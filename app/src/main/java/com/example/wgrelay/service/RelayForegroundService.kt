package com.example.wgrelay.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.example.wgrelay.client.ClientVpnService
import com.example.wgrelay.MainActivity
import com.example.wgrelay.R
import com.example.wgrelay.admin.DeviceOwnerHelper
import com.example.wgrelay.hotspot.HotspotEndpoint
import com.example.wgrelay.hotspot.HotspotStatus
import com.example.wgrelay.hotspot.LocalOnlyHotspotManager
import com.example.wgrelay.relay.HighVolumeRelayServer
import com.example.wgrelay.relay.MobileUplink
import com.example.wgrelay.relay.RelayStats
import com.example.wgrelay.vpn.VpnProtocol
import com.example.wgrelay.vpn.VpnServerManager
import com.example.wgrelay.wireguard.WireGuardState
import com.example.wgrelay.wireguard.WireGuardTunnelManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class RelayPhase { IDLE, STARTING, RUNNING, RECOVERING, STOPPING }

data class ServerStatus(
    val socksPort: Int? = null,
    val httpPort: Int? = null,
    val vpnPorts: Map<VpnProtocol, Int> = emptyMap(),
    val relay: RelayStats = RelayStats(),
)

data class ServiceSnapshot(
    val phase: RelayPhase = RelayPhase.IDLE,
    val hotspot: HotspotStatus = HotspotStatus(),
    val wireGuard: WireGuardState = WireGuardState(),
    val servers: ServerStatus = ServerStatus(),
    val error: String? = null,
)

class RelayForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var hotspot: LocalOnlyHotspotManager
    private lateinit var wireGuard: WireGuardTunnelManager
    private lateinit var mobile: MobileUplink
    private lateinit var vpn: VpnServerManager
    private var relay: HighVolumeRelayServer? = null
    private var relayStatsJob: Job? = null
    private val runningVpns = mutableMapOf<VpnProtocol, Process>()
    private val requestedVpns = mutableSetOf<VpnProtocol>()
    private var proxyRequested = false
    private val servers = MutableStateFlow(ServerStatus())
    private lateinit var settings: RelaySettings
    private val phase = MutableStateFlow(RelayPhase.IDLE)
    private val issue = MutableStateFlow<String?>(null)

    private var runJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        hotspot = LocalOnlyHotspotManager(this)
        wireGuard = WireGuardTunnelManager(this)
        mobile = MobileUplink(this)
        vpn = VpnServerManager(this)
        settings = RelaySettings(this)
        scope.launch {
            combine(phase, hotspot.state, wireGuard.state, servers, issue, ::ServiceSnapshot)
                .collect { current.value = it }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            if (runJob == null) {
                stopSelf()
            } else {
                phase.value = RelayPhase.STOPPING
                runJob?.cancel()
            }
            return START_NOT_STICKY
        }

        val action = intent?.action
        if (ClientVpnService.status.value.protocol != null) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_PROXY_START -> {
                proxyRequested = true
                settings.proxyEnabled = true
                issue.value = null
            }
            ACTION_PROXY_STOP -> {
                proxyRequested = false
                settings.proxyEnabled = false
                issue.value = null
            }
            ACTION_VPN_START, ACTION_VPN_STOP -> {
                val kind = intent?.getStringExtra(EXTRA_VPN)
                    ?.let { name -> VpnProtocol.entries.firstOrNull { it.name == name } }
                if (kind != null) {
                    if (action == ACTION_VPN_START) requestedVpns.add(kind) else requestedVpns.remove(kind)
                    issue.value = null
                }
            }
            ACTION_RESTORE, null -> if (runJob == null) proxyRequested = settings.proxyEnabled
        }
        if (runJob != null) return START_STICKY
        if (action == ACTION_PROXY_STOP || action == ACTION_VPN_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            showForegroundNotification()
        } catch (_: RuntimeException) {
            issue.value = "Android denied foreground service startup."
            publishIdle()
            stopSelf()
            return START_NOT_STICKY
        }

        issue.value = null
        phase.value = RelayPhase.STARTING
        current.value = current.value.copy(phase = RelayPhase.STARTING, error = null)
        runJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                resourceOwner.withLock { runRelay() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RelayFailure) {
                issue.value = e.message
            } catch (e: Exception) {
                issue.value = "Relay stopped (${e.javaClass.simpleName})."
            } finally {
                phase.value = RelayPhase.IDLE
                publishIdle()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_STICKY
    }

    private suspend fun runRelay() {
        try {
            withContext(Dispatchers.IO) {
                DeviceOwnerHelper(this@RelayForegroundService).grantRuntimePermissions(settings.autoStart)
            }
            if (!DeviceOwnerHelper.canStartHotspot(this)) {
                throw RelayFailure("Grant hotspot permission from the app before starting.")
            }
            acquireLocks()
            var retry = false
            var backoff = 2_000L
            while (true) {
                try {
                    hotspot.start(settings.hotspotCredentials)
                    val started = withTimeoutOrNull(20_000) {
                        hotspot.state.first { it.active || it.error != null }
                    }
                    if (started?.active != true) {
                        throw RelayFailure(started?.error ?: "Local-only hotspot startup timed out.")
                    }
                    val endpoint = hotspot.awaitEndpoint()
                        ?: throw RelayFailure(hotspot.state.value.error ?: "Could not find the hotspot IPv4 address.")
                    phase.value = RelayPhase.RUNNING
                    issue.value = null
                    retry = true
                    backoff = 2_000L
                    while (hotspot.state.value.active) {
                        updateServers(endpoint)
                        delay(500)
                    }
                    throw RelayFailure(hotspot.state.value.error ?: "Hotspot was lost.")
                } catch (e: RelayFailure) {
                    if (!retry) throw e
                    phase.value = RelayPhase.RECOVERING
                    issue.value = e.message
                    releaseComponents()
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(30_000)
                }
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    releaseComponents()
                } finally {
                    releaseLocks()
                }
            }
        }
    }

    private suspend fun updateServers(endpoint: HotspotEndpoint) {
        if (!proxyRequested && relay != null) stopProxy()

        val activeRelay = relay
        if (activeRelay != null) {
            val error = activeRelay.error.value
            if (error != null || (settings.proxyViaWireGuard && !wireGuard.hasVpnRoute())) {
                stopProxy()
                issue.value = error ?: "The WireGuard uplink was lost. Reconnecting…"
            }
        }

        for (kind in VpnProtocol.entries) {
            val process = runningVpns[kind]
            if (process != null && (kind !in requestedVpns || !process.isAlive || mobile.activeNetwork() == null)) {
                stopVpn(kind)
                if (kind in requestedVpns) {
                    issue.value = "${kind.title} stopped. Check mobile data and start it again."
                    requestedVpns.remove(kind)
                }
            }
        }

        if (proxyRequested && relay == null) {
            try {
                startProxy(endpoint)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                stopProxy()
                proxyRequested = false
                settings.proxyEnabled = false
                issue.value = (e as? RelayFailure)?.message ?: "Could not listen on the selected proxy ports."
            }
        }

        for (kind in requestedVpns.toList()) {
            if (kind in runningVpns) continue
            try {
                if (wireGuard.state.value.connected) {
                    throw RelayFailure("Stop the WireGuard proxy uplink before starting a VPN server.")
                }
                if (mobile.activeNetwork() == null) throw RelayFailure("Enable mobile data before starting a VPN server.")
                val port = vpn.port(kind)
                val address = endpoint.address.hostAddress ?: throw RelayFailure("Hotspot address unavailable.")
                val process = withContext(NonCancellable) { vpn.start(kind, address, port) }
                runningVpns[kind] = process
                servers.value = servers.value.copy(vpnPorts = servers.value.vpnPorts + (kind to port))
                issue.value = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                requestedVpns.remove(kind)
                issue.value = e.message ?: "Could not start ${kind.title}."
            }
        }
    }

    private suspend fun startProxy(endpoint: HotspotEndpoint) {
        val viaVpn = settings.proxyViaWireGuard
        if (viaVpn) {
            if (runningVpns.isNotEmpty()) {
                throw RelayFailure("Stop the VPN servers before using a WireGuard proxy uplink.")
            }
            if (wireGuard.prepareVpnIntent() != null) {
                throw RelayFailure("Approve WireGuard VPN access from the SOCKS5 tab.")
            }
            if (!wireGuard.hasCellularUplink()) throw RelayFailure("Enable mobile data for the WireGuard uplink.")
            val config = try {
                withContext(Dispatchers.IO) { WireGuardTunnelManager.parseConfig(settings.config, packageName) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw RelayFailure("Enter a valid WireGuard uplink configuration.")
            }
            if (!wireGuard.connect(config, endpoint.prefix)) {
                throw RelayFailure(wireGuard.state.value.error ?: "WireGuard could not start.")
            }
            val routeReady = withTimeoutOrNull(8_000) {
                while (!wireGuard.hasVpnRoute()) delay(200)
                true
            }
            if (routeReady != true) throw RelayFailure("Android did not make the WireGuard network available.")
        }

        val server = HighVolumeRelayServer(
            socksPort = settings.socksPort,
            httpPort = settings.httpPort,
            connectUpstream = if (viaVpn) wireGuard::connectUpstream else mobile::connect,
        )
        relay = server
        withContext(Dispatchers.IO) { server.start(endpoint.address, endpoint.prefix::contains) }
        val ports = checkNotNull(server.ports)
        servers.value = servers.value.copy(socksPort = ports.first, httpPort = ports.second, relay = RelayStats())
        relayStatsJob = scope.launch {
            server.state.collect { stats -> servers.value = servers.value.copy(relay = stats) }
        }
        issue.value = null
    }

    private suspend fun stopProxy() {
        relayStatsJob?.cancel()
        relayStatsJob = null
        val old = relay
        relay = null
        try {
            withContext(Dispatchers.IO) { old?.stop() }
        } finally {
            wireGuard.disconnect()
            servers.value = servers.value.copy(
                socksPort = null,
                httpPort = null,
                relay = old?.state?.value ?: servers.value.relay,
            )
        }
    }

    private suspend fun stopVpn(kind: VpnProtocol) {
        val process = runningVpns.remove(kind) ?: return
        withContext(Dispatchers.IO) { vpn.stop(process) }
        servers.value = servers.value.copy(vpnPorts = servers.value.vpnPorts - kind)
    }

    private suspend fun releaseComponents() = withContext(NonCancellable) {
        try {
            for (kind in runningVpns.keys.toList()) stopVpn(kind)
        } finally {
            try {
                stopProxy()
            } finally {
                hotspot.stop()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wgrelay:cpu").apply { acquire() }
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "wgrelay:wifi").apply { acquire() }
    }

    private fun releaseLocks() {
        try {
            wifiLock?.takeIf { it.isHeld }?.release()
        } finally {
            wifiLock = null
            wakeLock?.takeIf { it.isHeld }?.release()
            wakeLock = null
        }
    }

    private fun showForegroundNotification() {
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Relay service", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RelayForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_relay)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Hotspot and VPN relay service")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Open", open).build())
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()

        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        startForeground(NOTIFICATION_ID, notification, type)
    }

    private fun publishIdle() {
        current.value = ServiceSnapshot(servers = servers.value, error = issue.value)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private class RelayFailure(message: String) : Exception(message)

    companion object {
        private const val CHANNEL = "relay"
        private const val NOTIFICATION_ID = 1080
        private const val ACTION_STOP = "com.example.wgrelay.STOP"
        private const val ACTION_RESTORE = "com.example.wgrelay.RESTORE"
        private const val ACTION_PROXY_START = "com.example.wgrelay.PROXY_START"
        private const val ACTION_PROXY_STOP = "com.example.wgrelay.PROXY_STOP"
        private const val ACTION_VPN_START = "com.example.wgrelay.VPN_START"
        private const val ACTION_VPN_STOP = "com.example.wgrelay.VPN_STOP"
        private const val EXTRA_VPN = "vpn"
        private val resourceOwner = Mutex()
        private val current = MutableStateFlow(ServiceSnapshot())
        val snapshot = current.asStateFlow()
        internal val serverActive get() = current.value.phase != RelayPhase.IDLE

        fun requestStart(context: Context, restoreProxy: Boolean = false) {
            startForeground(context, Intent(context, RelayForegroundService::class.java).apply {
                if (restoreProxy) action = ACTION_RESTORE
                else action = "com.example.wgrelay.START"
            })
        }

        fun requestProxy(context: Context, enabled: Boolean) {
            val intent = Intent(context, RelayForegroundService::class.java)
                .setAction(if (enabled) ACTION_PROXY_START else ACTION_PROXY_STOP)
            if (enabled) startForeground(context, intent) else context.startService(intent)
        }

        fun requestVpn(context: Context, protocol: VpnProtocol, enabled: Boolean) {
            val intent = Intent(context, RelayForegroundService::class.java)
                .setAction(if (enabled) ACTION_VPN_START else ACTION_VPN_STOP)
                .putExtra(EXTRA_VPN, protocol.name)
            if (enabled) startForeground(context, intent) else context.startService(intent)
        }

        private fun startForeground(context: Context, intent: Intent) {
            try {
                context.startForegroundService(intent)
            } catch (_: IllegalStateException) {
                current.value = ServiceSnapshot(error = "Android blocked background startup. Open the app to start it.")
            } catch (_: SecurityException) {
                current.value = ServiceSnapshot(error = "Android denied permission to start the relay.")
            }
        }

        fun requestStop(context: Context) {
            context.startService(Intent(context, RelayForegroundService::class.java).setAction(ACTION_STOP))
        }
    }
}
