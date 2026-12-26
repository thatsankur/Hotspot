package com.example.wgrelay.hotspot

import android.annotation.SuppressLint
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiSsid
import android.os.Build
import androidx.annotation.RequiresApi
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executor

internal object ConfiguredHotspotApi {
    private const val ANDROID_36_1 = 3_600_001

    val available: Boolean by lazy {
        when {
            Build.VERSION.SDK_INT > 36 -> true
            Build.VERSION.SDK_INT < 36 -> false
            else -> runCatching {
                Build.VERSION::class.java.getField("SDK_INT_FULL").getInt(null) >= ANDROID_36_1
            }.getOrDefault(false)
        }
    }

    // The referenced APIs are public in 36.1, beyond the SDK used by lint.
    @SuppressLint("PrivateApi")
    @RequiresApi(36)
    fun start(
        wifi: WifiManager,
        executor: Executor,
        callback: WifiManager.LocalOnlyHotspotCallback,
        credentials: HotspotCredentials,
    ) {
        try {
            val builderType = Class.forName("android.net.wifi.SoftApConfiguration\$Builder")
            val builder = builderType.getConstructor().newInstance()
            builderType.getMethod("setWifiSsid", WifiSsid::class.java)
                .invoke(builder, WifiSsid.fromBytes(credentials.ssid.toByteArray(Charsets.UTF_8)))
            builderType.getMethod("setPassphrase", String::class.java, Int::class.javaPrimitiveType)
                .invoke(builder, credentials.passphrase, SoftApConfiguration.SECURITY_TYPE_WPA2_PSK)
            val config = builderType.getMethod("build").invoke(builder)
            WifiManager::class.java.getMethod(
                "startLocalOnlyHotspotWithConfiguration",
                SoftApConfiguration::class.java,
                Executor::class.java,
                WifiManager.LocalOnlyHotspotCallback::class.java,
            ).invoke(wifi, config, executor, callback)
        } catch (e: InvocationTargetException) {
            throw (e.targetException as? RuntimeException ?: e)
        }
    }
}
