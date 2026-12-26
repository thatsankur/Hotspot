package com.example.wgrelay.hotspot

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class HotspotStatus(
    val active: Boolean = false,
    val ssid: String? = null,
    val passphrase: String? = null,
    val address: String? = null,
    val error: String? = null,
)

data class HotspotEndpoint(val address: Inet4Address, val prefix: Ipv4Prefix)

@MainThread
class LocalOnlyHotspotManager(private val context: Context) {
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val status = MutableStateFlow(HotspotStatus())
    val state = status.asStateFlow()

    private var callback: WifiManager.LocalOnlyHotspotCallback? = null
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var addressesBeforeStart = emptySet<Inet4Address>()

    suspend fun start(custom: HotspotCredentials?) {
        if (callback != null) return
        addressesBeforeStart = withContext(Dispatchers.IO) {
            wifiAddresses().mapTo(mutableSetOf()) { it.endpoint.address }
        }
        val request = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                if (callback !== this) {
                    res.close()
                    return
                }
                reservation = res
                status.value = credentials(res)
            }

            override fun onStopped() {
                if (callback !== this) return
                callback = null
                reservation = null
                status.value = HotspotStatus(error = "Android stopped the local-only hotspot.")
            }

            override fun onFailed(reason: Int) {
                if (callback !== this) return
                callback = null
                val message = when (reason) {
                    ERROR_NO_CHANNEL -> "No Wi-Fi channel is available."
                    ERROR_INCOMPATIBLE_MODE -> "Turn off Internet tethering and try again."
                    ERROR_TETHERING_DISALLOWED -> "Device policy disallows the hotspot."
                    else -> "Android could not start the hotspot (error $reason)."
                }
                status.value = HotspotStatus(error = message)
            }
        }

        callback = request
        status.value = HotspotStatus()
        try {
            if (custom != null && Build.VERSION.SDK_INT >= 36 && ConfiguredHotspotApi.available) {
                ConfiguredHotspotApi.start(wifi, context.mainExecutor, request, custom)
            } else {
                wifi.startLocalOnlyHotspot(request, handler)
            }
        } catch (_: SecurityException) {
            callback = null
            status.value = HotspotStatus(error = hotspotPermissionMessage())
        } catch (_: ReflectiveOperationException) {
            callback = null
            status.value = HotspotStatus(error = "Custom hotspot settings are unavailable on this device.")
        } catch (e: RuntimeException) {
            callback = null
            status.value = HotspotStatus(error = "Android rejected the hotspot request (${e.javaClass.simpleName}).")
        }
    }

    suspend fun awaitEndpoint(): HotspotEndpoint? = withTimeoutOrNull(10_000) {
        while (status.value.active) {
            val previous = addressesBeforeStart
            val endpoint = withContext(Dispatchers.IO) { findEndpoint(previous) }
            if (endpoint != null && status.value.active) {
                status.value = status.value.copy(address = endpoint.address.hostAddress)
                return@withTimeoutOrNull endpoint
            }
            delay(250)
        }
        null
    }

    fun stop() {
        callback = null
        val oldReservation = reservation
        reservation = null
        try {
            oldReservation?.close()
        } finally {
            status.value = HotspotStatus()
        }
    }

    private fun hotspotPermissionMessage(): String {
        if (Build.VERSION.SDK_INT >= 33) return "Grant Nearby devices permission to start the hotspot."
        if (!context.getSystemService(LocationManager::class.java).isLocationEnabled) {
            return "Enable Location in Android Settings to start the hotspot."
        }
        if (context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return "Open the app to start the hotspot. For boot startup, allow Location all the time."
        }
        return "Android denied the hotspot request. Check Location permission and device policy."
    }

    @Suppress("DEPRECATION")
    private fun credentials(res: WifiManager.LocalOnlyHotspotReservation): HotspotStatus =
        if (Build.VERSION.SDK_INT >= 30) {
            val config = res.softApConfiguration
            HotspotStatus(active = true, ssid = config.ssid, passphrase = config.passphrase)
        } else {
            val config = res.wifiConfiguration
            HotspotStatus(
                active = true,
                ssid = config?.SSID?.removeSurrounding("\""),
                passphrase = config?.preSharedKey?.removeSurrounding("\""),
            )
        }

    // LocalOnlyHotspotReservation supplies credentials but no interface or gateway address.
    @Suppress("DEPRECATION")
    private fun findEndpoint(previous: Set<Inet4Address>): HotspotEndpoint? {
        val managed = connectivity.allNetworks.flatMap { network ->
            val properties = connectivity.getLinkProperties(network)
            properties?.linkAddresses.orEmpty().map { it.address }
        }.toSet()
        val candidates = wifiAddresses().filter { it.endpoint.address !in managed }
        return candidates.filter { it.endpoint.address !in previous }.let { added ->
            when {
                added.isNotEmpty() -> added.singleOrNull()
                else -> candidates.filter { it.apName }.singleOrNull()
            }
        }?.endpoint
    }

    private data class WifiAddress(val endpoint: HotspotEndpoint, val apName: Boolean)

    private fun wifiAddresses(): List<WifiAddress> =
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().flatMap { iface ->
            val apName = iface.name.startsWith("ap") || iface.name.startsWith("softap") ||
                iface.name.startsWith("swlan")
            val wifiName = apName || iface.name.startsWith("wlan") || iface.name.startsWith("wifi")
            if (!wifiName || !iface.isUp) return@flatMap emptyList()
            iface.interfaceAddresses.mapNotNull { entry ->
                val address = entry.address as? Inet4Address ?: return@mapNotNull null
                val length = entry.networkPrefixLength.toInt()
                if (!address.isSiteLocalAddress || length !in 1..30) return@mapNotNull null
                WifiAddress(HotspotEndpoint(address, Ipv4Prefix(address, length)), apName)
            }
        }
}
