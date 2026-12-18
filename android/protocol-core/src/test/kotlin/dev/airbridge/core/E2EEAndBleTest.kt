package dev.airbridge.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.util.UUID

// MARK: - Golden vector file

@Serializable
data class E2EERoomIdVector(val fpA: String, val fpB: String, val expectedRoomId: String)

@Serializable
data class E2EEHkdfVector(
    val sharedSecretHex: String,
    val nonceInitHex: String,
    val nonceRespHex: String,
    val initDeviceId: String,
    val respDeviceId: String,
    val expectedKeyInitToRespHex: String,
    val expectedKeyRespToInitHex: String
)

@Serializable
data class E2EEAeadVector(
    val keyHex: String,
    val counter: Long,
    val plaintextUtf8: String,
    val expectedRecordHex: String
)

@Serializable
data class E2EEVectorFile(
    val protocolVersion: Int,
    val roomId: E2EERoomIdVector,
    val hkdf: E2EEHkdfVector,
    val aead: E2EEAeadVector
)

private fun hexBytes(value: String): ByteArray = Hex.decode(value) ?: error("invalid hex $value")

private val vectorJson = Json { ignoreUnknownKeys = true }

private fun ecdhKeyPair() = KeyPairGenerator.getInstance("EC").run {
    initialize(ECGenParameterSpec("secp256r1"))
    generateKeyPair()
}

private fun trustedPeer(identity: DeviceIdentity, deviceOs: DeviceOs) = TrustedPeer(
    deviceId = identity.deviceId.toString(),
    certificateSha256 = identity.fingerprint,
    name = "Peer",
    os = deviceOs,
    pairedAt = 1,
    lastSeenAt = 1
)

// MARK: - E2EE

class E2EESessionTest {
    private fun loadVectors(): E2EEVectorFile = vectorJson
        .decodeFromString(E2EEVectorFile.serializer(), Files.readString(vectorPath("e2ee_hkdf.json")))

    @Test
    fun `room id golden vector is order independent`() {
        val file = loadVectors()
        assertEquals(1, file.protocolVersion)
        val expected = file.roomId.expectedRoomId
        assertTrue(Hex.isValid(expected, 64))
        assertEquals(expected, RelayRoom.roomId(file.roomId.fpA, file.roomId.fpB))
        assertEquals(expected, RelayRoom.roomId(file.roomId.fpB, file.roomId.fpA))
    }

    @Test
    fun `roles are deterministic from the lowercase device id strings`() {
        val lower = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e").toString()
        val higher = UUID.fromString("9f2c4a71-b8e3-4d65-9f2c-4a71b8e3d650").toString()
        assertEquals(RelayRole.INITIATOR, RelayRoom.role(lower, higher))
        assertEquals(RelayRole.RESPONDER, RelayRoom.role(higher, lower))
        assertEquals(RelayRole.RESPONDER, RelayRole.INITIATOR.peer)
        assertEquals(RelayRole.INITIATOR, RelayRole.RESPONDER.peer)
    }

    @Test
    fun `relay room composes the websocket path`() {
        val local = "0f8fad5b-d9cb-469f-a165-70867728950e"
        val peer = "9f2c4a71-b8e3-4d65-9f2c-4a71b8e3d650"
        val fingerprintA = "ab".repeat(32)
        val fingerprintB = "cd".repeat(32)
        val room = RelayRoom.create(local, fingerprintA, peer, fingerprintB)
        assertEquals(RelayRole.INITIATOR, room.role)
        assertEquals(RelayRoom.roomId(fingerprintA, fingerprintB), room.roomId)
        assertEquals("/v1/relay?room=${room.roomId}&role=initiator", room.websocketPath)
        assertThrows<RelayException> {
            RelayRoom.create(local, "abc", peer, fingerprintB)
        }
    }

