package dev.airbridge.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// MARK: - Roles and rooms

/** Deterministic relay role (PROTOCOL §15.1). */
enum class RelayRole(val wire: String) {
    INITIATOR("initiator"),
    RESPONDER("responder");

    val peer: RelayRole get() = if (this == INITIATOR) RESPONDER else INITIATOR
}

class RelayException(message: String) : Exception(message)

/** A blinded relay room derived from the two pinned certificate fingerprints (PROTOCOL §15.1). */
data class RelayRoom(
    val roomId: String,
    val role: RelayRole,
    val localDeviceId: String,
    val peerDeviceId: String,
    val localFingerprint: String,
    val peerFingerprint: String
) {
    /** `/v1/relay?room=<roomId>&role=<role>` (PROTOCOL §16.1). */
    val websocketPath: String get() = "/v1/relay?room=$roomId&role=${role.wire}"

    companion object {
        const val ROOM_ID_PREFIX = "airbridge-room-v1:"

        /** `SHA256_hex("airbridge-room-v1:" + min(fpA, fpB) + ":" + max(fpA, fpB))`. */
        fun roomId(fingerprintA: String, fingerprintB: String): String {
            requireFingerprint(fingerprintA)
            requireFingerprint(fingerprintB)
            val low = minOf(fingerprintA, fingerprintB)
            val high = maxOf(fingerprintA, fingerprintB)
            return Sha256.hex("$ROOM_ID_PREFIX$low:$high")
        }

        /** Deterministic role for a pair of canonical lowercase UUID strings. */
        fun role(localDeviceId: String, peerDeviceId: String): RelayRole {
            val local = localDeviceId.lowercase()
            val peer = peerDeviceId.lowercase()
            require(local != peer) { "identical device ids" }
            return if (local < peer) RelayRole.INITIATOR else RelayRole.RESPONDER
        }

        fun create(
            localDeviceId: String,
            localFingerprint: String,
            peerDeviceId: String,
            peerFingerprint: String
        ): RelayRoom = RelayRoom(
            roomId = roomId(localFingerprint, peerFingerprint),
            role = role(localDeviceId, peerDeviceId),
            localDeviceId = localDeviceId,
            peerDeviceId = peerDeviceId,
            localFingerprint = localFingerprint,
            peerFingerprint = peerFingerprint
        )

        private fun requireFingerprint(value: String) {
            if (!Hex.isValid(value, 64)) throw RelayException("invalid fingerprint $value")
        }
    }
}

// MARK: - Relay frames

/** Binary relay WebSocket frame types (PROTOCOL §16.1). */
enum class RelayFrameType(val value: Byte) {
    PEER_READY(0x01),
    DATA(0x02),
    PEER_LEFT(0x03);

    companion object {
        fun fromByte(value: Byte): RelayFrameType? = entries.firstOrNull { it.value == value }
    }
}

sealed class RelayFrame {
    data object PeerReady : RelayFrame()
    data object PeerLeft : RelayFrame()

    class DataPayload(val payload: ByteArray) : RelayFrame() {
        override fun equals(other: Any?): Boolean =
            other is DataPayload && payload.contentEquals(other.payload)

        override fun hashCode(): Int = payload.contentHashCode()
    }

    fun encode(): ByteArray = when (this) {
        PeerReady -> byteArrayOf(RelayFrameType.PEER_READY.value)
        PeerLeft -> byteArrayOf(RelayFrameType.PEER_LEFT.value)
        is DataPayload -> {
            if (payload.isEmpty() || payload.size > MAX_DATA_BYTES) {
                throw RelayException("invalid DATA payload length ${payload.size}")
            }
            byteArrayOf(RelayFrameType.DATA.value) + payload
        }
    }

