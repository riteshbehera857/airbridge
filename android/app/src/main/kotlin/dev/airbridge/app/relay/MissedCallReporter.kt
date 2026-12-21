package dev.airbridge.app.relay

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog
import androidx.core.content.ContextCompat
import dev.airbridge.core.CallLogRow
import dev.airbridge.core.MissedCallPayload
import dev.airbridge.core.MissedCallSelection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Reports missed calls from the call log after the Mac asks (PROTOCOL §8.4).
 * Never logs row contents.
 */
class MissedCallReporter(
    context: Context,
    private val scope: CoroutineScope,
    private val isRequested: () -> Boolean
) {
    private val appContext = context.applicationContext
    private val mutex = Mutex()
    private val sentIds = mutableSetOf<String>()
    private var cursor = 0L

    suspend fun answerRequest(since: Long, send: suspend (MissedCallPayload) -> Unit) {
        mutex.withLock {
            sentIds.clear()
            cursor = since
        }
        val now = System.currentTimeMillis()
        val cutoff = maxOf(since, now - MissedCallSelection.WINDOW_MS)
        val rows = query(cutoff)
        val alreadySent = mutex.withLock { sentIds.toSet() }
        val selected = MissedCallSelection.select(rows, since, now, alreadySent)
        for (payload in selected) {
            send(payload)
            mutex.withLock {
                sentIds.add(payload.id)
                if (payload.at > cursor) cursor = payload.at
            }
        }
    }

    fun onMissedCallCandidate(send: suspend (MissedCallPayload) -> Unit) {
        scope.launch {
            delay(2_000)
            if (!isRequested()) return@launch
            sendNew(send)
            delay(4_000)
            if (!isRequested()) return@launch
            sendNew(send)
        }
    }

    private suspend fun sendNew(send: suspend (MissedCallPayload) -> Unit) {
        val since = mutex.withLock { cursor }
        val alreadySent = mutex.withLock { sentIds.toSet() }
        val now = System.currentTimeMillis()
        val rows = query(since)
        val selected = MissedCallSelection.select(rows, since, now, alreadySent)
        for (payload in selected) {
            send(payload)
            mutex.withLock {
                sentIds.add(payload.id)
                if (payload.at > cursor) cursor = payload.at
            }
        }
    }

    private fun query(cutoff: Long): List<CallLogRow> {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_CALL_LOG) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        return try {
            appContext.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(
                    CallLog.Calls._ID,
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.DATE,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.NUMBER_PRESENTATION
                ),
                "${CallLog.Calls.TYPE} = ? AND ${CallLog.Calls.DATE} > ?",
                arrayOf(CallLog.Calls.MISSED_TYPE.toString(), cutoff.toString()),
                "${CallLog.Calls.DATE} DESC"
            )?.use { cursor ->
                val rows = mutableListOf<CallLogRow>()
                while (cursor.moveToNext()) {
                    rows.add(
                        CallLogRow(
                            id = cursor.getLong(0),
                            number = cursor.getString(1),
                            cachedName = cursor.getString(2),
                            date = cursor.getLong(3),
                            type = cursor.getInt(4),
                            presentation = cursor.getInt(5)
                        )
                    )
                }
                rows
            } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }
}