    @Test
    fun `hkdf golden vector`() {
        val vector = loadVectors().hkdf
        val initId = UUID.fromString(vector.initDeviceId).toString()
        val respId = UUID.fromString(vector.respDeviceId).toString()

        val (keyInitToResp, keyRespToInit) = E2EESession.deriveKeys(
            hexBytes(vector.sharedSecretHex),
            hexBytes(vector.nonceInitHex),
            hexBytes(vector.nonceRespHex),
            initId,
            respId
        )
        assertEquals(32, keyInitToResp.size)
        assertEquals(32, keyRespToInit.size)
        assertEquals(vector.expectedKeyInitToRespHex, Hex.encode(keyInitToResp))
        assertEquals(vector.expectedKeyRespToInitHex, Hex.encode(keyRespToInit))

        // The min/max ordering in `info` makes the result independent of who calls.
        val (swappedInit, swappedResp) = E2EESession.deriveKeys(
            hexBytes(vector.sharedSecretHex),
            hexBytes(vector.nonceInitHex),
            hexBytes(vector.nonceRespHex),
            respId,
            initId
        )
        assertEquals(vector.expectedKeyInitToRespHex, Hex.encode(swappedInit))
        assertEquals(vector.expectedKeyRespToInitHex, Hex.encode(swappedResp))
    }

    @Test
    fun `hkdf matches rfc 5869 test case 1`() {
        // RFC 5869 Appendix A.1: IKM 0x0b * 22, salt 000102...0c, info f0f1...f9, L = 42.
        val okm = E2EESession.hkdfSha256(
            ByteArray(22) { 0x0b },
            ByteArray(13) { it.toByte() },
            ByteArray(10) { (0xf0 + it).toByte() },
            42
        )
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            Hex.encode(okm)
        )
    }

    @Test
    fun `aead record golden vector`() {
        val file = loadVectors()
        val vector = file.aead
        val initId = UUID.fromString(file.hkdf.initDeviceId).toString()
        val respId = UUID.fromString(file.hkdf.respDeviceId).toString()
        val key = hexBytes(vector.keyHex)
        val other = ByteArray(32) { 0xAA.toByte() }

        val sender = E2EESession.fromKeys(
            RelayRole.INITIATOR, initId, respId, initId, respId, key, other
        )
        val plaintext = vector.plaintextUtf8.toByteArray(Charsets.UTF_8)
        val record = sender.seal(plaintext)
        assertEquals(vector.expectedRecordHex, Hex.encode(record))
        assertEquals(vector.counter + 1, sender.nextSendCounter)

        val receiver = E2EESession.fromKeys(
            RelayRole.RESPONDER, respId, initId, initId, respId, key, other
        )
        assertArrayEquals(plaintext, receiver.open(hexBytes(vector.expectedRecordHex)))
        assertEquals(vector.counter, receiver.lastAcceptedCounter)
    }

    @Test
    fun `full handshake, bidirectional records, replay and untrusted certificate`() {
        val alice = DeviceIdentity.generate(
            UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e")
        )
        val bob = DeviceIdentity.generate(
            UUID.fromString("9f2c4a71-b8e3-4d65-9f2c-4a71b8e3d650")
        )
        val mallory = DeviceIdentity.generate()
        val aliceId = alice.deviceId.toString()
        val bobId = bob.deviceId.toString()

        val aliceTrustsBob = InMemoryTrustStore(listOf(trustedPeer(bob, DeviceOs.ANDROID)))
        val bobTrustsAlice = InMemoryTrustStore(listOf(trustedPeer(alice, DeviceOs.MACOS)))

        val aliceEphemeral = ecdhKeyPair()
        val bobEphemeral = ecdhKeyPair()
        val random = SecureRandom()
        val aliceNonce = ByteArray(E2EEHandshake.NONCE_LENGTH).also(random::nextBytes)
        val bobNonce = ByteArray(E2EEHandshake.NONCE_LENGTH).also(random::nextBytes)

        // Initiator -> hello.
        val hello = E2EEHandshake.makeInitiatorHello(alice, aliceEphemeral, aliceNonce)
        val decodedHello = E2EEHandshake.decode(hello.encode())
        assertEquals(hello.deviceId, decodedHello.deviceId)
        assertArrayEquals(hello.ephemeralPublicKey, decodedHello.ephemeralPublicKey)
        assertArrayEquals(hello.nonce, decodedHello.nonce)
        assertArrayEquals(hello.signature, decodedHello.signature)

        // Responder verifies the pinned certificate and signature.
        val bobSeesAlice = decodedHello.verifyInitiatorHello(bobTrustsAlice)

        // Responder -> hello_ack.
        val helloAck = E2EEHandshake.makeResponderHelloAck(bob, bobEphemeral, bobNonce, decodedHello)
        val decodedAck = E2EEHandshake.decode(helloAck.encode())
        val aliceSeesBob = decodedAck.verifyResponderHelloAck(decodedHello, aliceTrustsBob)

        // Both sides derive the same keys and talk in both directions.
        val aliceSession = E2EESession.fromEphemeralKeys(
            RelayRole.INITIATOR, aliceId, bobId, aliceId, bobId,
            aliceEphemeral.private, aliceSeesBob, aliceNonce, bobNonce
        )
        val bobSession = E2EESession.fromEphemeralKeys(
            RelayRole.RESPONDER, bobId, aliceId, aliceId, bobId,
            bobEphemeral.private, bobSeesAlice, aliceNonce, bobNonce
        )

        val fromAlice = "ping from alice".toByteArray(Charsets.UTF_8)
        val aliceRecord = aliceSession.seal(fromAlice)
        assertArrayEquals(fromAlice, bobSession.open(aliceRecord))

        val fromBob = "pong from bob".toByteArray(Charsets.UTF_8)
        val bobRecord = bobSession.seal(fromBob)
        assertArrayEquals(fromBob, aliceSession.open(bobRecord))

        // Replay of an already accepted record is rejected before decryption.
        assertThrows<E2EEException.CounterReplay> { bobSession.open(aliceRecord) }

        // Counter zero is always rejected.
        val zeroCounter = aliceRecord.copyOf()
        zeroCounter.fill(0, 1, 9)
        assertThrows<E2EEException.CounterReplay> { bobSession.open(zeroCounter) }

        // Tampered ciphertext fails authentication and does not advance the counter.
        val tampered = aliceSession.seal("tamper me".toByteArray(Charsets.UTF_8))
        tampered[tampered.size - 20] = (tampered[tampered.size - 20].toInt() xor 0xff).toByte()
        assertThrows<E2EEException.AuthenticationFailed> { bobSession.open(tampered) }
        assertEquals(1L, bobSession.lastAcceptedCounter)

        // A certificate that is not pinned is rejected.
        val malloryHello = E2EEHandshake.makeInitiatorHello(mallory, ecdhKeyPair())
        assertThrows<E2EEException.UntrustedCertificate> {
            malloryHello.verifyInitiatorHello(bobTrustsAlice)
        }
    }

    @Test
    fun `relay frame codec round-trips and enforces limits`() {
        assertEquals(RelayFrame.PeerReady, RelayFrame.decode(RelayFrame.PeerReady.encode()))
        assertEquals(RelayFrame.PeerLeft, RelayFrame.decode(RelayFrame.PeerLeft.encode()))

        val payload = "handshake".toByteArray(Charsets.UTF_8)
        val frame = RelayFrame.DataPayload(payload).encode()
        assertEquals(RelayFrameType.DATA.value, frame[0])
        assertEquals(RelayFrame.DataPayload(payload), RelayFrame.decode(frame))

        assertThrows<RelayException> { RelayFrame.decode(ByteArray(0)) }
        assertThrows<RelayException> { RelayFrame.decode(byteArrayOf(0x7f)) }
        assertThrows<RelayException> { RelayFrame.decode(byteArrayOf(0x01, 0x00)) }
        assertThrows<RelayException> { RelayFrame.decode(byteArrayOf(0x02)) }
        assertThrows<RelayException> {
            RelayFrame.DataPayload(ByteArray(RelayFrame.MAX_DATA_BYTES + 1)).encode()
        }
    }
}

