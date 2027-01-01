import AppKit
import Foundation
import Security
import Testing
@testable import AirBridgeCore

// MARK: - 1. Path traversal & collisions

@Suite("Filename sanitization")
struct FilenameSanitizerTests {
    @Test("Traversal and separators are stripped")
    func traversal() {
        #expect(FilenameSanitizer.sanitize("../../etc/passwd") == "passwd")
        #expect(FilenameSanitizer.sanitize("..\\..\\Windows\\System32\\evil.exe") == "evil.exe")
        #expect(FilenameSanitizer.sanitize("/absolute/path/file.txt") == "file.txt")
        #expect(FilenameSanitizer.sanitize("C:\\Users\\ritesh\\Desktop\\report.pdf") == "report.pdf")
        #expect(FilenameSanitizer.sanitize("..") == "unnamed_file")
        #expect(FilenameSanitizer.sanitize(".") == "unnamed_file")
        #expect(FilenameSanitizer.sanitize("") == "unnamed_file")
        #expect(FilenameSanitizer.sanitize("...") == "unnamed_file")
        #expect(FilenameSanitizer.sanitize("   ") == "unnamed_file")
    }

    @Test("Control characters, NUL and bidi overrides are removed")
    func controls() {
        #expect(FilenameSanitizer.sanitize("foo\0bar.txt") == "foobar.txt")
        #expect(FilenameSanitizer.sanitize("in\u{202E}voice.exe") == "invoice.exe")
        #expect(FilenameSanitizer.sanitize("a\u{2066}b\u{2069}c.txt") == "abc.txt")
        #expect(FilenameSanitizer.sanitize("line\nbreak.txt") == "linebreak.txt")
    }

    @Test("Leading/trailing dots and whitespace")
    func dots() {
        #expect(FilenameSanitizer.sanitize(".hidden") == "hidden")
        #expect(FilenameSanitizer.sanitize(".hidden", stripsLeadingDots: false) == ".hidden")
        #expect(FilenameSanitizer.sanitize("notes.txt.") == "notes.txt")
        #expect(FilenameSanitizer.sanitize("  spaced  ") == "spaced")
        #expect(FilenameSanitizer.sanitize(" .hidden. ") == "hidden")
    }

    @Test("Windows reserved device names are prefixed")
    func reservedNames() {
        for name in ["CON", "con", "PRN", "aux", "NUL", "COM1", "com9", "LPT1"] {
            let sanitized = FilenameSanitizer.sanitize(name)
            #expect(sanitized.hasPrefix("_"), "\(name) -> \(sanitized)")
        }
        #expect(FilenameSanitizer.sanitize("CON.txt") == "_CON.txt")
        #expect(FilenameSanitizer.sanitize("COM1.log") == "_COM1.log")
        #expect(FilenameSanitizer.sanitize("CONSOLE.txt") == "CONSOLE.txt")
        #expect(FilenameSanitizer.sanitize("COM10.txt") == "COM10.txt")
    }

    @Test("Long names are truncated to 255 UTF-8 bytes, keeping the extension")
    func truncation() {
        let long = String(repeating: "a", count: 400) + ".txt"
        let sanitized = FilenameSanitizer.sanitize(long)
        #expect(sanitized.utf8.count <= 255)
        #expect(sanitized.hasSuffix(".txt"))

        let emoji = String(repeating: "😀", count: 100) + ".png"
        let sanitizedEmoji = FilenameSanitizer.sanitize(emoji)
        #expect(sanitizedEmoji.utf8.count <= 255)
        #expect(sanitizedEmoji.hasSuffix(".png"))
        #expect(!sanitizedEmoji.contains("\u{FFFD}"), "must not split a UTF-8 scalar")
    }

    @Test("Collisions resolve as name (1).ext")
    func collisions() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("airbridge-collision-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }

        let first = FilenameSanitizer.availableURL(for: "file.txt", in: directory)
        #expect(first.lastPathComponent == "file.txt")
        try Data("1".utf8).write(to: first)

        let second = FilenameSanitizer.availableURL(for: "file.txt", in: directory)
        #expect(second.lastPathComponent == "file (1).txt")
        try Data("2".utf8).write(to: second)

        let third = FilenameSanitizer.availableURL(for: "file.txt", in: directory)
        #expect(third.lastPathComponent == "file (2).txt")

        let archive = FilenameSanitizer.availableURL(for: "archive.tar.gz", in: directory)
        #expect(archive.lastPathComponent == "archive.tar.gz")
        try Data("3".utf8).write(to: archive)
        let archive2 = FilenameSanitizer.availableURL(for: "archive.tar.gz", in: directory)
        #expect(archive2.lastPathComponent == "archive.tar (1).gz")
    }

