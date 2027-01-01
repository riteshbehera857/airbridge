package dev.airbridge.app.service

import dev.airbridge.app.transport.RelayClientTransport
import dev.airbridge.core.ControlEnvelope
import dev.airbridge.core.FileAcceptPayload
import dev.airbridge.core.FileCompletePayload
import dev.airbridge.core.FileTransferException
import dev.airbridge.core.PingPayload
import dev.airbridge.core.RelayFileChunk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.ArrayDeque
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Streams outgoing files over the relay as chunked [RelayFileChunk] frames with
 * sliding-window `ping`/`pong` backpressure pacing.
 */
internal class RelayTransferHelper(
    private val pendingFileCompletes: ConcurrentHashMap<String, CompletableDeferred<FileCompletePayload>>,
    private val isCancelled: (transferId: String) -> Boolean,
    private val lookupPreparedFile: (transferId: String, fileId: String) -> AirBridgeService.PreparedFile?
) {
    private val pendingRelayPongs = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val relayWindowNonceCounter = AtomicLong(0L)

    fun onPong(nonce: String) {
        pendingRelayPongs.remove(nonce)?.complete(Unit)
    }

    fun failPendingRelayPongs(error: Exception) {
        val keys = pendingRelayPongs.keys.toList()
        for (key in keys) {
            pendingRelayPongs.remove(key)?.completeExceptionally(error)
        }
    }

    /** Streams accepted files as [RelayFileChunk]s and waits for each `file_complete`. */
    suspend fun sendAcceptedFilesOverRelay(
        relay: RelayClientTransport,
        transferId: String,
        accepted: FileAcceptPayload,
        onProgress: (bytesTransferred: Long, force: Boolean) -> Unit,
        sentFileIds: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap()),
        fileProgress: ConcurrentHashMap<String, Long> = ConcurrentHashMap()
    ) {
        for (acceptedFile in accepted.files) {
            if (isCancelled(transferId)) throw FileTransferException.Cancelled()
            if (acceptedFile.fileId in sentFileIds) continue
            val file = lookupPreparedFile(transferId, acceptedFile.fileId) ?: continue
            val resumeOffset = acceptedFile.resumeOffset ?: 0L
            fileProgress[acceptedFile.fileId] = resumeOffset
            val key = "${transferId}/${acceptedFile.fileId}"
            val completion = CompletableDeferred<FileCompletePayload>()
            pendingFileCompletes[key] = completion
            try {
                sendRelayFile(
                    relay = relay,
                    transferId = transferId,
                    fileId = acceptedFile.fileId,
                    prepared = file,
                    resumeOffset = resumeOffset,
                    onProgress = { sent ->
                        fileProgress[acceptedFile.fileId] = sent
                        onProgress(fileProgress.values.sum(), false)
                    }
                )
                val result = withTimeoutOrNull(RELAY_FILE_COMPLETE_TIMEOUT_MILLIS) {
                    completion.await()
                } ?: throw IllegalStateException("The Mac did not confirm the file")
                if (!result.ok) {
                    throw IllegalStateException(result.error ?: "The Mac could not save the file")
                }
                sentFileIds.add(acceptedFile.fileId)
                fileProgress[acceptedFile.fileId] = file.size
                onProgress(fileProgress.values.sum(), true)
            } finally {
                pendingFileCompletes.remove(key)
            }
        }
    }

    private suspend fun sendRelayFile(
        relay: RelayClientTransport,
        transferId: String,
        fileId: String,
        prepared: AirBridgeService.PreparedFile,
        resumeOffset: Long = 0L,
        onProgress: (Long) -> Unit
    ) {
        val transferUuid = UUID.fromString(transferId)
        val fileUuid = UUID.fromString(fileId)
        val size = prepared.file.length()
        if (isCancelled(transferId)) throw FileTransferException.Cancelled()
        val startOffset = resumeOffset.coerceIn(0L, size)
        if (size == 0L) {
            relay.sendRawPayload(
                RelayFileChunk(
                    transferId = transferUuid,
                    fileId = fileUuid,
                    offset = 0L,
                    isLastChunk = true,
                    data = ByteArray(0)
                ).encode()
            )
            onProgress(0L)
            relay.flushQueue(RELAY_FILE_COMPLETE_TIMEOUT_MILLIS)
            return
        }
        val inFlightWindows = ArrayDeque<Pair<String, CompletableDeferred<Unit>>>()
        var chunksSincePing = 0

        try {
            FileChannel.open(prepared.file.toPath(), StandardOpenOption.READ).use { channel ->
                channel.position(startOffset)
                var offset = startOffset
                val buffer = ByteArray(RelayFileChunk.SEND_CHUNK_BYTES)
                val byteBuffer = ByteBuffer.wrap(buffer)
                while (offset < size) {
                    if (isCancelled(transferId)) throw FileTransferException.Cancelled()
                    byteBuffer.clear()
                    byteBuffer.limit(minOf(buffer.size.toLong(), size - offset).toInt())
                    val read = channel.read(byteBuffer)
                    if (read <= 0) throw IllegalStateException("Could not read ${prepared.name}")
                    val isLast = offset + read >= size
                    relay.sendRawPayload(
                        RelayFileChunk.encode(
                            transferId = transferUuid,
                            fileId = fileUuid,
                            offset = offset,
                            isLastChunk = isLast,
                            source = buffer,
                            length = read
                        )
                    )
                    offset += read
                    onProgress(offset)
                    chunksSincePing += 1
                    if (!isLast && chunksSincePing >= RELAY_WINDOW_CHUNKS) {
                        chunksSincePing = 0
                        val nonce = "rw-${relayWindowNonceCounter.incrementAndGet()}"
                        val deferred = CompletableDeferred<Unit>()
                        pendingRelayPongs[nonce] = deferred
                        try {
                            relay.send(ControlEnvelope.create(PingPayload(nonce)))
                        } catch (error: Exception) {
                            pendingRelayPongs.remove(nonce, deferred)
                            throw error
                        }
                        inFlightWindows.addLast(nonce to deferred)
                        while (inFlightWindows.size >= RELAY_MAX_IN_FLIGHT_WINDOWS) {
                            if (isCancelled(transferId)) throw FileTransferException.Cancelled()
                            awaitRelayPong(inFlightWindows)
                        }
                    }
                    if (isLast) break
                }
            }
            while (inFlightWindows.isNotEmpty()) {
                if (isCancelled(transferId)) throw FileTransferException.Cancelled()
                awaitRelayPong(inFlightWindows)
            }
            relay.flushQueue(RELAY_FILE_COMPLETE_TIMEOUT_MILLIS)
        } finally {
            while (inFlightWindows.isNotEmpty()) {
                val (nonce, deferred) = inFlightWindows.removeFirst()
                pendingRelayPongs.remove(nonce, deferred)
                deferred.cancel()
            }
        }
    }

    private suspend fun awaitRelayPong(
        inFlightWindows: ArrayDeque<Pair<String, CompletableDeferred<Unit>>>
    ) {
        val (nonce, deferred) = inFlightWindows.removeFirst()
        try {
            withTimeoutOrNull(RELAY_PONG_TIMEOUT_MILLIS) {
                deferred.await()
            } ?: throw IllegalStateException("Relay peer stopped acknowledging chunks")
        } finally {
            pendingRelayPongs.remove(nonce, deferred)
        }
    }

    companion object {
        private const val RELAY_FILE_COMPLETE_TIMEOUT_MILLIS = 120_000L
        // 768 KiB default send chunks: 4 chunks = 3 MiB per window, 3 windows = 9 MiB in flight.
        private const val RELAY_WINDOW_CHUNKS = 4
        private const val RELAY_MAX_IN_FLIGHT_WINDOWS = 3
        private const val RELAY_PONG_TIMEOUT_MILLIS = 45_000L
    }
}