    companion object {
        const val MAX_DATA_BYTES = 1_100_000

        fun decode(frame: ByteArray): RelayFrame {
            if (frame.isEmpty()) throw RelayException("empty frame")
            val type = RelayFrameType.fromByte(frame[0])
                ?: throw RelayException("unknown frame type 0x${frame[0].toUByte().toString(16)}")
            return when (type) {
                RelayFrameType.PEER_READY -> {
                    if (frame.size != 1) throw RelayException("malformed PEER_READY")
                    PeerReady
                }

                RelayFrameType.PEER_LEFT -> {
                    if (frame.size != 1) throw RelayException("malformed PEER_LEFT")
                    PeerLeft
                }

                RelayFrameType.DATA -> {
                    val payload = frame.copyOfRange(1, frame.size)
                    if (payload.isEmpty() || payload.size > MAX_DATA_BYTES) {
                        throw RelayException("invalid DATA payload length ${payload.size}")
                    }
                    DataPayload(payload)
                }
            }
        }
    }
}

// MARK: - Errors

sealed class E2EEException(message: String) : Exception(message) {
    class MalformedHandshake(val field: String) :
        E2EEException("malformed handshake: $field")

    data object UnexpectedMessageType : E2EEException("unexpected handshake message type")
    data object UntrustedCertificate : E2EEException("certificate is not pinned for this device")
    data object InvalidCertificate : E2EEException("invalid certificate")
    data object InvalidSignature : E2EEException("invalid handshake signature")
    data object InvalidEphemeralKey : E2EEException("invalid ephemeral public key")
    data object InvalidKeyMaterial : E2EEException("invalid key material")
    data object MalformedRecord : E2EEException("malformed encrypted record")
    data object CounterReplay : E2EEException("record counter is zero or replayed")
    data object CounterOverflow : E2EEException("record counter exhausted")
    data object AuthenticationFailed : E2EEException("record authentication failed")
}

// MARK: - P-256 helpers

/** P-256 (secp256r1) key agreement and uncompressed point encoding. */
internal object EcP256 {
    private const val CURVE = "secp256r1"
    private val random = SecureRandom()

    val parameters: ECParameterSpec by lazy {
        val algorithmParameters = java.security.AlgorithmParameters.getInstance("EC")
        algorithmParameters.init(ECGenParameterSpec(CURVE))
        algorithmParameters.getParameterSpec(ECParameterSpec::class.java)
    }

    fun generateKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec(CURVE), random)
        return generator.generateKeyPair()
    }

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also(random::nextBytes)

    fun encodeUncompressed(publicKey: PublicKey): ByteArray {
        val point = (publicKey as ECPublicKey).w
        return byteArrayOf(0x04) + fixed32(point.affineX) + fixed32(point.affineY)
    }

    fun decodeUncompressed(bytes: ByteArray): ECPublicKey {
        if (bytes.size != 65 || bytes[0] != 0x04.toByte()) {
            throw E2EEException.InvalidEphemeralKey
        }
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        val point = ECPoint(x, y)
        if (!isOnCurve(point, parameters)) throw E2EEException.InvalidEphemeralKey
        return try {
            KeyFactory.getInstance("EC")
                .generatePublic(ECPublicKeySpec(point, parameters)) as ECPublicKey
        } catch (_: Exception) {
            throw E2EEException.InvalidEphemeralKey
        }
    }

    fun sharedSecret(privateKey: PrivateKey, peerPublicKey: PublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(peerPublicKey, true)
        return agreement.generateSecret()
    }

    private fun fixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size == 33 && raw[0] == 0.toByte() -> raw.copyOfRange(1, 33)
            raw.size < 32 -> ByteArray(32 - raw.size) + raw
            else -> throw IllegalArgumentException("coordinate does not fit in 32 bytes")
        }
    }

    private fun isOnCurve(point: ECPoint, parameters: ECParameterSpec): Boolean {
        if (point == ECPoint.POINT_INFINITY) return false
        val field = parameters.curve.field as? java.security.spec.ECFieldFp ?: return false
        val p = field.p
        val x = point.affineX
        val y = point.affineY
        if (x.signum() < 0 || y.signum() < 0 || x >= p || y >= p) return false
        val left = y.modPow(BigInteger.valueOf(2), p)
        val right = (x.modPow(BigInteger.valueOf(3), p) + parameters.curve.a.multiply(x) + parameters.curve.b)
            .mod(p)
        return left == right
    }
}