    @Test("Resolved destination stays inside the chosen directory")
    func staysInsideDirectory() {
        let directory = URL(fileURLWithPath: "/tmp/airbridge-destination")
        for raw in ["../../etc/passwd", "..\\..\\evil.exe", "/etc/shadow", "..", "CON"] {
            let resolved = FilenameSanitizer.availableURL(for: FilenameSanitizer.sanitize(raw), in: directory)
            #expect(resolved.deletingLastPathComponent().path == directory.path)
            #expect(!resolved.lastPathComponent.contains("/"))
        }
    }
}

// MARK: - 2. Clipboard echo suppression

@Suite("Clipboard echo suppression")
struct ClipboardEchoGuardTests {
    @Test("Remote text is suppressed only inside the TTL window")
    func ttlWindow() {
        let clock = ManualClock()
        let guardEcho = ClipboardEchoGuard(ttl: 5, clock: { clock.now })

        guardEcho.record("remote text")
        #expect(guardEcho.shouldSuppress("remote text"))
        #expect(!guardEcho.shouldSuppress("other text"))

        clock.advance(by: 4.9)
        #expect(guardEcho.shouldSuppress("remote text"))

        clock.advance(by: 0.2)
        #expect(!guardEcho.shouldSuppress("remote text"))
    }

    @Test("Entries are bounded by capacity, newest kept")
    func capacity() {
        let clock = ManualClock()
        let guardEcho = ClipboardEchoGuard(ttl: 60, capacity: 4, clock: { clock.now })
        for index in 0..<20 {
            guardEcho.record("text-\(index)")
            clock.advance(by: 0.1)
        }
        #expect(guardEcho.count == 4)
        #expect(guardEcho.shouldSuppress("text-19"))
        #expect(!guardEcho.shouldSuppress("text-0"))
    }

    @Test("Hash-based API matches text API")
    func hashAPI() {
        let clock = ManualClock()
        let guardEcho = ClipboardEchoGuard(clock: { clock.now })
        let hash = guardEcho.record("shared")
        #expect(hash == SHA256Hash.hex("shared"))
        #expect(guardEcho.shouldSuppress(hash: hash))
        guardEcho.reset()
        #expect(!guardEcho.shouldSuppress(hash: hash))
    }
}

// MARK: - 3. Framing failures

@Suite("Frame codec")
struct FrameCodecTests {
    @Test("Length zero is rejected")
    func zeroLength() {
        let zeroPrefix = Data([0, 0, 0, 0])
        #expect(throws: FrameCodecError.zeroLength) {
            try FrameCodec.decodeFrame(zeroPrefix)
        }
        #expect(throws: FrameCodecError.zeroLength) {
            try FrameCodec.encodeFrame(Data())
        }
    }

    @Test("Lengths above 1 MiB are rejected")
    func tooLarge() {
        let oversized = FrameCodec.maxControlFrameSize + 1
        let prefix = FrameCodec.encodeLengthPrefix(oversized)
        #expect(throws: FrameCodecError.frameTooLarge(oversized)) {
            try FrameCodec.decodeFrame(prefix)
        }
        #expect(throws: FrameCodecError.frameTooLarge(oversized)) {
            try FrameCodec.encodeFrame(Data(count: oversized))
        }
        // Exactly 1 MiB is allowed.
        let maxFrame = try? FrameCodec.encodeFrame(Data(count: FrameCodec.maxControlFrameSize))
        #expect(maxFrame?.count == FrameCodec.maxControlFrameSize + 4)
    }

    @Test("Truncated prefix and payload are rejected")
    func truncated() {
        #expect(throws: FrameCodecError.truncated(expected: 4, actual: 2)) {
            try FrameCodec.decodeFrame(Data([0, 0]))
        }
        // Prefix declares 100 payload bytes, only 10 are present.
        let partial = FrameCodec.encodeLengthPrefix(100) + Data(count: 10)
        #expect(throws: FrameCodecError.truncated(expected: 104, actual: 14)) {
            try FrameCodec.decodeFrame(partial)
        }
    }

    @Test("Incremental decoder handles split and coalesced frames")
    func incremental() throws {
        let frameA = try FrameCodec.encodeFrame(Data("hello".utf8))
        let frameB = try FrameCodec.encodeFrame(Data("world".utf8))
        var decoder = FrameDecoder()
        decoder.append(frameA.prefix(3))
        #expect(try decoder.nextFrame() == nil)
        decoder.append(frameA.dropFirst(3) + frameB)
        #expect(try decoder.nextFrame() == Data("hello".utf8))
        #expect(try decoder.nextFrame() == Data("world".utf8))
        #expect(try decoder.nextFrame() == nil)
        try decoder.finish()
    }

    @Test("finish rejects a buffered partial frame")
    func finishPartial() throws {
        let frame = try FrameCodec.encodeFrame(Data("hello".utf8))
        var decoder = FrameDecoder()
        decoder.append(frame.dropLast(2))
        #expect(throws: FrameCodecError.self) {
            try decoder.finish()
        }
    }

    @Test("Channel discriminator values")
    func channels() {
        #expect(ChannelDiscriminator.control.rawValue == 0x01)
        #expect(ChannelDiscriminator.bulkFile.rawValue == 0x02)
        #expect(ChannelDiscriminator(rawValue: 0x03) == nil)
    }
}

