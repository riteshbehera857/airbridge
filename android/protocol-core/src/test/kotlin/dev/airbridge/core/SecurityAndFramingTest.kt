package dev.airbridge.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import java.security.Security
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Comparator
import java.util.UUID

/** Deterministic, thread-safe clock for expiry tests. */
class ManualClock(start: Long = 1_800_000_000_000L) {
    @Volatile
    var now: Long = start
        private set

    fun advance(millis: Long) {
        now += millis
    }
}

private fun deleteRecursively(directory: Path) {
    if (!Files.exists(directory)) return
    Files.walk(directory).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
}

// MARK: - 1. Path traversal & collisions

class FilenameSanitizerTest {
    @Test
    fun `traversal and separators are stripped`() {
        assertEquals("passwd", FilenameSanitizer.sanitize("../../etc/passwd"))
        assertEquals("evil.exe", FilenameSanitizer.sanitize("..\\..\\Windows\\System32\\evil.exe"))
        assertEquals("file.txt", FilenameSanitizer.sanitize("/absolute/path/file.txt"))
        assertEquals(
            "report.pdf",
            FilenameSanitizer.sanitize("C:\\Users\\ritesh\\Desktop\\report.pdf")
        )
        assertEquals("unnamed_file", FilenameSanitizer.sanitize(".."))
        assertEquals("unnamed_file", FilenameSanitizer.sanitize("."))
        assertEquals("unnamed_file", FilenameSanitizer.sanitize(""))
        assertEquals("unnamed_file", FilenameSanitizer.sanitize("..."))
        assertEquals("unnamed_file", FilenameSanitizer.sanitize("   "))
    }

    @Test
    fun `control characters, NUL and bidi overrides are removed`() {
        assertEquals("foobar.txt", FilenameSanitizer.sanitize("foo\u0000bar.txt"))
        assertEquals("invoice.exe", FilenameSanitizer.sanitize("in\u202Evoice.exe"))
        assertEquals("abc.txt", FilenameSanitizer.sanitize("a\u2066b\u2069c.txt"))
        assertEquals("linebreak.txt", FilenameSanitizer.sanitize("line\nbreak.txt"))
    }

    @Test
    fun `leading and trailing dots and whitespace`() {
        assertEquals("hidden", FilenameSanitizer.sanitize(".hidden"))
        assertEquals(
            ".hidden",
            FilenameSanitizer.sanitize(".hidden", stripsLeadingDots = false)
        )
        assertEquals("notes.txt", FilenameSanitizer.sanitize("notes.txt."))
        assertEquals("spaced", FilenameSanitizer.sanitize("  spaced  "))
        assertEquals("hidden", FilenameSanitizer.sanitize(" .hidden. "))
    }

    @Test
    fun `windows reserved device names are prefixed`() {
        for (name in listOf("CON", "con", "PRN", "aux", "NUL", "COM1", "com9", "LPT1")) {
            val sanitized = FilenameSanitizer.sanitize(name)
            assertTrue(sanitized.startsWith("_"), "$name -> $sanitized")
        }
        assertEquals("_CON.txt", FilenameSanitizer.sanitize("CON.txt"))
        assertEquals("_COM1.log", FilenameSanitizer.sanitize("COM1.log"))
        assertEquals("CONSOLE.txt", FilenameSanitizer.sanitize("CONSOLE.txt"))
        assertEquals("COM10.txt", FilenameSanitizer.sanitize("COM10.txt"))
    }

