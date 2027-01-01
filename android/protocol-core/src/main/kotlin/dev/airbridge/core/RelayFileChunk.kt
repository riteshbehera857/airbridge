package dev.airbridge.core

import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID

// MARK: - Errors

sealed class RelayFileChunkException(message: String) : Exception(message) {
    class TooShort(val length: Int) :
        RelayFileChunkException(
            "relay file chunk is $length bytes; the header alone is " +
                RelayFileChunk.HEADER_LENGTH
        )

    class InvalidMagic(val value: Byte) :
        RelayFileChunkException(
            "relay file chunk magic is 0x${(value.toInt() and 0xff).toString(16)}, expected 0x46"
        )

    class ChunkTooLarge(val length: Int) :
        RelayFileChunkException(
            "relay file chunk of $length bytes exceeds ${RelayFileChunk.MAX_CHUNK_BYTES}"
        )

    class InvalidOffset(val offset: Long) :
        RelayFileChunkException("relay file chunk offset $offset is not a valid UInt64")
}

sealed class RelayFileReceiverException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {
    class UnknownFile(val fileId: UUID) :
        RelayFileReceiverException("no file offer for $fileId")

    class OutOfOrderOffset(val expected: Long, val actual: Long) :
        RelayFileReceiverException("relay file chunk offset $actual, expected $expected")

    class SizeMismatch(val expected: Long, val actual: Long) :
        RelayFileReceiverException("relay file size mismatch $expected != $actual")

    class HashMismatch(val expected: String, val actual: String) :
        RelayFileReceiverException("relay file hash mismatch $expected != $actual")

    class IoFailure(message: String, cause: Throwable? = null) :
        RelayFileReceiverException("relay file I/O failure: $message", cause)
}

// MARK: - Binary file chunk

/**
 * One binary file chunk carried as E2EE plaintext inside a relay `DATA` record
 * (PROTOCOL §16.1). A plaintext starting with `0x46` is this format; a plaintext
 * starting with `0x7B` (`{`) is a JSON `ControlEnvelope`.
 *
 * ```
 * [0x46][transferId: 16][fileId: 16][offset: 8 BE][flags: 1][chunk bytes: 0...983040]
 * ```
 */
class RelayFileChunk(
    val transferId: UUID,
    val fileId: UUID,
    val offset: Long,
    val isLastChunk: Boolean,
    val data: ByteArray
) {
    init {
        if (offset < 0) throw RelayFileChunkException.InvalidOffset(offset)
        if (data.size > MAX_CHUNK_BYTES) throw RelayFileChunkException.ChunkTooLarge(data.size)
    }

    fun encode(): ByteArray = encode(transferId, fileId, offset, isLastChunk, data, data.size)

    override fun equals(other: Any?): Boolean =
        other is RelayFileChunk &&
            transferId == other.transferId &&
            fileId == other.fileId &&
            offset == other.offset &&
            isLastChunk == other.isLastChunk &&
            data.contentEquals(other.data)

    override fun hashCode(): Int {
        var result = transferId.hashCode()
        result = 31 * result + fileId.hashCode()
        result = 31 * result + offset.hashCode()
        result = 31 * result + isLastChunk.hashCode()
        result = 31 * result + data.contentHashCode()
        return result
    }

    override fun toString(): String =
        "RelayFileChunk(transferId=$transferId, fileId=$fileId, offset=$offset, " +
            "isLastChunk=$isLastChunk, data=${data.size} bytes)"

    companion object {
        const val MAGIC: Byte = 0x46
        const val HEADER_LENGTH = 42
        const val MAX_CHUNK_BYTES = 983_040
        /**
         * Receivers accept up to [MAX_CHUNK_BYTES] (960 KiB), while senders default to 768 KiB
         * for backward compatibility with peers enforcing a 768 KiB decode ceiling.
         */
        const val SEND_CHUNK_BYTES = 786_432
        const val LAST_CHUNK_FLAG: Byte = 0x01

        fun encode(
            transferId: UUID,
            fileId: UUID,
            offset: Long,
            isLastChunk: Boolean,
            source: ByteArray,
            length: Int = source.size
        ): ByteArray {
            if (offset < 0) throw RelayFileChunkException.InvalidOffset(offset)
            require(length in 0..source.size) {
                "relay file chunk length $length is out of range 0..${source.size}"
            }
            if (length > MAX_CHUNK_BYTES) throw RelayFileChunkException.ChunkTooLarge(length)
            val buffer = ByteBuffer.allocate(HEADER_LENGTH + length)
            buffer.put(MAGIC)
            buffer.putLong(transferId.mostSignificantBits)
            buffer.putLong(transferId.leastSignificantBits)
            buffer.putLong(fileId.mostSignificantBits)
            buffer.putLong(fileId.leastSignificantBits)
            buffer.putLong(offset)
            buffer.put(if (isLastChunk) LAST_CHUNK_FLAG else 0)
            if (length > 0) buffer.put(source, 0, length)
            return buffer.array()
        }

        fun decode(bytes: ByteArray): RelayFileChunk {
            if (bytes.size < HEADER_LENGTH) throw RelayFileChunkException.TooShort(bytes.size)
            if (bytes[0] != MAGIC) throw RelayFileChunkException.InvalidMagic(bytes[0])
            val payloadLength = bytes.size - HEADER_LENGTH
            if (payloadLength > MAX_CHUNK_BYTES) {
                throw RelayFileChunkException.ChunkTooLarge(payloadLength)
            }
            val buffer = ByteBuffer.wrap(bytes)
            buffer.position(1)
            val transferId = UUID(buffer.long, buffer.long)
            val fileId = UUID(buffer.long, buffer.long)
            val offset = buffer.long
            val flags = buffer.get()
            val data = ByteArray(payloadLength)
            buffer.get(data)
            return RelayFileChunk(
                transferId = transferId,
                fileId = fileId,
                offset = offset,
                isLastChunk = (flags.toInt() and LAST_CHUNK_FLAG.toInt()) != 0,
                data = data
            )
        }
    }
}

