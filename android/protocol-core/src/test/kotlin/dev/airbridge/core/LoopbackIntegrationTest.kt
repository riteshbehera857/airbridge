package dev.airbridge.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private fun deleteTree(directory: Path) {
    if (!Files.exists(directory)) return
    Files.walk(directory).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
}

/** State written by the server thread and read by the test thread. */
private class ServerProbe {
    @Volatile
    var channel: ChannelDiscriminator? = null

    @Volatile
    var peerFingerprint: String? = null

    @Volatile
    var error: String? = null

    val received = CopyOnWriteArrayList<ControlEnvelope>()
    val clipboardTexts = CopyOnWriteArrayList<String>()
}

class LoopbackIntegrationTest {
    // MARK: Pairing, ping/pong, clipboard

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun `pairing handshake, ping pong and clipboard_set over real TLS`() {
        val hostIdentity = DeviceIdentity.generate()
        val clientIdentity = DeviceIdentity.generate()
        val trustStore = InMemoryTrustStore()
        val session = PairingSession(deviceId = hostIdentity.deviceId.toString())
        val probe = ServerProbe()

        TlsServer(hostIdentity, PeerVerification.Pairing(null)).use { listener ->
            val port = listener.port
            val serverThread = thread {
                try {
                    listener.accept().use { connection ->
                        probe.channel = connection.receiveChannel()
                        probe.peerFingerprint = connection.peerCertificateFingerprint

                        val requestEnvelope = connection.receiveEnvelope(10_000)
                        val request = requestEnvelope.payload as? PairRequestPayload
                            ?: throw ProtocolException("expected pair_request")
                        val presented = connection.peerCertificateFingerprint
                            ?: throw TlsTransportException.MissingPeerCertificate()
                        val peer = TrustedPeer(
                            deviceId = request.deviceId,
                            certificateSha256 = request.fp,
                            name = request.name,
                            os = request.os,
                            pairedAt = 1,
                            lastSeenAt = 1
                        )
                        session.completePairing(
                            peer = peer,
                            candidateToken = request.token,
                            claimedFingerprint = request.fp,
                            presentedFingerprint = presented,
                            trustStore = trustStore
                        )
                        connection.send(
                            ControlEnvelope.create(
                                PairAcceptPayload(
                                    deviceId = hostIdentity.deviceId.toString(),
                                    name = "Test Host",
                                    os = DeviceOs.MACOS,
                                    fp = hostIdentity.fingerprint
                                )
                            )
                        )

                        while (true) {
                            val envelope = connection.receiveEnvelope()
                            probe.received.add(envelope)
                            when (val payload = envelope.payload) {
                                is PingPayload -> connection.send(
                                    ControlEnvelope.create(PongPayload(payload.nonce))
                                )

                                is ClipboardSetPayload -> {
                                    check(payload.hasValidHash()) { "clipboard hash mismatch" }
                                    probe.clipboardTexts.add(payload.text)
                                }

                                else -> Unit
                            }
                        }
                    }
                } catch (error: Exception) {
                    probe.error = error.toString()
                }
            }

            TlsClient.connect(
                "127.0.0.1",
                port,
                clientIdentity,
                PeerVerification.Pairing(hostIdentity.fingerprint)
            ).use { client ->
                client.sendChannel(ChannelDiscriminator.CONTROL)
                client.send(
                    ControlEnvelope.create(
                        PairRequestPayload(
                            deviceId = clientIdentity.deviceId.toString(),
                            name = "Test Client",
                            os = DeviceOs.ANDROID,
                            fp = clientIdentity.fingerprint,
                            token = session.token
                        )
                    )
                )

                val accept = client.receiveEnvelope(10_000)
                val accepted = accept.payload as? PairAcceptPayload
                    ?: throw ProtocolException("expected pair_accept")
                assertEquals(hostIdentity.deviceId.toString(), accepted.deviceId)
                assertEquals(hostIdentity.fingerprint, accepted.fp)
                assertEquals(
                    clientIdentity.fingerprint,
                    trustStore.peer(clientIdentity.deviceId.toString())?.certificateSha256
                )

                val nonce = "loopback-nonce"
                client.send(ControlEnvelope.create(PingPayload(nonce)))
                val pong = client.receiveEnvelope(10_000)
                assertEquals(nonce, (pong.payload as PongPayload).nonce)

                val clipboardText = "clipboard from loopback"
                client.send(
                    ControlEnvelope.create(
                        ClipboardSetPayload(clipboardText, Sha256.hex(clipboardText))
                    )
                )
                // Round-trip a ping to know the server processed the clipboard frame.
                client.send(ControlEnvelope.create(PingPayload("sync")))
                client.receiveEnvelope(10_000)

                assertNull(probe.error, "server error: ${probe.error}")
                assertEquals(ChannelDiscriminator.CONTROL, probe.channel)
                assertEquals(clientIdentity.fingerprint, probe.peerFingerprint)
                assertEquals(listOf(clipboardText), probe.clipboardTexts)
                assertEquals(3, probe.received.size)
            }
            serverThread.join(5_000)
        }
    }

