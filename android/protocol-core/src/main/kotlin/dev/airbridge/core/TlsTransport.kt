package dev.airbridge.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

// MARK: - Configuration

object Alpn {
    const val AIRBRIDGE_V1 = "airbridge/1"
}

sealed class PeerVerification {
    /**
     * Pairing mode. A non-null fingerprint pins the peer's certificate (scanner side).
     * `null` accepts any presented certificate and lets the pairing payload verify the
     * claimed fingerprint against the presented one (QR host side).
     */
    data class Pairing(val expectedFingerprint: String?) : PeerVerification()

    /** Trusted mode: the peer certificate must be pinned in the TrustStore. */
    data class Trusted(val trustStore: TrustStore) : PeerVerification()
}

// MARK: - Errors

sealed class TlsTransportException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {
    class ListenerFailed(message: String, cause: Throwable? = null) :
        TlsTransportException("listener failed: $message", cause)

    class ConnectionFailed(message: String, cause: Throwable? = null) :
        TlsTransportException("connection failed: $message", cause)

    class Timeout : TlsTransportException("operation timed out")
    class IdentityUnavailable : TlsTransportException("TLS identity unavailable")
    class AlpnNotNegotiated : TlsTransportException("ALPN airbridge/1 was not negotiated")
    class CertificateRejected(val fingerprint: String) :
        TlsTransportException("certificate rejected: $fingerprint")

    class MissingPeerCertificate : TlsTransportException("peer did not present a certificate")
    data class InvalidChannel(val value: Int) :
        TlsTransportException("invalid channel discriminator $value")

    class Closed : TlsTransportException("connection closed")
    class SendFailed(message: String, cause: Throwable? = null) :
        TlsTransportException("send failed: $message", cause)

    data class Frame(val error: FrameCodecException) :
        TlsTransportException("frame error: ${error.message}")
}

// MARK: - Trust manager

/**
 * Pins the peer's leaf certificate by the exact SHA-256 of its DER encoding.
 * Pairing mode trusts only the fingerprint carried by the QR code; trusted mode
 * requires a TrustStore entry for the presented certificate.
 */