// MARK: - Completed file

data class CompletedRelayFile(
    val transferId: UUID,
    val fileId: UUID,
    val path: Path,
    val size: Long,
    val sha256: String
)

// MARK: - Receiver

/**
 * Reassembles [RelayFileChunk] streams for offered files.
 *
 * Chunks are streamed sequentially into a deterministic `.part` file while an
 * incremental SHA-256 runs. Offsets must be contiguous, the total must never
 * exceed the offered size, and the last chunk must match both the offered size
 * and hash. Interrupted transfers can be suspended without deleting `.part`
 * files and later resumed from their exact byte offset; `abort` and hash/size
 * errors always delete `.part` files.
 */
class RelayFileReceiver {
    private data class Key(val transferId: UUID, val fileId: UUID)

    private class Partial(
        val temporary: Path,
        val output: OutputStream,
        val digest: MessageDigest,
        var written: Long
    )

    private val lock = Any()
    private val offers = HashMap<Key, OfferedFile>()
    private val partials = HashMap<Key, Partial>()
    private val suspendedPartials = HashMap<Key, Path>()

    // MARK: Offers

    fun registerOffer(offer: FileOfferPayload) {
        synchronized(lock) {
            for (file in offer.files) {
                offers[Key(UUID.fromString(offer.transferId), UUID.fromString(file.fileId))] = file
            }
        }
    }

    fun unregisterOffer(transferId: UUID) {
        synchronized(lock) {
            offers.keys.removeAll { it.transferId == transferId }
        }
    }

    fun partialOffset(
        transferId: UUID,
        fileId: UUID,
        expectedSize: Long,
        destinationDirectory: Path
    ): Long {
        if (expectedSize <= 0L) return 0L
        val path = partialPath(transferId, fileId, destinationDirectory)
        val size = try {
            if (Files.isRegularFile(path)) Files.size(path) else return 0L
        } catch (_: IOException) {
            return 0L
        }
        return if (size > 0L && size < expectedSize) size else 0L
    }