    // MARK: Bulk 0x02

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun `bulk 0x02 file transfer streams, verifies SHA-256 and sanitizes the name`() {
        val hostIdentity = DeviceIdentity.generate()
        val clientIdentity = DeviceIdentity.generate()
        val destination = Files.createTempDirectory("airbridge-bulk-")
        val source = Files.createTempFile("airbridge-source-", ".bin")
        try {
            val contents = ByteArray(300_000) { (it % 251).toByte() }
            Files.write(source, contents)
            val sourceHash = Sha256.hex(contents)

            // An existing file forces the collision suffix.
            Files.writeString(destination.resolve("My File.txt"), "existing")

            val transferId = UUID.randomUUID().toString()
            val fileId = UUID.randomUUID().toString()
            val offered = OfferedFile(
                fileId = fileId,
                name = "../../My File.txt",
                size = contents.size.toLong(),
                sha256 = sourceHash
            )
            val service = FileTransferService(destination)
            service.registerOffer(FileOfferPayload(transferId, listOf(offered)))
            val token = service.tokenStore.issue(transferId, fileId)

            val receivedFuture = CompletableFuture<ReceivedFile>()
            TlsServer(
                hostIdentity,
                PeerVerification.Pairing(clientIdentity.fingerprint)
            ).use { listener ->
                val port = listener.port
                val serverThread = thread {
                    try {
                        listener.accept().use { connection ->
                            val channel = connection.receiveChannel()
                            if (channel != ChannelDiscriminator.BULK_FILE) {
                                throw TlsTransportException.InvalidChannel(channel.value.toInt())
                            }
                            receivedFuture.complete(service.receiveFile(connection))
                        }
                    } catch (error: Throwable) {
                        receivedFuture.completeExceptionally(error)
                    }
                }

                TlsClient.connect(
                    "127.0.0.1",
                    port,
                    clientIdentity,
                    PeerVerification.Pairing(hostIdentity.fingerprint)
                ).use { client ->
                    client.sendChannel(ChannelDiscriminator.BULK_FILE)
                    val ack = service.sendFile(
                        source = source,
                        transferId = transferId,
                        fileId = fileId,
                        transferToken = token.token,
                        connection = client
                    )
                    assertTrue(ack.ok)
                    assertEquals(sourceHash, ack.sha256)
                }

                val received = receivedFuture.get(30, TimeUnit.SECONDS)
                assertEquals(sourceHash, received.sha256)
                assertEquals(contents.size.toLong(), received.size)
                assertEquals("My File (1).txt", received.path.fileName.toString())
                assertEquals(destination, received.path.parent)
                assertArrayEquals(contents, Files.readAllBytes(received.path))
                serverThread.join(5_000)
            }

            val leftovers = Files.list(destination).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".part") }.count()
            }
            assertEquals(0L, leftovers)
        } finally {
            deleteTree(destination)
            Files.deleteIfExists(source)
        }
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun `receiveEnvelope skips envelopes with an unknown type`() {
        val hostIdentity = DeviceIdentity.generate()
        val clientIdentity = DeviceIdentity.generate()
        val receivedFuture = CompletableFuture<ControlEnvelope>()

        TlsServer(
            hostIdentity,
            PeerVerification.Pairing(clientIdentity.fingerprint)
        ).use { listener ->
            val port = listener.port
            val serverThread = thread {
                try {
                    listener.accept().use { connection ->
                        connection.receiveChannel()
                        receivedFuture.complete(connection.receiveEnvelope(10_000))
                    }
                } catch (error: Throwable) {
                    receivedFuture.completeExceptionally(error)
                }
            }

            TlsClient.connect(
                "127.0.0.1",
                port,
                clientIdentity,
                PeerVerification.Pairing(hostIdentity.fingerprint)
            ).use { client ->
                client.sendChannel(ChannelDiscriminator.CONTROL)
                val unknown =
                    """{"v":1,"id":"00000000-0000-4000-8000-000000000099","ts":1797465600099,"type":"future_packet","payload":{}}"""
                client.sendControl(unknown.toByteArray(Charsets.UTF_8))
                client.send(ControlEnvelope.create(PingPayload("after-unknown")))
            }

            val received = receivedFuture.get(10, TimeUnit.SECONDS)
            assertEquals("after-unknown", (received.payload as PingPayload).nonce)
            serverThread.join(5_000)
        }
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun `a second file is still accepted when the first took longer than a token lifetime`() {
        val hostIdentity = DeviceIdentity.generate()
        val clientIdentity = DeviceIdentity.generate()
        val sources = Files.createTempDirectory("airbridge-two-files-src-")
        val destination = Files.createTempDirectory("airbridge-two-files-")
        try {
            val contents = linkedMapOf(
                "slow.bin" to ByteArray(200_000) { 0x5A },
                "next.bin" to "next".toByteArray()
            )
            val files = contents.map { (name, bytes) ->
                Files.write(sources.resolve(name), bytes)
                OfferedFile(
                    fileId = UUID.randomUUID().toString(),
                    name = name,
                    size = bytes.size.toLong(),
                    sha256 = Sha256.hex(bytes)
                )
            }

            val clock = ManualClock()
            val service = FileTransferService(
                destination,
                TransferTokenStore { clock.now },
                chunkSize = 64 * 1024
            )
            val transferId = UUID.randomUUID().toString()
            service.registerOffer(FileOfferPayload(transferId, files))
            val issuedAt = clock.now
            val tokens = files.map { service.tokenStore.issue(transferId, it.fileId) }

            TlsServer(
                hostIdentity,
                PeerVerification.Pairing(clientIdentity.fingerprint)
            ).use { listener ->
                val serverThread = thread {
                    repeat(files.size) {
                        // A refusal reaches the sender as a failed ack, which fails the test there.
                        runCatching {
                            listener.accept().use { connection ->
                                connection.receiveChannel()
                                // The first file needs at least four 64 KiB chunks: 80 s or more.
                                service.receiveFile(
                                    connection,
                                    onProgress = { clock.advance(20_000) }
                                )
                            }
                        }
                    }
                }

                for ((file, token) in files.zip(tokens)) {
                    if (file.name == "next.bin") assertTrue(clock.now - issuedAt > 60_000)
                    TlsClient.connect(
                        "127.0.0.1",
                        listener.port,
                        clientIdentity,
                        PeerVerification.Pairing(hostIdentity.fingerprint)
                    ).use { client ->
                        client.sendChannel(ChannelDiscriminator.BULK_FILE)
                        val ack = service.sendFile(
                            source = sources.resolve(file.name),
                            transferId = transferId,
                            fileId = file.fileId,
                            transferToken = token.token,
                            sha256 = file.sha256,
                            connection = client
                        )
                        assertTrue(ack.ok)
                    }
                    assertArrayEquals(
                        contents.getValue(file.name),
                        Files.readAllBytes(destination.resolve(file.name))
                    )
                }
                serverThread.join(5_000)
            }
        } finally {
            deleteTree(sources)
            deleteTree(destination)
        }
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun `bulk transfer with a mismatched hash deletes the partial file`() {
        val hostIdentity = DeviceIdentity.generate()
        val clientIdentity = DeviceIdentity.generate()
        val destination = Files.createTempDirectory("airbridge-bulk-bad-")
        val source = Files.createTempFile("airbridge-source-bad-", ".bin")
        try {
            val contents = "hash mismatch contents".toByteArray()
            Files.write(source, contents)

            val transferId = UUID.randomUUID().toString()
            val fileId = UUID.randomUUID().toString()
            val offered = OfferedFile(
                fileId = fileId,
                name = "bad.bin",
                size = contents.size.toLong(),
                sha256 = Sha256.hex(contents)
            )
            val service = FileTransferService(destination)
            service.registerOffer(FileOfferPayload(transferId, listOf(offered)))
            val token = service.tokenStore.issue(transferId, fileId)

            val receivedFuture = CompletableFuture<ReceivedFile>()
            TlsServer(
                hostIdentity,
                PeerVerification.Pairing(clientIdentity.fingerprint)
            ).use { listener ->
                val port = listener.port
                val serverThread = thread {
                    try {
                        listener.accept().use { connection ->
                            connection.receiveChannel()
                            receivedFuture.complete(service.receiveFile(connection))
                        }
                    } catch (error: Throwable) {
                        receivedFuture.completeExceptionally(error)
                    }
                }

                TlsClient.connect(
                    "127.0.0.1",
                    port,
                    clientIdentity,
                    PeerVerification.Pairing(hostIdentity.fingerprint)
                ).use { client ->
                    client.sendChannel(ChannelDiscriminator.BULK_FILE)
                    assertThrows<FileTransferException.PeerRejected> {
                        service.sendFile(
                            source = source,
                            transferId = transferId,
                            fileId = fileId,
                            transferToken = token.token,
                            sha256 = "00".repeat(32),
                            connection = client
                        )
                    }
                }

                // The receiver rejects the header hash against the offer and writes nothing.
                val failure = assertThrows<ExecutionException> {
                    receivedFuture.get(30, TimeUnit.SECONDS)
                }
                assertTrue(failure.cause is FileTransferException)
                serverThread.join(5_000)
            }

            val files = Files.list(destination).use { stream ->
                stream.map { it.fileName.toString() }.toList()
            }
            assertTrue(files.isEmpty(), "partial files must be deleted, found $files")
        } finally {
            deleteTree(destination)
            Files.deleteIfExists(source)
        }
    }
}
