package com.example.wgrelay.service

import android.content.Context
import com.example.wgrelay.hotspot.HotspotCredentials

class RelaySettings(context: Context) {
    private val prefs = context.getSharedPreferences("relay_settings", Context.MODE_PRIVATE)

    var config: String
        get() = prefs.getString("wg_config", "").orEmpty()
        set(value) {
            prefs.edit().putString("wg_config", value).apply()
        }

    var autoStart: Boolean
        get() = prefs.getBoolean("auto_start", false)
        set(value) {
            prefs.edit().putBoolean("auto_start", value).apply()
        }

    var hotspotCredentials: HotspotCredentials?
        get() = HotspotCredentials.from(
            prefs.getString("hotspot_ssid", "").orEmpty(),
            prefs.getString("hotspot_passphrase", "").orEmpty(),
        )
        set(value) {
            prefs.edit().apply {
                if (value == null) {
                    remove("hotspot_ssid")
                    remove("hotspot_passphrase")
                } else {
                    putString("hotspot_ssid", value.ssid)
                    putString("hotspot_passphrase", value.passphrase)
                }
            }.apply()
        }

    var socksPort: Int
        get() = prefs.getInt("socks_port", 1080)
        set(value) { prefs.edit().putInt("socks_port", value).apply() }

    var httpPort: Int
        get() = prefs.getInt("http_port", 8080)
        set(value) { prefs.edit().putInt("http_port", value).apply() }

    var proxyEnabled: Boolean
        get() = prefs.getBoolean("proxy_enabled", config.isNotBlank())
        set(value) { prefs.edit().putBoolean("proxy_enabled", value).apply() }

    var proxyViaWireGuard: Boolean
        get() = prefs.getBoolean("proxy_via_wireguard", config.isNotBlank())
        set(value) { prefs.edit().putBoolean("proxy_via_wireguard", value).apply() }
}