// MARK: - 4. Pairing failures

@Suite("Pairing session")
struct PairingSessionTests {
    private let token = "0123456789abcdef0123456789abcdef"
    private let fingerprint = String(repeating: "ab", count: 32)
    private let presented = String(repeating: "cd", count: 32)

    private func makePeer(fingerprint: String) -> TrustedPeer {
        TrustedPeer(
            deviceId: UUID(),
            certificateSha256: fingerprint,
            name: "Peer",
            os: .android,
            pairedAt: 1,
            lastSeenAt: 1
        )
    }

    @Test("Wrong token is rejected and leaves the TrustStore untouched")
    func wrongToken() throws {
        let clock = ManualClock()
        let session = PairingSession(deviceId: UUID(), token: token, clock: { clock.now })
        let store = InMemoryTrustStore()
        let peer = makePeer(fingerprint: presented)

        #expect(throws: PairingError.invalidToken) {
            try session.completePairing(
                peer: peer,
                token: "ffffffffffffffffffffffffffffffff",
                claimedFingerprint: presented,
                presentedFingerprint: presented,
                trustStore: store
            )
        }
        #expect(try store.allPeers().isEmpty)
    }

    @Test("Expired token is rejected and leaves the TrustStore untouched")
    func expiredToken() throws {
        let clock = ManualClock()
        let session = PairingSession(deviceId: UUID(), token: token, clock: { clock.now })
        let store = InMemoryTrustStore()
        let peer = makePeer(fingerprint: presented)

        clock.advance(by: PairingSession.tokenLifetime + 1)
        #expect(throws: PairingError.expired) {
            try session.completePairing(
                peer: peer,
                token: token,
                claimedFingerprint: presented,
                presentedFingerprint: presented,
                trustStore: store
            )
        }
        #expect(try store.allPeers().isEmpty)
    }

    @Test("Claimed fingerprint must match the presented certificate")
    func fingerprintMismatch() throws {
        let clock = ManualClock()
        let session = PairingSession(deviceId: UUID(), token: token, clock: { clock.now })
        let store = InMemoryTrustStore()
        let peer = makePeer(fingerprint: presented)

        #expect(throws: PairingError.fingerprintMismatch) {
            try session.completePairing(
                peer: peer,
                token: token,
                claimedFingerprint: fingerprint,
                presentedFingerprint: presented,
                trustStore: store
            )
        }
        #expect(try store.allPeers().isEmpty)
    }

    @Test("Peer entry fingerprint must match the presented certificate")
    func peerFingerprintMismatch() throws {
        let clock = ManualClock()
        let session = PairingSession(deviceId: UUID(), token: token, clock: { clock.now })
        let store = InMemoryTrustStore()
        let peer = makePeer(fingerprint: fingerprint)

        #expect(throws: PairingError.fingerprintMismatch) {
            try session.completePairing(
                peer: peer,
                token: token,
                claimedFingerprint: presented,
                presentedFingerprint: presented,
                trustStore: store
            )
        }
        #expect(try store.allPeers().isEmpty)
    }

    @Test("Successful pairing stores the peer exactly once")
    func success() throws {
        let clock = ManualClock()
        let session = PairingSession(deviceId: UUID(), token: token, clock: { clock.now })
        let store = InMemoryTrustStore()
        let peer = makePeer(fingerprint: presented)

        let saved = try session.completePairing(
            peer: peer,
            token: token,
            claimedFingerprint: presented,
            presentedFingerprint: presented,
            trustStore: store
        )
        #expect(saved == peer)
        #expect(try store.allPeers() == [peer])

        // Token is single use.
        #expect(throws: PairingError.sessionInactive) {
            try session.completePairing(
                peer: peer,
                token: token,
                claimedFingerprint: presented,
                presentedFingerprint: presented,
                trustStore: store
            )
        }
        #expect(try store.allPeers() == [peer])
    }

    @Test("Constant-time comparison semantics")
    func constantTime() {
        #expect(SecureCompare.equals("abc", "abc"))
        #expect(!SecureCompare.equals("abc", "abd"))
        #expect(!SecureCompare.equals("abc", "ab"))
        #expect(SecureCompare.equals("", ""))
    }
}