// MARK: - Handshake

/**
 * One plaintext handshake message carried inside a relay DATA frame or BLE chunk
 * (PROTOCOL §15.2).
 */
class E2EEHandshake(
    val messageType: MessageType,
    val deviceId: String,
    val ephemeralPublicKey: ByteArray,
    val nonce: ByteArray,
    val certificateDer: ByteArray,
    val signature: ByteArray
) {
    enum class MessageType(val wire: String) {
        HELLO("hello"),
        HELLO_ACK("hello_ack")
    }

    init {
        if (ephemeralPublicKey.size != UNCOMPRESSED_PUBLIC_KEY_LENGTH ||
            ephemeralPublicKey[0] != 0x04.toByte()
        ) {
            throw E2EEException.InvalidEphemeralKey
        }
        if (nonce.size != NONCE_LENGTH) throw E2EEException.MalformedHandshake("nonce")
        if (certificateDer.isEmpty()) throw E2EEException.MalformedHandshake("certDer")
        if (signature.isEmpty()) throw E2EEException.MalformedHandshake("sig")
    }

    // MARK: Encoding

    fun encode(): ByteArray = buildJsonObject {
        put("t", messageType.wire)
        put("deviceId", deviceId)
        put("ephemeralPub", Base64.getEncoder().encodeToString(ephemeralPublicKey))
        put("nonce", Base64.getEncoder().encodeToString(nonce))
        put("certDer", Base64.getEncoder().encodeToString(certificateDer))
        put("sig", Base64.getEncoder().encodeToString(signature))
    }.toString().toByteArray(Charsets.UTF_8)

    // MARK: Signed bytes

    fun initiatorSignedBytes(): ByteArray = initiatorSignedBytes(
        deviceId,
        ephemeralPublicKey,
        nonce
    )

    fun responderSignedBytes(
        initiatorEphemeralPublicKey: ByteArray,
        initiatorNonce: ByteArray
    ): ByteArray = responderSignedBytes(
        deviceId,
        ephemeralPublicKey,
        initiatorEphemeralPublicKey,
        initiatorNonce,
        nonce
    )

    // MARK: Verification

    fun verifyInitiatorHello(trustStore: TrustStore): ECPublicKey {
        if (messageType != MessageType.HELLO) throw E2EEException.UnexpectedMessageType
        verifyPinnedCertificate(trustStore)
        verifySignature(initiatorSignedBytes())
        return EcP256.decodeUncompressed(ephemeralPublicKey)
    }

    fun verifyResponderHelloAck(hello: E2EEHandshake, trustStore: TrustStore): ECPublicKey {
        if (messageType != MessageType.HELLO_ACK || hello.messageType != MessageType.HELLO) {
            throw E2EEException.UnexpectedMessageType
        }
        verifyPinnedCertificate(trustStore)
        verifySignature(
            responderSignedBytes(
                hello.ephemeralPublicKey,
                hello.nonce
            )
        )
        return EcP256.decodeUncompressed(ephemeralPublicKey)
    }

    private fun verifyPinnedCertificate(trustStore: TrustStore) {
        val peer = trustStore.peer(deviceId) ?: throw E2EEException.UntrustedCertificate
        if (peer.certificateSha256 != Sha256.hex(certificateDer)) {
            throw E2EEException.UntrustedCertificate
        }
    }

    private fun verifySignature(signedBytes: ByteArray) {
        val certificate = try {
            CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certificateDer)) as X509Certificate
        } catch (_: Exception) {
            throw E2EEException.InvalidCertificate
        }
        val valid = try {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(certificate.publicKey)
                update(signedBytes)
                verify(signature)
            }
        } catch (_: Exception) {
            false
        }
        if (!valid) throw E2EEException.InvalidSignature
    }

    companion object {
        const val NONCE_LENGTH = 32
        const val UNCOMPRESSED_PUBLIC_KEY_LENGTH = 65
        const val SIGNED_PREFIX_INIT = "airbridge-e2ee-v1|init|"
        const val SIGNED_PREFIX_RESP = "airbridge-e2ee-v1|resp|"

        private val FIELD_NAMES = setOf(
            "t", "deviceId", "ephemeralPub", "nonce", "certDer", "sig"
        )

        fun initiatorSignedBytes(
            deviceId: String,
            ephemeralPublicKey: ByteArray,
            nonce: ByteArray
        ): ByteArray =
            SIGNED_PREFIX_INIT.toByteArray(Charsets.UTF_8) +
                deviceId.toByteArray(Charsets.UTF_8) +
                ephemeralPublicKey +
                nonce

        fun responderSignedBytes(
            deviceId: String,
            ephemeralPublicKey: ByteArray,
            initiatorEphemeralPublicKey: ByteArray,
            initiatorNonce: ByteArray,
            nonce: ByteArray
        ): ByteArray =
            SIGNED_PREFIX_RESP.toByteArray(Charsets.UTF_8) +
                deviceId.toByteArray(Charsets.UTF_8) +
                ephemeralPublicKey +
                initiatorEphemeralPublicKey +
                initiatorNonce +
                nonce

        fun decode(data: ByteArray): E2EEHandshake {
            val objectValue = try {
                Json.parseToJsonElement(data.toString(Charsets.UTF_8)) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: throw E2EEException.MalformedHandshake("JSON")

            if (objectValue.keys != FIELD_NAMES) {
                throw E2EEException.MalformedHandshake("fields")
            }
            fun stringField(name: String): String {
                val primitive = objectValue[name] as? JsonPrimitive
                if (primitive == null || !primitive.isString) {
                    throw E2EEException.MalformedHandshake(name)
                }
                return primitive.content
            }

            val messageType = MessageType.entries
                .firstOrNull { it.wire == stringField("t") }
                ?: throw E2EEException.MalformedHandshake("t")

            val deviceId = stringField("deviceId")
            val canonicalId = try {
                UUID.fromString(deviceId).toString()
            } catch (_: IllegalArgumentException) {
                null
            }
            if (canonicalId != deviceId) throw E2EEException.MalformedHandshake("deviceId")

            fun base64Field(name: String): ByteArray = try {
                Base64.getDecoder().decode(stringField(name))
            } catch (_: IllegalArgumentException) {
                throw E2EEException.MalformedHandshake(name)
            }

            val ephemeral = base64Field("ephemeralPub")
            if (ephemeral.size != UNCOMPRESSED_PUBLIC_KEY_LENGTH ||
                ephemeral[0] != 0x04.toByte()
            ) {
                throw E2EEException.InvalidEphemeralKey
            }
            val nonce = base64Field("nonce")
            if (nonce.size != NONCE_LENGTH) throw E2EEException.MalformedHandshake("nonce")

            return E2EEHandshake(
                messageType = messageType,
                deviceId = deviceId,
                ephemeralPublicKey = ephemeral,
                nonce = nonce,
                certificateDer = base64Field("certDer"),
                signature = base64Field("sig")
            )
        }

        fun makeInitiatorHello(
            identity: DeviceIdentity,
            ephemeralKeyPair: KeyPair,
            nonce: ByteArray = EcP256.randomBytes(NONCE_LENGTH)
        ): E2EEHandshake {
            val deviceId = identity.deviceId.toString()
            val ephemeral = EcP256.encodeUncompressed(ephemeralKeyPair.public)
            val signature = sign(
                identity.privateKey,
                initiatorSignedBytes(deviceId, ephemeral, nonce)
            )
            return E2EEHandshake(
                MessageType.HELLO,
                deviceId,
                ephemeral,
                nonce,
                identity.certificate.encoded,
                signature
            )
        }

        fun makeResponderHelloAck(
            identity: DeviceIdentity,
            ephemeralKeyPair: KeyPair,
            nonce: ByteArray = EcP256.randomBytes(NONCE_LENGTH),
            hello: E2EEHandshake
        ): E2EEHandshake {
            if (hello.messageType != MessageType.HELLO) {
                throw E2EEException.UnexpectedMessageType
            }
            val deviceId = identity.deviceId.toString()
            val ephemeral = EcP256.encodeUncompressed(ephemeralKeyPair.public)
            val signature = sign(
                identity.privateKey,
                responderSignedBytes(
                    deviceId,
                    ephemeral,
                    hello.ephemeralPublicKey,
                    hello.nonce,
                    nonce
                )
            )
            return E2EEHandshake(
                MessageType.HELLO_ACK,
                deviceId,
                ephemeral,
                nonce,
                identity.certificate.encoded,
                signature
            )
        }

        private fun sign(privateKey: PrivateKey, data: ByteArray): ByteArray =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(privateKey)
                update(data)
                sign()
            }
    }
}

