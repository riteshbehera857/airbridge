package dev.airbridge.core

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// MARK: - Constant-time comparison

object SecureCompare {
    /** Compares two UTF-8 strings without short-circuiting on the first differing byte. */
    fun equals(lhs: String, rhs: String): Boolean {
        val a = lhs.toByteArray(Charsets.UTF_8)
        val b = rhs.toByteArray(Charsets.UTF_8)
        var difference = a.size xor b.size
        val count = maxOf(a.size, b.size)
        for (index in 0 until count) {
            val x = if (index < a.size) a[index].toInt() and 0xff else 0
            val y = if (index < b.size) b[index].toInt() and 0xff else 0
            difference = difference or (x xor y)
        }
        return difference == 0
    }
}

// MARK: - Random tokens

object SecureRandomHex {
    private val random = SecureRandom()

    fun bytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

    fun token(byteCount: Int = 16): String = Hex.encode(bytes(byteCount))
}

// MARK: - Pairing URI

/**
 * `airbridge://pair?...` QR payload (PROTOCOL §5.1).
 *
 * `id` is the canonical lowercase UUID string of the QR host. Parse errors carry the
 * descriptive `label` used by the golden vectors.
 */
data class PairingUri(
    val v: Int = 1,
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val fp: String,
    val token: String
) {
    init {
        if (v != PROTOCOL_VERSION) throw PairingUriException.UnsupportedVersion
        if (port !in 1..65535) throw PairingUriException.InvalidPort
        if (!Hex.isValid(fp, 64)) throw PairingUriException.InvalidFingerprint
        if (!Hex.isValid(token, 32)) throw PairingUriException.InvalidToken
        validateName(name)
        validateHost(host)
        val uuid = try {
            UUID.fromString(id)
        } catch (_: IllegalArgumentException) {
            null
        }
        if (uuid == null || uuid.toString() != id) throw PairingUriException.InvalidDeviceId
    }

    /** Canonical QR string with parameters in the order used by the golden vectors. */
    fun encode(): String = buildString {
        append("airbridge://pair?v=1")
        append("&id=").append(id)
        append("&name=").append(percentEncode(name))
        append("&host=").append(percentEncode(host))
        append("&port=").append(port)
        append("&fp=").append(fp)
        append("&token=").append(token)
    }

    companion object {
        const val PROTOCOL_VERSION = 1
        private val REQUIRED_PARAMETERS =
            listOf("v", "id", "name", "host", "port", "fp", "token")

        fun parse(uri: String): PairingUri {
            if (uri.contains('#')) throw PairingUriException.MalformedUri
            val schemeSeparator = uri.indexOf("://")
            if (schemeSeparator < 0) throw PairingUriException.MalformedUri
            val scheme = uri.substring(0, schemeSeparator)
            if (!scheme.equals("airbridge", ignoreCase = true)) {
                throw PairingUriException.BadScheme
            }

            val remainder = uri.substring(schemeSeparator + 3)
            val questionIndex = remainder.indexOf('?')
            val authority = if (questionIndex >= 0) remainder.substring(0, questionIndex) else remainder
            if (!authority.equals("pair", ignoreCase = true)) {
                throw PairingUriException.BadAuthority
            }
            if (questionIndex < 0) throw PairingUriException.MissingParameter("v")

            val parameters = LinkedHashMap<String, String>()
            val query = remainder.substring(questionIndex + 1)
            for (item in query.split('&').filter { it.isNotEmpty() }) {
                val equalsIndex = item.indexOf('=')
                if (equalsIndex < 0) throw PairingUriException.MalformedUri
                val key = percentDecode(item.substring(0, equalsIndex))
                val value = percentDecode(item.substring(equalsIndex + 1))
                if (parameters.containsKey(key)) {
                    throw PairingUriException.DuplicateParameter(key)
                }
                parameters[key] = value
            }

            for (required in REQUIRED_PARAMETERS) {
                if (!parameters.containsKey(required)) {
                    throw PairingUriException.MissingParameter(required)
                }
            }

            val version = parameters.getValue("v").toLongOrNull()
                ?: throw PairingUriException.MalformedUri
            if (version != PROTOCOL_VERSION.toLong()) {
                throw PairingUriException.UnsupportedVersion
            }

            val idString = parameters.getValue("id")
            val uuid = try {
                UUID.fromString(idString)
            } catch (_: IllegalArgumentException) {
                null
            }
            if (uuid == null || uuid.toString() != idString) {
                throw PairingUriException.InvalidDeviceId
            }

            val name = parameters.getValue("name")
            validateName(name)

            val host = parameters.getValue("host")
            validateHost(host)

            val portString = parameters.getValue("port")
            if (portString.isEmpty() ||
                portString.any { it !in '0'..'9' } ||
                (portString.length > 1 && portString[0] == '0')
            ) {
                throw PairingUriException.InvalidPort
            }
            val port = portString.toIntOrNull()
            if (port == null || port !in 1..65535) throw PairingUriException.InvalidPort

            val fp = parameters.getValue("fp")
            if (!Hex.isValid(fp, 64)) throw PairingUriException.InvalidFingerprint

            val token = parameters.getValue("token")
            if (!Hex.isValid(token, 32)) throw PairingUriException.InvalidToken

            return PairingUri(
                v = PROTOCOL_VERSION,
                id = idString,
                name = name,
                host = host,
                port = port,
                fp = fp,
                token = token
            )
        }

        // MARK: Validation

        internal fun validateName(name: String) {
            if (name.toByteArray(Charsets.UTF_8).size !in 1..64 || name.contains('\u0000')) {
                throw PairingUriException.InvalidName
            }
        }

        internal fun validateHost(host: String) {
            if (host.isEmpty() || host.toByteArray(Charsets.UTF_8).size > 253) {
                throw PairingUriException.InvalidHost
            }
            if (host.startsWith("[")) {
                if (!host.endsWith("]") || host.length <= 2) throw PairingUriException.InvalidHost
                val inner = host.substring(1, host.length - 1)
                if (!inner.contains(':')) throw PairingUriException.InvalidHost
                if (!inner.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
                    throw PairingUriException.InvalidHost
                }
            } else {
                for (char in host) {
                    if (char.isWhitespace() ||
                        Character.getType(char) == Character.CONTROL.toInt() ||
                        char in "/?#@"
                    ) {
                        throw PairingUriException.InvalidHost
                    }
                }
            }
        }

        // MARK: Percent coding (RFC 3986)

        private const val UNRESERVED =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
        private const val DIGITS = "0123456789ABCDEF"

        fun percentEncode(value: String): String {
            val out = StringBuilder()
            for (byte in value.toByteArray(Charsets.UTF_8)) {
                val unsigned = byte.toInt() and 0xff
                val char = unsigned.toChar()
                if (char in UNRESERVED) {
                    out.append(char)
                } else {
                    out.append('%').append(DIGITS[unsigned ushr 4]).append(DIGITS[unsigned and 0x0f])
                }
            }
            return out.toString()
        }

        fun percentDecode(value: String): String {
            val bytes = value.toByteArray(Charsets.UTF_8)
            val decoded = ByteArray(bytes.size)
            var length = 0
            var index = 0
            while (index < bytes.size) {
                if (bytes[index] == '%'.code.toByte()) {
                    if (index + 2 >= bytes.size) throw PairingUriException.InvalidPercentEncoding
                    val high = hexNibble(bytes[index + 1])
                        ?: throw PairingUriException.InvalidPercentEncoding
                    val low = hexNibble(bytes[index + 2])
                        ?: throw PairingUriException.InvalidPercentEncoding
                    decoded[length++] = ((high shl 4) or low).toByte()
                    index += 3
                } else {
                    decoded[length++] = bytes[index]
                    index += 1
                }
            }
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return try {
                decoder.decode(ByteBuffer.wrap(decoded, 0, length)).toString()
            } catch (_: CharacterCodingException) {
                throw PairingUriException.InvalidPercentEncoding
            }
        }

        private fun hexNibble(byte: Byte): Int? = when (val value = byte.toInt() and 0xff) {
            in 0x30..0x39 -> value - 0x30
            in 0x41..0x46 -> value - 0x41 + 10
            in 0x61..0x66 -> value - 0x61 + 10
            else -> null
        }
    }
}

