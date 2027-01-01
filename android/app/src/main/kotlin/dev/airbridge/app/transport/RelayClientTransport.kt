package dev.airbridge.app.transport

import dev.airbridge.core.ControlEnvelope
import dev.airbridge.core.DeviceIdentity
import dev.airbridge.core.LanEndpointHint
import dev.airbridge.core.RelayException
import dev.airbridge.core.RelayFileChunk
import dev.airbridge.core.RelayFrame
import dev.airbridge.core.RelayFrameType
import dev.airbridge.core.RelayRole
import dev.airbridge.core.RelayRoom
import dev.airbridge.core.TrustStore
import dev.airbridge.core.TrustedPeer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.net.URI
import java.util.concurrent.TimeUnit

class RelayTransportException(message: String) : Exception(message)

/**
 * Blind relay WebSocket client (PROTOCOL §15 and §16.1), the Android counterpart of
 * the macOS `RelayClientTransport`.
 *
 * The relay only ever sees the opaque room ID and E2EE ciphertext. This transport
 * owns the WebSocket, runs the E2EE handshake, seals outgoing control envelopes and
 * reconnects with exponential backoff (2 s … 30 s) until stopped.
 */
class RelayClientTransport(
    private val identity: DeviceIdentity,
    private val trustStore: TrustStore,
    private val peer: TrustedPeer,
    private val baseURL: String,
    private val scope: CoroutineScope,
    private val onConnected: (TrustedPeer) -> Unit = {},
    private val onDisconnected: () -> Unit = {},
    private val onEnvelope: (ControlEnvelope, TrustedPeer) -> Unit = { _, _ -> },
    private val onBinaryPayload: (ByteArray, TrustedPeer) -> Unit = { _, _ -> },
    private val onStatus: (String) -> Unit = {}
) : ContinuityTransport {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    /** Guards [socket], [handshake], [session] and [connectedPeer]. */
    private val stateLock = Any()

    /** Serializes sealing + writing so AEAD counters never reorder. */
    private val sendMutex = Mutex()

    private var runJob: Job? = null
    @Volatile
    private var stopped = true

    private var socket: WebSocket? = null
    private var room: RelayRoom? = null
    private var handshake: E2EEHandshakeDriver? = null
    private var session: dev.airbridge.core.E2EESession? = null
    private var connectedPeer: TrustedPeer? = null
    private var established = false
    private var closedSignal: CompletableDeferred<Unit>? = null

    override val isConnected: Boolean
        get() = synchronized(stateLock) { session != null }

    override val activePeer: TrustedPeer?
        get() = synchronized(stateLock) { connectedPeer }

    // MARK: Lifecycle

    override fun start() {
        synchronized(stateLock) {
            if (runJob != null) return
            stopped = false
            runJob = scope.launch { runLoop() }
        }
    }

    override fun stop() {
        val job: Job?
        val signal: CompletableDeferred<Unit>?
        synchronized(stateLock) {
            stopped = true
            job = runJob
            runJob = null
            signal = closedSignal
            closedSignal = null
        }
        job?.cancel()
        closeSocket()
        val notify = synchronized(stateLock) { finishConnectionLocked() }
        signal?.complete(Unit)
        if (notify) onDisconnected()
    }

    private suspend fun runLoop() {
        var backoff = INITIAL_BACKOFF_MILLIS
        while (!stopped && currentCoroutineContext().isActive) {
            val wasEstablished = try {
                runOnce()
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                onStatus("Relay connection failed: ${error.message ?: error.javaClass.simpleName}")
                false
            }
            closeSocket()
            val notify = synchronized(stateLock) { finishConnectionLocked() }
            if (notify) onDisconnected()
            synchronized(stateLock) { handshake = null }

            if (stopped || !currentCoroutineContext().isActive) break
            delay(backoff)
            if (stopped || !currentCoroutineContext().isActive) break
            backoff = if (wasEstablished) {
                INITIAL_BACKOFF_MILLIS
            } else {
                minOf(backoff * 2, MAXIMUM_BACKOFF_MILLIS)
            }
        }
    }

    /** One WebSocket lifetime. Returns true when the E2EE session was established. */
    private suspend fun runOnce(): Boolean {
        val targetRoom = RelayRoom.create(
            localDeviceId = identity.deviceId.toString(),
            localFingerprint = identity.fingerprint,
            peerDeviceId = peer.deviceId,
            peerFingerprint = peer.certificateSha256
        )
        val url = websocketUrl(baseURL, targetRoom)
        val closed = CompletableDeferred<Unit>()

        synchronized(stateLock) {
            room = targetRoom
            handshake = E2EEHandshakeDriver(targetRoom.role)
            session = null
            connectedPeer = null
            established = false
            closedSignal = closed
        }
        onStatus("Connecting to the blind relay…")

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                // onOpen always precedes onMessage, so the socket is visible to senders
                // even if `runOnce` has not assigned it yet.
                // A socket that finishes opening after stop() is already closing; don't adopt it.
                val stoppedNow = synchronized(stateLock) {
                    if (!stopped && socket == null) socket = webSocket
                    stopped
                }
                if (!stoppedNow) onStatus("Relay connected; waiting for the peer")
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleBinary(bytes.toByteArray())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                // PROTOCOL §16.1: only binary frames are used.
                webSocket.close(CLOSE_UNSUPPORTED, "binary frames only")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(CLOSE_NORMAL, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                // After stop() the service has already logged why; the close echo is noise.
                if (!isStopped()) onStatus("Relay closed ($code): $reason")
                closed.complete(Unit)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!isStopped()) onStatus("Relay error: ${t.message ?: t.javaClass.simpleName}")
                closed.complete(Unit)
            }
        }

        val request = Request.Builder().url(url).build()
        val webSocket = client.newWebSocket(request, listener)
        val shouldClose = synchronized(stateLock) {
            if (stopped) true else {
                socket = webSocket
                false
            }
        }
        if (shouldClose) {
            webSocket.cancel()
            return false
        }
        closed.await()
        return synchronized(stateLock) { established }
    }

    private fun isStopped(): Boolean = synchronized(stateLock) { stopped }

    private fun closeSocket() {
        val current = synchronized(stateLock) {
            socket.also { socket = null }
        }
        current?.close(CLOSE_NORMAL, null)
    }

    // MARK: Incoming frames

    private fun handleBinary(bytes: ByteArray) {
        val frame = try {
            RelayFrame.decode(bytes)
        } catch (error: Exception) {
            onStatus("Malformed relay frame: ${error.message}")
            closeSocket()
            return
        }
        when (frame) {
            RelayFrame.PeerReady -> handlePeerReady()
            RelayFrame.PeerLeft -> handlePeerLeft()
            is RelayFrame.DataPayload -> handleData(frame.payload)
        }
    }

    private fun handlePeerReady() {
        var notifyDisconnected = false
        var hello: ByteArray? = null
        synchronized(stateLock) {
            if (session != null) {
                notifyDisconnected = finishConnectionLocked()
            }
            val driver = E2EEHandshakeDriver(room?.role ?: RelayRole.INITIATOR)
            handshake = driver
            // Only the initiator opens the handshake; the responder waits for `hello`.
            if (driver.role == RelayRole.INITIATOR) {
                hello = try {
                    driver.makeInitiatorHello(identity)
                } catch (error: Exception) {
                    onStatus("Could not start the handshake: ${error.message}")
                    null
                }
            }
        }
        if (notifyDisconnected) onDisconnected()
        hello?.let { sendFrame(RelayFrame.DataPayload(it)) }
    }

    private fun handlePeerLeft() {
        val notify = synchronized(stateLock) {
            handshake = E2EEHandshakeDriver(room?.role ?: RelayRole.INITIATOR)
            finishConnectionLocked()
        }
        if (notify) onDisconnected()
        onStatus("The peer left the relay")
    }

    private fun handleData(payload: ByteArray) {
        var envelope: ControlEnvelope? = null
        var envelopePeer: TrustedPeer? = null
        var binaryPayload: ByteArray? = null
        var binaryPeer: TrustedPeer? = null
        var reply: ByteArray? = null
        var connectedNow: TrustedPeer? = null
        var failed = false

        synchronized(stateLock) {
            val currentSession = session
            val currentPeer = connectedPeer
            if (currentSession != null && currentPeer != null) {
                try {
                    val plaintext = currentSession.open(payload)
                    if (plaintext.isNotEmpty() &&
                        (plaintext[0] == RelayFileChunk.MAGIC || plaintext[0] == LanEndpointHint.MAGIC)
                    ) {
                        binaryPayload = plaintext
                        binaryPeer = currentPeer
                    } else {
                        envelope = ControlEnvelope.decodeIfKnown(plaintext)
                        envelopePeer = currentPeer
                    }
                } catch (error: Exception) {
                    onStatus("Encrypted record rejected: ${error.message}")
                    failed = true
                }
            } else {
                val driver = handshake
                if (driver == null) {
                    failed = true
                } else {
                    try {
                        val outcome = driver.receive(payload, identity, trustStore)
                        handshake = null
                        reply = outcome.reply
                        session = outcome.session
                        connectedPeer = outcome.peer
                        established = true
                        connectedNow = outcome.peer
                    } catch (error: Exception) {
                        onStatus("Handshake failed: ${error.message}")
                        handshake = null
                        failed = true
                    }
                }
            }
        }

        if (failed) {
            closeSocket()
            return
        }
        reply?.let { sendFrame(RelayFrame.DataPayload(it)) }
        connectedNow?.let {
            onStatus("E2EE session established")
            onConnected(it)
        }
        envelope?.let { message ->
            envelopePeer?.let { peerOfMessage -> onEnvelope(message, peerOfMessage) }
        }
        binaryPayload?.let { data ->
            binaryPeer?.let { peerOfMessage -> onBinaryPayload(data, peerOfMessage) }
        }
    }

    // MARK: Sending

    override suspend fun send(envelope: ControlEnvelope) {
        sendRawPayload(envelope.canonicalJsonBytes())
    }

    /**
     * Seals an arbitrary plaintext (for example a [RelayFileChunk]) into one relay
     * `DATA` record. It shares the [sendMutex] with [send] so AEAD counters never reorder.
     */
    suspend fun sendRawPayload(data: ByteArray) {
        sendMutex.withLock {
            var backoffMillis = SEND_BACKPRESSURE_INITIAL_MILLIS
            var lastQueueSize = Long.MAX_VALUE
            while (true) {
                if (!currentCoroutineContext().isActive) {
                    throw CancellationException()
                }
                val (liveSocket, liveSession) = synchronized(stateLock) { socket to session }
                if (stopped || liveSocket == null || liveSession == null) {
                    throw RelayTransportException("not connected")
                }
                val queueSize = liveSocket.queueSize()
                if (queueSize < MAX_BUFFERED_BYTES) break
                if (queueSize < lastQueueSize) {
                    backoffMillis = SEND_BACKPRESSURE_INITIAL_MILLIS
                }
                lastQueueSize = queueSize
                delay(backoffMillis)
                backoffMillis = minOf(backoffMillis * 2, SEND_BACKPRESSURE_MAX_MILLIS)
            }
            val (current, frame) = synchronized(stateLock) {
                val currentSession = session ?: throw RelayTransportException("not connected")
                val liveSocket = socket ?: throw RelayTransportException("not connected")
                if (stopped) throw RelayTransportException("not connected")
                val sealed = currentSession.seal(data)
                if (sealed.isEmpty() || sealed.size > RelayFrame.MAX_DATA_BYTES) {
                    throw RelayException("invalid DATA payload length ${sealed.size}")
                }
                val encoded = Buffer()
                    .writeByte(RelayFrameType.DATA.value.toInt())
                    .write(sealed)
                    .readByteString()
                liveSocket to encoded
            }
            if (!current.send(frame)) {
                throw RelayTransportException("relay write failed")
            }
        }
    }

    suspend fun flushQueue(timeoutMillis: Long = 120_000L) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        var backoffMillis = SEND_BACKPRESSURE_INITIAL_MILLIS
        var lastQueueSize = Long.MAX_VALUE
        while (true) {
            currentCoroutineContext().ensureActive()
            val liveSocket = synchronized(stateLock) {
                if (stopped || session == null) null else socket
            } ?: throw RelayTransportException("not connected")
            val queueSize = liveSocket.queueSize()
            if (queueSize == 0L) return
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0L) {
                throw RelayTransportException("relay flush timed out")
            }
            if (queueSize < lastQueueSize) {
                backoffMillis = SEND_BACKPRESSURE_INITIAL_MILLIS
            }
            lastQueueSize = queueSize
            val remainingMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
            delay(minOf(backoffMillis, remainingMillis))
            backoffMillis = minOf(backoffMillis * 2, SEND_BACKPRESSURE_MAX_MILLIS)
        }
    }

    private fun sendFrame(frame: RelayFrame) {
        val current = synchronized(stateLock) { socket } ?: return
        try {
            current.send(frame.encode().toByteString())
        } catch (_: Exception) {
            closeSocket()
        }
    }

    /**
     * Clears the session and peer. Returns true when a connected peer was dropped,
     * so the caller can notify outside the lock.
     */
    private fun finishConnectionLocked(): Boolean {
        val wasConnected = connectedPeer != null
        session = null
        connectedPeer = null
        established = false
        return wasConnected
    }

    companion object {
        const val INITIAL_BACKOFF_MILLIS = 2_000L
        const val MAXIMUM_BACKOFF_MILLIS = 30_000L
        const val MAX_BUFFERED_BYTES = 6L * 1024 * 1024
        private const val SEND_BACKPRESSURE_INITIAL_MILLIS = 5L
        private const val SEND_BACKPRESSURE_MAX_MILLIS = 40L
        private const val CLOSE_NORMAL = 1000
        private const val CLOSE_UNSUPPORTED = 1003

        /**
         * Builds `<baseURL>/v1/relay?room=<64-hex>&role=<initiator|responder>` from a
         * `ws://`, `wss://`, `http://` or `https://` base URL (PROTOCOL §16.1).
         */
        fun websocketUrl(baseURL: String, room: RelayRoom): String {
            val trimmed = baseURL.trim()
            val uri = try {
                URI(trimmed)
            } catch (_: Exception) {
                throw RelayTransportException("invalid relay URL")
            }
            val scheme = uri.scheme?.lowercase()
                ?: throw RelayTransportException("invalid relay URL")
            val normalized = when (scheme) {
                "ws", "http" -> "http"
                "wss", "https" -> "https"
                else -> throw RelayTransportException("invalid relay URL scheme $scheme")
            }
            val host = uri.host?.takeIf { it.isNotEmpty() }
                ?: throw RelayTransportException("invalid relay URL host")
            if (uri.query != null || uri.fragment != null) {
                throw RelayTransportException("relay URL must not carry a query or fragment")
            }
            val path = (uri.rawPath ?: "").trimEnd('/') + "/v1/relay"
            return URI(
                normalized,
                null,
                host,
                uri.port,
                path,
                "room=${room.roomId}&role=${room.role.wire}",
                null
            ).toString()
        }

        /** True when [baseURL] is a usable `ws(s)://` or `http(s)://` relay address. */
        fun isValidBaseUrl(baseURL: String): Boolean = try {
            val uri = URI(baseURL.trim())
            uri.scheme?.lowercase() in setOf("ws", "wss", "http", "https") &&
                !uri.host.isNullOrEmpty() &&
                uri.query == null &&
                uri.fragment == null
        } catch (_: Exception) {
            false
        }
    }
}