internal class PinningTrustManager(private val verification: PeerVerification) :
    X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        check(chain)

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        check(chain)

    private fun check(chain: Array<out X509Certificate>?) {
        val leaf = chain?.firstOrNull()
            ?: throw CertificateException("peer did not present a certificate")
        val fingerprint = Sha256.hex(leaf.encoded)
        when (val mode = verification) {
            is PeerVerification.Pairing -> {
                val expected = mode.expectedFingerprint
                if (expected != null && !SecureCompare.equals(expected, fingerprint)) {
                    throw CertificateException("certificate rejected: $fingerprint")
                }
            }

            is PeerVerification.Trusted -> {
                if (!mode.trustStore.isTrusted(certificateSha256 = fingerprint)) {
                    throw CertificateException("certificate rejected: $fingerprint")
                }
            }
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

// MARK: - SSL plumbing

private val KEY_PASSWORD = CharArray(0)

internal fun sslContext(
    identity: DeviceIdentity,
    verification: PeerVerification
): SSLContext {
    val store = KeyStore.getInstance("PKCS12")
    store.load(null, null)
    store.setKeyEntry(
        DeviceIdentity.KEY_ALIAS,
        identity.privateKey,
        KEY_PASSWORD,
        arrayOf(identity.certificate)
    )
    val keyManagerFactory = KeyManagerFactory.getInstance(
        KeyManagerFactory.getDefaultAlgorithm()
    )
    keyManagerFactory.init(store, KEY_PASSWORD)
    val keyManagers: Array<KeyManager> = keyManagerFactory.keyManagers
    val trustManagers: Array<TrustManager> = arrayOf(PinningTrustManager(verification))

    return SSLContext.getInstance("TLS").apply {
        init(keyManagers, trustManagers, SecureRandom())
    }
}

private fun sslParameters(): SSLParameters = SSLParameters().apply {
    applicationProtocols = arrayOf(Alpn.AIRBRIDGE_V1)
    protocols = arrayOf("TLSv1.2", "TLSv1.3")
}

// MARK: - Connection

/** One TLS connection carrying exactly one channel. */
class TlsConnection internal constructor(
    private val socket: SSLSocket,
    /** Fingerprint of the peer's leaf certificate. */
    val peerCertificateFingerprint: String
) : Closeable {
    private val input: InputStream = BufferedInputStream(socket.inputStream)
    private val output: OutputStream = BufferedOutputStream(socket.outputStream)
    private val sendLock = Any()
    private val frameLock = Any()
    private val frameDecoder = FrameDecoder()

    val negotiatedProtocol: String? get() = socket.applicationProtocol

    // MARK: Channel discriminator

    /** Initiator side: sends the one-byte channel discriminator. */
    fun sendChannel(channel: ChannelDiscriminator) {
        send(byteArrayOf(channel.value))
    }

    /** Responder side: reads and validates the one-byte channel discriminator. */
    fun receiveChannel(timeoutMillis: Int = 5_000): ChannelDiscriminator {
        val byte = receiveExactly(1, timeoutMillis)[0]
        if (negotiatedProtocol != Alpn.AIRBRIDGE_V1) {
            throw TlsTransportException.AlpnNotNegotiated()
        }
        return ChannelDiscriminator.fromByte(byte)
            ?: throw TlsTransportException.InvalidChannel(byte.toInt() and 0xff)
    }

    // MARK: Raw I/O

    fun send(data: ByteArray) {
        synchronized(sendLock) {
            try {
                output.write(data)
                output.flush()
            } catch (error: IOException) {
                throw TlsTransportException.SendFailed(error.message ?: "write failed", error)
            }
        }
    }

    /** Reads at least one byte (or up to [maxLength]), throwing on EOF. */
    fun receive(maxLength: Int = 65_536, timeoutMillis: Int? = null): ByteArray {
        require(maxLength > 0) { "maxLength must be positive" }
        val buffer = ByteArray(maxLength)
        val read = withTimeout(timeoutMillis) {
            try {
                input.read(buffer)
            } catch (_: SocketTimeoutException) {
                throw TlsTransportException.Timeout()
            } catch (error: IOException) {
                throw TlsTransportException.ConnectionFailed(
                    error.message ?: "read failed",
                    error
                )
            }
        }
        if (read <= 0) throw TlsTransportException.Closed()
        return buffer.copyOf(read)
    }

    /** Reads exactly [count] bytes. [timeoutMillis] is an idle timeout applied to each read. */
    fun receiveExactly(count: Int, timeoutMillis: Int? = null): ByteArray {
        if (count <= 0) return ByteArray(0)
        val collected = ByteArrayOutputStream(count)
        while (collected.size() < count) {
            collected.write(receive(count - collected.size(), timeoutMillis))
        }
        return collected.toByteArray()
    }

    // MARK: Control framing

    fun sendControl(payload: ByteArray) {
        try {
            send(FrameCodec.encodeFrame(payload))
        } catch (error: FrameCodecException) {
            throw TlsTransportException.Frame(error)
        }
    }

    fun send(envelope: ControlEnvelope) {
        sendControl(envelope.canonicalJsonBytes())
    }

    fun receiveControlFrame(timeoutMillis: Int? = null): ByteArray {
        while (true) {
            nextBufferedFrame()?.let { return it }
            val chunk = receive(timeoutMillis = timeoutMillis)
            synchronized(frameLock) { frameDecoder.append(chunk) }
        }
    }

    /**
     * Receives the next envelope. Envelopes with an unknown `type` are skipped
     * (PROTOCOL §4); a known type with an invalid payload still throws.
     */
    fun receiveEnvelope(timeoutMillis: Int? = null): ControlEnvelope {
        while (true) {
            val frame = receiveControlFrame(timeoutMillis)
            ControlEnvelope.decodeIfKnown(frame)?.let { return it }
        }
    }

    override fun close() {
        try {
            socket.close()
        } catch (_: IOException) {
            // Already closed.
        }
    }

    // MARK: Helpers

    private fun nextBufferedFrame(): ByteArray? = synchronized(frameLock) {
        try {
            frameDecoder.nextFrame()
        } catch (error: FrameCodecException) {
            throw TlsTransportException.Frame(error)
        }
    }

    private fun <T> withTimeout(timeoutMillis: Int?, block: () -> T): T {
        val previous = socket.soTimeout
        if (timeoutMillis != null) socket.soTimeout = timeoutMillis
        try {
            return block()
        } finally {
            socket.soTimeout = previous
        }
    }

    internal companion object {
        private const val SOCKET_BUFFER_BYTES = 1024 * 1024

        internal fun configureSocket(socket: SSLSocket) {
            runCatching { socket.tcpNoDelay = true }
            runCatching { socket.sendBufferSize = SOCKET_BUFFER_BYTES }
            runCatching { socket.receiveBufferSize = SOCKET_BUFFER_BYTES }
        }

        fun establish(socket: SSLSocket, handshakeTimeoutMillis: Int): TlsConnection {
            configureSocket(socket)
            socket.soTimeout = handshakeTimeoutMillis
            try {
                socket.startHandshake()
            } catch (error: IOException) {
                try {
                    socket.close()
                } catch (_: IOException) {
                    // Ignore.
                }
                throw TlsTransportException.ConnectionFailed(
                    error.message ?: "TLS handshake failed",
                    error
                )
            }

            if (socket.applicationProtocol != Alpn.AIRBRIDGE_V1) {
                socket.close()
                throw TlsTransportException.AlpnNotNegotiated()
            }
            val peer = socket.session.peerCertificates.firstOrNull() as? X509Certificate
            if (peer == null) {
                socket.close()
                throw TlsTransportException.MissingPeerCertificate()
            }
            socket.soTimeout = 0
            return TlsConnection(socket, Sha256.hex(peer.encoded))
        }
    }
}

// MARK: - Listener

/** TLS server: one listener, mutual authentication, certificate pinning. */
class TlsServer(
    identity: DeviceIdentity,
    verification: PeerVerification,
    bindHost: String = "127.0.0.1",
    port: Int = 0,
    backlog: Int = 32
) : Closeable {
    private val serverSocket: SSLServerSocket

    init {
        val factory = sslContext(identity, verification).serverSocketFactory
            as SSLServerSocketFactory
        serverSocket = factory.createServerSocket(
            port,
            backlog,
            InetAddress.getByName(bindHost)
        ) as SSLServerSocket
        serverSocket.sslParameters = sslParameters().apply { needClientAuth = true }
    }

    val port: Int get() = serverSocket.localPort

    fun accept(handshakeTimeoutMillis: Int = 10_000): TlsConnection {
        val socket = serverSocket.accept() as SSLSocket
        return TlsConnection.establish(socket, handshakeTimeoutMillis)
    }

    override fun close() {
        serverSocket.close()
    }
}

// MARK: - Client

object TlsClient {
    /** Opens a TLS connection and waits for the handshake to complete. */
    fun connect(
        host: String,
        port: Int,
        identity: DeviceIdentity,
        verification: PeerVerification,
        timeoutMillis: Int = 10_000
    ): TlsConnection {
        val context = sslContext(identity, verification)
        val socket = context.socketFactory.createSocket() as SSLSocket
        TlsConnection.configureSocket(socket)
        try {
            socket.connect(InetSocketAddress(host, port), timeoutMillis)
        } catch (error: IOException) {
            socket.close()
            throw TlsTransportException.ConnectionFailed(
                error.message ?: "could not connect to $host:$port",
                error
            )
        }
        socket.soTimeout = timeoutMillis
        socket.sslParameters = sslParameters()
        return TlsConnection.establish(socket, timeoutMillis)
    }
}