// MARK: - Session

/** The symmetric E2EE session established after a successful handshake (PROTOCOL §15.3/§15.4). */
class E2EESession private constructor(
    val role: RelayRole,
    val localDeviceId: String,
    val peerDeviceId: String,
    val initiatorDeviceId: String,
    val responderDeviceId: String,
    private val sendKey: ByteArray,
    private val receiveKey: ByteArray
) {
    private var sendCounter: Long = 0
    private var lastReceivedCounter: Long = 0

    val nextSendCounter: Long get() = sendCounter + 1
    val lastAcceptedCounter: Long get() = lastReceivedCounter

    // MARK: Records

    /** Encrypts one record. The counter starts at 1 and increases monotonically. */
    fun seal(plaintext: ByteArray): ByteArray {
        if (sendCounter == -1L) throw E2EEException.CounterOverflow
        val counter = sendCounter + 1
        val counterBytes = bigEndian(counter)
        val nonce = ByteArray(4) + counterBytes
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(sendKey, "AES"),
            GCMParameterSpec(128, nonce)
        )
        cipher.updateAAD(counterBytes)
        val ciphertextAndTag = cipher.doFinal(plaintext)
        sendCounter = counter
        return byteArrayOf(RECORD_VERSION) + counterBytes + ciphertextAndTag
    }

    /** Decrypts one record, rejecting malformed records, counter 0 and replays. */
    fun open(record: ByteArray): ByteArray {
        if (record.size < RECORD_OVERHEAD || record[0] != RECORD_VERSION) {
            throw E2EEException.MalformedRecord
        }
        val counterBytes = record.copyOfRange(1, 9)
        val counter = bigEndian(counterBytes)
        if (counter == 0L || java.lang.Long.compareUnsigned(counter, lastReceivedCounter) <= 0) {
            throw E2EEException.CounterReplay
        }
        val nonce = ByteArray(4) + counterBytes
        val plaintext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(receiveKey, "AES"),
                GCMParameterSpec(128, nonce)
            )
            cipher.updateAAD(counterBytes)
            cipher.doFinal(record.copyOfRange(9, record.size))
        } catch (_: Exception) {
            throw E2EEException.AuthenticationFailed
        }
        lastReceivedCounter = counter
        return plaintext
    }

    companion object {
        const val RECORD_VERSION: Byte = 0x01
        const val TAG_LENGTH = 16
        const val COUNTER_LENGTH = 8
        const val RECORD_OVERHEAD = 1 + COUNTER_LENGTH + TAG_LENGTH

        /** HKDF-SHA256 (RFC 5869) as specified in PROTOCOL §15.3. */
        fun deriveKeys(
            sharedSecret: ByteArray,
            initiatorNonce: ByteArray,
            responderNonce: ByteArray,
            initiatorDeviceId: String,
            responderDeviceId: String
        ): Pair<ByteArray, ByteArray> {
            if (sharedSecret.size != 32 ||
                initiatorNonce.size != E2EEHandshake.NONCE_LENGTH ||
                responderNonce.size != E2EEHandshake.NONCE_LENGTH
            ) {
                throw E2EEException.InvalidKeyMaterial
            }
            val low = minOf(initiatorDeviceId.lowercase(), responderDeviceId.lowercase())
            val high = maxOf(initiatorDeviceId.lowercase(), responderDeviceId.lowercase())
            val info = "airbridge-e2ee-v1|$low|$high".toByteArray(Charsets.UTF_8)
            val salt = initiatorNonce + responderNonce
            val okm = hkdfSha256(sharedSecret, salt, info, 64)
            return okm.copyOfRange(0, 32) to okm.copyOfRange(32, 64)
        }

        /** RFC 5869 HKDF with HMAC-SHA256, implemented in pure Kotlin on top of JCA HMAC. */
        fun hkdfSha256(
            inputKeyMaterial: ByteArray,
            salt: ByteArray,
            info: ByteArray,
            outputByteCount: Int
        ): ByteArray {
            val hashLength = 32
            require(outputByteCount in 1..(255 * hashLength)) { "invalid HKDF output length" }
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(hashLength) else salt, "HmacSHA256"))
            val pseudoRandomKey = mac.doFinal(inputKeyMaterial)
            mac.init(SecretKeySpec(pseudoRandomKey, "HmacSHA256"))
            val out = ByteArrayOutputStream()
            var previous = ByteArray(0)
            var counter = 1
            while (out.size() < outputByteCount) {
                mac.update(previous)
                mac.update(info)
                mac.update(counter.toByte())
                previous = mac.doFinal()
                out.write(previous)
                counter++
            }
            return out.toByteArray().copyOf(outputByteCount)
        }

        fun fromKeys(
            role: RelayRole,
            localDeviceId: String,
            peerDeviceId: String,
            initiatorDeviceId: String,
            responderDeviceId: String,
            keyInitToResp: ByteArray,
            keyRespToInit: ByteArray
        ): E2EESession {
            if (keyInitToResp.size != 32 || keyRespToInit.size != 32) {
                throw E2EEException.InvalidKeyMaterial
            }
            return if (role == RelayRole.INITIATOR) {
                if (localDeviceId != initiatorDeviceId || peerDeviceId != responderDeviceId) {
                    throw E2EEException.InvalidKeyMaterial
                }
                E2EESession(
                    role, localDeviceId, peerDeviceId, initiatorDeviceId, responderDeviceId,
                    sendKey = keyInitToResp, receiveKey = keyRespToInit
                )
            } else {
                if (localDeviceId != responderDeviceId || peerDeviceId != initiatorDeviceId) {
                    throw E2EEException.InvalidKeyMaterial
                }
                E2EESession(
                    role, localDeviceId, peerDeviceId, initiatorDeviceId, responderDeviceId,
                    sendKey = keyRespToInit, receiveKey = keyInitToResp
                )
            }
        }

        fun fromSharedSecret(
            role: RelayRole,
            localDeviceId: String,
            peerDeviceId: String,
            initiatorDeviceId: String,
            responderDeviceId: String,
            sharedSecret: ByteArray,
            initiatorNonce: ByteArray,
            responderNonce: ByteArray
        ): E2EESession {
            val (keyInitToResp, keyRespToInit) = deriveKeys(
                sharedSecret,
                initiatorNonce,
                responderNonce,
                initiatorDeviceId,
                responderDeviceId
            )
            return fromKeys(
                role, localDeviceId, peerDeviceId, initiatorDeviceId, responderDeviceId,
                keyInitToResp, keyRespToInit
            )
        }

        fun fromEphemeralKeys(
            role: RelayRole,
            localDeviceId: String,
            peerDeviceId: String,
            initiatorDeviceId: String,
            responderDeviceId: String,
            localEphemeralKey: PrivateKey,
            peerEphemeralPublicKey: PublicKey,
            initiatorNonce: ByteArray,
            responderNonce: ByteArray
        ): E2EESession = fromSharedSecret(
            role, localDeviceId, peerDeviceId, initiatorDeviceId, responderDeviceId,
            EcP256.sharedSecret(localEphemeralKey, peerEphemeralPublicKey),
            initiatorNonce,
            responderNonce
        )

        private fun bigEndian(value: Long): ByteArray =
            ByteArray(8) { index -> (value ushr (56 - 8 * index)).toByte() }

        private fun bigEndian(bytes: ByteArray): Long {
            var value = 0L
            for (byte in bytes) value = (value shl 8) or (byte.toLong() and 0xff)
            return value
        }
    }
}
