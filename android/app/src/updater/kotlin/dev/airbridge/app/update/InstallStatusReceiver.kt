package dev.airbridge.app.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Receives `PackageInstaller`'s verdict on an update. Not exported: only our own intent reaches it. */
class InstallStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Updates.get(context)?.onInstallStatus(intent)
    }
}
