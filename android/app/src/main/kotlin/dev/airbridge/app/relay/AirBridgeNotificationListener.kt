package dev.airbridge.app.relay

import android.app.Notification
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import dev.airbridge.app.AirBridgeApplication
import dev.airbridge.app.AppContainer
import dev.airbridge.app.ServiceCommand
import dev.airbridge.app.service.AirBridgeService
import dev.airbridge.app.util.truncateUtf8
import dev.airbridge.core.ClipboardSetPayload
import dev.airbridge.core.NotificationPostPayload
import dev.airbridge.core.OtpExtractor

/**
 * Mirrors Android notifications to the Mac (PROTOCOL §8.3), caches quick-reply actions,
 * applies remote replies/dismissals and auto-copies OTPs.
 */
class AirBridgeNotificationListener : NotificationListenerService() {

    private data class CachedNotification(
        val statusBarKey: String,
        val action: Notification.Action,
        val remoteInput: android.app.RemoteInput,
        val cachedAt: Long
    )

    private val lock = Any()
    private val cache = LinkedHashMap<String, CachedNotification>()

    private val container: AppContainer
        get() = (application as AirBridgeApplication).container

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onListenerConnected() {
        instance = this
        // Android rebinds the listener on its own after a crash, force-stop or app update,
        // without starting the relay service; nothing else would start it until the app opens.
        AirBridgeService.startFromBackground(this, "notification listener connected")
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /**
     * True for the phone dialer's own missed-call notification while the Mac is receiving
     * missed calls as missed_call packets, so the call is not shown twice. Only the default
     * dialer, the system dialer and Telecom itself count: other apps' missed_call
     * notifications (VoIP apps) are not in the call log and keep being mirrored.
     */
    private fun isDialerMissedCall(sbn: StatusBarNotification): Boolean {
        // Notification.CATEGORY_MISSED_CALL is API 30; the literal keeps API 26-29 lint-clean.
        if (sbn.notification.category != "missed_call") return false
        if (!container.state.missedCallsRequested.value) return false
        return sbn.packageName in dialerPackages()
    }

    private fun dialerPackages(): Set<String> {
        val telecom = getSystemService(TelecomManager::class.java) ?: return setOf(TELECOM_PACKAGE)
        return buildSet {
            add(TELECOM_PACKAGE)
            telecom.defaultDialerPackage?.let { add(it) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                telecom.systemDialerPackage?.let { add(it) }
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        if (isDialerMissedCall(sbn)) return
        if (container.preferences.isPackageMuted(sbn.packageName)) return

        val key = protocolKey(sbn)
        val extras = sbn.notification.extras
        val title = truncateUtf8(
            extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
            512
        )
        val text = truncateUtf8(
            (
                extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                    ?: extras.getCharSequence(Notification.EXTRA_TEXT)
                )?.toString().orEmpty(),
            4096
        )

        val replyAction = sbn.notification.actions
            ?.firstOrNull { !it.remoteInputs.isNullOrEmpty() }
        val remoteInput = replyAction?.remoteInputs?.firstOrNull()

        if (replyAction != null && remoteInput != null) {
            synchronized(lock) {
                cache[key] = CachedNotification(
                    statusBarKey = sbn.key,
                    action = replyAction,
                    remoteInput = remoteInput,
                    cachedAt = System.currentTimeMillis()
                )
                while (cache.size > MAX_CACHE) {
                    val oldest = cache.keys.firstOrNull() ?: break
                    cache.remove(oldest)
                }
            }
        }

        AirBridgeService.startFromBackground(this, "notification posted")

        val payload = runCatching {
            NotificationPostPayload(
                key = key,
                app = truncateUtf8(appLabel(sbn.packageName), 128),
                title = title,
                text = text,
                postedAt = sbn.postTime.coerceAtLeast(0),
                replyable = replyAction != null
            )
        }.getOrNull() ?: return
        submit(ServiceCommand.Send(payload))

        if (container.preferences.autoCopyOtp.value) {
            val otp = OtpExtractor.extract("$title $text") ?: return
            copyOtp(otp)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        if (isDialerMissedCall(sbn)) return
        if (container.preferences.isPackageMuted(sbn.packageName)) return
        val key = protocolKey(sbn)
        synchronized(lock) { cache.remove(key) }
        submit(ServiceCommand.Send(dev.airbridge.core.NotificationDismissPayload(key)))
    }

    // MARK: Remote actions

    private fun dismiss(key: String) {
        val cached = synchronized(lock) { cache.remove(key) }
        try {
            cancelNotification(cached?.statusBarKey ?: key)
        } catch (_: Exception) {
            // The notification is already gone.
        }
    }

    private fun reply(key: String, text: String) {
        val cached = synchronized(lock) { cache[key] } ?: return
        val intent = Intent()
        val results = Bundle().apply {
            putCharSequence(cached.remoteInput.resultKey, text)
        }
        android.app.RemoteInput.addResultsToIntent(
            arrayOf(cached.remoteInput),
            intent,
            results
        )
        try {
            cached.action.actionIntent.send(this, 0, intent)
        } catch (_: android.app.PendingIntent.CanceledException) {
            // The app or its reply action went away.
        }
    }

    // MARK: Helpers

    private fun submit(command: ServiceCommand) {
        container.submit(command)
    }

    private fun copyOtp(otp: String) {
        try {
            val manager = getSystemService(ClipboardManager::class.java)
            container.echoGuard.record(otp)
            manager.setPrimaryClip(ClipData.newPlainText("OTP", otp))
            submit(ServiceCommand.Send(ClipboardSetPayload(otp)))
        } catch (_: Exception) {
            // Clipboard access denied.
        }
    }

    private fun appLabel(packageName: String): String = try {
        val info = packageManager.getApplicationInfo(packageName, 0)
        packageManager.getApplicationLabel(info).toString()
    } catch (_: Exception) {
        packageName
    }

    private fun protocolKey(sbn: StatusBarNotification): String =
        "${sbn.packageName}|${sbn.tag.orEmpty()}|${sbn.id}".take(256)

    companion object {
        private const val MAX_CACHE = 200
        private const val TELECOM_PACKAGE = "com.android.server.telecom"

        @Volatile
        private var instance: AirBridgeNotificationListener? = null

        fun dismissByProtocolKey(key: String) {
            instance?.dismiss(key)
        }

        fun replyByProtocolKey(key: String, text: String) {
            instance?.reply(key, text)
        }
    }
}