// MARK: - 5. OTP precision

@Suite("OTP precision")
struct OtpPrecisionTests {
    @Test("Currency and order prefixes reject the candidate")
    func prefixedNumbers() {
        #expect(OtpExtractor.extract(from: "Your code is $1234") == nil)
        #expect(OtpExtractor.extract(from: "#987654 is your order code") == nil)
    }

    @Test("Non-OTP numbers without keywords are ignored")
    func negatives() {
        #expect(OtpExtractor.extract(from: "Meeting in 2026 at 14:30") == nil)
        #expect(OtpExtractor.extract(from: "Call me at 555-0199") == nil)
        #expect(OtpExtractor.extract(from: "Flight AA1299 boards at gate 18") == nil)
        #expect(OtpExtractor.extract(from: "123456789") == nil) // 9 digits
        #expect(OtpExtractor.extract(from: "code") == nil)
    }

    @Test("Keyword forms and separators")
    func positives() {
        #expect(OtpExtractor.extract(from: "Your PIN is 1234") == "1234")
        #expect(OtpExtractor.extract(from: "2FA code: 998877") == "998877")
        #expect(OtpExtractor.extract(from: "code 12 34") == "1234")
        #expect(OtpExtractor.extract(from: "login code 12-34") == "1234")
        #expect(OtpExtractor.extract(from: "Passcode 87654321") == "87654321")
    }

    @Test("Nearest keyword wins, ties by earliest position")
    func nearest() {
        #expect(OtpExtractor.extract(from: "code 1111 and 2222") == "1111")
        #expect(OtpExtractor.extract(from: "1111 and code 2222") == "2222")
    }
}

// MARK: - Trust store persistence

@Suite("Trust store")
struct TrustStoreTests {
    private func makePeer(certificate: String = String(repeating: "ab", count: 32)) -> TrustedPeer {
        TrustedPeer(
            deviceId: UUID(),
            certificateSha256: certificate,
            name: "Pixel",
            os: .android,
            pairedAt: 10,
            lastSeenAt: 10
        )
    }

    @Test("File trust store persists, reloads and removes entries")
    func filePersistence() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("airbridge-trust-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: directory) }

        let store = FileTrustStore(directory: directory)
        let peer = makePeer()
        #expect(try store.allPeers().isEmpty)
        try store.save(peer)
        #expect(try store.peer(deviceId: peer.deviceId) == peer)
        #expect(try store.isTrusted(
            deviceId: peer.deviceId,
            certificateSha256: peer.certificateSha256
        ))
        #expect(try !store.isTrusted(
            deviceId: peer.deviceId,
            certificateSha256: String(repeating: "cd", count: 32)
        ))

        // A fresh instance sees the persisted value.
        let reloaded = FileTrustStore(directory: directory)
        #expect(try reloaded.allPeers() == [peer])

        try reloaded.updateLastSeen(deviceId: peer.deviceId, at: 99)
        #expect(try store.peer(deviceId: peer.deviceId)?.lastSeenAt == 99)

        let attributes = try FileManager.default.attributesOfItem(atPath: store.fileURL.path)
        let permissions = (attributes[.posixPermissions] as? NSNumber)?.intValue
        #expect(permissions == 0o600)

        try reloaded.remove(deviceId: peer.deviceId)
        #expect(try store.allPeers().isEmpty)
    }

    @Test("Corrupted trust store files throw")
    func corruptedFile() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("airbridge-trust-bad-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let store = FileTrustStore(directory: directory)
        try Data("not json".utf8).write(to: store.fileURL)
        #expect(throws: TrustStoreError.self) {
            try store.allPeers()
        }
    }

    @Test("In-memory trust store behaves like the file store")
    func inMemory() throws {
        let store = InMemoryTrustStore()
        let peer = makePeer()
        try store.save(peer)
        #expect(try store.allPeers() == [peer])
        #expect(try store.peer(certificateSha256: peer.certificateSha256) == peer)
        try store.remove(deviceId: peer.deviceId)
        #expect(try store.allPeers().isEmpty)
    }
}

