package com.example.wgrelay.admin

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

class DeviceOwnerHelper(private val context: Context) {
    private val policy = context.getSystemService(DevicePolicyManager::class.java)
    private val admin = ComponentName(context, RelayDeviceAdminReceiver::class.java)

    val isDeviceOwner: Boolean
        get() = policy.isDeviceOwnerApp(context.packageName)

    val isUninstallBlocked: Boolean
        get() = isDeviceOwner && runCatching {
            policy.isUninstallBlocked(admin, context.packageName)
        }.getOrDefault(false)

    fun grantRuntimePermissions(autoStart: Boolean) {
        if (!isDeviceOwner) return
        val backgroundPermissions = if (autoStart && Build.VERSION.SDK_INT in 29..32) {
            listOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        } else {
            emptyList()
        }
        for (permission in hotspotPermissions + backgroundPermissions + notificationPermissions) {
            runCatching {
                policy.setPermissionGrantState(
                    admin,
                    context.packageName,
                    permission,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
                )
            }
        }
    }

    fun setUninstallBlocked(blocked: Boolean): Boolean {
        if (!isDeviceOwner) return false
        return runCatching {
            policy.setUninstallBlocked(admin, context.packageName, blocked)
            policy.isUninstallBlocked(admin, context.packageName) == blocked
        }.getOrDefault(false)
    }

    companion object {
        val hotspotPermissions: List<String>
            get() = if (Build.VERSION.SDK_INT >= 33) {
                listOf(Manifest.permission.NEARBY_WIFI_DEVICES)
            } else {
                listOf(
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                )
            }

        val notificationPermissions: List<String>
            get() = if (Build.VERSION.SDK_INT >= 33) {
                listOf(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                emptyList()
            }

        fun canStartHotspot(context: Context): Boolean {
            val required = if (Build.VERSION.SDK_INT >= 33) {
                Manifest.permission.NEARBY_WIFI_DEVICES
            } else {
                Manifest.permission.ACCESS_FINE_LOCATION
            }
            return context.checkSelfPermission(required) == PackageManager.PERMISSION_GRANTED
        }
    }
}
