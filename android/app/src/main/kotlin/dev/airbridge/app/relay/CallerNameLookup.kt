package dev.airbridge.app.relay

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import dev.airbridge.app.util.truncateUtf8

/** Finds the saved contact name for a caller's number. Blocks; call it off the main thread. */
class CallerNameLookup(context: Context) {
    private val appContext = context.applicationContext

    /** Null when there is no match or READ_CONTACTS is not granted; the Mac then shows the number. */
    fun nameFor(number: String?): String? {
        if (number.isNullOrBlank()) return null
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return try {
            appContext.contentResolver.query(
                Uri.withAppendedPath(
                    ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                    Uri.encode(number)
                ),
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }?.takeIf { it.isNotBlank() }?.let { truncateUtf8(it, MAX_CONTACT_BYTES) }
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        /** `call_state.contact` limit in PROTOCOL.md §6.11. */
        const val MAX_CONTACT_BYTES = 128
    }
}