// MARK: - Device identity

@Suite("Device identity")
struct DeviceIdentityTests {
    @Test("Self-signed certificate is valid DER with a matching fingerprint")
    func certificate() throws {
        let identity = try DeviceIdentity()
        #expect(identity.fingerprint.count == 64)
        #expect(identity.fingerprint == SHA256Hash.hex(identity.certificateDER))
        #expect(identity.fingerprintPrefix == String(identity.fingerprint.prefix(16)))

        let certificate = try #require(identity.secCertificate)
        #expect(SecCertificateCopyData(certificate) as Data == identity.certificateDER)
        let summary = try #require(SecCertificateCopySubjectSummary(certificate) as String?)
        #expect(summary.lowercased() == identity.deviceId.uuidString.lowercased())

        let secIdentity = try identity.secIdentity()
        var roundTripped: SecCertificate?
        SecIdentityCopyCertificate(secIdentity, &roundTripped)
        #expect(roundTripped != nil)

        let tls = try identity.tlsIdentity()
        #expect(tls.fingerprint == identity.fingerprint)
        #expect(tls.certificateDER == identity.certificateDER)
    }

    @Test("Identity survives a secret-store round trip")
    func identityStore() throws {
        let storage = InMemorySecretDataStore()
        let store = IdentityStore(storage: storage, account: "test-identity")
        #expect(try store.load() == nil)

        let identity = try DeviceIdentity()
        try store.save(identity)
        let loaded = try #require(try store.load())
        #expect(loaded.deviceId == identity.deviceId)
        #expect(loaded.certificateDER == identity.certificateDER)
        #expect(loaded.fingerprint == identity.fingerprint)
        #expect(loaded.privateKey.publicKey.rawRepresentation
            == identity.privateKey.publicKey.rawRepresentation)

        try store.delete()
        #expect(try store.load() == nil)
    }

    @Test("Invalid PKCS#12 data is rejected")
    func invalidPKCS12() {
        #expect(throws: DeviceIdentityError.self) {
            try PKCS12Loader.identity(from: Data("not a p12".utf8), password: "")
        }
    }
}

// MARK: - Bonjour TXT records

@Suite("Bonjour TXT record")
struct BonjourTXTRecordTests {
    private func makeInfo() throws -> AirBridgeServiceInfo {
        let identity = try DeviceIdentity()
        return try AirBridgeServiceInfo(identity: identity, name: "Ritesh's Mac")
    }

    private func wire(_ entries: [String]) -> Data {
        var data = Data()
        for entry in entries {
            let bytes = Data(entry.utf8)
            data.append(UInt8(bytes.count))
            data.append(bytes)
        }
        return data
    }

    @Test("TXT record round-trips through the DNS-SD wire format")
    func roundTrip() throws {
        let info = try makeInfo()
        let decoded = try AirBridgeServiceInfo(txtRecordData: info.txtRecordData)
        #expect(decoded == info)
        #expect(info.txtDictionary["v"] == "1")
        #expect(info.txtDictionary["os"] == "macos")
        #expect(info.txtDictionary["id"] == info.deviceId.uuidString.lowercased())
        #expect(info.txtDictionary["fp"]?.count == 16)
    }

    @Test("Extra TXT keys are ignored")
    func extraKeys() throws {
        let info = try makeInfo()
        var dictionary = info.txtDictionary
        dictionary["extra"] = "ignored"
        #expect(try AirBridgeServiceInfo(txtDictionary: dictionary) == info)
    }

    @Test("Missing, duplicate and malformed keys are rejected")
    func invalidRecords() throws {
        let info = try makeInfo()
        #expect(throws: ServiceTXTError.missingKey("v")) {
            try AirBridgeServiceInfo(txtDictionary: [:])
        }

