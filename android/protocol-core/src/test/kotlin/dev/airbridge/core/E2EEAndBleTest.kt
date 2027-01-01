package dev.airbridge.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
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
    fun `re-initializing handshake replaces an established session with fresh keys and reset counters`() {
        val alice = DeviceIdentity.generate(
            UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e")
        )
        val bob = DeviceIdentity.generate(
            UUID.fromString("9f2c4a71-b8e3-4d65-9f2c-4a71b8e3d650")
        )
        val aliceId = alice.deviceId.toString()
        val bobId = bob.deviceId.toString()
        val aliceTrustsBob = InMemoryTrustStore(listOf(trustedPeer(bob, DeviceOs.ANDROID)))
        val bobTrustsAlice = InMemoryTrustStore(listOf(trustedPeer(alice, DeviceOs.MACOS)))
        val random = SecureRandom()

        fun completeHandshake(): Pair<E2EESession, E2EESession> {
            val aliceEphemeral = ecdhKeyPair()
            val bobEphemeral = ecdhKeyPair()
            val aliceNonce = ByteArray(E2EEHandshake.NONCE_LENGTH).also(random::nextBytes)
            val bobNonce = ByteArray(E2EEHandshake.NONCE_LENGTH).also(random::nextBytes)

            val hello = E2EEHandshake.decode(
                E2EEHandshake.makeInitiatorHello(alice, aliceEphemeral, aliceNonce).encode()
            )
            val bobSeesAlice = hello.verifyInitiatorHello(bobTrustsAlice)
            val helloAck = E2EEHandshake.decode(
                E2EEHandshake.makeResponderHelloAck(bob, bobEphemeral, bobNonce, hello).encode()
            )
            val aliceSeesBob = helloAck.verifyResponderHelloAck(hello, aliceTrustsBob)

            val aliceSession = E2EESession.fromEphemeralKeys(
                RelayRole.INITIATOR, aliceId, bobId, aliceId, bobId,
                aliceEphemeral.private, aliceSeesBob, aliceNonce, bobNonce
            )
            val bobSession = E2EESession.fromEphemeralKeys(
                RelayRole.RESPONDER, bobId, aliceId, aliceId, bobId,
                bobEphemeral.private, bobSeesAlice, aliceNonce, bobNonce
            )
            return aliceSession to bobSession
        }

        // First session exchanges traffic and advances counters past 1.
        val (aliceFirst, bobFirst) = completeHandshake()
        val ping1 = "first ping".toByteArray(Charsets.UTF_8)
        assertArrayEquals(ping1, bobFirst.open(aliceFirst.seal(ping1)))
        val pong1 = "first pong".toByteArray(Charsets.UTF_8)
        assertArrayEquals(pong1, aliceFirst.open(bobFirst.seal(pong1)))
        assertEquals(2L, aliceFirst.nextSendCounter)
        assertEquals(1L, bobFirst.lastAcceptedCounter)

        // Second handshake produces fresh keys and resets counters.
        val (aliceSecond, bobSecond) = completeHandshake()
        assertEquals(1L, aliceSecond.nextSendCounter)
        assertEquals(1L, bobSecond.nextSendCounter)
        assertEquals(0L, aliceSecond.lastAcceptedCounter)
        assertEquals(0L, bobSecond.lastAcceptedCounter)

        // A record sealed under the old session fails authentication (counter 2 > 0, so not replay).
        val staleRecord = aliceFirst.seal("stale".toByteArray(Charsets.UTF_8))
        assertThrows<E2EEException.AuthenticationFailed> { bobSecond.open(staleRecord) }
        assertEquals(0L, bobSecond.lastAcceptedCounter)

        // The new session exchanges bidirectional records starting from counter 1.
        val ping2 = "second ping".toByteArray(Charsets.UTF_8)
        val record2 = aliceSecond.seal(ping2)
        assertEquals(2L, aliceSecond.nextSendCounter)
        assertArrayEquals(ping2, bobSecond.open(record2))
        assertEquals(1L, bobSecond.lastAcceptedCounter)

        val pong2 = "second pong".toByteArray(Charsets.UTF_8)
        val back2 = bobSecond.seal(pong2)
        assertEquals(2L, bobSecond.nextSendCounter)
        assertArrayEquals(pong2, aliceSecond.open(back2))
        assertEquals(1L, aliceSecond.lastAcceptedCounter)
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

// MARK: - Relay file chunks

class RelayFileChunkTest {
    @TempDir
    lateinit var directory: Path

    private fun makeOffer(
        transferId: UUID = UUID.randomUUID(),
        fileId: UUID = UUID.randomUUID(),
        name: String,
        data: ByteArray
    ) = FileOfferPayload(
        transferId.toString(),
        listOf(OfferedFile(fileId.toString(), name, data.size.toLong(), Sha256.hex(data)))
    )

    @Test
    fun `default send chunk size stays within decode ceiling`() {
        assertEquals(786_432, RelayFileChunk.SEND_CHUNK_BYTES)
        assertTrue(RelayFileChunk.SEND_CHUNK_BYTES <= RelayFileChunk.MAX_CHUNK_BYTES)
    }

    @Test
    fun `encoded header is exactly 42 bytes with big-endian fields`() {
        val transferId = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e")
        val fileId = UUID.fromString("9f2c4a71-b8e3-4d65-9f2c-4a71b8e3d650")
        val chunk = RelayFileChunk(
            transferId = transferId,
            fileId = fileId,
            offset = 0x0102030405060708L,
            isLastChunk = true,
            data = byteArrayOf(0xaa.toByte(), 0xbb.toByte())
        )

        val encoded = chunk.encode()
        assertEquals(44, encoded.size)
        assertEquals(0x46.toByte(), encoded[0])
        assertArrayEquals(
            Hex.decode("0f8fad5bd9cb469fa16570867728950e"),
            encoded.copyOfRange(1, 17)
        )
        assertArrayEquals(
            Hex.decode("9f2c4a71b8e34d659f2c4a71b8e3d650"),
            encoded.copyOfRange(17, 33)
        )
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), encoded.copyOfRange(33, 41))
        assertEquals(0x01.toByte(), encoded[41])
        assertArrayEquals(byteArrayOf(0xaa.toByte(), 0xbb.toByte()), encoded.copyOfRange(42, 44))
        assertEquals(chunk, RelayFileChunk.decode(encoded))

        assertThrows<RelayFileChunkException.TooShort> {
            RelayFileChunk.decode(ByteArray(41))
        }
        assertThrows<RelayFileChunkException.InvalidMagic> {
            RelayFileChunk.decode(ByteArray(42) { 0x7b })
        }
        assertThrows<RelayFileChunkException.ChunkTooLarge> {
            RelayFileChunk(
                transferId,
                fileId,
                0,
                false,
                ByteArray(RelayFileChunk.MAX_CHUNK_BYTES + 1)
            )
        }
    }

    @Test
    fun `zero-copy encode overload matches instance encode and validates inputs`() {
        val transferId = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e")
        val fileId = UUID.fromString("9f2c4a71-b8e3-4d65-9f2c-4a71b8e3d650")
        val source = ByteArray(128) { (it * 3 + 7).toByte() }

        // Full slice (default length parameter).
        assertArrayEquals(
            RelayFileChunk(transferId, fileId, 42L, false, source.copyOf(source.size)).encode(),
            RelayFileChunk.encode(transferId, fileId, 42L, false, source)
        )
        // Partial slice.
        assertArrayEquals(
            RelayFileChunk(transferId, fileId, 1024L, true, source.copyOf(37)).encode(),
            RelayFileChunk.encode(transferId, fileId, 1024L, true, source, 37)
        )
        // Zero-length slice.
        assertArrayEquals(
            RelayFileChunk(transferId, fileId, 0L, true, ByteArray(0)).encode(),
            RelayFileChunk.encode(transferId, fileId, 0L, true, source, 0)
        )

        assertThrows<RelayFileChunkException.InvalidOffset> {
            RelayFileChunk.encode(transferId, fileId, -1L, false, source, 10)
        }
        assertThrows<RelayFileChunkException.ChunkTooLarge> {
            RelayFileChunk.encode(
                transferId,
                fileId,
                0L,
                false,
                ByteArray(RelayFileChunk.MAX_CHUNK_BYTES + 1)
            )
        }
        assertThrows<IllegalArgumentException> {
            RelayFileChunk.encode(transferId, fileId, 0L, false, source, -1)
        }
        assertThrows<IllegalArgumentException> {
            RelayFileChunk.encode(transferId, fileId, 0L, false, source, source.size + 1)
        }
    }

    @Test
    fun `multi-chunk file streams in order and completes`() {
        val contents = ByteArray(RelayFileChunk.MAX_CHUNK_BYTES + 1_000) { (it and 0xff).toByte() }
        val offer = makeOffer(name = "payload.bin", data = contents)
        val file = offer.files.first()
        val transferId = UUID.fromString(offer.transferId)
        val fileId = UUID.fromString(file.fileId)
        val receiver = RelayFileReceiver()
        receiver.registerOffer(offer)

        val first = RelayFileChunk(
            transferId,
            fileId,
            0,
            false,
            contents.copyOfRange(0, RelayFileChunk.MAX_CHUNK_BYTES)
        )
        val second = RelayFileChunk(
            transferId,
            fileId,
            RelayFileChunk.MAX_CHUNK_BYTES.toLong(),
            true,
            contents.copyOfRange(RelayFileChunk.MAX_CHUNK_BYTES, contents.size)
        )

        // A chunk before offset 0 is rejected.
        assertThrows<RelayFileReceiverException.OutOfOrderOffset> {
            receiver.ingest(second, directory)
        }
        assertNull(receiver.ingest(first, directory))
        val completed = receiver.ingest(second, directory)!!
        assertEquals(offer.transferId, completed.transferId.toString())
        assertEquals(file.fileId, completed.fileId.toString())
        assertEquals(contents.size.toLong(), completed.size)
        assertEquals(file.sha256, completed.sha256)
        assertArrayEquals(contents, Files.readAllBytes(completed.path))
        assertEquals(directory.toAbsolutePath(), completed.path.parent.toAbsolutePath())
    }

    @Test
    fun `zero-byte file is one empty last chunk`() {
        val offer = makeOffer(name = "empty.txt", data = ByteArray(0))
        val file = offer.files.first()
        val receiver = RelayFileReceiver()
        receiver.registerOffer(offer)

        val completed = receiver.ingest(
            RelayFileChunk(
                UUID.fromString(offer.transferId),
                UUID.fromString(file.fileId),
                0,
                true,
                ByteArray(0)
            ),
            directory
        )!!
        assertEquals(0L, completed.size)
        assertEquals(Sha256.hex(ByteArray(0)), completed.sha256)
        assertEquals(0L, Files.size(completed.path))
        assertEquals("empty.txt", completed.path.fileName.toString())
    }

    @Test
    fun `sha-256 mismatch deletes the temporary file`() {
        val actual = ByteArray(1_000) { 0x42 }
        val wrongHash = Sha256.hex("different".toByteArray(Charsets.UTF_8))
        val offer = FileOfferPayload(
            UUID.randomUUID().toString(),
            listOf(
                OfferedFile(
                    UUID.randomUUID().toString(),
                    "wrong.txt",
                    actual.size.toLong(),
                    wrongHash
                )
            )
        )
        val file = offer.files.first()
        val receiver = RelayFileReceiver()
        receiver.registerOffer(offer)

        val error = assertThrows<RelayFileReceiverException.HashMismatch> {
            receiver.ingest(
                RelayFileChunk(
                    UUID.fromString(offer.transferId),
                    UUID.fromString(file.fileId),
                    0,
                    true,
                    actual
                ),
                directory
            )
        }
        assertEquals(wrongHash, error.expected)
        assertEquals(Sha256.hex(actual), error.actual)
        Files.newDirectoryStream(directory).use { stream ->
            assertTrue(!stream.iterator().hasNext())
        }
    }

    @Test
    fun `path traversal in the offered name cannot escape the destination`() {
        val contents = "safe contents".toByteArray(Charsets.UTF_8)
        val offer = makeOffer(name = "../../../evil.txt", data = contents)
        val file = offer.files.first()
        val receiver = RelayFileReceiver()
        receiver.registerOffer(offer)

        val completed = receiver.ingest(
            RelayFileChunk(
                UUID.fromString(offer.transferId),
                UUID.fromString(file.fileId),
                0,
                true,
                contents
            ),
            directory
        )!!
        assertEquals("evil.txt", completed.path.fileName.toString())
        assertEquals(directory.toAbsolutePath(), completed.path.parent.toAbsolutePath())
        assertArrayEquals(contents, Files.readAllBytes(completed.path))
    }

    @Test
    fun `large 22 MiB multi-chunk file streams in order with verified sha-256`() {
        val chunkSize = RelayFileChunk.MAX_CHUNK_BYTES
        val totalSize = 22 * 1024 * 1024
        val chunkCount = (totalSize + chunkSize - 1) / chunkSize
        val expectedLastChunkSize = totalSize - (chunkCount - 1) * chunkSize
        val contents = ByteArray(totalSize)
        for (index in 0 until chunkCount) {
            val seed = (index * 31) and 0xff
            val base = index * chunkSize
            val length = minOf(chunkSize, totalSize - base)
            for (offset in 0 until length) {
                contents[base + offset] = ((seed + (offset and 0xff)) and 0xff).toByte()
            }
        }
        assertEquals(22 * 1024 * 1024, contents.size)

        val offer = makeOffer(name = "large-video.mp4", data = contents)
        val file = offer.files.first()
        val transferId = UUID.fromString(offer.transferId)
        val fileId = UUID.fromString(file.fileId)
        val receiver = RelayFileReceiver()
        receiver.registerOffer(offer)

        var completed: CompletedRelayFile? = null
        var offset = 0L
        var chunksSent = 0
        var lastChunkSize = 0
        for (index in 0 until chunkCount) {
            val start = index * chunkSize
            val end = minOf(start + chunkSize, contents.size)
            val block = contents.copyOfRange(start, end)
            val isLast = index == chunkCount - 1
            val result = receiver.ingest(
                RelayFileChunk(transferId, fileId, offset, isLast, block),
                directory
            )
            if (isLast) {
                completed = result
            } else {
                assertNull(result)
            }
            offset += block.size
            chunksSent += 1
            lastChunkSize = block.size
        }
        assertEquals(chunkCount, chunksSent)
        assertEquals(totalSize.toLong(), offset)
        assertTrue(lastChunkSize < chunkSize, "last chunk must be shorter than a full chunk")
        assertEquals(expectedLastChunkSize, lastChunkSize)

        val finished = completed!!
        assertEquals(offer.transferId, finished.transferId.toString())
        assertEquals(file.fileId, finished.fileId.toString())
        assertEquals(totalSize.toLong(), finished.size)
        assertEquals(file.sha256, finished.sha256)
        assertArrayEquals(contents, Files.readAllBytes(finished.path))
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

// MARK: - LAN endpoint hints

class LanEndpointHintTest {
    private fun hintBytes(json: String): ByteArray =
        byteArrayOf(LanEndpointHint.MAGIC) + json.toByteArray(Charsets.UTF_8)

    @Test
    fun `default LAN port and magic are stable`() {
        assertEquals(47821, AirBridgeDefaults.DEFAULT_PORT)
        assertEquals(0x4C.toByte(), LanEndpointHint.MAGIC)
    }

    @Test
    fun `encode and decode round-trip with a fixed byte layout`() {
        val hint = LanEndpointHint(listOf("192.168.1.7", "10.0.0.5"), 47821)
        val encoded = hint.encode()
        assertEquals(0x4C.toByte(), encoded[0])
        assertArrayEquals(
            "{\"hosts\":[\"192.168.1.7\",\"10.0.0.5\"],\"port\":47821}"
                .toByteArray(Charsets.UTF_8),
            encoded.copyOfRange(1, encoded.size)
        )
        assertEquals(hint, LanEndpointHint.decode(encoded))
    }

    @Test
    fun `an empty host list still round-trips`() {
        val hint = LanEndpointHint(emptyList(), 47821)
        assertEquals(hint, LanEndpointHint.decode(hint.encode()))
    }

    @Test
    fun `constructor rejects invalid input`() {
        assertThrows<LanEndpointHintException.InvalidPort> {
            LanEndpointHint(listOf("192.168.1.7"), 0)
        }
        assertThrows<LanEndpointHintException.InvalidHost> {
            LanEndpointHint(listOf("127.0.0.1"), 47821)
        }
        assertThrows<LanEndpointHintException.TooManyHosts> {
            LanEndpointHint((1..9).map { "192.168.1.$it" }, 47821)
        }
    }

    @Test
    fun `decode rejects malformed or unsafe hints`() {
        assertThrows<LanEndpointHintException.Empty> {
            LanEndpointHint.decode(ByteArray(0))
        }
        assertThrows<LanEndpointHintException.InvalidMagic> {
            LanEndpointHint.decode(byteArrayOf(0x46) + "{}".toByteArray(Charsets.UTF_8))
        }
        assertThrows<LanEndpointHintException.MalformedPayload> {
            LanEndpointHint.decode(hintBytes("not json"))
        }
        assertThrows<LanEndpointHintException.MalformedPayload> {
            LanEndpointHint.decode(hintBytes("{\"hosts\":\"192.168.1.7\",\"port\":47821}"))
        }
        assertThrows<LanEndpointHintException.MalformedPayload> {
            LanEndpointHint.decode(hintBytes("{\"hosts\":[1],\"port\":47821}"))
        }
        assertThrows<LanEndpointHintException.MalformedPayload> {
            LanEndpointHint.decode(hintBytes("{\"hosts\":[\"192.168.1.7\"],\"port\":true}"))
        }
        assertThrows<LanEndpointHintException.MalformedPayload> {
            LanEndpointHint.decode(hintBytes("{\"hosts\":[\"192.168.1.7\"],\"port\":\"47821\"}"))
        }
        assertThrows<LanEndpointHintException.InvalidPort> {
            LanEndpointHint.decode(hintBytes("{\"hosts\":[\"192.168.1.7\"],\"port\":0}"))
        }
        assertThrows<LanEndpointHintException.InvalidPort> {
            LanEndpointHint.decode(hintBytes("{\"hosts\":[\"192.168.1.7\"],\"port\":65536}"))
        }
        for (host in listOf("127.0.0.1", "169.254.10.2", "8.8.8.8", "::1")) {
            assertThrows<LanEndpointHintException.InvalidHost> {
                LanEndpointHint.decode(hintBytes("{\"hosts\":[\"$host\"],\"port\":47821}"))
            }
        }
        val nineHosts = (1..9).joinToString(",") { "\"192.168.1.$it\"" }
        assertThrows<LanEndpointHintException.TooManyHosts> {
            LanEndpointHint.decode(hintBytes("{\"hosts\":[$nineHosts],\"port\":47821}"))
        }
    }

    @Test
    fun `only RFC 1918 IPv4 addresses count as private`() {
        for (address in listOf(
            "10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.255.254",
            "192.168.0.1", "192.168.255.255"
        )) {
            assertTrue(LanAddressMatcher.isPrivateIPv4(address), "$address should be private")
        }
        for (address in listOf(
            "172.15.255.255", "172.32.0.0", "11.0.0.1", "192.169.0.1",
            "127.0.0.1", "169.254.1.1", "8.8.8.8", "0.0.0.0", "255.255.255.255",
            "192.168.1", "192.168.1.256", "192.168.01.1",
            "::1", "fe80::1", "example.com", ""
        )) {
            assertTrue(!LanAddressMatcher.isPrivateIPv4(address), "$address should not be private")
        }
    }

    @Test
    fun `slash-24 comparison needs two valid IPv4 addresses`() {
        assertTrue(LanAddressMatcher.sharesSlash24("192.168.1.7", "192.168.1.200"))
        assertTrue(!LanAddressMatcher.sharesSlash24("192.168.1.7", "192.168.2.7"))
        assertTrue(!LanAddressMatcher.sharesSlash24("192.168.1.7", "not-an-ip"))
    }

    @Test
    fun `candidates prefer the local slash-24, keep the rest and deduplicate`() {
        assertEquals(
            listOf("192.168.1.9", "10.0.0.5", "172.16.4.4"),
            LanAddressMatcher.prioritizeCandidates(
                remoteHosts = listOf(
                    "10.0.0.5", "192.168.1.9", "10.0.0.5", "172.16.4.4", "8.8.8.8"
                ),
                localHosts = listOf("192.168.1.20")
            )
        )
        // No private local address: suppress every probe.
        assertTrue(
            LanAddressMatcher.prioritizeCandidates(
                remoteHosts = listOf("192.168.1.9", "10.0.0.5"),
                localHosts = emptyList()
            ).isEmpty()
        )
        assertTrue(
            LanAddressMatcher.prioritizeCandidates(
                remoteHosts = listOf("192.168.1.9"),
                localHosts = listOf("127.0.0.1", "8.8.8.8")
            ).isEmpty()
        )
    }
}
