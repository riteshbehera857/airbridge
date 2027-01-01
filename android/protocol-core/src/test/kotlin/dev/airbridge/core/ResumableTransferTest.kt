package dev.airbridge.core

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ResumableTransferTest {
    @TempDir
    lateinit var directory: Path

    private val lenientJson = Json { ignoreUnknownKeys = true }

    @Test
    fun `AcceptedFile resumeOffset omits null and zero, round-trips positive, rejects invalid`() {
        val fileId = UUID.randomUUID().toString()
        val token = "a".repeat(32)

        val defaultEncoded = Json.encodeToString(AcceptedFile.serializer(), AcceptedFile(fileId, token))
        assertFalse(defaultEncoded.contains("resumeOffset"))

        val zeroEncoded = Json.encodeToString(AcceptedFile.serializer(), AcceptedFile(fileId, token, 0L))
        assertFalse(zeroEncoded.contains("resumeOffset"))

        val positiveEncoded = Json.encodeToString(
            AcceptedFile.serializer(),
            AcceptedFile(fileId, token, 4096L)
        )
        assertTrue(positiveEncoded.contains("\"resumeOffset\":4096"))
        assertEquals(
            AcceptedFile(fileId, token, 4096L),
            Json.decodeFromString(AcceptedFile.serializer(), positiveEncoded)
        )

        val decodedZero = Json.decodeFromString(
            AcceptedFile.serializer(),
            """{"fileId":"$fileId","transferToken":"$token","resumeOffset":0}"""
        )
        assertNull(decodedZero.resumeOffset)

        assertThrows<ProtocolException> {
            Json.decodeFromString(
                AcceptedFile.serializer(),
                """{"fileId":"$fileId","transferToken":"$token","resumeOffset":null}"""
            )
        }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                AcceptedFile.serializer(),
                """{"fileId":"$fileId","transferToken":"$token","resumeOffset":-1}"""
            )
        }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                AcceptedFile.serializer(),
                """{"fileId":"$fileId","transferToken":"$token","resumeOffset":${ProtocolLimits.MAX_SAFE_INTEGER + 1}}"""
            )
        }
        assertThrows<ProtocolException> {
            lenientJson.decodeFromString(
                AcceptedFile.serializer(),
                """{"fileId":"$fileId","transferToken":"$token","extra":true}"""
            )
        }
    }

    @Test
    fun `BulkFileHeader resumeOffset omits null and zero, round-trips positive, rejects invalid`() {
        val transferId = UUID.randomUUID().toString()
        val fileId = UUID.randomUUID().toString()
        val token = "b".repeat(32)
        val hash = "c".repeat(64)

        val base = BulkFileHeader(transferId, fileId, token, 10_000L, hash)
        assertFalse(base.canonicalJson().contains("resumeOffset"))

        val zero = BulkFileHeader(transferId, fileId, token, 10_000L, hash, resumeOffset = 0L)
        assertFalse(zero.canonicalJson().contains("resumeOffset"))

        val resumed = BulkFileHeader(transferId, fileId, token, 10_000L, hash, resumeOffset = 2048L)
        assertTrue(resumed.canonicalJson().contains("\"resumeOffset\":2048"))
        assertEquals(resumed, Json.decodeFromString(BulkFileHeader.serializer(), resumed.canonicalJson()))

        val decodedZero = Json.decodeFromString(
            BulkFileHeader.serializer(),
            """{"transferId":"$transferId","fileId":"$fileId","transferToken":"$token","size":10000,"sha256":"$hash","resumeOffset":0}"""
        )
        assertNull(decodedZero.resumeOffset)

        assertThrows<ProtocolException> {
            Json.decodeFromString(
                BulkFileHeader.serializer(),
                """{"transferId":"$transferId","fileId":"$fileId","transferToken":"$token","size":10000,"sha256":"$hash","resumeOffset":null}"""
            )
        }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                BulkFileHeader.serializer(),
                """{"transferId":"$transferId","fileId":"$fileId","transferToken":"$token","size":10000,"sha256":"$hash","resumeOffset":-5}"""
            )
        }
        assertThrows<ProtocolException> {
            Json.decodeFromString(
                BulkFileHeader.serializer(),
                """{"transferId":"$transferId","fileId":"$fileId","transferToken":"$token","size":10000,"sha256":"$hash","resumeOffset":${ProtocolLimits.MAX_SAFE_INTEGER + 1}}"""
            )
        }
        assertThrows<ProtocolException> {
            lenientJson.decodeFromString(
                BulkFileHeader.serializer(),
                """{"transferId":"$transferId","fileId":"$fileId","transferToken":"$token","size":10000,"sha256":"$hash","extra":1}"""
            )
        }
    }

    @Test
    fun `LAN bulk transfer preserves partial on interrupt and resumes with verified sha-256`() {
        val data = ByteArray(128 * 1024) { (it * 13 and 0xff).toByte() }
        val sha = Sha256.hex(data)
        val source = directory.resolve("source.bin").also { Files.write(it, data) }
        val incomingDir = directory.resolve("incoming").also { Files.createDirectories(it) }

        val transferId = UUID.randomUUID().toString()
        val fileId = UUID.randomUUID().toString()
        val offer = FileOfferPayload(
            transferId,
            listOf(OfferedFile(fileId, "resumed.bin", data.size.toLong(), sha))
        )

        val macId = DeviceIdentity.generate()
        val phoneId = DeviceIdentity.generate()
        val macTrust = InMemoryTrustStore(listOf(trustedPeer(phoneId, DeviceOs.ANDROID)))
        val phoneTrust = InMemoryTrustStore(listOf(trustedPeer(macId, DeviceOs.MACOS)))

        val receiver = FileTransferService(incomingDir, chunkSize = 16 * 1024)
        receiver.registerOffer(offer)
        val senderService = FileTransferService(directory.resolve("sender"), chunkSize = 16 * 1024)
        val executor = Executors.newSingleThreadExecutor()

        try {
            TlsServer(macId, PeerVerification.Trusted(macTrust)).use { server ->
                // First attempt: interrupt mid-stream after sending 40 KiB.
                val firstToken = receiver.tokenStore.issue(transferId, fileId).token
                val firstFuture = executor.submit<Throwable?> {
                    try {
                        server.accept().use { conn ->
                            assertEquals(ChannelDiscriminator.BULK_FILE, conn.receiveChannel())
                            receiver.receiveFile(conn, preservePartialOnInterrupt = true)
                        }
                        null
                    } catch (error: Throwable) {
                        error
                    }
                }
                TlsClient.connect("127.0.0.1", server.port, phoneId, PeerVerification.Trusted(phoneTrust)).use { conn ->
                    conn.sendChannel(ChannelDiscriminator.BULK_FILE)
                    val header = BulkFileHeader(transferId, fileId, firstToken, data.size.toLong(), sha)
                    val headerBytes = header.canonicalJson().toByteArray(Charsets.UTF_8)
                    conn.send(FrameCodec.encodeLengthPrefix(headerBytes.size.toLong()) + headerBytes)
                    conn.send(data.copyOfRange(0, 40 * 1024))
                }
                val firstError = firstFuture.get(10, TimeUnit.SECONDS)
                assertTrue(firstError is FileTransferException.SizeMismatch)

                val savedOffset = receiver.partialOffset(transferId, fileId, data.size.toLong())
                assertEquals(40L * 1024, savedOffset)

                // Second attempt: resume from savedOffset and verify complete SHA-256.
                val secondToken = receiver.tokenStore.issue(transferId, fileId).token
                val progress = mutableListOf<Long>()
                val secondFuture = executor.submit<ReceivedFile> {
                    server.accept().use { conn ->
                        assertEquals(ChannelDiscriminator.BULK_FILE, conn.receiveChannel())
                        receiver.receiveFile(conn, preservePartialOnInterrupt = true)
                    }
                }
                TlsClient.connect("127.0.0.1", server.port, phoneId, PeerVerification.Trusted(phoneTrust)).use { conn ->
                    conn.sendChannel(ChannelDiscriminator.BULK_FILE)
                    val ack = senderService.sendFile(
                        source = source,
                        transferId = transferId,
                        fileId = fileId,
                        transferToken = secondToken,
                        sha256 = sha,
                        connection = conn,
                        resumeOffset = savedOffset,
                        onProgress = { progress.add(it) }
                    )
                    assertTrue(ack.ok)
                    assertEquals(sha, ack.sha256)
                }
                val received = secondFuture.get(10, TimeUnit.SECONDS)
                assertEquals(data.size.toLong(), received.size)
                assertEquals(sha, received.sha256)
                assertArrayEquals(data, Files.readAllBytes(received.path))
                assertFalse(Files.exists(receiver.partialPath(transferId, fileId)))
                assertTrue(progress.first() > savedOffset)
                assertEquals(data.size.toLong(), progress.last())
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `LAN hash mismatch deletes partial even when preservePartialOnInterrupt is true`() {
        val data = ByteArray(32 * 1024) { (it * 7 and 0xff).toByte() }
        val wrongHash = Sha256.hex("not-the-right-hash".toByteArray(Charsets.UTF_8))
        val incomingDir = directory.resolve("incoming-mismatch").also { Files.createDirectories(it) }

        val transferId = UUID.randomUUID().toString()
        val fileId = UUID.randomUUID().toString()
        val offer = FileOfferPayload(
            transferId,
            listOf(OfferedFile(fileId, "bad.bin", data.size.toLong(), wrongHash))
        )

        val macId = DeviceIdentity.generate()
        val phoneId = DeviceIdentity.generate()
        val macTrust = InMemoryTrustStore(listOf(trustedPeer(phoneId, DeviceOs.ANDROID)))
        val phoneTrust = InMemoryTrustStore(listOf(trustedPeer(macId, DeviceOs.MACOS)))

        val receiver = FileTransferService(incomingDir)
        receiver.registerOffer(offer)
        val token = receiver.tokenStore.issue(transferId, fileId).token
        val executor = Executors.newSingleThreadExecutor()

        try {
            TlsServer(macId, PeerVerification.Trusted(macTrust)).use { server ->
                val future = executor.submit<Throwable?> {
                    try {
                        server.accept().use { conn ->
                            assertEquals(ChannelDiscriminator.BULK_FILE, conn.receiveChannel())
                            receiver.receiveFile(conn, preservePartialOnInterrupt = true)
                        }
                        null
                    } catch (error: Throwable) {
                        error
                    }
                }
                TlsClient.connect("127.0.0.1", server.port, phoneId, PeerVerification.Trusted(phoneTrust)).use { conn ->
                    conn.sendChannel(ChannelDiscriminator.BULK_FILE)
                    val header = BulkFileHeader(transferId, fileId, token, data.size.toLong(), wrongHash)
                    val headerBytes = header.canonicalJson().toByteArray(Charsets.UTF_8)
                    conn.send(FrameCodec.encodeLengthPrefix(headerBytes.size.toLong()) + headerBytes)
                    conn.send(data)
                }
                val error = future.get(10, TimeUnit.SECONDS)
                assertTrue(error is FileTransferException.HashMismatch)
                assertFalse(Files.exists(receiver.partialPath(transferId, fileId)))
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `RelayFileReceiver suspends, resumes, aborts suspended partial, and prunes stale partials`() {
        val data = ByteArray(100_000) { (it * 17 and 0xff).toByte() }
        val sha = Sha256.hex(data)
        val transferId = UUID.randomUUID()
        val fileId = UUID.randomUUID()
        val offer = FileOfferPayload(
            transferId.toString(),
            listOf(OfferedFile(fileId.toString(), "relay.bin", data.size.toLong(), sha))
        )

        val receiver = RelayFileReceiver()
        receiver.registerOffer(offer)

        val split = 35_000
        assertNull(
            receiver.ingest(
                RelayFileChunk(transferId, fileId, 0L, false, data.copyOfRange(0, split)),
                directory
            )
        )
        receiver.suspend(transferId.toString())

        val offset = receiver.partialOffset(transferId, fileId, data.size.toLong(), directory)
        assertEquals(split.toLong(), offset)

        // Fresh receiver simulates process/session restart with the same .part file on disk.
        val resumedReceiver = RelayFileReceiver()
        resumedReceiver.registerOffer(offer)
        val completed = resumedReceiver.ingest(
            RelayFileChunk(transferId, fileId, offset, true, data.copyOfRange(split, data.size)),
            directory
        )!!
        assertEquals(data.size.toLong(), completed.size)
        assertEquals(sha, completed.sha256)
        assertArrayEquals(data, Files.readAllBytes(completed.path))
        assertFalse(Files.exists(RelayFileReceiver.partialPath(transferId, fileId, directory)))

        // Abort removes suspended partial files as well.
        val abortTransfer = UUID.randomUUID()
        val abortFile = UUID.randomUUID()
        val abortOffer = FileOfferPayload(
            abortTransfer.toString(),
            listOf(OfferedFile(abortFile.toString(), "abort.bin", 1024L, Sha256.hex(ByteArray(1024))))
        )
        receiver.registerOffer(abortOffer)
        receiver.ingest(RelayFileChunk(abortTransfer, abortFile, 0L, false, ByteArray(256)), directory)
        receiver.suspendAll()
        val abortPart = RelayFileReceiver.partialPath(abortTransfer, abortFile, directory)
        assertTrue(Files.exists(abortPart))
        receiver.abort(abortTransfer.toString())
        assertFalse(Files.exists(abortPart))

        // pruneStalePartials deletes only old .airbridge-part-*.part files.
        val stale = directory.resolve(".airbridge-part-${UUID.randomUUID()}-${UUID.randomUUID()}.part")
        val fresh = directory.resolve(".airbridge-part-${UUID.randomUUID()}-${UUID.randomUUID()}.part")
        Files.write(stale, byteArrayOf(1, 2, 3))
        Files.write(fresh, byteArrayOf(4, 5, 6))
        Files.setLastModifiedTime(stale, FileTime.fromMillis(System.currentTimeMillis() - 1_000_000L))
        receiver.pruneStalePartials(directory, maxAgeMillis = 900_000L)
        assertFalse(Files.exists(stale))
        assertTrue(Files.exists(fresh))
    }

    private fun trustedPeer(identity: DeviceIdentity, os: DeviceOs) = TrustedPeer(
        deviceId = identity.deviceId.toString(),
        certificateSha256 = identity.fingerprint,
        name = "Peer",
        os = os,
        pairedAt = 1L,
        lastSeenAt = 1L
    )
}