        var entries: [String] = []
        for key in ["v", "id", "name", "os", "fp"] {
            entries.append("\(key)=\(info.txtDictionary[key]!)")
        }
        var duplicated = entries
        duplicated.append("v=1")
        #expect(throws: ServiceTXTError.duplicateKey("v")) {
            try AirBridgeServiceInfo(txtRecordData: wire(duplicated))
        }

        var badVersion = info.txtDictionary
        badVersion["v"] = "2"
        #expect(throws: ServiceTXTError.invalidValue("v")) {
            try AirBridgeServiceInfo(txtDictionary: badVersion)
        }

        var badFingerprint = info.txtDictionary
        badFingerprint["fp"] = "abc"
        #expect(throws: ServiceTXTError.invalidValue("fp")) {
            try AirBridgeServiceInfo(txtDictionary: badFingerprint)
        }

        #expect(throws: ServiceTXTError.malformedRecord) {
            try AirBridgeServiceInfo(txtRecordData: Data([20, 0x76, 0x3d]))
        }
    }
}

// MARK: - Transfer tokens

@Suite("Transfer tokens")
struct TransferTokenStoreTests {
    private let clock = ManualClock()
    private let transfer = UUID()
    private let fileA = UUID()
    private let fileB = UUID()

    private func makeStore() -> TransferTokenStore {
        TransferTokenStore(clock: { [clock] in clock.now })
    }

    @Test("A token nobody uses expires 60 seconds after it is issued")
    func idleTokenExpires() {
        let store = makeStore()
        let token = store.issue(transferId: transfer, fileId: fileA)
        clock.advance(by: 60)
        #expect(!store.consume(transferId: transfer, fileId: fileA, token: token.token))
    }

    @Test("Activity keeps the transfer's other tokens valid, until it stops for 60 seconds")
    func activityExtendsTokens() {
        let store = makeStore()
        let tokenA = store.issue(transferId: transfer, fileId: fileA)
        let tokenB = store.issue(transferId: transfer, fileId: fileB)

        clock.advance(by: 50)
        store.markActive(transferId: transfer)
        clock.advance(by: 50)
        #expect(store.consume(transferId: transfer, fileId: fileA, token: tokenA.token))
        #expect(!store.consume(transferId: transfer, fileId: fileA, token: tokenA.token))

        // Using token A was activity too, so token B has 60 seconds from here.
        clock.advance(by: 60)
        #expect(!store.consume(transferId: transfer, fileId: fileB, token: tokenB.token))
    }

    @Test("Activity on one transfer does not extend another's tokens")
    func activityIsPerTransfer() {
        let store = makeStore()
        let other = UUID()
        _ = store.issue(transferId: transfer, fileId: fileA)
        let otherToken = store.issue(transferId: other, fileId: fileB)

        clock.advance(by: 50)
        store.markActive(transferId: transfer)
        clock.advance(by: 10)
        #expect(!store.consume(transferId: other, fileId: fileB, token: otherToken.token))
    }

    @Test("A wrong token is refused without using up the real one")
    func wrongTokenKeepsStored() {
        let store = makeStore()
        let token = store.issue(transferId: transfer, fileId: fileA)
        let wrong = String(repeating: "0", count: 32)
        #expect(!store.consume(transferId: transfer, fileId: fileA, token: wrong))
        #expect(store.consume(transferId: transfer, fileId: fileA, token: token.token))
    }
}

// MARK: - Relay state

