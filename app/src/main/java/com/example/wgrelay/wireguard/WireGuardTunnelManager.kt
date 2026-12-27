package com.example.wgrelay.wireguard

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import com.example.wgrelay.hotspot.Ipv4Prefix
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.InetNetwork
import com.wireguard.config.Peer
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketException
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

data class WireGuardState(
    val connected: Boolean = false,
    val tunnelName: String? = null,
    val error: String? = null,
)

class WireGuardTunnelManager(private val context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val status = MutableStateFlow(WireGuardState())
    val state = status.asStateFlow()

    private val backend by lazy { GoBackend(context.applicationContext) }
    @Volatile private var tunnel: Tunnel? = null
    @Volatile private var appliedConfig: Config? = null

    fun prepareVpnIntent(): Intent? = VpnService.prepare(context)

    suspend fun connect(config: Config, hotspotPrefix: Ipv4Prefix? = null): Boolean = withContext(Dispatchers.IO) {
        val relayTunnel = object : Tunnel {
            override fun getName() = "wg-relay"

            override fun onStateChange(newState: Tunnel.State) {
                if (tunnel !== this) return
                status.value = WireGuardState(
                    connected = newState == Tunnel.State.UP,
                    tunnelName = name,
                )
            }
        }
        tunnel = relayTunnel
        try {
            val routedConfig = if (hotspotPrefix == null) config else withoutHotspotRoute(config, hotspotPrefix)
            appliedConfig = routedConfig
            check(backend.setState(relayTunnel, Tunnel.State.UP, routedConfig) == Tunnel.State.UP)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = if (prepareVpnIntent() != null) {
                "VPN authorization is required. Open the app and tap Start relay."
            } else {
                "WireGuard startup failed (${e.javaClass.simpleName}). Check the peer endpoint and addresses."
            }
            status.value = WireGuardState(tunnelName = relayTunnel.name, error = message)
            false
        } catch (_: LinkageError) {
            status.value = WireGuardState(error = "The bundled WireGuard native library could not load.")
            false
        }
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        val previous = tunnel
        tunnel = null
        appliedConfig = null
        try {
            if (previous != null && status.value.connected) {
                backend.setState(previous, Tunnel.State.DOWN, null)
            }
        } finally {
            // Also stop an idle VPN service left behind after a failed GoBackend startup.
            if (previous != null) {
                context.stopService(Intent(context, GoBackend.VpnService::class.java))
            }
            status.value = WireGuardState()
        }
    }

    fun hasCellularUplink(): Boolean {
        val network = connectivity.activeNetwork ?: return false
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCellularUplink()
    }

    fun hasVpnRoute(): Boolean = vpnNetwork() != null

    fun connectUpstream(host: String, port: Int, ipv4Only: Boolean, newSocket: () -> Socket): Socket {
        val (network, properties) = vpnNetwork() ?: throw SocketException("WireGuard network unavailable")
        val literal = runCatching { InetAddresses.parseNumericAddress(host) }.getOrNull()
        val addresses = if (literal != null) {
            listOf(literal)
        } else {
            if (properties.dnsServers.none { isRouted(properties, it) }) {
                throw UnknownHostException("Configure a routed DNS server in the WireGuard interface")
            }
            network.getAllByName(host).toList()
        }

        val localAddresses = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .flatMap { it.inetAddresses.toList() }.toSet()
        var failure: IOException = SocketException("No WireGuard route to destination")
        val deadline = System.nanoTime() + 10_000_000_000L
        for (address in addresses) {
            if (ipv4Only && address.address.size != 4) continue
            if (!isRouted(properties, address) || address in localAddresses) continue
            val source = properties.linkAddresses.firstOrNull {
                it.address.address.size == address.address.size
            }?.address ?: continue
            val timeLeftMs = (deadline - System.nanoTime()) / 1_000_000L
            if (timeLeftMs <= 0) break

            val socket = newSocket()
            try {
                network.bindSocket(socket)
                socket.bind(InetSocketAddress(source, 0))
                socket.connect(InetSocketAddress(address, port), timeLeftMs.coerceAtMost(4_000).toInt())
                if (vpnNetwork()?.first != network) throw SocketException("WireGuard network changed")
                return socket
            } catch (e: IOException) {
                socket.close()
                failure = e
            }
        }
        throw failure
    }

    private fun vpnNetwork(): Pair<Network, LinkProperties>? {
        val config = appliedConfig ?: return null
        if (!state.value.connected) return null
        val network = connectivity.activeNetwork ?: return null
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return null
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            !capabilities.hasCellularUplink()
        ) return null
        val properties = connectivity.getLinkProperties(network) ?: return null
        val addresses = properties.linkAddresses.map { it.address }.toSet()
        if (!addresses.containsAll(config.getInterface().addresses.map { it.address })) return null
        return network to properties
    }

    private fun NetworkCapabilities.hasCellularUplink(): Boolean =
        hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            NON_CELLULAR_UPLINKS.none(::hasTransport) &&
            (Build.VERSION.SDK_INT < 31 || !hasTransport(NetworkCapabilities.TRANSPORT_USB))

    private fun isRouted(properties: LinkProperties, address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isMulticastAddress
        ) return false
        return properties.routes.any {
            it.destination.contains(address) && it.`interface` == properties.interfaceName
        }
    }

    companion object {
        private val NON_CELLULAR_UPLINKS = intArrayOf(
            NetworkCapabilities.TRANSPORT_WIFI,
            NetworkCapabilities.TRANSPORT_ETHERNET,
            NetworkCapabilities.TRANSPORT_BLUETOOTH,
        )

        fun parseConfig(text: String, packageName: String): Config {
            val config = text.reader().buffered().use { Config.parse(it) }
            val vpnInterface = config.getInterface()
            require(vpnInterface.addresses.isNotEmpty()) { "Add an Address to the WireGuard interface." }
            require(config.peers.any { it.allowedIps.isNotEmpty() }) { "Add a peer with AllowedIPs." }
            require(
                packageName !in vpnInterface.excludedApplications &&
                    (vpnInterface.includedApplications.isEmpty() || packageName in vpnInterface.includedApplications),
            ) { "The WireGuard config must include the relay app in VPN routing." }
            return config
        }

        private fun withoutHotspotRoute(config: Config, hotspot: Ipv4Prefix): Config {
            val result = Config.Builder().setInterface(config.getInterface())
            for (peer in config.peers) {
                val routes = peer.allowedIps.flatMap { route ->
                    val address = route.address
                    if (address is Inet4Address) {
                        // Leave the hotspot subnet in Android's local routing table.
                        Ipv4Prefix(address, route.mask).excluding(hotspot).map { InetNetwork.parse(it.toString()) }
                    } else {
                        listOf(route)
                    }
                }
                val builder = Peer.Builder().setPublicKey(peer.publicKey).addAllowedIps(routes)
                peer.endpoint.ifPresent { builder.setEndpoint(it) }
                peer.persistentKeepalive.ifPresent { builder.setPersistentKeepalive(it) }
                peer.preSharedKey.ifPresent { builder.setPreSharedKey(it) }
                result.addPeer(builder.build())
            }
            return result.build()
        }
    }
}