sealed class PairingUriException(val label: String, message: String = label) : Exception(message) {
    data object MalformedUri : PairingUriException("malformed_uri")
    data object BadScheme : PairingUriException("bad_scheme")
    data object BadAuthority : PairingUriException("bad_authority")
    data object UnsupportedVersion : PairingUriException("unsupported_version")

    data class MissingParameter(val parameter: String) :
        PairingUriException("missing_parameter", "missing parameter $parameter")

    data class DuplicateParameter(val parameter: String) :
        PairingUriException("duplicate_parameter", "duplicate parameter $parameter")

    data object InvalidPort : PairingUriException("invalid_port")
    data object InvalidFingerprint : PairingUriException("invalid_fingerprint")
    data object InvalidToken : PairingUriException("invalid_token")
    data object InvalidDeviceId : PairingUriException("invalid_device_id")
    data object InvalidName : PairingUriException("invalid_name")
    data object InvalidHost : PairingUriException("invalid_host")
    data object InvalidPercentEncoding : PairingUriException("invalid_percent_encoding")
}

// MARK: - Pairing session

sealed class PairingException(message: String) : Exception(message) {
    data object InvalidToken : PairingException("invalid pairing token")
    data object Expired : PairingException("pairing token expired")
    data object FingerprintMismatch : PairingException("certificate fingerprint mismatch")
    data object SessionInactive : PairingException("pairing session is no longer active")

