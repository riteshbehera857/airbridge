package dev.airbridge.core

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// MARK: - GATT UUIDs

/** BLE GATT identifiers (PROTOCOL §16.2). The Mac is the GATT server. */
object BleUuids {
    const val SERVICE = "7a4b0001-3e2d-4c8a-9f1b-a0b1c2d3e4f5"
    /** Mac -> Android notifications. */
    const val TX = "7a4b0002-3e2d-4c8a-9f1b-a0b1c2d3e4f5"
    /** Android -> Mac writes / writeWithoutResponse. */
    const val RX = "7a4b0003-3e2d-4c8a-9f1b-a0b1c2d3e4f5"
}

// MARK: - Errors

sealed class BleChunkException(message: String) : Exception(message) {
    data object InvalidMaxChunkBytes : BleChunkException("invalid maximum chunk size")
    data class PayloadTooLarge(val size: Int) :
        BleChunkException("payload of $size bytes exceeds the maximum")

    data object TooManyChunks : BleChunkException("too many chunks")
    data class TruncatedHeader(val size: Int) :
        BleChunkException("truncated chunk header: $size bytes")

    data object InvalidTotalChunks : BleChunkException("totalChunks must be at least 1")
    data class InvalidChunkIndex(val index: Int, val total: Int) :
        BleChunkException("chunk index $index is not below $total")

    data class InconsistentTotalChunks(val expected: Int, val actual: Int) :
        BleChunkException("totalChunks changed from $expected to $actual")

    data class DuplicateChunk(val index: Int) :
        BleChunkException("duplicate chunk index $index")

    data class MessageTooLarge(val size: Int) :
        BleChunkException("reassembled message of $size bytes exceeds the maximum")
}

// MARK: - Chunking

/**
 * Splits messages into BLE chunks and back (PROTOCOL §16.3).
 *
 * Chunk layout: `[msgId: UInt16 BE][chunkIndex: UInt16 BE][totalChunks: UInt16 BE][bytes...]`.
 */
object BleChunkCodec {
    const val HEADER_LENGTH = 6
    const val MAX_REASSEMBLED_BYTES = 65_536

    /** 176 payload bytes + 6 header bytes fit a 185-byte ATT MTU notification. */
    const val DEFAULT_MAX_CHUNK_BYTES = 176

    fun chunks(
        payload: ByteArray,
        messageId: Int,
        maxChunkBytes: Int = DEFAULT_MAX_CHUNK_BYTES
    ): List<ByteArray> {
        require(messageId in 0..0xFFFF) { "messageId does not fit in UInt16" }
        if (maxChunkBytes <= 0 || maxChunkBytes > MAX_REASSEMBLED_BYTES) {
            throw BleChunkException.InvalidMaxChunkBytes
        }
        if (payload.size > MAX_REASSEMBLED_BYTES) {
            throw BleChunkException.PayloadTooLarge(payload.size)
        }
        val totalChunks = maxOf(1, (payload.size + maxChunkBytes - 1) / maxChunkBytes)
        if (totalChunks > 0xFFFF) throw BleChunkException.TooManyChunks

        return List(totalChunks) { index ->
            val start = index * maxChunkBytes
            val end = minOf(start + maxChunkBytes, payload.size)
            header(messageId, index, totalChunks) + payload.copyOfRange(start, end)
        }
    }

    internal fun header(messageId: Int, chunkIndex: Int, totalChunks: Int): ByteArray =
        byteArrayOf(
            ((messageId ushr 8) and 0xff).toByte(),
            (messageId and 0xff).toByte(),
            ((chunkIndex ushr 8) and 0xff).toByte(),
            (chunkIndex and 0xff).toByte(),
            ((totalChunks ushr 8) and 0xff).toByte(),
            (totalChunks and 0xff).toByte()
        )

    internal fun uint16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)
}

// MARK: - Reassembly

/** Reassembles BLE chunks with a 64 KiB cap and 10-second stale expiry. */
class BleChunkReassembler(
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private data class Assembly(
        val totalChunks: Int,
        val chunks: MutableMap<Int, ByteArray>,
        var byteCount: Int,
        var lastActivity: Long
    )

    private val lock = ReentrantLock()
    private val assemblies = LinkedHashMap<Int, Assembly>()

    val pendingMessageIds: Set<Int>
        get() = lock.withLock {
            purgeLocked()
            assemblies.keys.toSet()
        }

    /** Feeds one chunk. Returns the complete message when the last missing chunk arrives. */
    fun accept(chunk: ByteArray): ByteArray? = lock.withLock {
        purgeLocked()

        if (chunk.size < BleChunkCodec.HEADER_LENGTH) {
            throw BleChunkException.TruncatedHeader(chunk.size)
        }
        val messageId = BleChunkCodec.uint16(chunk, 0)
        val chunkIndex = BleChunkCodec.uint16(chunk, 2)
        val totalChunks = BleChunkCodec.uint16(chunk, 4)
        if (totalChunks < 1) throw BleChunkException.InvalidTotalChunks
        if (chunkIndex >= totalChunks) {
            throw BleChunkException.InvalidChunkIndex(chunkIndex, totalChunks)
        }
        val payload = chunk.copyOfRange(BleChunkCodec.HEADER_LENGTH, chunk.size)
        val now = clock()

        val assembly = assemblies[messageId] ?: Assembly(
            totalChunks = totalChunks,
            chunks = LinkedHashMap(),
            byteCount = 0,
            lastActivity = now
        )
        if (assembly.totalChunks != totalChunks) {
            throw BleChunkException.InconsistentTotalChunks(assembly.totalChunks, totalChunks)
        }
        if (assembly.chunks.containsKey(chunkIndex)) {
            throw BleChunkException.DuplicateChunk(chunkIndex)
        }
        assembly.chunks[chunkIndex] = payload
        assembly.byteCount += payload.size
        if (assembly.byteCount > BleChunkCodec.MAX_REASSEMBLED_BYTES) {
            assemblies.remove(messageId)
            throw BleChunkException.MessageTooLarge(assembly.byteCount)
        }
        assembly.lastActivity = now
        assemblies[messageId] = assembly

        if (assembly.chunks.size != totalChunks) return@withLock null

        val out = ByteArray(assembly.byteCount)
        var offset = 0
        for (index in 0 until totalChunks) {
            val part = assembly.chunks[index] ?: return@withLock null
            part.copyInto(out, offset)
            offset += part.size
        }
        assemblies.remove(messageId)
        out
    }

    /** Drops incomplete messages older than 10 seconds. Returns how many were dropped. */
    fun purgeExpired(): Int = lock.withLock { purgeLocked() }

    private fun purgeLocked(): Int {
        val cutoff = clock() - STALE_MILLIS
        val stale = assemblies.values.filter { it.lastActivity <= cutoff }
        for (assembly in stale) {
            assemblies.entries.removeIf { it.value === assembly }
        }
        return stale.size
    }

    companion object {
        const val STALE_MILLIS = 10_000L
    }
}
