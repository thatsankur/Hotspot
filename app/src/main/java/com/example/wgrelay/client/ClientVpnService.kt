package com.example.wgrelay.client

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import com.example.wgrelay.MainActivity
import com.example.wgrelay.R
import com.example.wgrelay.service.RelayForegroundService
import com.example.wgrelay.wireguard.WireGuardTunnelManager
import com.wireguard.config.Config
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class ClientProtocol(val label: String, val defaultPort: Int? = null) {
    WIREGUARD("WireGuard"),
    OPENVPN("OpenVPN"),
    SOCKS5("SOCKS5", 1080),
    HTTP("HTTP", 8080),
}

internal class ClientRequest(val protocol: ClientProtocol, val value: String, val port: Int = 0) {
    val endpoint: String
        get() = if (protocol == ClientProtocol.OPENVPN) {
            val remote = value.lineSequence().map { it.trim().split(Whitespace) }
                .lastOrNull { it.firstOrNull() == "remote" }
            remote?.getOrNull(1).orEmpty().trim('"', '[', ']')
        } else {
            value.trim().removeSurrounding("[", "]")
        }

    companion object {
        const val MAX_PROFILE_BYTES = 64 * 1024
        private val Whitespace = Regex("\\s+")
    }
}

internal data class ClientStatus(
    val protocol: ClientProtocol? = null,
    val connected: Boolean = false,
    val stopping: Boolean = false,
    val error: String? = null,
)

class ClientVpnService : VpnService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var connection: Job? = null
    private var nativeTunnel: NativeClientTunnel? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            disconnect()
            return START_NOT_STICKY
        }
        if (connection != null) return START_NOT_STICKY
        val protocol = ClientProtocol.entries.firstOrNull { it.name == intent?.getStringExtra("protocol") }
        val value = intent?.getStringExtra("value")
        if (protocol == null || value == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val request = ClientRequest(protocol, value, intent.getIntExtra("port", 0))
        try {
            showNotification("Connecting to ${protocol.label}")
        } catch (_: RuntimeException) {
            current.value = ClientStatus(error = "Android denied client service startup.")
            stopSelf()
            return START_NOT_STICKY
        }
        if (RelayForegroundService.serverActive) {
            current.value = ClientStatus(error = "Stop the HotShare server before connecting a client.")
            stopSelf()
            return START_NOT_STICKY
        }

        current.value = ClientStatus(protocol)
        connection = scope.launch(start = CoroutineStart.LAZY) {
            var error: String? = null
            var wireGuard: WireGuardTunnelManager? = null
            try {
                if (prepare(this@ClientVpnService) != null) error("Approve Android’s VPN request to connect.")
                if (protocol == ClientProtocol.WIREGUARD) {
                    val config = withContext(Dispatchers.IO) {
                        runCatching { Config.parse(value.byteInputStream()) }.getOrElse {
                            error("The WireGuard profile could not be read.")
                        }
                    }
                    wireGuard = WireGuardTunnelManager(this@ClientVpnService)
                    check(wireGuard.connect(config)) {
                        wireGuard.state.value.error ?: "WireGuard could not start."
                    }
                    connected(protocol)
                    wireGuard.state.first { !it.connected }
                } else {
                    val endpoint = resolveEndpoint(request.endpoint)
                    val engine = NativeClientTunnel.start(this@ClientVpnService, request, endpoint)
                    nativeTunnel = engine
                    val network = engine.awaitNetwork()
                    val tunnel = Builder()
                        .setSession("HotShare ${protocol.label}")
                        .setMtu(network.mtu)
                        .addAddress(network.address, network.prefix)
                        .addRoute("0.0.0.0", 0)
                        // The native engine shares this app's UID and needs an outside route to its server.
                        .addDisallowedApplication(packageName)
                    network.dns.forEach(tunnel::addDnsServer)
                    engine.attach(tunnel.establish() ?: error("Android did not establish the VPN."))
                    connected(protocol)
                    engine.relay()
                }
                error = "${protocol.label} connection closed."
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: ClientConnectionException) {
                error = failure.message
            } catch (failure: IllegalStateException) {
                error = failure.message
            } catch (_: Exception) {
                error = "${protocol.label} connection failed. Check the endpoint and try again."
            } finally {
                nativeTunnel?.close()
                nativeTunnel = null
                withContext(NonCancellable) {
                    runCatching { wireGuard?.disconnect() }
                    current.value = ClientStatus(error = error)
                    connection = null
                    stopSelf()
                }
            }
        }
        connection?.start()
        return START_NOT_STICKY
    }

    private fun connected(protocol: ClientProtocol) {
        current.value = ClientStatus(protocol, connected = true)
        showNotification("${protocol.label} connected")
    }

    private fun disconnect() {
        val job = connection
        if (job == null) {
            stopSelf()
            return
        }
        current.value = current.value.copy(stopping = true)
        job.cancel()
        nativeTunnel?.close()
    }

    override fun onRevoke() {
        scope.launch { disconnect() }
    }

    override fun onDestroy() {
        nativeTunnel?.close()
        scope.cancel()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private suspend fun resolveEndpoint(host: String): ClientEndpoint = withContext(Dispatchers.IO) {
        if (host.isBlank()) throw ClientConnectionException("Set a server endpoint in the profile or connection form.")
        val address = runCatching { InetAddresses.parseNumericAddress(host) }.getOrNull()
            ?: runCatching { InetAddress.getByName(host) }.getOrElse {
                throw ClientConnectionException("The server hostname could not be resolved.")
            }
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val source = connectivity.allNetworks.asSequence()
            .filter { connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
            .mapNotNull(connectivity::getLinkProperties)
            .filter { link ->
                link.routes.any { !it.hasGateway() && it.destination.prefixLength > 0 && it.destination.contains(address) }
            }
            .flatMap { it.linkAddresses.asSequence() }
            .firstOrNull { it.address.javaClass == address.javaClass }
        ClientEndpoint(checkNotNull(address.hostAddress), source?.address?.hostAddress)
    }

    private fun showNotification(message: String) {
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "Client connection", NotificationManager.IMPORTANCE_LOW),
        )
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags,
        )
        val stop = PendingIntent.getService(this, 0, Intent(this, ClientVpnService::class.java).setAction(STOP), flags)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_relay)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(message)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Disconnect", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val STOP = "com.example.wgrelay.CLIENT_STOP"
        private const val CHANNEL = "client-vpn"
        private const val NOTIFICATION_ID = 1081
        private val current = MutableStateFlow(ClientStatus())
        internal val status = current.asStateFlow()

        internal fun connect(context: Context, request: ClientRequest) {
            try {
                context.startForegroundService(
                    Intent(context, ClientVpnService::class.java)
                        .putExtra("protocol", request.protocol.name)
                        .putExtra("value", request.value)
                        .putExtra("port", request.port),
                )
            } catch (_: RuntimeException) {
                current.value = ClientStatus(error = "Android blocked client startup. Keep HotShare open and try again.")
            }
        }

        internal fun disconnect(context: Context) {
            context.startService(Intent(context, ClientVpnService::class.java).setAction(STOP))
        }
    }
}

internal data class ClientEndpoint(val host: String, val source: String?)
internal class ClientConnectionException(message: String) : Exception(message)