    /** `pair_reject.reason` to send for this failure. */
    val rejectReason: PairRejectReason
        get() = when (this) {
            InvalidToken, Expired, FingerprintMismatch, SessionInactive -> PairRejectReason.BAD_TOKEN
        }
}

/**
 * Host-side pairing state: one 128-bit token, 120-second expiry, single use.
 *
 * The clock is injectable so expiry is deterministic in tests. A failed attempt
 * consumes the token (PROTOCOL §5.1) and never touches the TrustStore.
 */
class PairingSession(
    val deviceId: String,
    val token: String = SecureRandomHex.token(),
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private enum class State { ACTIVE, COMPLETED, FAILED }

    private val lock = ReentrantLock()
    private var state = State.ACTIVE

    val createdAt: Long = clock()
    val expiresAt: Long get() = createdAt + TOKEN_LIFETIME_MILLIS

    init {
        require(Hex.isValid(token, 32)) {
            "pairing token must be 32 lowercase hex characters"
        }
        ProtocolValidation.requireCanonicalUuid(deviceId, "deviceId")
    }

    fun isExpired(): Boolean = clock() >= expiresAt

    val isActive: Boolean
        get() = lock.withLock { state == State.ACTIVE && clock() < expiresAt }

    /** Constant-time token comparison. */
    fun tokenMatches(candidate: String): Boolean = SecureCompare.equals(candidate, token)

    /**
     * Validates a pairing attempt and, on success, persists the peer.
     *
     * All checks run before the TrustStore is touched: a wrong or expired token or a
     * certificate-fingerprint mismatch leaves the store exactly as it was.
     */
    fun completePairing(
        peer: TrustedPeer,
        candidateToken: String,
        claimedFingerprint: String,
        presentedFingerprint: String,
        trustStore: TrustStore
    ): TrustedPeer = lock.withLock {
        checkActiveLocked()
        if (!SecureCompare.equals(candidateToken, token)) fail(PairingException.InvalidToken)
        if (!SecureCompare.equals(claimedFingerprint, presentedFingerprint)) {
            fail(PairingException.FingerprintMismatch)
        }
        if (!SecureCompare.equals(peer.certificateSha256, presentedFingerprint)) {
            fail(PairingException.FingerprintMismatch)
        }
        try {
            trustStore.save(peer)
        } catch (error: Exception) {
            state = State.FAILED
            throw error
        }
        state = State.COMPLETED
        peer
    }

    /**
     * Non-mutating check used by callers that want to display a prompt before pairing.
     * Does not consume the token on success; failures still invalidate the session.
     */
    fun validate(
        candidateToken: String,
        claimedFingerprint: String,
        presentedFingerprint: String
    ) = lock.withLock {
        checkActiveLocked()
        if (!SecureCompare.equals(candidateToken, token)) fail(PairingException.InvalidToken)
        if (!SecureCompare.equals(claimedFingerprint, presentedFingerprint)) {
            fail(PairingException.FingerprintMismatch)
        }
    }

    /** Invalidates the token without a pairing attempt (user declined, timeout, new QR). */
    fun invalidate() {
        lock.withLock {
            if (state == State.ACTIVE) state = State.FAILED
        }
    }

    private fun checkActiveLocked() {
        if (state != State.ACTIVE) throw PairingException.SessionInactive
        if (clock() >= expiresAt) fail(PairingException.Expired)
    }

    private fun fail(error: PairingException): Nothing {
        state = State.FAILED
        throw error
    }

    companion object {
        const val TOKEN_LIFETIME_MILLIS: Long = 120_000
    }
}
