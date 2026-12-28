package com.tanghuang.silentledger.util

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.tanghuang.silentledger.service.SilentAccessibilityService

data class VivoHealthStatus(
    val isAccessibilityEnabled: Boolean,
    val isAccessibilityConnected: Boolean,
    val isSmsGranted: Boolean,
    val isIgnoringBatteryOpt: Boolean,
    val deviceManufacturer: String,
    val isVivoDevice: Boolean,
)

object VivoSystemHelper {

    fun inspectStatus(context: Context): VivoHealthStatus {
        val manufacturer = Build.MANUFACTURER.orEmpty()
        return VivoHealthStatus(
            isAccessibilityEnabled = isAccessibilityServiceEnabled(context),
            isAccessibilityConnected = SilentAccessibilityService.isConnected.value,
            isSmsGranted = isSmsPermissionGranted(context),
            isIgnoringBatteryOpt = isIgnoringBatteryOptimizations(context),
            deviceManufacturer = manufacturer.ifBlank { "Android" },
            isVivoDevice = manufacturer.contains("vivo", ignoreCase = true) ||
                manufacturer.contains("iqoo", ignoreCase = true),
        )
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val expected = ComponentName(context, SilentAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        return enabled.split(':').any { raw ->
            val parsed = ComponentName.unflattenFromString(raw.trim())
            parsed == expected
        }
    }

    fun isSmsPermissionGranted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECEIVE_SMS) ==
            PackageManager.PERMISSION_GRANTED

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun openAccessibilitySettings(context: Context): Boolean =
        launchSafe(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))

    fun openBatteryOptimizationSettings(context: Context): Boolean =
        launchSafe(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))

    fun openAppDetailsSettings(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
        }
        return launchSafe(context, intent)
    }

    private fun launchSafe(context: Context, intent: Intent): Boolean =
        runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.isSuccess
}