    @Test
    fun `long names are truncated to 255 UTF-8 bytes keeping the extension`() {
        val long = "a".repeat(400) + ".txt"
        val sanitized = FilenameSanitizer.sanitize(long)
        assertTrue(sanitized.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(sanitized.endsWith(".txt"))

        val emoji = "😀".repeat(100) + ".png"
        val sanitizedEmoji = FilenameSanitizer.sanitize(emoji)
        assertTrue(sanitizedEmoji.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(sanitizedEmoji.endsWith(".png"))
        assertFalse(sanitizedEmoji.contains("\uFFFD"), "must not split a UTF-8 scalar")
    }

    @Test
    fun `collisions resolve as name (1) ext`() {
        val directory = Files.createTempDirectory("airbridge-collision-")
        try {
            val first = FilenameSanitizer.availablePath("file.txt", directory)
            assertEquals("file.txt", first.fileName.toString())
            Files.writeString(first, "1")

            val second = FilenameSanitizer.availablePath("file.txt", directory)
            assertEquals("file (1).txt", second.fileName.toString())
            Files.writeString(second, "2")

            val third = FilenameSanitizer.availablePath("file.txt", directory)
            assertEquals("file (2).txt", third.fileName.toString())

            val archive = FilenameSanitizer.availablePath("archive.tar.gz", directory)
            assertEquals("archive.tar.gz", archive.fileName.toString())
            Files.writeString(archive, "3")
            val archive2 = FilenameSanitizer.availablePath("archive.tar.gz", directory)
            assertEquals("archive.tar (1).gz", archive2.fileName.toString())
        } finally {
            deleteRecursively(directory)
        }
    }

    @Test
    fun `resolved destination stays inside the chosen directory`() {
        val directory = Path.of("/tmp/airbridge-destination")
        for (raw in listOf("../../etc/passwd", "..\\..\\evil.exe", "/etc/shadow", "..", "CON")) {
            val resolved = FilenameSanitizer.availablePath(
                FilenameSanitizer.sanitize(raw),
                directory
            )
            assertEquals(directory, resolved.parent)
            assertFalse(resolved.fileName.toString().contains("/"))
        }
    }
}

// MARK: - 2. Clipboard echo suppression

class ClipboardEchoGuardTest {
    @Test
    fun `remote text is suppressed only inside the TTL window`() {
        val clock = ManualClock()
        val guardEcho = ClipboardEchoGuard(ttlMillis = 5_000, clock = { clock.now })

        guardEcho.record("remote text")
        assertTrue(guardEcho.shouldSuppress("remote text"))
        assertFalse(guardEcho.shouldSuppress("other text"))

        clock.advance(4_900)
        assertTrue(guardEcho.shouldSuppress("remote text"))

        clock.advance(200)
        assertFalse(guardEcho.shouldSuppress("remote text"))
    }

    @Test
    fun `entries are bounded by capacity, newest kept`() {
        val clock = ManualClock()
        val guardEcho = ClipboardEchoGuard(ttlMillis = 60_000, capacity = 4, clock = { clock.now })
        repeat(20) { index ->
            guardEcho.record("text-$index")
            clock.advance(100)
        }
        assertEquals(4, guardEcho.count)
        assertTrue(guardEcho.shouldSuppress("text-19"))
        assertFalse(guardEcho.shouldSuppress("text-0"))
    }

    @Test
    fun `hash-based API matches text API`() {
        val clock = ManualClock()
        val guardEcho = ClipboardEchoGuard(clock = { clock.now })
        val hash = guardEcho.record("shared")
        assertEquals(Sha256.hex("shared"), hash)
        assertTrue(guardEcho.shouldSuppressHash(hash))
        guardEcho.reset()
        assertFalse(guardEcho.shouldSuppressHash(hash))
    }
}

// MARK: - 3. Framing failures

class FrameCodecTest {
    @Test
    fun `length zero is rejected`() {
        assertThrows<FrameCodecException.ZeroLength> {
            FrameCodec.decodeFrame(byteArrayOf(0, 0, 0, 0))
        }
        assertThrows<FrameCodecException.ZeroLength> {
            FrameCodec.encodeFrame(ByteArray(0))
        }
    }

    @Test
    fun `lengths above 1 MiB are rejected`() {
        val oversized = FrameCodec.MAX_CONTROL_FRAME_SIZE + 1
        val prefix = FrameCodec.encodeLengthPrefix(oversized.toLong())
        val error = assertThrows<FrameCodecException.FrameTooLarge> {
            FrameCodec.decodeFrame(prefix)
        }
        assertEquals(oversized.toLong(), error.length)
        assertThrows<FrameCodecException.FrameTooLarge> {
            FrameCodec.encodeFrame(ByteArray(oversized))
        }
        // Exactly 1 MiB is allowed.
        val maxFrame = FrameCodec.encodeFrame(ByteArray(FrameCodec.MAX_CONTROL_FRAME_SIZE))
        assertEquals(FrameCodec.MAX_CONTROL_FRAME_SIZE + 4, maxFrame.size)
    }

    @Test
    fun `truncated prefix and payload are rejected`() {
        val prefixError = assertThrows<FrameCodecException.Truncated> {
            FrameCodec.decodeFrame(byteArrayOf(0, 0))
        }
        assertEquals(4, prefixError.expected)
        assertEquals(2, prefixError.actual)

        // Prefix declares 100 payload bytes, only 10 are present.
        val partial = FrameCodec.encodeLengthPrefix(100) + ByteArray(10)
        val payloadError = assertThrows<FrameCodecException.Truncated> {
            FrameCodec.decodeFrame(partial)
        }
        assertEquals(104, payloadError.expected)
        assertEquals(14, payloadError.actual)
    }

    @Test
    fun `incremental decoder handles split and coalesced frames`() {
        val frameA = FrameCodec.encodeFrame("hello")
        val frameB = FrameCodec.encodeFrame("world")
        val decoder = FrameDecoder()
        decoder.append(frameA.copyOfRange(0, 3))
        assertNull(decoder.nextFrame())
        decoder.append(frameA.copyOfRange(3, frameA.size) + frameB)
        assertArrayEquals("hello".toByteArray(), decoder.nextFrame())
        assertArrayEquals("world".toByteArray(), decoder.nextFrame())
        assertNull(decoder.nextFrame())
        decoder.finish()
    }

    @Test
    fun `finish rejects a buffered partial frame`() {
        val frame = FrameCodec.encodeFrame("hello")
        val decoder = FrameDecoder()
        decoder.append(frame.copyOfRange(0, frame.size - 2))
        assertThrows<FrameCodecException> { decoder.finish() }
    }

    @Test
    fun `channel discriminator values`() {
        assertEquals(0x01.toByte(), ChannelDiscriminator.CONTROL.value)
        assertEquals(0x02.toByte(), ChannelDiscriminator.BULK_FILE.value)
        assertNull(ChannelDiscriminator.fromByte(0x03))
    }
}

// MARK: - 4. Pairing failures

class PairingSessionTest {
    private val token = "0123456789abcdef0123456789abcdef"
    private val fingerprint = "ab".repeat(32)
    private val presented = "cd".repeat(32)

    private fun makePeer(certificate: String) = TrustedPeer(
        deviceId = UUID.randomUUID().toString(),
        certificateSha256 = certificate,
        name = "Peer",
        os = DeviceOs.ANDROID,
        pairedAt = 1,
        lastSeenAt = 1
    )

    private fun makeSession(clock: ManualClock) = PairingSession(
        deviceId = UUID.randomUUID().toString(),
        token = token,
        clock = { clock.now }
    )

    @Test
    fun `wrong token is rejected and leaves the TrustStore untouched`() {
        val clock = ManualClock()
        val session = makeSession(clock)
        val store = InMemoryTrustStore()
        val peer = makePeer(presented)

        assertThrows<PairingException.InvalidToken> {
            session.completePairing(
                peer,
                "f".repeat(32),
                presented,
                presented,
                store
            )
        }
        assertTrue(store.allPeers().isEmpty())
    }

    @Test
    fun `expired token is rejected and leaves the TrustStore untouched`() {
        val clock = ManualClock()
        val session = makeSession(clock)
        val store = InMemoryTrustStore()
        val peer = makePeer(presented)

        clock.advance(PairingSession.TOKEN_LIFETIME_MILLIS + 1)
        assertThrows<PairingException.Expired> {
            session.completePairing(peer, token, presented, presented, store)
        }
        assertTrue(store.allPeers().isEmpty())
    }

    @Test
    fun `claimed fingerprint must match the presented certificate`() {
        val clock = ManualClock()
        val session = makeSession(clock)
        val store = InMemoryTrustStore()
        val peer = makePeer(presented)

        assertThrows<PairingException.FingerprintMismatch> {
            session.completePairing(peer, token, fingerprint, presented, store)
        }
        assertTrue(store.allPeers().isEmpty())
    }

    @Test
    fun `peer entry fingerprint must match the presented certificate`() {
        val clock = ManualClock()
        val session = makeSession(clock)
        val store = InMemoryTrustStore()
        val peer = makePeer(fingerprint)

        assertThrows<PairingException.FingerprintMismatch> {
            session.completePairing(peer, token, presented, presented, store)
        }
        assertTrue(store.allPeers().isEmpty())
    }

    @Test
    fun `successful pairing stores the peer exactly once`() {
        val clock = ManualClock()
        val session = makeSession(clock)
        val store = InMemoryTrustStore()
        val peer = makePeer(presented)

        val saved = session.completePairing(peer, token, presented, presented, store)
        assertEquals(peer, saved)
        assertEquals(listOf(peer), store.allPeers())

        // Token is single use.
        assertThrows<PairingException.SessionInactive> {
            session.completePairing(peer, token, presented, presented, store)
        }
        assertEquals(listOf(peer), store.allPeers())
    }

    @Test
    fun `constant-time comparison semantics`() {
        assertTrue(SecureCompare.equals("abc", "abc"))
        assertFalse(SecureCompare.equals("abc", "abd"))
        assertFalse(SecureCompare.equals("abc", "ab"))
        assertTrue(SecureCompare.equals("", ""))
    }
}

// MARK: - Trust store persistence

class TrustStoreTest {
    private fun makePeer(certificate: String = "ab".repeat(32)) = TrustedPeer(
        deviceId = UUID.randomUUID().toString(),
        certificateSha256 = certificate,
        name = "Pixel",
        os = DeviceOs.ANDROID,
        pairedAt = 10,
        lastSeenAt = 10
    )

    @Test
    fun `file trust store persists, reloads and removes entries`() {
        val directory = Files.createTempDirectory("airbridge-trust-")
        try {
            val store = FileTrustStore.inDirectory(directory)
            val peer = makePeer()
            assertTrue(store.allPeers().isEmpty())
            store.save(peer)
            assertEquals(peer, store.peer(peer.deviceId))
            assertTrue(store.isTrusted(peer.deviceId, peer.certificateSha256))
            assertFalse(store.isTrusted(peer.deviceId, "cd".repeat(32)))

            // A fresh instance sees the persisted value.
            val reloaded = FileTrustStore.inDirectory(directory)
            assertEquals(listOf(peer), reloaded.allPeers())

            reloaded.updateLastSeen(peer.deviceId, 99)
            assertEquals(99, store.peer(peer.deviceId)?.lastSeenAt)

            val permissions = Files.getPosixFilePermissions(store.file)
            assertEquals("rw-------", PosixFilePermissions.toString(permissions))

            reloaded.remove(peer.deviceId)
            assertTrue(store.allPeers().isEmpty())
        } finally {
            deleteRecursively(directory)
        }
    }

    @Test
    fun `corrupted trust store files throw`() {
        val directory = Files.createTempDirectory("airbridge-trust-bad-")
        try {
            val store = FileTrustStore.inDirectory(directory)
            Files.writeString(store.file, "not json")
            assertThrows<TrustStoreException> { store.allPeers() }
        } finally {
            deleteRecursively(directory)
        }
    }

    @Test
    fun `trust store files with malformed UTF-8 are corrupted`() {
        val directory = Files.createTempDirectory("airbridge-trust-utf8-")
        try {
            val store = FileTrustStore.inDirectory(directory)
            store.save(makePeer().copy(name = "Mac~"))
            val bytes = Files.readAllBytes(store.file)
            bytes[bytes.indexOf('~'.code.toByte())] = 0xFF.toByte()
            Files.write(store.file, bytes)
            assertThrows<TrustStoreException.CorruptedFile> { store.allPeers() }
        } finally {
            deleteRecursively(directory)
        }
    }

    @Test
    fun `in-memory trust store behaves like the file store`() {
        val store = InMemoryTrustStore()
        val peer = makePeer()
        store.save(peer)
        assertEquals(listOf(peer), store.allPeers())
        assertEquals(peer, store.peerByCertificate(peer.certificateSha256))
        store.remove(peer.deviceId)
        assertTrue(store.allPeers().isEmpty())
    }
}

// MARK: - Device identity

class DeviceIdentityTest {
    @Test
    fun `self-signed certificate is X509 v3 with a matching fingerprint`() {
        val identity = DeviceIdentity.generate()
        assertEquals(64, identity.fingerprint.length)
        assertEquals(Sha256.hex(identity.certificate.encoded), identity.fingerprint)
        assertEquals(identity.fingerprint.take(16), identity.fingerprintPrefix)

        val certificate = identity.certificate
        certificate.checkValidity()
        certificate.verify(identity.publicKey)
        assertEquals(3, certificate.version)
        assertTrue(
            certificate.subjectX500Principal.name.contains(identity.deviceId.toString())
        )
        assertTrue(certificate.extendedKeyUsage.contains("1.3.6.1.5.5.7.3.1")) // serverAuth
        assertTrue(certificate.extendedKeyUsage.contains("1.3.6.1.5.5.7.3.2")) // clientAuth
    }

    @Test
    fun `identity survives a PKCS12 round trip`() {
        val directory = Files.createTempDirectory("airbridge-identity-")
        try {
            val path = directory.resolve("identity.p12")
            val password = "test-password".toCharArray()
            val identity = DeviceIdentity.generate()
            identity.savePkcs12(path, password)

            val loaded = DeviceIdentity.loadPkcs12(path, password)
            assertEquals(identity.deviceId, loaded.deviceId)
            assertArrayEquals(identity.certificate.encoded, loaded.certificate.encoded)
            assertEquals(identity.fingerprint, loaded.fingerprint)
            assertArrayEquals(identity.publicKey.encoded, loaded.publicKey.encoded)
        } finally {
            deleteRecursively(directory)
        }
    }

    @Test
    fun `generate does not rely on a registered BC provider and survives a PKCS#12 round trip`() {
        val original = Security.getProvider("BC")
        if (original != null) Security.removeProvider("BC")
        try {
            val identity = DeviceIdentity.generate()
            assertNotNull(identity)

            val password = "roundtrip-password".toCharArray()
            val bytes = identity.toPkcs12(password)
            val loaded = DeviceIdentity.fromPkcs12(bytes, password)
            assertEquals(identity.deviceId, loaded.deviceId)
            assertArrayEquals(identity.certificate.encoded, loaded.certificate.encoded)
            assertEquals(identity.fingerprint, loaded.fingerprint)
        } finally {
            if (original != null) Security.addProvider(original)
        }
    }

    @Test
    fun `invalid PKCS#12 data is rejected`() {
        assertThrows<DeviceIdentityException> {
            DeviceIdentity.fromPkcs12("not a p12".toByteArray(), CharArray(0))
        }
    }
}

// MARK: - 5. OTP precision

class OtpPrecisionTest {
    @Test
    fun `currency and order prefixes reject the candidate`() {
        assertNull(OtpExtractor.extract("Your code is \$1234"))
        assertNull(OtpExtractor.extract("#987654 is your order code"))
    }

    @Test
    fun `non-OTP numbers without keywords are ignored`() {
        assertNull(OtpExtractor.extract("Meeting in 2026 at 14:30"))
        assertNull(OtpExtractor.extract("Call me at 555-0199"))
        assertNull(OtpExtractor.extract("Flight AA1299 boards at gate 18"))
        assertNull(OtpExtractor.extract("123456789")) // 9 digits
        assertNull(OtpExtractor.extract("code"))
    }

    @Test
    fun `keyword forms and separators`() {
        assertEquals("1234", OtpExtractor.extract("Your PIN is 1234"))
        assertEquals("998877", OtpExtractor.extract("2FA code: 998877"))
        assertEquals("1234", OtpExtractor.extract("code 12 34"))
        assertEquals("1234", OtpExtractor.extract("login code 12-34"))
        assertEquals("87654321", OtpExtractor.extract("Passcode 87654321"))
    }

    @Test
    fun `nearest keyword wins, ties by earliest position`() {
        assertEquals("1111", OtpExtractor.extract("code 1111 and 2222"))
        assertEquals("2222", OtpExtractor.extract("1111 and code 2222"))
    }
}
