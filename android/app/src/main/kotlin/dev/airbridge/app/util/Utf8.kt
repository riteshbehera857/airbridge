package dev.airbridge.app.util

/** Truncates a string to at most [maxBytes] UTF-8 bytes without splitting a code point. */
fun truncateUtf8(value: String, maxBytes: Int): String {
    if (value.toByteArray(Charsets.UTF_8).size <= maxBytes) return value
    val out = StringBuilder()
    var used = 0
    var index = 0
    while (index < value.length) {
        val codePoint = value.codePointAt(index)
        val piece = String(Character.toChars(codePoint))
        val width = piece.toByteArray(Charsets.UTF_8).size
        if (used + width > maxBytes) break
        out.append(piece)
        used += width
        index += Character.charCount(codePoint)
    }
    return out.toString()
}