// MARK: - BLE

class BleChunkCodecTest {
    @Test
    fun `chunks round-trip out of order`() {
        val payload = ByteArray(1_000) { (it and 0xff).toByte() }
        val chunks = BleChunkCodec.chunks(payload, messageId = 7, maxChunkBytes = 100)
        assertEquals(10, chunks.size)
        assertTrue(chunks.all { it.size == BleChunkCodec.HEADER_LENGTH + 100 })

        val clock = ManualClock()
        val reassembler = BleChunkReassembler(clock = { clock.now })
        var result: ByteArray? = null
        for (chunk in chunks.reversed()) {
            reassembler.accept(chunk)?.let { result = it }
        }
        assertArrayEquals(payload, result)
        assertTrue(reassembler.pendingMessageIds.isEmpty())
    }

    @Test
    fun `interleaved messages and an empty message`() {
        val first = ByteArray(50) { 0x11 }
        val second = ByteArray(70) { 0x22 }
        val firstChunks = BleChunkCodec.chunks(first, messageId = 1, maxChunkBytes = 20)
        val secondChunks = BleChunkCodec.chunks(second, messageId = 2, maxChunkBytes = 20)

        val reassembler = BleChunkReassembler()
        var firstResult: ByteArray? = null
        var secondResult: ByteArray? = null
        for (index in 0 until maxOf(firstChunks.size, secondChunks.size)) {
            if (index < firstChunks.size) {
                reassembler.accept(firstChunks[index])?.let { firstResult = it }
            }
            if (index < secondChunks.size) {
                reassembler.accept(secondChunks[index])?.let { secondResult = it }
            }
        }
        assertArrayEquals(first, firstResult)
        assertArrayEquals(second, secondResult)

        val emptyChunks = BleChunkCodec.chunks(ByteArray(0), messageId = 9)
        assertEquals(1, emptyChunks.size)
        assertEquals(BleChunkCodec.HEADER_LENGTH, emptyChunks[0].size)
        assertArrayEquals(ByteArray(0), reassembler.accept(emptyChunks[0]))
    }

