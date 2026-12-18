package dev.airbridge.core

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Turns untrusted display names into safe basenames (PROTOCOL §9) and resolves collisions.
 */
object FilenameSanitizer {
    const val MAX_UTF8_BYTES = 255
    const val DEFAULT_FALLBACK = "unnamed_file"

    private val RESERVED_DEVICE_NAMES: Set<String> = buildSet {
        addAll(listOf("CON", "PRN", "AUX", "NUL"))
        for (index in 1..9) {
            add("COM$index")
            add("LPT$index")
        }
    }

    /**
     * @param raw untrusted display name from a peer.
     * @param fallback used when nothing usable remains.
     * @param stripsLeadingDots removes leading dots so names can never look like traversal or
     *   hidden path tricks. Set to `false` to keep `.hidden` files.
     */
    fun sanitize(
        raw: String,
        fallback: String = DEFAULT_FALLBACK,
        stripsLeadingDots: Boolean = true
    ): String {
        // 1. Windows separators become POSIX ones; keep only the basename.
        val normalized = raw.replace('\\', '/')
        var name = normalized.substringAfterLast('/')

        // 2. Drop control characters (includes NUL) and bidi overrides.
        name = name.filter { !isForbidden(it) }

        // 3. Trim ASCII whitespace and trailing dots.
        name = trim(name)

        if (stripsLeadingDots) {
            name = name.trimStart('.')
        }

        // 4. Empty or dot-only names are not usable.
        if (name.isEmpty() || name == "." || name == "..") return fallback

        // 5. Windows reserved device names get a safe prefix.
        if (isReservedDeviceName(name)) {
            name = "_$name"
        }

        // 6. Bound the UTF-8 length, keeping the extension when possible.
        name = truncate(name, MAX_UTF8_BYTES)

        if (name.isEmpty() || name == "." || name == "..") return fallback
        return name
    }

    /** Returns a non-colliding path inside [directory] for the sanitized name. */
    fun availablePath(
        name: String,
        directory: Path,
        exists: (Path) -> Boolean = { Files.exists(it) }
    ): Path {
        val first = directory.resolve(name)
        if (!exists(first)) return first

        val extension = pathExtension(name)
        val suffix = if (extension.isEmpty()) "" else ".$extension"
        val stem = if (suffix.isEmpty()) name else name.dropLast(suffix.length)

        var index = 1
        while (index < 10_000) {
            val candidateName = truncate("$stem ($index)$suffix", MAX_UTF8_BYTES)
            val candidate = directory.resolve(candidateName)
            if (!exists(candidate)) return candidate
            index += 1
        }
        return directory.resolve(
            truncate("$stem (${UUID.randomUUID()})$suffix", MAX_UTF8_BYTES)
        )
    }

    fun resolvedName(
        raw: String,
        directory: Path,
        fallback: String = DEFAULT_FALLBACK
    ): String {
        val sanitized = sanitize(raw, fallback)
        return availablePath(sanitized, directory).fileName.toString()
    }

    // MARK: Helpers

    private fun isForbidden(char: Char): Boolean {
        if (Character.getType(char) == Character.CONTROL.toInt()) return true
        return when (char.code) {
            in 0x202A..0x202E, in 0x2066..0x2069 -> true
            else -> false
        }
    }

    private fun isAsciiWhitespace(char: Char): Boolean =
        char == ' ' || char == '\t' || char == '\n' || char == '\r' ||
            char == '\u000B' || char == '\u000C'

    private fun trim(input: String): String {
        var name = input
        while (true) {
            while (name.isNotEmpty() && isAsciiWhitespace(name.first())) {
                name = name.substring(1)
            }
            while (name.isNotEmpty() && (isAsciiWhitespace(name.last()) || name.last() == '.')) {
                name = name.dropLast(1)
            }
            if (name == "." || name == "..") return name
            if (name.isNotEmpty() && isAsciiWhitespace(name.first())) continue
            break
        }
        return name
    }

    private fun isReservedDeviceName(name: String): Boolean {
        val stem = name.substringBefore('.')
        return stem.uppercase() in RESERVED_DEVICE_NAMES
    }

    /** Mirrors `NSString.pathExtension` for the cases the protocol produces. */
    private fun pathExtension(name: String): String {
        val lastDot = name.lastIndexOf('.')
        if (lastDot <= 0 || lastDot == name.length - 1) return ""
        return name.substring(lastDot + 1)
    }

    private fun truncate(name: String, maxBytes: Int): String {
        if (name.toByteArray(Charsets.UTF_8).size <= maxBytes) return name
        val extension = pathExtension(name)
        var suffix = if (extension.isEmpty()) "" else ".$extension"
        if (suffix.toByteArray(Charsets.UTF_8).size >= maxBytes) suffix = ""
        val base = if (suffix.isEmpty()) name else name.dropLast(suffix.length)
        val budget = maxBytes - suffix.toByteArray(Charsets.UTF_8).size

        val result = StringBuilder()
        var used = 0
        var index = 0
        while (index < base.length) {
            val codePoint = base.codePointAt(index)
            val width = String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8).size
            if (used + width > budget) break
            result.appendCodePoint(codePoint)
            used += width
            index += Character.charCount(codePoint)
        }
        return result.toString() + suffix
    }
}
