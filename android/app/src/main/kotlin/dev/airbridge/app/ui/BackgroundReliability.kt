package dev.airbridge.app.ui

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * Settings that decide whether the relay survives in the background. Android's battery
 * optimization exemption lets the notification listener restart the relay and keeps the
 * network up in Doze. vivo (OriginOS) adds its own Autostart and background-power switches,
 * which have no public API to read, so the app can only open them.
 */
internal object BackgroundReliability {
    val isVivo: Boolean
        get() = Build.MANUFACTURER.equals("vivo", ignoreCase = true) ||
            Build.BRAND.equals("vivo", ignoreCase = true) ||
            Build.BRAND.equals("iqoo", ignoreCase = true)

    fun isIgnoringBatteryOptimizations(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true

    /** Shows Android's one-tap "Allow AirBridge to run in the background?" dialog. */
    @SuppressLint("BatteryLife")
    fun requestBatteryExemption(context: Context) {
        val request = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.fromParts("package", context.packageName, null)
        )
        if (!launch(context, request)) {
            launch(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    /** vivo Settings > Apps > Autostart. */
    fun openVivoAutostart(context: Context) {
        val opened = launch(
            context,
            Intent(VIVO_AUTOSTART_ACTION).setComponent(
                ComponentName(
                    "com.android.settings",
                    "com.vivo.overseas.settings.OverseasSettings\$SelfStartListActivity"
                )
            )
        ) || launch(context, Intent(VIVO_AUTOSTART_ACTION))
        if (!opened) openAppDetails(context)
    }

    /** vivo Settings > Battery > Background power consumption management. */
    fun openVivoBackgroundPower(context: Context) {
        if (!launch(context, Intent(VIVO_BACKGROUND_POWER_ACTION))) openAppDetails(context)
    }

    private fun openAppDetails(context: Context) {
        launch(
            context,
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null)
            )
        )
    }

    private fun launch(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) {
        // The screen is missing or not exported on this build.
        false
    }

    private const val VIVO_AUTOSTART_ACTION = "com.iqoo.secure.BGSTARTUPMANAGER"
    private const val VIVO_BACKGROUND_POWER_ACTION = "com.iqoo.powersaving.battery.high.power.jump"
}