    @Test
    fun `oversized message is rejected`() {
        val reassembler = BleChunkReassembler()
        val oversized = BleChunkCodec.header(1, 0, 1) +
            ByteArray(BleChunkCodec.MAX_REASSEMBLED_BYTES + 1)
        assertThrows<BleChunkException.MessageTooLarge> { reassembler.accept(oversized) }
        assertTrue(reassembler.pendingMessageIds.isEmpty())

        assertThrows<BleChunkException.PayloadTooLarge> {
            BleChunkCodec.chunks(
                ByteArray(BleChunkCodec.MAX_REASSEMBLED_BYTES + 1),
                messageId = 1
            )
        }
    }

    @Test
    fun `incomplete messages expire after 10 seconds`() {
        val clock = ManualClock()
        val reassembler = BleChunkReassembler(clock = { clock.now })
        val chunks = BleChunkCodec.chunks(ByteArray(300) { 0x33 }, messageId = 4, maxChunkBytes = 100)
        assertNull(reassembler.accept(chunks[0]))
        assertNull(reassembler.accept(chunks[1]))
        assertEquals(setOf(4), reassembler.pendingMessageIds)

        clock.advance(BleChunkReassembler.STALE_MILLIS)
        assertEquals(1, reassembler.purgeExpired())
        assertTrue(reassembler.pendingMessageIds.isEmpty())
        // The late final chunk cannot complete the expired message.
        assertNull(reassembler.accept(chunks[2]))
    }

    @Test
    fun `duplicate, inconsistent and malformed chunks are rejected`() {
        val reassembler = BleChunkReassembler()
        val chunks = BleChunkCodec.chunks(ByteArray(200) { 0x44 }, messageId = 5, maxChunkBytes = 100)
        reassembler.accept(chunks[0])
        assertThrows<BleChunkException.DuplicateChunk> { reassembler.accept(chunks[0]) }

        val wrongTotal = chunks[1].copyOf()
        wrongTotal[5] = 0x09
        assertThrows<BleChunkException.InconsistentTotalChunks> {
            reassembler.accept(wrongTotal)
        }

        assertThrows<BleChunkException.TruncatedHeader> {
            reassembler.accept(byteArrayOf(0, 1, 0))
        }
        assertThrows<BleChunkException.InvalidTotalChunks> {
            reassembler.accept(byteArrayOf(0, 1, 0, 0, 0, 0))
        }
        assertThrows<BleChunkException.InvalidChunkIndex> {
            reassembler.accept(byteArrayOf(0, 1, 0, 2, 0, 2))
        }
    }
}

// MARK: - Vector location

private fun vectorPath(name: String): Path {
    val candidates = listOf(
        Path.of("../protocol/schemas/vectors"), // when the working directory is android/
        Path.of("../../protocol/schemas/vectors"), // when it is android/protocol-core/
        Path.of("protocol/schemas/vectors")
    )
    for (candidate in candidates) {
        if (Files.isDirectory(candidate)) return candidate.resolve(name)
    }
    var current: Path? = Path.of("").toAbsolutePath()
    while (current != null) {
        val candidate = current.resolve("protocol/schemas/vectors")
        if (Files.isDirectory(candidate)) return candidate.resolve(name)
        current = current.parent
    }
    error("could not locate protocol/schemas/vectors from ${Path.of("").toAbsolutePath()}")
}