    fun pruneStalePartials(
        destinationDirectory: Path,
        maxAgeMillis: Long = DEFAULT_PARTIAL_MAX_AGE_MILLIS
    ) {
        if (!Files.isDirectory(destinationDirectory)) return
        val cutoff = System.currentTimeMillis() - maxAgeMillis
        synchronized(lock) {
            val activePaths = partials.values.mapTo(HashSet()) { it.temporary.toAbsolutePath().normalize() }
            val candidates = try {
                Files.newDirectoryStream(destinationDirectory).use { stream ->
                    stream.filter { entry ->
                        val name = entry.fileName?.toString() ?: return@filter false
                        name.startsWith(PARTIAL_PREFIX) &&
                            name.endsWith(PARTIAL_SUFFIX) &&
                            Files.isRegularFile(entry)
                    }
                }
            } catch (_: IOException) {
                return
            }
            for (entry in candidates) {
                val normalized = entry.toAbsolutePath().normalize()
                if (normalized in activePaths) continue
                val modifiedAt = try {
                    Files.getLastModifiedTime(entry).toMillis()
                } catch (_: IOException) {
                    continue
                }
                if (modifiedAt < cutoff) {
                    try {
                        Files.deleteIfExists(entry)
                    } catch (_: IOException) {
                        continue
                    }
                    suspendedPartials.entries.removeAll {
                        it.value.toAbsolutePath().normalize() == normalized
                    }
                }
            }
        }
    }

    /** Closes active streams for [transferId] without deleting their `.part` files. */
    fun suspend(transferId: String) {
        val uuid = try {
            UUID.fromString(transferId)
        } catch (_: IllegalArgumentException) {
            return
        }
        synchronized(lock) {
            val matching = partials.entries.filter { it.key.transferId == uuid }
            for ((key, partial) in matching) {
                try {
                    partial.output.close()
                } catch (_: IOException) {
                    // Best effort close so the partial remains on disk.
                }
                suspendedPartials[key] = partial.temporary
                partials.remove(key)
            }
        }
    }

    /** Closes all active streams without deleting their `.part` files. */
    fun suspendAll() {
        synchronized(lock) {
            for ((key, partial) in partials) {
                try {
                    partial.output.close()
                } catch (_: IOException) {
                    // Best effort close so the partial remains on disk.
                }
                suspendedPartials[key] = partial.temporary
            }
            partials.clear()
        }
    }

    /** Closes and deletes any active or suspended partial files for [transferId] and removes its offers. */
    fun abort(transferId: String) {
        val uuid = try {
            UUID.fromString(transferId)
        } catch (_: IllegalArgumentException) {
            return
        }
        synchronized(lock) {
            val matching = partials.entries.filter { it.key.transferId == uuid }
            for ((key, partial) in matching) {
                discard(key, partial)
            }
            val suspendedMatching = suspendedPartials.entries.filter { it.key.transferId == uuid }
            for ((key, path) in suspendedMatching) {
                try {
                    Files.deleteIfExists(path)
                } catch (_: IOException) {
                    // Best effort cleanup.
                }
                suspendedPartials.remove(key)
            }
            offers.keys.removeAll { it.transferId == uuid }
        }
    }

    // MARK: Ingestion

    /** Accepts the next chunk. Returns the finished file when `isLastChunk` arrives. */
    fun ingest(chunk: RelayFileChunk, destinationDirectory: Path): CompletedRelayFile? =
        synchronized(lock) {
            val key = Key(chunk.transferId, chunk.fileId)
            val offer = offers[key]
                ?: throw RelayFileReceiverException.UnknownFile(chunk.fileId)

            var partial = partials[key]
            if (partial == null) {
                partial = if (chunk.offset == 0L) {
                    createPartial(key, destinationDirectory)
                } else {
                    resumePartial(key, offer, chunk.offset, destinationDirectory)
                }
            }

            if (chunk.offset != partial.written) {
                discard(key, partial)
                throw RelayFileReceiverException.OutOfOrderOffset(partial.written, chunk.offset)
            }
            val newSize = partial.written + chunk.data.size
            if (newSize > offer.size) {
                discard(key, partial)
                throw RelayFileReceiverException.SizeMismatch(offer.size, newSize)
            }

            try {
                if (chunk.data.isNotEmpty()) partial.output.write(chunk.data)
            } catch (error: IOException) {
                discard(key, partial)
                throw RelayFileReceiverException.IoFailure(error.message ?: "write failed", error)
            }
            partial.digest.update(chunk.data)
            partial.written = newSize

            if (!chunk.isLastChunk) {
                partials[key] = partial
                return@synchronized null
            }
            finish(key, offer, partial, destinationDirectory)
        }

