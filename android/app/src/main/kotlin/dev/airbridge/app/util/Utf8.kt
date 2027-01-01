package dev.airbridge.app.util

import dev.airbridge.core.truncateUtf8 as coreTruncateUtf8

/** Truncates a string to at most [maxBytes] UTF-8 bytes without splitting a code point. */
fun truncateUtf8(value: String, maxBytes: Int): String = coreTruncateUtf8(value, maxBytes)