@Suite("Relay coordinators")
struct RelayCoordinatorTests {
    @Test("Notifications upsert by key, dismiss and reply")
    func notifications() {
        var state = NotificationRelayState()
        let payload = NotificationPostPayload(
            key: "app|tag|1",
            app: "Mail",
            title: "Sam",
            text: "Lunch?",
            postedAt: 1,
            replyable: true
        )
        state.apply(payload)
        #expect(state.count == 1)

        var update = payload
        update.text = "Lunch at 12:30?"
        update.postedAt = 2
        state.apply(update)
        #expect(state.count == 1)
        #expect(state["app|tag|1"]?.text == "Lunch at 12:30?")

        #expect(state.reply(to: "app|tag|1", text: "Yes") == NotificationReplyPayload(
            key: "app|tag|1",
            text: "Yes"
        ))
        #expect(state.dismiss(key: "app|tag|1")?.key == "app|tag|1")
        #expect(state.count == 0)
        #expect(state.reply(to: "app|tag|1", text: "Yes") == nil)
    }

    @Test("Only the same title and text within a minute is a repeat")
    func notificationRepeats() {
        var state = NotificationRelayState()
        let first = NotificationPostPayload(
            key: "chat|sam|1",
            app: "Chat",
            title: "Sam",
            text: "Lunch?",
            postedAt: 1,
            replyable: true
        )
        #expect(!state.isRepeat(first))
        state.apply(first)

        var again = first
        again.postedAt += 60_000
        #expect(state.isRepeat(again))
        again.postedAt += 1
        #expect(!state.isRepeat(again))

        // Each repeat restarts the minute, so a steady stream of them stays quiet.
        var steady = first
        for _ in 0..<3 {
            steady.postedAt += 45_000
            #expect(state.isRepeat(steady))
            state.apply(steady)
        }

        var newMessage = steady
        newMessage.text = "12:30?"
        #expect(!state.isRepeat(newMessage))

        var newSender = steady
        newSender.title = "Alex"
        #expect(!state.isRepeat(newSender))

        state.dismiss(key: first.key)
        #expect(!state.isRepeat(steady))
    }

    @Test("Call state drives silence/reject actions")
    func calls() {
        var state = CallRelayState()
        #expect(!state.isOnCall)
        state.apply(CallStatePayload(state: .ringing, number: "+15550199", contact: "Sam"))
        #expect(state.isRinging)
        #expect(!state.isOnCall)
        #expect(state.displayName == "Sam")
        #expect(state.action(.silence) == CallActionPayload(action: .silence))
        #expect(state.action(.answer) == CallActionPayload(action: .answer))
        #expect(state.action(.hangUp) == CallActionPayload(action: .hangUp))
        #expect(state.action(.reject) == CallActionPayload(action: .reject))

        state.apply(CallStatePayload(state: .active))
        #expect(state.isOnCall)
        #expect(state.action(.answer) == nil)
        #expect(state.action(.silence) == nil)
        #expect(state.action(.hangUp) == CallActionPayload(action: .hangUp))
        #expect(state.action(.reject) == CallActionPayload(action: .reject))

        state.apply(CallStatePayload(state: .ended))
        #expect(!state.isOnCall)
        #expect(!state.isActive)
        #expect(state.action(.silence) == nil)
        #expect(state.action(.answer) == nil)
        #expect(state.action(.hangUp) == nil)
        #expect(state.action(.reject) == nil)
        state.clear()
        #expect(state.state == nil)
    }

    @Test("Call action payloads encode answer and hang_up canonically")
    func callActionEncoding() throws {
        #expect(try CanonicalJSON.string(CallActionPayload(action: .hangUp)) == "{\"action\":\"hang_up\"}")
        #expect(try CanonicalJSON.string(CallActionPayload(action: .answer)) == "{\"action\":\"answer\"}")
        #expect(
            try JSONDecoder().decode(
                CallActionPayload.self,
                from: Data("{\"action\":\"hang_up\"}".utf8)
            ) == CallActionPayload(action: .hangUp)
        )
        #expect(
            try JSONDecoder().decode(
                CallActionPayload.self,
                from: Data("{\"action\":\"answer\"}".utf8)
            ) == CallActionPayload(action: .answer)
        )
        #expect(throws: DecodingError.self) {
            _ = try JSONDecoder().decode(
                CallActionPayload.self,
                from: Data("{\"action\":\"mute\"}".utf8)
            )
        }
    }

    @Test("Device status tracks battery and feature flags")
    func deviceStatus() {
        var state = DeviceStatusState()
        state.apply(
            DeviceStatusPayload(
                battery: BatteryStatus(level: 82, charging: false),
                clipboardSync: true,
                notificationSync: false
            ),
            at: Date(timeIntervalSince1970: 5)
        )
        #expect(state.batteryLevel == 82)
        #expect(!state.isCharging)
        #expect(state.clipboardSync)
        #expect(!state.notificationSync)
        #expect(state.updatedAt == Date(timeIntervalSince1970: 5))
    }

    @Test("Clipboard monitor suppresses its own remote writes")
    @MainActor
    func clipboardMonitor() {
        let pasteboard = MockPasteboard()
        let clock = ManualClock()
        let monitor = ClipboardMonitor(
            pasteboard: pasteboard,
            echoGuard: ClipboardEchoGuard(ttl: 5, clock: { clock.now })
        )

        pasteboard.text = "local copy"
        pasteboard.changeCount += 1
        #expect(monitor.pollOnce() == "local copy")
        #expect(monitor.pollOnce() == nil)

        // A remote write must not be re-broadcast by the next poll.
        monitor.applyRemote("remote copy")
        #expect(monitor.pollOnce() == nil)

        pasteboard.text = "another local copy"
        pasteboard.changeCount += 1
        #expect(monitor.pollOnce() == "another local copy")
    }

    @Test("Clipboard monitor skips content marked private")
    @MainActor
    func clipboardMonitorSkipsPrivateContent() {
        let pasteboard = MockPasteboard()
        let monitor = ClipboardMonitor(pasteboard: pasteboard)
        var sentText: [String] = []
        var sentImages: [Data] = []
        monitor.onChange = { sentText.append($0) }
        monitor.onImageChange = { sentImages.append($0) }

        pasteboard.isPrivate = true
        pasteboard.text = "hunter2"
        pasteboard.changeCount += 1
        #expect(monitor.pollOnce() == nil)

        pasteboard.text = nil
        pasteboard.imagePNG = Data([0x89, 0x50, 0x4E, 0x47])
        pasteboard.changeCount += 1
        #expect(monitor.pollOnce() == nil)
        #expect(sentText.isEmpty)
        #expect(sentImages.isEmpty)

        // The same text copied from an ordinary app is still sent.
        pasteboard.isPrivate = false
        pasteboard.text = "hunter2"
        pasteboard.changeCount += 1
        #expect(monitor.pollOnce() == "hunter2")
        #expect(sentText == ["hunter2"])
    }

    @Test("The system pasteboard recognizes password manager markers", arguments: [
        ("org.nspasteboard.ConcealedType", true),
        ("org.nspasteboard.TransientType", true),
        ("dev.airbridge.test.ordinary", false)
    ])
    @MainActor
    func systemPasteboardPrivateMarkers(marker: String, isPrivate: Bool) {
        let pasteboard = NSPasteboard.withUniqueName()
        defer { pasteboard.releaseGlobally() }
        pasteboard.clearContents()
        pasteboard.setString("hunter2", forType: .string)
        pasteboard.setString("", forType: NSPasteboard.PasteboardType(marker))
        #expect(SystemClipboardPasteboard(pasteboard: pasteboard).isPrivate == isPrivate)
    }

    @Test("Clipboard monitor handles images, suppresses echoes, and enforces 10 MiB cap")
    @MainActor
    func clipboardMonitorImages() {
        let pasteboard = MockPasteboard()
        let clock = ManualClock()
        let monitor = ClipboardMonitor(
            pasteboard: pasteboard,
            echoGuard: ClipboardEchoGuard(ttl: 5, clock: { clock.now })
        )

        var receivedImages: [Data] = []
        monitor.onImageChange = { receivedImages.append($0) }

        let localPNG = Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01])
        pasteboard.text = nil
        pasteboard.imagePNG = localPNG
        pasteboard.changeCount += 1
        #expect(monitor.pollOnce() == nil)
        #expect(receivedImages == [localPNG])

        // No changeCount bump -> no duplicate callback.
        monitor.pollOnce()
        #expect(receivedImages.count == 1)

        // Same image re-copied within TTL -> suppressed.
        pasteboard.changeCount += 1
        monitor.pollOnce()
        #expect(receivedImages.count == 1)

        // Remote image write must not be re-broadcast.
        let remotePNG = Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x02])
        monitor.applyRemoteImage(remotePNG)
        #expect(pasteboard.imagePNG == remotePNG)
        monitor.pollOnce()
        #expect(receivedImages.count == 1)

        // Image exceeding 10 MiB cap is rejected.
        let oversized = Data(repeating: 0x42, count: ClipboardMonitor.maxClipboardImageBytes + 1)
        pasteboard.imagePNG = oversized
        pasteboard.changeCount += 1
        monitor.pollOnce()
        #expect(receivedImages.count == 1)

        // Text takes precedence over image when both are present.
        let anotherPNG = Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x03])
        pasteboard.imagePNG = anotherPNG
        pasteboard.text = "hello"
        pasteboard.changeCount += 1
        #expect(monitor.pollOnce() == "hello")
        #expect(receivedImages.count == 1)

        // Empty text falls back to image.
        pasteboard.text = ""
        pasteboard.changeCount += 1
        #expect(monitor.pollOnce() == nil)
        #expect(receivedImages == [localPNG, anotherPNG])
    }
}

@MainActor
final class MockPasteboard: ClipboardPasteboard {
    var changeCount: Int = 0
    var isPrivate = false
    var text: String?
    var imagePNG: Data?

    func readString() -> String? { text }

    func writeString(_ string: String) {
        text = string
        imagePNG = nil
        changeCount += 1
    }

    func readImagePNG() -> Data? { imagePNG }

    func writeImagePNG(_ data: Data) {
        text = nil
        imagePNG = data
        changeCount += 1
    }
}
