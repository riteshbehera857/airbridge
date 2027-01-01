package dev.airbridge.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

// MARK: - Bulk header / ack

/** JSON header that precedes the raw bytes on the 0x02 channel (PROTOCOL §3.4). */
@Serializable(with = BulkFileHeaderSerializer::class)
data class BulkFileHeader(
    val transferId: String,
    val fileId: String,
    val transferToken: String,
    val size: Long,
    val sha256: String,
    val resumeOffset: Long? = null
) {
    init {
        ProtocolValidation.requireCanonicalUuid(transferId, "transferId")
        ProtocolValidation.requireCanonicalUuid(fileId, "fileId")
        ProtocolValidation.requireLowercaseHex(transferToken, 32, "transferToken")
        ProtocolValidation.requireLowercaseHex(sha256, 64, "sha256")
        ProtocolValidation.requireSafeInteger(size, "size")
        if (resumeOffset != null) {
            ProtocolValidation.requireSafeInteger(resumeOffset, "resumeOffset")
        }
    }

    fun canonicalJson(): String = CanonicalJson.encode(BulkFileHeader.serializer(), this)
}

internal object BulkFileHeaderSerializer : KSerializer<BulkFileHeader> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.airbridge.core.BulkFileHeader")

    override fun serialize(encoder: Encoder, value: BulkFileHeader) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw ProtocolException("BulkFileHeader requires a JSON encoder")
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("transferId", value.transferId)
                put("fileId", value.fileId)
                put("transferToken", value.transferToken)
                put("size", value.size)
                put("sha256", value.sha256)
                val offset = value.resumeOffset
                if (offset != null && offset > 0L) {
                    put("resumeOffset", offset)
                }
            }
        )
    }

    override fun deserialize(decoder: Decoder): BulkFileHeader {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw ProtocolException("BulkFileHeader requires a JSON decoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw ProtocolException("bulk file header must be a JSON object")

        val allowed = setOf("transferId", "fileId", "transferToken", "size", "sha256", "resumeOffset")
        val extra = obj.keys.firstOrNull { it !in allowed }
        if (extra != null) throw ProtocolException("unexpected field $extra")

        val transferId = (obj["transferId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw ProtocolException("invalid field transferId")
        val fileId = (obj["fileId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw ProtocolException("invalid field fileId")
        val transferToken = (obj["transferToken"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw ProtocolException("invalid field transferToken")
        val size = (obj["size"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
            ?: throw ProtocolException("invalid field size")
        val sha256 = (obj["sha256"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw ProtocolException("invalid field sha256")
        val resumeOffset = if ("resumeOffset" in obj) {
            val parsed = (obj["resumeOffset"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
                ?: throw ProtocolException("invalid field resumeOffset")
            ProtocolValidation.requireSafeInteger(parsed, "resumeOffset")
            parsed.takeIf { it > 0L }
        } else {
            null
        }
        return BulkFileHeader(
            transferId = transferId,
            fileId = fileId,
            transferToken = transferToken,
            size = size,
            sha256 = sha256,
            resumeOffset = resumeOffset
        )
    }
}

/** JSON acknowledgement sent by the receiver after the raw bytes. */
data class BulkAck(val ok: Boolean, val sha256: String?, val error: String?) {
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("ok", ok)
        put("sha256", sha256?.let { JsonPrimitive(it) } ?: JsonNull)
        put("error", error?.let { JsonPrimitive(it) } ?: JsonNull)
    }

    fun canonicalJson(): String = CanonicalJson.encode(toJsonObject())

    companion object {
        fun success(sha256: String): BulkAck = BulkAck(ok = true, sha256 = sha256, error = null)

        fun failure(code: BulkTransferErrorCode): BulkAck =
            BulkAck(ok = false, sha256 = null, error = code.wire)

        fun parse(bytes: ByteArray): BulkAck {
            val element = try {
                Json.parseToJsonElement(bytes.toString(Charsets.UTF_8))
            } catch (error: SerializationException) {
                throw ProtocolException("invalid bulk ack: ${error.message}")
            }
            val obj = element as? JsonObject
                ?: throw ProtocolException("invalid bulk ack: not an object")
            val allowed = setOf("ok", "sha256", "error")
            if (obj.keys != allowed) throw ProtocolException("invalid bulk ack fields")
            val ok = obj.getValue("ok").jsonPrimitive.let {
                if (it.isString) throw ProtocolException("invalid bulk ack ok")
                it.content.toBooleanStrictOrNull()
            } ?: throw ProtocolException("invalid bulk ack ok")
            val sha256 = obj.getValue("sha256").let {
                if (it is JsonNull) null else it.jsonPrimitive.takeIf { p -> p.isString }?.content
            }
            val error = obj.getValue("error").let {
                if (it is JsonNull) null else it.jsonPrimitive.takeIf { p -> p.isString }?.content
            }
            if (sha256 != null) ProtocolValidation.requireLowercaseHex(sha256, 64, "sha256")
            return BulkAck(ok, sha256, error)
        }
    }
}

// MARK: - Errors

enum class BulkTransferErrorCode(val wire: String) {
    BAD_TOKEN("bad_token"),
    SIZE_MISMATCH("size_mismatch"),
    HASH_MISMATCH("hash_mismatch"),
    IO_ERROR("io_error"),
    TIMEOUT("timeout")
}

sealed class FileTransferException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {
    val errorCode: BulkTransferErrorCode
        get() = when (this) {
            is BadToken, is ExpiredToken, is UnknownTransfer, is UnknownFile ->
                BulkTransferErrorCode.BAD_TOKEN

            is SizeMismatch -> BulkTransferErrorCode.SIZE_MISMATCH
            is HashMismatch -> BulkTransferErrorCode.HASH_MISMATCH
            is IoFailure, is NoSpace, is PeerRejected, is InvalidHeaderLength, is InvalidAckLength,
            is Cancelled ->
                BulkTransferErrorCode.IO_ERROR
        }

    class InvalidHeaderLength(val length: Long) :
        FileTransferException("invalid bulk header length $length")

    class InvalidAckLength(val length: Long) :
        FileTransferException("invalid bulk ack length $length")

    class UnknownTransfer(val transferId: String) :
        FileTransferException("unknown transfer $transferId")

    class UnknownFile(val fileId: String) : FileTransferException("unknown file $fileId")

    data object BadToken : FileTransferException("bad transfer token")
    data object ExpiredToken : FileTransferException("expired transfer token")

    class SizeMismatch(val expected: Long, val actual: Long) :
        FileTransferException("size mismatch $expected != $actual")

    class HashMismatch(val expected: String, val actual: String) :
        FileTransferException("hash mismatch $expected != $actual")

    class IoFailure(message: String, cause: Throwable? = null) :
        FileTransferException("I/O failure: $message", cause)

    class PeerRejected(val error: String?) :
        FileTransferException("peer rejected transfer: ${error ?: "unknown"}")

    data object NoSpace : FileTransferException("not enough space")

    class Cancelled : FileTransferException("transfer cancelled")
}

// MARK: - Transfer tokens

data class TransferToken(
    val transferId: String,
    val fileId: String,
    val token: String,
    val issuedAt: Long,
    val lifetimeMillis: Long = TransferTokenStore.TOKEN_LIFETIME_MILLIS
) {
    init {
        ProtocolValidation.requireLowercaseHex(token, 32, "token")
    }

    /** The lifetime runs from the later of [issuedAt] and the last activity on the transfer. */
    fun isExpired(now: Long, lastActivity: Long = issuedAt): Boolean =
        now - maxOf(issuedAt, lastActivity) >= lifetimeMillis
}

/**
 * Single-use transfer tokens bound to one `(transferId, fileId)` pair.
 *
 * `file_accept` issues every file's token at once, but only a few files arrive at a time, so
 * activity on a transfer keeps its remaining tokens alive (PROTOCOL §7).
 */
class TransferTokenStore(
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private class PendingTransfer {
        val tokens = HashMap<String, TransferToken>()
        var lastActivity = 0L
    }

    private val lock = Any()
    private val transfers = HashMap<String, PendingTransfer>()

    fun issue(
        transferId: String,
        fileId: String,
        token: String = SecureRandomHex.token(),
        lifetimeMillis: Long = TOKEN_LIFETIME_MILLIS
    ): TransferToken {
        val value = TransferToken(transferId, fileId, token, clock(), lifetimeMillis)
        synchronized(lock) {
            transfers.getOrPut(transferId.lowercase()) { PendingTransfer() }
                .tokens[fileId.lowercase()] = value
        }
        return value
    }

    /** Restarts the lifetime of the transfer's remaining tokens. Called for every received chunk. */
    fun markActive(transferId: String) {
        synchronized(lock) { transfers[transferId.lowercase()]?.lastActivity = clock() }
    }

    /** Validates and consumes. Returns `false` for a wrong, reused, or expired token. */
    fun consume(transferId: String, fileId: String, token: String): Boolean =
        synchronized(lock) {
            val transfer = transfers[transferId.lowercase()] ?: return false
            val stored = transfer.tokens[fileId.lowercase()] ?: return false
            if (!SecureCompare.equals(stored.token, token)) return false
            removeToken(transferId, fileId)

            val now = clock()
            if (stored.isExpired(now, transfer.lastActivity)) return false
            transfer.lastActivity = now
            true
        }

    fun revoke(transferId: String, fileId: String) {
        synchronized(lock) { removeToken(transferId, fileId) }
    }

    fun revokeTransfer(transferId: String) {
        synchronized(lock) { transfers.remove(transferId.lowercase()) }
    }

    fun removeAll() {
        synchronized(lock) { transfers.clear() }
    }

    /** Call with [lock] held. */
    private fun removeToken(transferId: String, fileId: String) {
        val transfer = transfers[transferId.lowercase()] ?: return
        transfer.tokens.remove(fileId.lowercase())
        if (transfer.tokens.isEmpty()) transfers.remove(transferId.lowercase())
    }

    companion object {
        const val TOKEN_LIFETIME_MILLIS: Long = 60_000
    }
}

// MARK: - Received file

data class ReceivedFile(
    val transferId: String,
    val fileId: String,
    val path: Path,
    val size: Long,
    val sha256: String,
    val ack: BulkAck
)

// MARK: - Service

/** Sender and receiver sides of the bulk 0x02 channel. */
class FileTransferService(
    val destinationDirectory: Path,
    val tokenStore: TransferTokenStore = TransferTokenStore(),
    private val chunkSize: Int = 512 * 1024
) {
    private val lock = Any()
    private val offers = HashMap<String, MutableMap<String, OfferedFile>>()

    // MARK: Offers

    fun registerOffer(offer: FileOfferPayload) {
        synchronized(lock) {
            val files = offers.getOrPut(offer.transferId) { HashMap() }
            for (file in offer.files) files[file.fileId] = file
        }
    }

    fun unregisterOffer(transferId: String) {
        synchronized(lock) { offers.remove(transferId) }
    }

    fun offeredFile(transferId: String, fileId: String): OfferedFile? =
        synchronized(lock) { offers[transferId]?.get(fileId) }

    fun partialPath(transferId: String, fileId: String): Path =
        destinationDirectory.resolve(
            "$PARTIAL_PREFIX${transferId.lowercase()}-${fileId.lowercase()}$PARTIAL_SUFFIX"
        )

    fun partialOffset(transferId: String, fileId: String, expectedSize: Long): Long {
        if (expectedSize <= 0L) return 0L
        val path = partialPath(transferId, fileId)
        val size = try {
            if (Files.isRegularFile(path)) Files.size(path) else return 0L
        } catch (_: IOException) {
            return 0L
        }
        return if (size > 0L && size < expectedSize) size else 0L
    }

    fun cleanupPartial(transferId: String, fileId: String) {
        try {
            Files.deleteIfExists(partialPath(transferId, fileId))
        } catch (_: IOException) {
            // Best effort cleanup.
        }
    }

    fun pruneStalePartials(maxAgeMillis: Long = DEFAULT_PARTIAL_MAX_AGE_MILLIS) {
        if (!Files.isDirectory(destinationDirectory)) return
        val cutoff = System.currentTimeMillis() - maxAgeMillis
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
            val modifiedAt = try {
                Files.getLastModifiedTime(entry).toMillis()
            } catch (_: IOException) {
                continue
            }
            if (modifiedAt < cutoff) {
                try {
                    Files.deleteIfExists(entry)
                } catch (_: IOException) {
                    // Best effort cleanup.
                }
            }
        }
    }

    // MARK: Sender

    /** Streams one file over an already-open 0x02 connection and returns the peer ack. */
    fun sendFile(
        source: Path,
        transferId: String,
        fileId: String,
        transferToken: String,
        sha256: String? = null,
        connection: TlsConnection,
        ackTimeoutMillis: Int = 30_000,
        resumeOffset: Long = 0L,
        onProgress: ((Long) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null
    ): BulkAck {
        val fileSize = Files.size(source)
        if (resumeOffset < 0L || resumeOffset > fileSize) {
            throw FileTransferException.SizeMismatch(fileSize, resumeOffset)
        }
        val digest = sha256 ?: hashFile(source)

        val header = BulkFileHeader(
            transferId = transferId,
            fileId = fileId,
            transferToken = transferToken,
            size = fileSize,
            sha256 = digest,
            resumeOffset = resumeOffset.takeIf { it > 0L }
        )
        val headerBytes = header.canonicalJson().toByteArray(Charsets.UTF_8)
        if (headerBytes.size !in 1..FrameCodec.MAX_BULK_HEADER_SIZE) {
            throw FileTransferException.InvalidHeaderLength(headerBytes.size.toLong())
        }
        if (isCancelled?.invoke() == true) {
            throw FileTransferException.Cancelled()
        }
        connection.send(FrameCodec.encodeLengthPrefix(headerBytes.size.toLong()) + headerBytes)

        FileChannel.open(source, StandardOpenOption.READ).use { channel ->
            channel.position(resumeOffset)
            val buffer = ByteArray(chunkSize)
            val byteBuffer = ByteBuffer.wrap(buffer)
            var remaining = fileSize - resumeOffset
            var sentThisPass = 0L
            while (remaining > 0) {
                if (isCancelled?.invoke() == true) {
                    throw FileTransferException.Cancelled()
                }
                byteBuffer.clear()
                byteBuffer.limit(minOf(buffer.size.toLong(), remaining).toInt())
                val read = channel.read(byteBuffer)
                if (read <= 0) {
                    throw FileTransferException.SizeMismatch(fileSize, resumeOffset + sentThisPass)
                }
                connection.send(if (read == buffer.size) buffer else buffer.copyOf(read))
                remaining -= read
                sentThisPass += read
                onProgress?.invoke(resumeOffset + sentThisPass)
            }
        }

        val ackLength = try {
            FrameCodec.decodeLengthPrefix(
                connection.receiveExactly(FrameCodec.LENGTH_PREFIX_SIZE, ackTimeoutMillis)
            )
        } catch (error: FrameCodecException) {
            throw FileTransferException.InvalidAckLength(-1)
        }
        try {
            FrameCodec.validateLength(ackLength, FrameCodec.MAX_BULK_ACK_SIZE.toLong())
        } catch (error: FrameCodecException) {
            throw FileTransferException.InvalidAckLength(ackLength)
        }
        val ackBytes = connection.receiveExactly(ackLength.toInt(), ackTimeoutMillis)
        val ack = BulkAck.parse(ackBytes)
        if (!ack.ok) throw FileTransferException.PeerRejected(ack.error)
        return ack
    }

    // MARK: Receiver

    /**
     * Receives one bulk file. The 0x02 channel byte must already have been consumed.
     * Writes to a deterministic `.part` file, verifies size and SHA-256, then atomically
     * moves the sanitized, collision-free destination name into place. Hash mismatch and
     * cancellation always delete the partial file; transient network interrupts preserve
     * it when [preservePartialOnInterrupt] is true and at least one byte was written.
     */
    fun receiveFile(
        connection: TlsConnection,
        maximumFileSize: Long = ProtocolLimits.MAX_SAFE_INTEGER,
        headerTimeoutMillis: Int = 10_000,
        idleTimeoutMillis: Int = 30_000,
        ackTimeoutMillis: Int = 30_000,
        preservePartialOnInterrupt: Boolean = false,
        onProgress: ((Long) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null,
        onHeader: ((BulkFileHeader) -> Unit)? = null
    ): ReceivedFile {
        val headerLength = FrameCodec.decodeLengthPrefix(
            connection.receiveExactly(FrameCodec.LENGTH_PREFIX_SIZE, headerTimeoutMillis)
        )
        if (headerLength !in 1L..FrameCodec.MAX_BULK_HEADER_SIZE.toLong()) {
            throw FileTransferException.InvalidHeaderLength(headerLength)
        }
        val headerBytes = connection.receiveExactly(headerLength.toInt(), headerTimeoutMillis)
        val header = try {
            Json.decodeFromString(
                BulkFileHeader.serializer(),
                headerBytes.toString(Charsets.UTF_8)
            )
        } catch (error: SerializationException) {
            throw FileTransferException.IoFailure("invalid bulk header: ${error.message}", error)
        } catch (error: ProtocolException) {
            throw FileTransferException.IoFailure("invalid bulk header: ${error.message}", error)
        }

        if (header.size > maximumFileSize) {
            failWith(
                BulkAck.failure(BulkTransferErrorCode.SIZE_MISMATCH),
                connection,
                ackTimeoutMillis,
                FileTransferException.SizeMismatch(maximumFileSize, header.size)
            )
        }

        val offered = offeredFile(header.transferId, header.fileId)
            ?: failWith(
                BulkAck.failure(BulkTransferErrorCode.BAD_TOKEN),
                connection,
                ackTimeoutMillis,
                FileTransferException.UnknownFile(header.fileId)
            )

        if (offered.size != header.size) {
            failWith(
                BulkAck.failure(BulkTransferErrorCode.SIZE_MISMATCH),
                connection,
                ackTimeoutMillis,
                FileTransferException.SizeMismatch(offered.size, header.size)
            )
        }
        if (offered.sha256 != header.sha256) {
            failWith(
                BulkAck.failure(BulkTransferErrorCode.HASH_MISMATCH),
                connection,
                ackTimeoutMillis,
                FileTransferException.HashMismatch(offered.sha256, header.sha256)
            )
        }
        if (!tokenStore.consume(header.transferId, header.fileId, header.transferToken)) {
            failWith(
                BulkAck.failure(BulkTransferErrorCode.BAD_TOKEN),
                connection,
                ackTimeoutMillis,
                FileTransferException.BadToken
            )
        }

        onHeader?.invoke(header)
        if (isCancelled?.invoke() == true) {
            cleanupPartial(header.transferId, header.fileId)
            throw FileTransferException.Cancelled()
        }

        Files.createDirectories(destinationDirectory)
        val temporary = partialPath(header.transferId, header.fileId)
        val resumeOffset = header.resumeOffset ?: 0L
        val digest: MessageDigest
        var written = 0L

        if (resumeOffset > 0L) {
            if (resumeOffset >= header.size) {
                failWith(
                    BulkAck.failure(BulkTransferErrorCode.SIZE_MISMATCH),
                    connection,
                    ackTimeoutMillis,
                    FileTransferException.SizeMismatch(header.size, resumeOffset)
                )
            }
            val existingSize = try {
                if (Files.isRegularFile(temporary)) Files.size(temporary) else -1L
            } catch (error: IOException) {
                failWith(
                    BulkAck.failure(BulkTransferErrorCode.IO_ERROR),
                    connection,
                    ackTimeoutMillis,
                    FileTransferException.IoFailure(
                        error.message ?: "could not inspect partial file",
                        error
                    )
                )
            }
            if (existingSize != resumeOffset) {
                failWith(
                    BulkAck.failure(BulkTransferErrorCode.SIZE_MISMATCH),
                    connection,
                    ackTimeoutMillis,
                    FileTransferException.SizeMismatch(resumeOffset, existingSize.coerceAtLeast(0L))
                )
            }
            digest = try {
                hashPrefix(temporary, resumeOffset)
            } catch (error: IOException) {
                failWith(
                    BulkAck.failure(BulkTransferErrorCode.IO_ERROR),
                    connection,
                    ackTimeoutMillis,
                    FileTransferException.IoFailure(
                        error.message ?: "could not hash partial file",
                        error
                    )
                )
            }
            written = resumeOffset
            onProgress?.invoke(written)
        } else {
            digest = Sha256.newDigest()
        }

        var completed = false
        var preservePartial = false

        try {
            val openOptions = if (resumeOffset > 0L) {
                arrayOf(StandardOpenOption.WRITE, StandardOpenOption.APPEND)
            } else {
                arrayOf(
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE
                )
            }
            try {
                Files.newOutputStream(temporary, *openOptions).use { output ->
                    while (written < header.size) {
                        if (isCancelled?.invoke() == true) {
                            throw FileTransferException.Cancelled()
                        }
                        val want = minOf(chunkSize.toLong(), header.size - written).toInt()
                        val chunk = connection.receive(want, idleTimeoutMillis)
                        if (isCancelled?.invoke() == true) {
                            throw FileTransferException.Cancelled()
                        }
                        digest.update(chunk)
                        output.write(chunk)
                        written += chunk.size
                        tokenStore.markActive(header.transferId)
                        onProgress?.invoke(written)
                    }
                }
            } catch (error: Exception) {
                val mapped = when {
                    error is FileTransferException -> error
                    isCancelled?.invoke() == true -> FileTransferException.Cancelled()
                    error is TlsTransportException -> FileTransferException.SizeMismatch(
                        header.size,
                        written
                    )

                    else -> FileTransferException.IoFailure(
                        error.message ?: "stream failed",
                        error
                    )
                }
                if (mapped !is FileTransferException.Cancelled) {
                    if (preservePartialOnInterrupt && written > 0L && error is TlsTransportException) {
                        preservePartial = true
                    }
                    trySendAck(BulkAck.failure(mapped.errorCode), connection, ackTimeoutMillis)
                }
                throw mapped
            }

            if (isCancelled?.invoke() == true) {
                throw FileTransferException.Cancelled()
            }

            val actualHash = Hex.encode(digest.digest())
            if (written != header.size) {
                val error = FileTransferException.SizeMismatch(header.size, written)
                trySendAck(BulkAck.failure(error.errorCode), connection, ackTimeoutMillis)
                throw error
            }
            if (actualHash != header.sha256) {
                val error = FileTransferException.HashMismatch(header.sha256, actualHash)
                trySendAck(BulkAck.failure(error.errorCode), connection, ackTimeoutMillis)
                throw error
            }

            val destination = FilenameSanitizer.availablePath(
                FilenameSanitizer.sanitize(offered.name),
                destinationDirectory
            )
            try {
                atomicMove(temporary, destination)
            } catch (error: IOException) {
                val failure = FileTransferException.IoFailure(
                    error.message ?: "could not move file into place",
                    error
                )
                trySendAck(BulkAck.failure(failure.errorCode), connection, ackTimeoutMillis)
                throw failure
            }
            completed = true

            val ack = BulkAck.success(actualHash)
            sendAck(ack, connection, ackTimeoutMillis)
            return ReceivedFile(
                transferId = header.transferId,
                fileId = header.fileId,
                path = destination,
                size = written,
                sha256 = actualHash,
                ack = ack
            )
        } finally {
            if (!completed && !preservePartial) Files.deleteIfExists(temporary)
        }
    }

    // MARK: Helpers

    @Suppress("UNUSED_PARAMETER")
    private fun sendAck(ack: BulkAck, connection: TlsConnection, timeoutMillis: Int) {
        val bytes = ack.canonicalJson().toByteArray(Charsets.UTF_8)
        if (bytes.size > FrameCodec.MAX_BULK_ACK_SIZE) {
            throw FileTransferException.InvalidAckLength(bytes.size.toLong())
        }
        connection.send(FrameCodec.encodeLengthPrefix(bytes.size.toLong()) + bytes)
    }

    private fun trySendAck(ack: BulkAck, connection: TlsConnection, timeoutMillis: Int) {
        try {
            sendAck(ack, connection, timeoutMillis)
        } catch (_: Exception) {
            // Best effort: the peer may already have gone away.
        }
    }

    private fun failWith(
        ack: BulkAck,
        connection: TlsConnection,
        timeoutMillis: Int,
        error: FileTransferException
    ): Nothing {
        trySendAck(ack, connection, timeoutMillis)
        throw error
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

        fun hashPrefix(path: Path, byteCount: Long): MessageDigest {
            val digest = Sha256.newDigest()
            Files.newInputStream(path).use { input ->
                val buffer = ByteArray(64 * 1024)
                var remaining = byteCount
                while (remaining > 0L) {
                    val want = minOf(buffer.size.toLong(), remaining).toInt()
                    val read = input.read(buffer, 0, want)
                    if (read <= 0) {
                        throw IOException("partial file shorter than $byteCount bytes")
                    }
                    digest.update(buffer, 0, read)
                    remaining -= read
                }
            }
            return digest
        }

        fun hashFile(path: Path): String {
            val digest = Sha256.newDigest()
            Files.newInputStream(path).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return Hex.encode(digest.digest())
        }
    }
}
