package dev.airbridge.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

// MARK: - Bulk header / ack

/** JSON header that precedes the raw bytes on the 0x02 channel (PROTOCOL §3.4). */
@Serializable
data class BulkFileHeader(
    val transferId: String,
    val fileId: String,
    val transferToken: String,
    val size: Long,
    val sha256: String
) {
    init {
        ProtocolValidation.requireCanonicalUuid(transferId, "transferId")
        ProtocolValidation.requireCanonicalUuid(fileId, "fileId")
        ProtocolValidation.requireLowercaseHex(transferToken, 32, "transferToken")
        ProtocolValidation.requireLowercaseHex(sha256, 64, "sha256")
        ProtocolValidation.requireSafeInteger(size, "size")
    }

    fun canonicalJson(): String = CanonicalJson.encode(BulkFileHeader.serializer(), this)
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
 * `file_accept` issues every file's token at once, but the files arrive one after another, so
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
    private val chunkSize: Int = 64 * 1024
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
        onProgress: ((Long) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null
    ): BulkAck {
        val fileSize = Files.size(source)
        val digest = sha256 ?: hashFile(source)

        val header = BulkFileHeader(
            transferId = transferId,
            fileId = fileId,
            transferToken = transferToken,
            size = fileSize,
            sha256 = digest
        )
        val headerBytes = header.canonicalJson().toByteArray(Charsets.UTF_8)
        if (headerBytes.size !in 1..FrameCodec.MAX_BULK_HEADER_SIZE) {
            throw FileTransferException.InvalidHeaderLength(headerBytes.size.toLong())
        }
        if (isCancelled?.invoke() == true) {
            throw FileTransferException.Cancelled()
        }
        connection.send(FrameCodec.encodeLengthPrefix(headerBytes.size.toLong()) + headerBytes)

        Files.newInputStream(source).use { input ->
            val buffer = ByteArray(chunkSize)
            var remaining = fileSize
            var sent = 0L
            while (remaining > 0) {
                if (isCancelled?.invoke() == true) {
                    throw FileTransferException.Cancelled()
                }
                val want = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, want)
                if (read <= 0) {
                    throw FileTransferException.SizeMismatch(fileSize, fileSize - remaining)
                }
                connection.send(if (read == buffer.size) buffer else buffer.copyOf(read))
                remaining -= read
                sent += read
                onProgress?.invoke(sent)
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
     * Writes to a temporary file, verifies size and SHA-256, then atomically moves the
     * sanitized, collision-free destination name into place. A partial file is deleted
     * on every failure path.
     */
    fun receiveFile(
        connection: TlsConnection,
        maximumFileSize: Long = ProtocolLimits.MAX_SAFE_INTEGER,
        headerTimeoutMillis: Int = 10_000,
        idleTimeoutMillis: Int = 30_000,
        ackTimeoutMillis: Int = 30_000,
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
            throw FileTransferException.Cancelled()
        }

        Files.createDirectories(destinationDirectory)
        val temporary = destinationDirectory.resolve(".airbridge-${UUID.randomUUID()}.part")
        val digest = Sha256.newDigest()
        var written = 0L
        var completed = false

        try {
            try {
                Files.newOutputStream(
                    temporary,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE
                ).use { output ->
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
            if (!completed) Files.deleteIfExists(temporary)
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
