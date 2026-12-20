package dev.airbridge.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Restarts the relay after a reboot or an app update. An update stops the service, and
 * Android only rebinds the notification listener, so OTPs would wait until the app is opened.
 * Both broadcasts allow a foreground-service start from the background.
 */
class RelayStartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        AirBridgeService.startFromBackground(context, action.substringAfterLast('.'))
    }
}
