package dev.airbridge.app.relay

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.CallLog
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import dev.airbridge.app.util.truncateUtf8
import dev.airbridge.core.CallAction
import dev.airbridge.core.CallState

/**
 * Forwards Android call state to the Mac and applies silence/reject/answer/hang-up actions.
 * Uses TelephonyCallback on API 31+ and PhoneStateListener on API 26-30.
 */
class CallMonitor(
    context: Context,
    private val onCallState: (CallState, String?) -> Unit
) {
    private val appContext = context.applicationContext
    private val telephonyManager =
        appContext.getSystemService(TelephonyManager::class.java)

    private var callback: Any? = null

    @Suppress("DEPRECATION")
    private var legacyListener: PhoneStateListener? = null

    private var lastState: CallState? = null

    fun start() {
        val manager = telephonyManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                val telephonyCallback = object : TelephonyCallback(),
                    TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        publish(state, latestCallNumber())
                    }
                }
                callback = telephonyCallback
                manager.registerTelephonyCallback(appContext.mainExecutor, telephonyCallback)
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        publish(state, phoneNumber ?: latestCallNumber())
                    }
                }
                legacyListener = listener
                @Suppress("DEPRECATION")
                manager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
            }
        } catch (_: SecurityException) {
            // READ_PHONE_STATE was not granted; call mirroring degrades to nothing.
        }
    }

    fun stop() {
        val manager = telephonyManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                (callback as? TelephonyCallback)?.let { manager.unregisterTelephonyCallback(it) }
            } else {
                @Suppress("DEPRECATION")
                legacyListener?.let { manager.listen(it, PhoneStateListener.LISTEN_NONE) }
            }
        } catch (_: Exception) {
            // Already unregistered.
        }
        callback = null
        legacyListener = null
    }

    @SuppressLint("MissingPermission") // Guarded by the SecurityException catch below.
    fun handleAction(action: CallAction) {
        val telecom = appContext.getSystemService(TelecomManager::class.java) ?: return
        try {
            when (action) {
                CallAction.SILENCE -> telecom.silenceRinger()
                CallAction.REJECT -> if (Build.VERSION.SDK_INT >= 28) telecom.endCall()
                CallAction.ANSWER -> if (lastState == CallState.RINGING) {
                    @Suppress("DEPRECATION")
                    telecom.acceptRingingCall()
                }
                CallAction.HANG_UP -> if (Build.VERSION.SDK_INT >= 28) {
                    @Suppress("DEPRECATION")
                    telecom.endCall()
                }
            }
        } catch (_: SecurityException) {
            // ANSWER_PHONE_CALLS (or the default-dialer role) is missing.
        } catch (_: Exception) {
            // The call already ended.
        }
    }

    private fun publish(telephonyState: Int, number: String?) {
        @Suppress("DEPRECATION")
        val mapped = when (telephonyState) {
            TelephonyManager.CALL_STATE_RINGING -> CallState.RINGING
            TelephonyManager.CALL_STATE_OFFHOOK -> CallState.ACTIVE
            else -> CallState.ENDED
        }
        if (mapped == lastState) return
        lastState = mapped
        onCallState(mapped, number?.takeIf { it.isNotBlank() }?.let { truncateUtf8(it, 32) })
    }

    private fun latestCallNumber(): String? {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_CALL_LOG) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return try {
            appContext.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER),
                null,
                null,
                CallLog.Calls.DATE + " DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
