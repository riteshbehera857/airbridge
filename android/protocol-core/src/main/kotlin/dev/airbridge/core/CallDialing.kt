package dev.airbridge.core

object CallDialing {
    /** Check order from PROTOCOL §6.27: number, switch, permission, busy. */
    fun decide(
        number: String,
        callsFromMacEnabled: Boolean,
        hasCallPermission: Boolean,
        callInProgress: Boolean
    ): CallDialStatus {
        if (!PhoneNumberRules.isDialable(number)) return CallDialStatus.INVALID_NUMBER
        if (!callsFromMacEnabled) return CallDialStatus.DISABLED
        if (!hasCallPermission) return CallDialStatus.NO_PERMISSION
        if (callInProgress) return CallDialStatus.BUSY
        return CallDialStatus.DIALING
    }
}

data class CallLogRow(
    val id: Long,
    val number: String?,
    val cachedName: String?,
    val date: Long,
    val type: Int,
    val presentation: Int
)

object MissedCallSelection {
    const val MISSED_TYPE = 3            // android.provider.CallLog.Calls.MISSED_TYPE
    const val PRESENTATION_ALLOWED = 1   // android.provider.CallLog.Calls.PRESENTATION_ALLOWED
    const val WINDOW_MS = 24L * 60 * 60 * 1000
    const val MAX_CALLS = 10

    fun select(
        rows: List<CallLogRow>,
        since: Long,
        now: Long,
        alreadySent: Set<String> = emptySet()
    ): List<MissedCallPayload> {
        val cutoff = maxOf(since, now - WINDOW_MS)
        return rows
            .filter { row ->
                row.type == MISSED_TYPE &&
                    row.date > cutoff &&
                    row.id.toString() !in alreadySent
            }
            .sortedByDescending { it.date }
            .take(MAX_CALLS)
            .sortedBy { it.date }
            .map { row ->
                MissedCallPayload(
                    id = row.id.toString(),
                    at = row.date,
                    number = row.number
                        ?.takeIf { row.presentation == PRESENTATION_ALLOWED && it.isNotBlank() }
                        ?.let { truncateUtf8(it, PhoneNumberRules.MAX_BYTES) },
                    contact = row.cachedName
                        ?.takeIf { it.isNotBlank() }
                        ?.let { truncateUtf8(it, CONTACT_MAX_BYTES) }
                )
            }
    }

    private const val CONTACT_MAX_BYTES = 128

    /** Truncates to at most [maxBytes] UTF-8 bytes without splitting a code point. */
    private fun truncateUtf8(text: String, maxBytes: Int): String {
        if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
        val result = StringBuilder()
        var used = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            val width = String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8).size
            if (used + width > maxBytes) break
            result.appendCodePoint(codePoint)
            used += width
            index += Character.charCount(codePoint)
        }
        return result.toString()
    }
}