    // MARK: Streaming helpers

    private fun createPartial(key: Key, directory: Path): Partial {
        try {
            Files.createDirectories(directory)
            val temporary = partialPath(key.transferId, key.fileId, directory)
            val output = Files.newOutputStream(
                temporary,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE
            )
            suspendedPartials.remove(key)
            return Partial(temporary, output, Sha256.newDigest(), 0)
        } catch (error: IOException) {
            throw RelayFileReceiverException.IoFailure(
                error.message ?: "could not create temporary file",
                error
            )
        }
    }

    private fun resumePartial(
        key: Key,
        offer: OfferedFile,
        offset: Long,
        directory: Path
    ): Partial {
        if (offset >= offer.size) {
            throw RelayFileReceiverException.OutOfOrderOffset(0, offset)
        }
        val temporary = partialPath(key.transferId, key.fileId, directory)
        val existingSize = try {
            if (Files.isRegularFile(temporary)) Files.size(temporary) else -1L
        } catch (error: IOException) {
            throw RelayFileReceiverException.IoFailure(
                error.message ?: "could not inspect partial file",
                error
            )
        }
        if (existingSize != offset) {
            throw RelayFileReceiverException.OutOfOrderOffset(
                if (existingSize >= 0L) existingSize else 0L,
                offset
            )
        }
        return try {
            val digest = FileTransferService.hashPrefix(temporary, offset)
            val output = Files.newOutputStream(
                temporary,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND
            )
            suspendedPartials.remove(key)
            Partial(temporary, output, digest, offset)
        } catch (error: IOException) {
            throw RelayFileReceiverException.IoFailure(
                error.message ?: "could not resume partial file",
                error
            )
        }
    }

    private fun discard(key: Key, partial: Partial) {
        try {
            partial.output.close()
        } catch (_: IOException) {
            // The temporary file is deleted regardless.
        }
        Files.deleteIfExists(partial.temporary)
        partials.remove(key)
        suspendedPartials.remove(key)
    }

    private fun finish(
        key: Key,
        offer: OfferedFile,
        partial: Partial,
        destinationDirectory: Path
    ): CompletedRelayFile {
        val actualHash = Hex.encode(partial.digest.digest())
        try {
            partial.output.close()
        } catch (_: IOException) {
            // Verification below decides the outcome.
        }

        if (partial.written != offer.size) {
            Files.deleteIfExists(partial.temporary)
            partials.remove(key)
            suspendedPartials.remove(key)
            throw RelayFileReceiverException.SizeMismatch(offer.size, partial.written)
        }
        if (actualHash != offer.sha256) {
            Files.deleteIfExists(partial.temporary)
            partials.remove(key)
            suspendedPartials.remove(key)
            throw RelayFileReceiverException.HashMismatch(offer.sha256, actualHash)
        }

        val destination = FilenameSanitizer.availablePath(
            FilenameSanitizer.sanitize(offer.name),
            destinationDirectory
        )
        try {
            atomicMove(partial.temporary, destination)
        } catch (error: IOException) {
            Files.deleteIfExists(partial.temporary)
            partials.remove(key)
            suspendedPartials.remove(key)
            throw RelayFileReceiverException.IoFailure(
                error.message ?: "could not move file into place",
                error
            )
        }

        partials.remove(key)
        suspendedPartials.remove(key)
        offers.remove(key)
        return CompletedRelayFile(
            transferId = key.transferId,
            fileId = key.fileId,
            path = destination,
            size = partial.written,
            sha256 = actualHash
        )
    }

    private fun atomicMove(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val PARTIAL_PREFIX = ".airbridge-part-"
        const val PARTIAL_SUFFIX = ".part"
        const val DEFAULT_PARTIAL_MAX_AGE_MILLIS = 900_000L

        fun partialPath(transferId: UUID, fileId: UUID, destinationDirectory: Path): Path =
            destinationDirectory.resolve(
                "$PARTIAL_PREFIX${transferId.toString().lowercase()}-" +
                    "${fileId.toString().lowercase()}$PARTIAL_SUFFIX"
            )
    }
}
