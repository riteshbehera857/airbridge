package dev.airbridge.app.transport

import dev.airbridge.core.DeviceIdentity
import dev.airbridge.core.E2EEException
import dev.airbridge.core.E2EEHandshake
import dev.airbridge.core.E2EESession
import dev.airbridge.core.RelayRole
import dev.airbridge.core.TrustStore
import dev.airbridge.core.TrustedPeer
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec

/**
 * Drives one E2EE handshake (PROTOCOL §15.2) on top of an arbitrary transport,
 * mirroring the macOS `E2EEHandshakeState`: fresh ephemeral P-256 key and a fresh
 * 32-byte nonce per handshake, pinned-certificate and signature verification, and
 * a symmetric [E2EESession] on success.
 */
internal class E2EEHandshakeDriver(val role: RelayRole) {
    /** The handshake completed; [reply] must be sent back before any record. */
    class Established(
        val reply: ByteArray?,
        val session: E2EESession,
        val peer: TrustedPeer
    )

    private val ephemeralKey: KeyPair = generateEphemeralKey()
    private val nonce: ByteArray = randomNonce()
    private var localHello: E2EEHandshake? = null

    /** Initiator: builds and remembers the signed `hello` message. */
    fun makeInitiatorHello(identity: DeviceIdentity): ByteArray {
        if (role != RelayRole.INITIATOR) throw E2EEException.UnexpectedMessageType
        val hello = E2EEHandshake.makeInitiatorHello(identity, ephemeralKey, nonce)
        localHello = hello
        return hello.encode()
    }

    /** Processes one plaintext handshake message from the peer. */
    fun receive(
        payload: ByteArray,
        identity: DeviceIdentity,
        trustStore: TrustStore
    ): Established {
        val message = E2EEHandshake.decode(payload)
        val localId = identity.deviceId.toString()

        return when {
            role == RelayRole.RESPONDER &&
                message.messageType == E2EEHandshake.MessageType.HELLO -> {
                val peerEphemeral = message.verifyInitiatorHello(trustStore)
                val reply = E2EEHandshake.makeResponderHelloAck(
                    identity, ephemeralKey, nonce, message
                )
                val peer = trustStore.peer(message.deviceId)
                    ?: throw E2EEException.UntrustedCertificate
                val session = E2EESession.fromEphemeralKeys(
                    role = RelayRole.RESPONDER,
                    localDeviceId = localId,
                    peerDeviceId = message.deviceId,
                    initiatorDeviceId = message.deviceId,
                    responderDeviceId = localId,
                    localEphemeralKey = ephemeralKey.private,
                    peerEphemeralPublicKey = peerEphemeral,
                    initiatorNonce = message.nonce,
                    responderNonce = nonce
                )
                Established(reply.encode(), session, peer)
            }

            role == RelayRole.INITIATOR &&
                message.messageType == E2EEHandshake.MessageType.HELLO_ACK -> {
                val hello = localHello ?: throw E2EEException.UnexpectedMessageType
                val peerEphemeral = message.verifyResponderHelloAck(hello, trustStore)
                val peer = trustStore.peer(message.deviceId)
                    ?: throw E2EEException.UntrustedCertificate
                val session = E2EESession.fromEphemeralKeys(
                    role = RelayRole.INITIATOR,
                    localDeviceId = localId,
                    peerDeviceId = message.deviceId,
                    initiatorDeviceId = localId,
                    responderDeviceId = message.deviceId,
                    localEphemeralKey = ephemeralKey.private,
                    peerEphemeralPublicKey = peerEphemeral,
                    initiatorNonce = nonce,
                    responderNonce = message.nonce
                )
                Established(null, session, peer)
            }

            else -> throw E2EEException.UnexpectedMessageType
        }
    }

    companion object {
        /** Handshake messages are JSON objects; encrypted records start with `0x01`. */
        fun isHandshakeMessage(payload: ByteArray): Boolean =
            payload.firstOrNull() == '{'.code.toByte()

        private fun generateEphemeralKey(): KeyPair =
            KeyPairGenerator.getInstance("EC").run {
                initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
                generateKeyPair()
            }

        private fun randomNonce(): ByteArray =
            ByteArray(E2EEHandshake.NONCE_LENGTH).also { SecureRandom().nextBytes(it) }
    }
}
