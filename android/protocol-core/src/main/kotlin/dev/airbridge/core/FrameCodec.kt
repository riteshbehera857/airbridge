package dev.airbridge.core

import java.io.ByteArrayOutputStream

// MARK: - Channel discriminator

/** The single byte the initiator sends immediately after the TLS handshake (PROTOCOL §3.2). */
enum class ChannelDiscriminator(val value: Byte) {
    CONTROL(0x01),
    BULK_FILE(0x02);

    companion object {
        fun fromByte(value: Byte): ChannelDiscriminator? = entries.firstOrNull { it.value == value }
    }
}

// MARK: - Errors

sealed class FrameCodecException(message: String) : Exception(message) {
    data object ZeroLength : FrameCodecException("frame length must be at least 1")

    data class FrameTooLarge(val length: Long) :
        FrameCodecException("frame length $length exceeds the maximum")

    data class Truncated(val expected: Int, val actual: Int) :
        FrameCodecException("truncated frame: expected $expected bytes, got $actual")

    data class InvalidChannel(val value: Int) :
        FrameCodecException("invalid channel discriminator 0x${value.toString(16)}")
}

// MARK: - Framing

/** Big-endian UInt32 length-prefixed framing shared by the control and bulk channels. */
object FrameCodec {
    const val LENGTH_PREFIX_SIZE = 4
    const val MAX_CONTROL_FRAME_SIZE = 1_048_576
    const val MAX_BULK_HEADER_SIZE = 65_536
    const val MAX_BULK_ACK_SIZE = 65_536

    private const val MAX_UINT32 = 0xFFFF_FFFFL

    // MARK: Length prefix

    fun encodeLengthPrefix(length: Long): ByteArray {
        require(length in 0..MAX_UINT32) { "length does not fit in UInt32: $length" }
        return byteArrayOf(
            ((length ushr 24) and 0xff).toByte(),
            ((length ushr 16) and 0xff).toByte(),
            ((length ushr 8) and 0xff).toByte(),
            (length and 0xff).toByte()
        )
    }

    fun decodeLengthPrefix(data: ByteArray): Long {
        if (data.size < LENGTH_PREFIX_SIZE) {
            throw FrameCodecException.Truncated(LENGTH_PREFIX_SIZE, data.size)
        }
        return ((data[0].toLong() and 0xff) shl 24) or
            ((data[1].toLong() and 0xff) shl 16) or
            ((data[2].toLong() and 0xff) shl 8) or
            (data[3].toLong() and 0xff)
    }

    /** Validates a declared length against the protocol range `1 .. maxSize`. */
    fun validateLength(length: Long, maxSize: Long = MAX_CONTROL_FRAME_SIZE.toLong()) {
        if (length == 0L) throw FrameCodecException.ZeroLength
        if (length > maxSize) throw FrameCodecException.FrameTooLarge(length)
    }

    // MARK: Control frames

    fun encodeFrame(payload: ByteArray): ByteArray {
        validateLength(payload.size.toLong())
        return encodeLengthPrefix(payload.size.toLong()) + payload
    }

    fun encodeFrame(payload: String): ByteArray = encodeFrame(payload.toByteArray(Charsets.UTF_8))

    /** Splits one complete frame off the front of [data]. */
    fun decodeFrame(data: ByteArray): DecodedFrame {
        val length = decodeLengthPrefix(data)
        validateLength(length)
        val total = LENGTH_PREFIX_SIZE + length.toInt()
        if (data.size < total) {
            throw FrameCodecException.Truncated(total, data.size)
        }
        return DecodedFrame(
            payload = data.copyOfRange(LENGTH_PREFIX_SIZE, total),
            remainder = data.copyOfRange(total, data.size)
        )
    }

    /** Decodes every complete frame in [data]; trailing partial bytes are an error. */
    fun decodeFrames(data: ByteArray): List<ByteArray> {
        var remainder = data
        val frames = mutableListOf<ByteArray>()
        while (remainder.isNotEmpty()) {
            val decoded = decodeFrame(remainder)
            frames.add(decoded.payload)
            remainder = decoded.remainder
        }
        return frames
    }

    // MARK: Bulk helpers

    fun encodeLengthPrefixed(payload: ByteArray, maxSize: Int): ByteArray {
        validateLength(payload.size.toLong(), maxSize.toLong())
        return encodeLengthPrefix(payload.size.toLong()) + payload
    }

    fun decodeLengthPrefixed(buffer: ByteArray, maxSize: Int): DecodedFrame {
        val length = decodeLengthPrefix(buffer)
        validateLength(length, maxSize.toLong())
        val total = LENGTH_PREFIX_SIZE + length.toInt()
        if (buffer.size < total) {
            throw FrameCodecException.Truncated(total, buffer.size)
        }
        return DecodedFrame(
            payload = buffer.copyOfRange(LENGTH_PREFIX_SIZE, total),
            remainder = buffer.copyOfRange(total, buffer.size)
        )
    }

    data class DecodedFrame(val payload: ByteArray, val remainder: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is DecodedFrame &&
                payload.contentEquals(other.payload) &&
                remainder.contentEquals(other.remainder)

        override fun hashCode(): Int = 31 * payload.contentHashCode() + remainder.contentHashCode()
    }
}

// MARK: - Incremental decoder

/** Accumulates bytes from a stream and yields complete length-prefixed frames. */
class FrameDecoder {
    private val buffer = ByteArrayOutputStream()

    val bufferedByteCount: Int get() = buffer.size()

    fun append(data: ByteArray) {
        buffer.write(data)
    }

    /** Returns the next complete frame, or `null` when more bytes are needed. */
    fun nextFrame(): ByteArray? {
        val bytes = buffer.toByteArray()
        if (bytes.size < FrameCodec.LENGTH_PREFIX_SIZE) return null
        val length = FrameCodec.decodeLengthPrefix(bytes)
        FrameCodec.validateLength(length)
        val total = FrameCodec.LENGTH_PREFIX_SIZE + length.toInt()
        if (bytes.size < total) return null
        buffer.reset()
        if (bytes.size > total) buffer.write(bytes, total, bytes.size - total)
        return bytes.copyOfRange(FrameCodec.LENGTH_PREFIX_SIZE, total)
    }

    /** Call at end of stream. Throws if a partial frame is buffered. */
    fun finish() {
        if (buffer.size() == 0) return
        val bytes = buffer.toByteArray()
        if (bytes.size < FrameCodec.LENGTH_PREFIX_SIZE) {
            throw FrameCodecException.Truncated(FrameCodec.LENGTH_PREFIX_SIZE, bytes.size)
        }
        val length = FrameCodec.decodeLengthPrefix(bytes)
        FrameCodec.validateLength(length)
        throw FrameCodecException.Truncated(
            FrameCodec.LENGTH_PREFIX_SIZE + length.toInt(),
            bytes.size
        )
    }

    fun reset() {
        buffer.reset()
    }
}
