package dev.airbridge.app.relay

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import dev.airbridge.app.util.truncateUtf8
import dev.airbridge.core.CallAction
import dev.airbridge.core.CallDialStatus
import dev.airbridge.core.CallDialing
import dev.airbridge.core.CallState

/**
 * Forwards Android call state to the Mac and applies silence/reject/answer/hang-up actions.
 * Uses the deprecated PhoneStateListener on every API level.
 */
class CallMonitor(
    context: Context,
    private val onCallState: (CallState, String?) -> Unit,
    private val onMissedCallCandidate: () -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val telephonyManager =
        appContext.getSystemService(TelephonyManager::class.java)

    @Suppress("DEPRECATION")
    private var legacyListener: PhoneStateListener? = null

    // Written on the main thread, read by placeCall and handleAction on IO threads.
    @Volatile
    private var lastState: CallState? = null
    private var ringingNumber: String? = null
    private var rangSinceIdle = false

    /** When placeCall last ran; Android reports OFFHOOK only some time later. */
    private var lastPlacedAt: Long? = null

    val callInProgress: Boolean
        get() = lastState == CallState.RINGING || lastState == CallState.ACTIVE

    fun start() {
        val manager = telephonyManager ?: return
        try {
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener() {
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    publish(state, phoneNumber)
                }
            }
            legacyListener = listener
            @Suppress("DEPRECATION")
            manager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
        } catch (_: SecurityException) {
            // READ_PHONE_STATE was not granted; call mirroring degrades to nothing.
        }
    }

    fun stop() {
        val manager = telephonyManager ?: return
        try {
            @Suppress("DEPRECATION")
            legacyListener?.let { manager.listen(it, PhoneStateListener.LISTEN_NONE) }
        } catch (_: Exception) {
            // Already unregistered.
        }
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

    /** Synchronized so two quick requests cannot both pass the busy check. */
    @Synchronized
    @SuppressLint("MissingPermission")
    fun placeCall(number: String, callsFromMacEnabled: Boolean): CallDialStatus {
        val hasPermission = ContextCompat.checkSelfPermission(appContext, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        val justPlaced = lastPlacedAt?.let { SystemClock.elapsedRealtime() - it < PLACE_CALL_GUARD_MS } == true
        val decision =
            CallDialing.decide(number, callsFromMacEnabled, hasPermission, callInProgress || justPlaced)
        if (decision != CallDialStatus.DIALING) return decision
        val telecom = appContext.getSystemService(TelecomManager::class.java) ?: return CallDialStatus.NO_PERMISSION
        return try {
            telecom.placeCall(Uri.fromParts("tel", number, null), Bundle())
            lastPlacedAt = SystemClock.elapsedRealtime()
            CallDialStatus.DIALING
        } catch (_: SecurityException) {
            CallDialStatus.NO_PERMISSION
        }
    }

    private fun publish(telephonyState: Int, number: String?) {
        @Suppress("DEPRECATION")
        val mapped = when (telephonyState) {
            TelephonyManager.CALL_STATE_RINGING -> CallState.RINGING
            TelephonyManager.CALL_STATE_OFFHOOK -> CallState.ACTIVE
            else -> CallState.ENDED
        }
        val previous = lastState
        val hadRingingNumber = !ringingNumber.isNullOrBlank()
        val effectiveNumber = when (mapped) {
            CallState.RINGING -> {
                if (!number.isNullOrBlank()) ringingNumber = number
                rangSinceIdle = true
                ringingNumber
            }
            CallState.ACTIVE -> {
                if (!number.isNullOrBlank()) {
                    ringingNumber = number
                    number
                } else {
                    ringingNumber
                }
            }
            CallState.ENDED -> null
        }
        // Android may report RINGING twice: first without the number, then with it.
        // Re-publish once when the number arrives so the Mac's banner can show it.
        val numberArrived = mapped == CallState.RINGING && previous == CallState.RINGING &&
            !hadRingingNumber && !ringingNumber.isNullOrBlank()
        if (mapped == lastState && !numberArrived) return
        lastState = mapped
        onCallState(mapped, effectiveNumber?.takeIf { it.isNotBlank() }?.let { truncateUtf8(it, 32) })
        if (mapped == CallState.ENDED) {
            // Any ring counts, so a call-waiting call missed during another call is found too.
            // The call log decides which calls were really missed.
            val missedCandidate = rangSinceIdle
            ringingNumber = null
            rangSinceIdle = false
            if (missedCandidate) onMissedCallCandidate()
        }
    }

    private companion object {
        const val PLACE_CALL_GUARD_MS = 5_000L
    }
}
