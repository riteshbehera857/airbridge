import CryptoKit
import Foundation
import Testing
@testable import AirBridgeCore

// MARK: - Golden vector file

private struct E2EEVectorFile: Decodable {
    struct RoomIdVector: Decodable {
        let fpA: String
        let fpB: String
        let expectedRoomId: String
    }

    struct HkdfVector: Decodable {
        let sharedSecretHex: String
        let nonceInitHex: String
        let nonceRespHex: String
        let initDeviceId: String
        let respDeviceId: String
        let expectedKeyInitToRespHex: String
        let expectedKeyRespToInitHex: String
    }

    struct AeadVector: Decodable {
        let keyHex: String
        let counter: UInt64
        let plaintextUtf8: String
        let expectedRecordHex: String
    }

    let protocolVersion: Int
    let roomId: RoomIdVector
    let hkdf: HkdfVector
    let aead: AeadVector
}

private func hexData(_ hex: String) throws -> Data {
    try #require(Hex.decode(hex), "invalid hex \(hex)")
}

// MARK: - Helpers

private func makeTrustedPeer(identity: DeviceIdentity, os: DeviceOS) -> TrustedPeer {
    TrustedPeer(
        deviceId: identity.deviceId,
        certificateSha256: identity.fingerprint,
        name: "Peer",
        os: os,
        pairedAt: 1,
        lastSeenAt: 1
    )
}

// MARK: - E2EE

@Suite("E2EE session")
struct E2EESessionTests {
    private func loadVectors() throws -> E2EEVectorFile {
        try TestSupport.loadJSON(E2EEVectorFile.self, named: "e2ee_hkdf.json")
    }

    @Test("Room ID golden vector is order independent")
    func roomIdVector() throws {
        let file = try loadVectors()
        #expect(file.protocolVersion == 1)

        let expected = file.roomId.expectedRoomId
        #expect(Hex.isValid(expected, count: 64))
        #expect(try RelayRoom.roomId(
            fingerprintA: file.roomId.fpA,
            fingerprintB: file.roomId.fpB
        ) == expected)
        #expect(try RelayRoom.roomId(
            fingerprintA: file.roomId.fpB,
            fingerprintB: file.roomId.fpA
        ) == expected)
    }

    @Test("Roles are deterministic from the lowercase device ID strings")
    func deterministicRoles() throws {
        let lower = try #require(UUID(uuidString: "0f8fad5b-d9cb-469f-a165-70867728950e"))
        let higher = try #require(UUID(uuidString: "9f2c4a71-b8e3-4d65-9f2c-4a71b8e3d650"))
        #expect(RelayRoom.role(localDeviceId: lower, peerDeviceId: higher) == .initiator)
        #expect(RelayRoom.role(localDeviceId: higher, peerDeviceId: lower) == .responder)
        #expect(RelayRoom.role(localDeviceId: lower, peerDeviceId: higher).peerRole == .responder)
    }

    @Test("Relay room composes the WebSocket path")
    func relayRoomPath() throws {
        let local = try #require(UUID(uuidString: "0f8fad5b-d9cb-469f-a165-70867728950e"))
        let peer = try #require(UUID(uuidString: "9f2c4a71-b8e3-4d65-9f2c-4a71b8e3d650"))
        let fpA = String(repeating: "ab", count: 32)
        let fpB = String(repeating: "cd", count: 32)
        let room = try RelayRoom(
            localDeviceId: local,
            localFingerprint: fpA,
            peerDeviceId: peer,
            peerFingerprint: fpB
        )
        #expect(room.role == .initiator)
        #expect(room.roomId == (try RelayRoom.roomId(fingerprintA: fpA, fingerprintB: fpB)))
        #expect(room.websocketPath == "/v1/relay?room=\(room.roomId)&role=initiator")
        #expect(throws: RelayError.invalidFingerprint("abc")) {
            try RelayRoom(
                localDeviceId: local,
                localFingerprint: "abc",
                peerDeviceId: peer,
                peerFingerprint: fpB
            )
        }
    }

    @Test("HKDF golden vector")
    func hkdfVector() throws {
        let file = try loadVectors()
        let vector = file.hkdf
        let initId = try #require(UUID(uuidString: vector.initDeviceId))
        let respId = try #require(UUID(uuidString: vector.respDeviceId))

        let keys = try E2EESession.deriveKeys(
            sharedSecret: try hexData(vector.sharedSecretHex),
            initiatorNonce: try hexData(vector.nonceInitHex),
            responderNonce: try hexData(vector.nonceRespHex),
            initiatorDeviceId: initId,
            responderDeviceId: respId
        )
        #expect(keys.keyInitToResp.count == 32)
        #expect(keys.keyRespToInit.count == 32)
        #expect(Hex.encode(keys.keyInitToResp) == vector.expectedKeyInitToRespHex)
        #expect(Hex.encode(keys.keyRespToInit) == vector.expectedKeyRespToInitHex)

        // The min/max ordering in `info` makes the result independent of who calls.
        let swapped = try E2EESession.deriveKeys(
            sharedSecret: try hexData(vector.sharedSecretHex),
            initiatorNonce: try hexData(vector.nonceInitHex),
            responderNonce: try hexData(vector.nonceRespHex),
            initiatorDeviceId: respId,
            responderDeviceId: initId
        )
        #expect(Hex.encode(swapped.keyInitToResp) == vector.expectedKeyInitToRespHex)
        #expect(Hex.encode(swapped.keyRespToInit) == vector.expectedKeyRespToInitHex)
    }

    @Test("AEAD record golden vector")
    func aeadVector() throws {
        let file = try loadVectors()
        let vector = file.aead
        let initId = try #require(UUID(uuidString: file.hkdf.initDeviceId))
        let respId = try #require(UUID(uuidString: file.hkdf.respDeviceId))
        let key = try hexData(vector.keyHex)

        var sender = try E2EESession(
            role: .initiator,
            localDeviceId: initId,
            peerDeviceId: respId,
            initiatorDeviceId: initId,
            responderDeviceId: respId,
            keyInitToResp: key,
            keyRespToInit: Data(repeating: 0xAA, count: 32)
        )
        let plaintext = Data(vector.plaintextUtf8.utf8)
        let record = try sender.seal(plaintext)
        #expect(Hex.encode(record) == vector.expectedRecordHex)
        #expect(sender.nextSendCounter == vector.counter + 1)

        var receiver = try E2EESession(
            role: .responder,
            localDeviceId: respId,
            peerDeviceId: initId,
            initiatorDeviceId: initId,
            responderDeviceId: respId,
            keyInitToResp: key,
            keyRespToInit: Data(repeating: 0xAA, count: 32)
        )
        #expect(try receiver.open(try hexData(vector.expectedRecordHex)) == plaintext)
        #expect(receiver.lastAcceptedCounter == vector.counter)
    }

    @Test("Full handshake, bidirectional records, replay and untrusted certificate")
    func handshakeAndSession() throws {
        let alice = try DeviceIdentity(
            deviceId: try #require(UUID(uuidString: "0f8fad5b-d9cb-469f-a165-70867728950e")),
            commonName: "Alice"
        )
        let bob = try DeviceIdentity(
            deviceId: try #require(UUID(uuidString: "9f2c4a71-b8e3-4d65-9f2c-4a71b8e3d650")),
            commonName: "Bob"
        )
        let mallory = try DeviceIdentity(commonName: "Mallory")

        let aliceTrustsBob = InMemoryTrustStore(peers: [makeTrustedPeer(identity: bob, os: .android)])
        let bobTrustsAlice = InMemoryTrustStore(peers: [makeTrustedPeer(identity: alice, os: .macos)])

        let aliceEphemeral = P256.KeyAgreement.PrivateKey()
        let bobEphemeral = P256.KeyAgreement.PrivateKey()
        let aliceNonce = SecureRandom.bytes(count: E2EEHandshake.nonceLength)
        let bobNonce = SecureRandom.bytes(count: E2EEHandshake.nonceLength)

        // Initiator -> hello.
        let hello = try E2EEHandshake.makeInitiatorHello(
            identity: alice,
            ephemeralKey: aliceEphemeral,
            nonce: aliceNonce
        )
        let decodedHello = try E2EEHandshake.decode(try hello.encoded())
        #expect(decodedHello == hello)

        // Responder verifies the pinned certificate and signature.
        let bobSeesAlice = try decodedHello.verifyInitiatorHello(trustStore: bobTrustsAlice)

        // Responder -> hello_ack.
        let helloAck = try E2EEHandshake.makeResponderHelloAck(
            identity: bob,
            ephemeralKey: bobEphemeral,
            nonce: bobNonce,
            hello: decodedHello
        )
        let decodedAck = try E2EEHandshake.decode(try helloAck.encoded())
        let aliceSeesBob = try decodedAck.verifyResponderHelloAck(
            hello: decodedHello,
            trustStore: aliceTrustsBob
        )

        // Both sides derive the same keys and talk in both directions.
        var aliceSession = try E2EESession(
            role: .initiator,
            localDeviceId: alice.deviceId,
            peerDeviceId: bob.deviceId,
            initiatorDeviceId: alice.deviceId,
            responderDeviceId: bob.deviceId,
            localEphemeralKey: aliceEphemeral,
            peerEphemeralPublicKey: aliceSeesBob,
            initiatorNonce: aliceNonce,
            responderNonce: bobNonce
        )
        var bobSession = try E2EESession(
            role: .responder,
            localDeviceId: bob.deviceId,
            peerDeviceId: alice.deviceId,
            initiatorDeviceId: alice.deviceId,
            responderDeviceId: bob.deviceId,
            localEphemeralKey: bobEphemeral,
            peerEphemeralPublicKey: bobSeesAlice,
            initiatorNonce: aliceNonce,
            responderNonce: bobNonce
        )

        let fromAlice = Data("ping from alice".utf8)
        let aliceRecord = try aliceSession.seal(fromAlice)
        #expect(try bobSession.open(aliceRecord) == fromAlice)

        let fromBob = Data("pong from bob".utf8)
        let bobRecord = try bobSession.seal(fromBob)
        #expect(try aliceSession.open(bobRecord) == fromBob)

        // Replay of an already accepted record is rejected before decryption.
        #expect(throws: E2EEError.counterReplay) {
            _ = try bobSession.open(aliceRecord)
        }
        // Counter zero is always rejected.
        var zeroCounter = aliceRecord
        zeroCounter.replaceSubrange(1..<9, with: Data(repeating: 0, count: 8))
        #expect(throws: E2EEError.counterReplay) {
            _ = try bobSession.open(zeroCounter)
        }
        // Tampered ciphertext fails authentication and does not advance the counter.
        var tampered = try aliceSession.seal(Data("tamper me".utf8))
        tampered[tampered.count - 20] ^= 0xff
        #expect(throws: E2EEError.authenticationFailed) {
            _ = try bobSession.open(tampered)
        }
        #expect(bobSession.lastAcceptedCounter == 1)

        // A certificate that is not pinned is rejected.
        let malloryEphemeral = P256.KeyAgreement.PrivateKey()
        let malloryHello = try E2EEHandshake.makeInitiatorHello(
            identity: mallory,
            ephemeralKey: malloryEphemeral
        )
        #expect(throws: E2EEError.untrustedCertificate) {
            _ = try malloryHello.verifyInitiatorHello(trustStore: bobTrustsAlice)
        }
    }

    @Test("Relay frame codec round-trips and enforces limits")
    func relayFrames() throws {
        #expect(try RelayFrame.decode(try RelayFrame.peerReady.encoded()) == .peerReady)
        #expect(try RelayFrame.decode(try RelayFrame.peerLeft.encoded()) == .peerLeft)

        let payload = Data("handshake".utf8)
        let frame = try RelayFrame.data(payload).encoded()
        #expect(frame.first == RelayFrameType.data.rawValue)
        #expect(try RelayFrame.decode(frame) == .data(payload))

        #expect(throws: RelayError.emptyFrame) { try RelayFrame.decode(Data()) }
        #expect(throws: RelayError.unknownFrameType(0x7f)) {
            try RelayFrame.decode(Data([0x7f]))
        }
        #expect(throws: RelayError.malformedControlFrame(.peerReady)) {
            try RelayFrame.decode(Data([0x01, 0x00]))
        }
        #expect(throws: RelayError.invalidDataLength(0)) {
            try RelayFrame.decode(Data([0x02]))
        }
        #expect(throws: RelayError.invalidDataLength(RelayFrame.maxDataBytes + 1)) {
            _ = try RelayFrame.data(Data(repeating: 0, count: RelayFrame.maxDataBytes + 1)).encoded()
        }
    }
}

// MARK: - Relay file chunks

@Suite("Relay file chunks")
struct RelayFileChunkTests {
    private func makeDirectory() throws -> URL {
        let url = FileManager.default.temporaryDirectory
            .appendingPathComponent("airbridge-relay-file-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        return url
    }

    private func makeOffer(
        transferId: UUID = UUID(),
        fileId: UUID = UUID(),
        name: String,
        data: Data
    ) -> FileOfferPayload {
        FileOfferPayload(
            transferId: transferId,
            files: [
                OfferedFile(
                    fileId: fileId,
                    name: name,
                    size: Int64(data.count),
                    sha256: SHA256Hash.hex(data)
                )
            ]
        )
    }

    @Test("Default send chunk size stays within decode ceiling")
    func sendChunkSizeCompatibility() {
        #expect(RelayFileChunk.sendChunkBytes == 786_432)
        #expect(RelayFileChunk.sendChunkBytes <= RelayFileChunk.maxChunkBytes)
    }

    @Test("Decode handles Data slice with non-zero startIndex")
    func decodeNonZeroStartIndexSlice() throws {
        let transferId = try #require(UUID(uuidString: "0f8fad5b-d9cb-469f-a165-70867728950e"))
        let fileId = try #require(UUID(uuidString: "9f2c4a71-b8e3-4d65-9f2c-4a71b8e3d650"))
        let chunk = try RelayFileChunk(
            transferId: transferId,
            fileId: fileId,
            offset: 0x0102_0304_0506_0708,
            isLastChunk: true,
            data: Data([0x10, 0x20, 0x30, 0x40])
        )
        let prefixed = Data([0xaa, 0xbb, 0xcc]) + chunk.encode()
        let slice = prefixed.dropFirst(3)
        #expect(slice.startIndex == 3)

        let decoded = try RelayFileChunk.decode(slice)
        #expect(decoded == chunk)
        #expect(decoded.data.startIndex == 0)

        let badMagicSlice = (Data([0x46, 0x00]) + Data(repeating: 0x7b, count: 42)).dropFirst(2)
        #expect(badMagicSlice.startIndex == 2)
        #expect(throws: RelayFileChunkError.invalidMagic(0x7b)) {
            _ = try RelayFileChunk.decode(badMagicSlice)
        }

        let tooShortSlice = (Data([0x46]) + Data(repeating: 0x46, count: 41)).dropFirst(1)
        #expect(tooShortSlice.startIndex == 1)
        #expect(throws: RelayFileChunkError.tooShort(41)) {
            _ = try RelayFileChunk.decode(tooShortSlice)
        }

        let oversizedHeader = Data([RelayFileChunk.magic]) + Data(repeating: 0x00, count: 41)
        let oversizedSlice = (Data([0xde, 0xad]) + oversizedHeader
            + Data(repeating: 0x55, count: RelayFileChunk.maxChunkBytes + 1)).dropFirst(2)
        #expect(oversizedSlice.startIndex == 2)
        #expect(throws: RelayFileChunkError.chunkTooLarge(RelayFileChunk.maxChunkBytes + 1)) {
            _ = try RelayFileChunk.decode(oversizedSlice)
        }
    }

    @Test("Decode round-trips multi-hundred-KiB payload from sliced Data")
    func decodeRoundTripsMultiHundredKiBPayload() throws {
        let transferId = try #require(UUID(uuidString: "11223344-5566-7788-99aa-bbccddeeff00"))
        let fileId = try #require(UUID(uuidString: "ffeeddcc-bbaa-9988-7766-554433221100"))
        let payloadSize = RelayFileChunk.sendChunkBytes
        var payload = Data(count: payloadSize)
        payload.withUnsafeMutableBytes { raw in
            guard let base = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
            for index in 0..<payloadSize {
                base[index] = UInt8((index &* 31 &+ 7) & 0xff)
            }
        }
        let chunk = try RelayFileChunk(
            transferId: transferId,
            fileId: fileId,
            offset: 2_097_152,
            isLastChunk: false,
            data: payload
        )
        let prefixed = Data([0xde, 0xad, 0xbe, 0xef, 0x01]) + chunk.encode()
        let slice = prefixed.dropFirst(5)
        #expect(slice.startIndex == 5)

        let decoded = try RelayFileChunk.decode(slice)
        #expect(decoded == chunk)
        #expect(decoded.transferId == transferId)
        #expect(decoded.fileId == fileId)
        #expect(decoded.offset == 2_097_152)
        #expect(!decoded.isLastChunk)
        #expect(decoded.data.count == payloadSize)
        #expect(decoded.data.startIndex == 0)
    }

    @Test("Encoded header is exactly 42 bytes with big-endian fields")
    func headerLayout() throws {
        let transferId = try #require(UUID(uuidString: "0f8fad5b-d9cb-469f-a165-70867728950e"))
        let fileId = try #require(UUID(uuidString: "9f2c4a71-b8e3-4d65-9f2c-4a71b8e3d650"))
        let chunk = try RelayFileChunk(
            transferId: transferId,
            fileId: fileId,
            offset: 0x0102_0304_0506_0708,
            isLastChunk: true,
            data: Data([0xaa, 0xbb])
        )

        let encoded = chunk.encode()
        #expect(encoded.count == 44)
        #expect(encoded[0] == 0x46)
        #expect(Data(encoded[1..<17]) == Data([
            0x0f, 0x8f, 0xad, 0x5b, 0xd9, 0xcb, 0x46, 0x9f,
            0xa1, 0x65, 0x70, 0x86, 0x77, 0x28, 0x95, 0x0e
        ]))
        #expect(Data(encoded[17..<33]) == Data([
            0x9f, 0x2c, 0x4a, 0x71, 0xb8, 0xe3, 0x4d, 0x65,
            0x9f, 0x2c, 0x4a, 0x71, 0xb8, 0xe3, 0xd6, 0x50
        ]))
        #expect(Data(encoded[33..<41]) == Data([1, 2, 3, 4, 5, 6, 7, 8]))
        #expect(encoded[41] == 0x01)
        #expect(Data(encoded[42...]) == Data([0xaa, 0xbb]))
        #expect(try RelayFileChunk.decode(encoded) == chunk)

        #expect(throws: RelayFileChunkError.tooShort(41)) {
            _ = try RelayFileChunk.decode(Data(repeating: 0, count: 41))
        }
        #expect(throws: RelayFileChunkError.invalidMagic(0x7b)) {
            _ = try RelayFileChunk.decode(Data(repeating: 0x7b, count: 42))
        }
        #expect(throws: RelayFileChunkError.chunkTooLarge(RelayFileChunk.maxChunkBytes + 1)) {
            _ = try RelayFileChunk(
                transferId: transferId,
                fileId: fileId,
                offset: 0,
                isLastChunk: false,
                data: Data(repeating: 0, count: RelayFileChunk.maxChunkBytes + 1)
            )
        }
    }

    @Test("Multi-chunk file streams in order and completes")
    func multiChunkStreaming() throws {
        let directory = try makeDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }

        let contents = Data((0..<(RelayFileChunk.maxChunkBytes + 1_000)).map { UInt8($0 & 0xff) })
        let offer = makeOffer(name: "payload.bin", data: contents)
        let file = try #require(offer.files.first)
        let receiver = RelayFileReceiver()
        receiver.registerOffer(offer)

        let first = try RelayFileChunk(
            transferId: offer.transferId,
            fileId: file.fileId,
            offset: 0,
            isLastChunk: false,
            data: contents.prefix(RelayFileChunk.maxChunkBytes)
        )
        let second = try RelayFileChunk(
            transferId: offer.transferId,
            fileId: file.fileId,
            offset: UInt64(RelayFileChunk.maxChunkBytes),
            isLastChunk: true,
            data: contents.suffix(1_000)
        )

        // A chunk before offset 0 is rejected.
        #expect(throws: RelayFileReceiverError.outOfOrderOffset(
            expected: 0,
            actual: UInt64(RelayFileChunk.maxChunkBytes)
        )) {
            _ = try receiver.ingest(second, destinationDirectory: directory)
        }
        #expect(try receiver.ingest(first, destinationDirectory: directory) == nil)
        let completed = try #require(
            try receiver.ingest(second, destinationDirectory: directory)
        )
        #expect(completed.transferId == offer.transferId)
        #expect(completed.fileId == file.fileId)
        #expect(completed.size == Int64(contents.count))
        #expect(completed.sha256 == file.sha256)
        #expect(try Data(contentsOf: completed.url) == contents)
        #expect(completed.url.deletingLastPathComponent().standardizedFileURL == directory.standardizedFileURL)
    }

    @Test("Zero-byte file is one empty last chunk")
    func zeroByteFile() throws {
        let directory = try makeDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }

        let offer = makeOffer(name: "empty.txt", data: Data())
        let file = try #require(offer.files.first)
        let receiver = RelayFileReceiver()
        receiver.registerOffer(offer)

        let chunk = try RelayFileChunk(
            transferId: offer.transferId,
            fileId: file.fileId,
            offset: 0,
            isLastChunk: true,
            data: Data()
        )
        let completed = try #require(try receiver.ingest(chunk, destinationDirectory: directory))
        #expect(completed.size == 0)
        #expect(completed.sha256 == SHA256Hash.hex(Data()))
        #expect(try Data(contentsOf: completed.url).isEmpty)
        #expect(completed.url.lastPathComponent == "empty.txt")
    }

    @Test("SHA-256 mismatch deletes the temporary file")
    func hashMismatchCleanup() throws {
        let directory = try makeDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }

        let actual = Data(repeating: 0x42, count: 1_000)
        let offer = FileOfferPayload(
            transferId: UUID(),
            files: [
                OfferedFile(
                    fileId: UUID(),
                    name: "wrong.txt",
                    size: Int64(actual.count),
                    sha256: SHA256Hash.hex(Data("different".utf8))
                )
            ]
        )
        let file = try #require(offer.files.first)
        let receiver = RelayFileReceiver()
        receiver.registerOffer(offer)

        let chunk = try RelayFileChunk(
            transferId: offer.transferId,
            fileId: file.fileId,
            offset: 0,
            isLastChunk: true,
            data: actual
        )
        #expect(throws: RelayFileReceiverError.hashMismatch(
            expected: file.sha256,
            actual: SHA256Hash.hex(actual)
        )) {
            _ = try receiver.ingest(chunk, destinationDirectory: directory)
        }
        #expect(try FileManager.default.contentsOfDirectory(atPath: directory.path).isEmpty)
    }

    @Test("Path traversal in the offered name cannot escape the destination")
    func pathTraversal() throws {
        let directory = try makeDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }

        let contents = Data("safe contents".utf8)
        let offer = makeOffer(name: "../../../evil.txt", data: contents)
        let file = try #require(offer.files.first)
        let receiver = RelayFileReceiver()
        receiver.registerOffer(offer)

        let chunk = try RelayFileChunk(
            transferId: offer.transferId,
            fileId: file.fileId,
            offset: 0,
            isLastChunk: true,
            data: contents
        )
        let completed = try #require(try receiver.ingest(chunk, destinationDirectory: directory))
        #expect(completed.url.lastPathComponent == "evil.txt")
        #expect(completed.url.deletingLastPathComponent().standardizedFileURL == directory.standardizedFileURL)
        #expect(try Data(contentsOf: completed.url) == contents)
    }

    @Test("Large 22 MiB multi-chunk file streams in order with verified SHA-256")
    func largeMultiChunkStreaming() throws {
        let directory = try makeDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }

        let chunkSize = RelayFileChunk.maxChunkBytes
        let totalSize = 22 * 1024 * 1024
        var contents = Data()
        contents.reserveCapacity(totalSize)
        var chunks: [Data] = []
        var sliceOffset = 0
        var chunkIndex = 0
        while sliceOffset < totalSize {
            let blockSize = min(chunkSize, totalSize - sliceOffset)
            let seed = UInt8((chunkIndex * 31) & 0xff)
            var block = Data(count: blockSize)
            block.withUnsafeMutableBytes { raw in
                guard let base = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
                for offset in 0..<blockSize {
                    base[offset] = seed &+ UInt8(offset & 0xff)
                }
            }
            chunks.append(block)
            contents.append(block)
            sliceOffset += blockSize
            chunkIndex += 1
        }
        let chunkCount = chunks.count
        #expect(contents.count == totalSize)
        #expect(contents.count == 22 * 1024 * 1024)
        #expect(chunkCount == (totalSize + chunkSize - 1) / chunkSize)
        let lastChunk = try #require(chunks.last)
        #expect(lastChunk.count < RelayFileChunk.maxChunkBytes)

        let offer = makeOffer(name: "large-video.mp4", data: contents)
        let file = try #require(offer.files.first)
        let receiver = RelayFileReceiver()
        receiver.registerOffer(offer)

        var completed: CompletedRelayFile?
        var offset: UInt64 = 0
        for (index, block) in chunks.enumerated() {
            let isLast = index == chunkCount - 1
            let chunk = try RelayFileChunk(
                transferId: offer.transferId,
                fileId: file.fileId,
                offset: offset,
                isLastChunk: isLast,
                data: block
            )
            let result = try receiver.ingest(chunk, destinationDirectory: directory)
            if isLast {
                completed = result
            } else {
                #expect(result == nil)
            }
            offset += UInt64(block.count)
        }

        let finished = try #require(completed)
        #expect(finished.transferId == offer.transferId)
        #expect(finished.fileId == file.fileId)
        #expect(finished.size == Int64(totalSize))
        #expect(finished.sha256 == file.sha256)
        #expect(try Data(contentsOf: finished.url) == contents)
    }
}

// MARK: - Transport plumbing

@Suite("Transport plumbing")
struct TransportPlumbingTests {
    private func makeIdentities() throws -> (DeviceIdentity, DeviceIdentity) {
        let alice = try DeviceIdentity(
            deviceId: try #require(UUID(uuidString: "0f8fad5b-d9cb-469f-a165-70867728950e")),
            commonName: "Alice"
        )
        let bob = try DeviceIdentity(
            deviceId: try #require(UUID(uuidString: "9f2c4a71-b8e3-4d65-9f2c-4a71b8e3d650")),
            commonName: "Bob"
        )
        return (alice, bob)
    }

    @Test("Handshake driver mirrors sessions and exchanges control envelopes")
    func handshakeDriver() throws {
        let (alice, bob) = try makeIdentities()
        let aliceTrustsBob = InMemoryTrustStore(peers: [makeTrustedPeer(identity: bob, os: .android)])
        let bobTrustsAlice = InMemoryTrustStore(peers: [makeTrustedPeer(identity: alice, os: .macos)])

        var initiator = E2EEHandshakeState(role: .initiator)
        var responder = E2EEHandshakeState(role: .responder)

        let hello = try initiator.makeInitiatorHello(identity: alice)
        let responderOutcome = try responder.receive(
            hello,
            identity: bob,
            trustStore: bobTrustsAlice
        )
        guard case .established(let reply, var bobSession, let bobPeer) = responderOutcome else {
            Issue.record("responder did not establish a session")
            return
        }
        #expect(bobPeer.deviceId == alice.deviceId)
        let ack = try #require(reply)

        let initiatorOutcome = try initiator.receive(
            ack,
            identity: alice,
            trustStore: aliceTrustsBob
        )
        guard case .established(let initiatorReply, var aliceSession, let alicePeer)
            = initiatorOutcome
        else {
            Issue.record("initiator did not establish a session")
            return
        }
        #expect(initiatorReply == nil)
        #expect(alicePeer.deviceId == bob.deviceId)

        let envelope = ControlEnvelope(payload: .ping(PingPayload(nonce: "abc123")))
        let record = try aliceSession.seal(try envelope.canonicalJSON())
        #expect(try ControlEnvelope.decode(from: bobSession.open(record)) == envelope)

        let pong = ControlEnvelope(payload: .pong(PongPayload(nonce: "abc123")))
        let back = try bobSession.seal(try pong.canonicalJSON())
        #expect(try ControlEnvelope.decode(from: aliceSession.open(back)) == pong)
    }

    @Test("Re-initializing handshake replaces an established session with fresh keys and reset counters")
    func reinitializeHandshakeReplacesSession() throws {
        let (alice, bob) = try makeIdentities()
        let aliceTrustsBob = InMemoryTrustStore(peers: [makeTrustedPeer(identity: bob, os: .android)])
        let bobTrustsAlice = InMemoryTrustStore(peers: [makeTrustedPeer(identity: alice, os: .macos)])

        func completeHandshake() throws -> (E2EESession, E2EESession) {
            var initiator = E2EEHandshakeState(role: .initiator)
            var responder = E2EEHandshakeState(role: .responder)

            let hello = try initiator.makeInitiatorHello(identity: alice)
            guard case .established(let reply, let bobSession, _) = try responder.receive(
                hello,
                identity: bob,
                trustStore: bobTrustsAlice
            ) else {
                throw RelayTransportError.handshakeFailed
            }
            let ack = try #require(reply)
            guard case .established(let initiatorReply, let aliceSession, _) = try initiator.receive(
                ack,
                identity: alice,
                trustStore: aliceTrustsBob
            ) else {
                throw RelayTransportError.handshakeFailed
            }
            #expect(initiatorReply == nil)
            return (aliceSession, bobSession)
        }

        // First session exchanges traffic and advances counters past 1.
        var (aliceFirst, bobFirst) = try completeHandshake()
        let ping1 = ControlEnvelope(payload: .ping(PingPayload(nonce: "first-ping")))
        let record1 = try aliceFirst.seal(try ping1.canonicalJSON())
        #expect(try ControlEnvelope.decode(from: bobFirst.open(record1)) == ping1)
        let pong1 = ControlEnvelope(payload: .pong(PongPayload(nonce: "first-ping")))
        let back1 = try bobFirst.seal(try pong1.canonicalJSON())
        #expect(try ControlEnvelope.decode(from: aliceFirst.open(back1)) == pong1)
        #expect(aliceFirst.nextSendCounter == 2)
        #expect(bobFirst.lastAcceptedCounter == 1)

        // Second handshake replaces the established session with fresh keys and reset counters.
        var (aliceSecond, bobSecond) = try completeHandshake()
        #expect(aliceSecond.nextSendCounter == 1)
        #expect(bobSecond.nextSendCounter == 1)
        #expect(aliceSecond.lastAcceptedCounter == 0)
        #expect(bobSecond.lastAcceptedCounter == 0)

        // A record sealed under the old session fails authentication (counter 2 > 0, so not replay).
        let staleRecord = try aliceFirst.seal(Data("stale".utf8))
        #expect(throws: E2EEError.authenticationFailed) {
            _ = try bobSecond.open(staleRecord)
        }
        #expect(bobSecond.lastAcceptedCounter == 0)

        // The new session exchanges bidirectional envelopes starting from counter 1.
        let ping2 = ControlEnvelope(payload: .ping(PingPayload(nonce: "second-ping")))
        let record2 = try aliceSecond.seal(try ping2.canonicalJSON())
        #expect(aliceSecond.nextSendCounter == 2)
        #expect(try ControlEnvelope.decode(from: bobSecond.open(record2)) == ping2)
        #expect(bobSecond.lastAcceptedCounter == 1)

        let pong2 = ControlEnvelope(payload: .pong(PongPayload(nonce: "second-ping")))
        let back2 = try bobSecond.seal(try pong2.canonicalJSON())
        #expect(bobSecond.nextSendCounter == 2)
        #expect(try ControlEnvelope.decode(from: aliceSecond.open(back2)) == pong2)
        #expect(aliceSecond.lastAcceptedCounter == 1)
    }

    @Test("Relay WebSocket URL follows the base URL, room and role")
    func relayWebSocketURL() throws {
        let (alice, bob) = try makeIdentities()
        let room = try RelayRoom(
            localDeviceId: alice.deviceId,
            localFingerprint: alice.fingerprint,
            peerDeviceId: bob.deviceId,
            peerFingerprint: bob.fingerprint
        )
        let base = try #require(URL(string: "wss://relay.example.com"))
        let url = try RelayClientTransport.websocketURL(baseURL: base, room: room)
        #expect(
            url.absoluteString
                == "wss://relay.example.com/v1/relay?room=\(room.roomId)&role=\(room.role.rawValue)"
        )

        // http(s) convenience schemes map to ws(s) and an existing path is kept.
        let local = try #require(URL(string: "http://localhost:8787/relay/"))
        let localURL = try RelayClientTransport.websocketURL(baseURL: local, room: room)
        #expect(localURL.absoluteString.hasPrefix("ws://localhost:8787/relay/v1/relay?room="))

        #expect(throws: RelayTransportError.invalidBaseURL) {
            try RelayClientTransport.websocketURL(
                baseURL: try #require(URL(string: "ftp://relay.example.com")),
                room: room
            )
        }
    }
}

// MARK: - BLE

@Suite("BLE chunk codec")struct BleChunkCodecTests {
    @Test("Chunks round-trip out of order")
    func roundTripOutOfOrder() throws {
        let payload = Data((0..<1_000).map { UInt8($0 & 0xff) })
        let chunks = try BleChunkCodec.chunks(payload, messageId: 7, maxChunkBytes: 100)
        #expect(chunks.count == 10)
        #expect(chunks.allSatisfy { $0.count == BleChunkCodec.headerLength + 100 })

        let clock = ManualClock()
        let reassembler = BleChunkReassembler(clock: { clock.now })
        var result: Data?
        for chunk in chunks.reversed() {
            if let completed = try reassembler.accept(chunk) { result = completed }
        }
        #expect(result == payload)
        #expect(reassembler.pendingMessageIds.isEmpty)
    }

    @Test("Interleaved messages and an empty message")
    func interleavedAndEmpty() throws {
        let first = Data(repeating: 0x11, count: 50)
        let second = Data(repeating: 0x22, count: 70)
        let firstChunks = try BleChunkCodec.chunks(first, messageId: 1, maxChunkBytes: 20)
        let secondChunks = try BleChunkCodec.chunks(second, messageId: 2, maxChunkBytes: 20)

        let reassembler = BleChunkReassembler()
        var firstResult: Data?
        var secondResult: Data?
        for index in 0..<max(firstChunks.count, secondChunks.count) {
            if index < firstChunks.count {
                firstResult = try reassembler.accept(firstChunks[index]) ?? firstResult
            }
            if index < secondChunks.count {
                secondResult = try reassembler.accept(secondChunks[index]) ?? secondResult
            }
        }
        #expect(firstResult == first)
        #expect(secondResult == second)

        let emptyChunks = try BleChunkCodec.chunks(Data(), messageId: 9)
        #expect(emptyChunks.count == 1)
        #expect(emptyChunks[0].count == BleChunkCodec.headerLength)
        #expect(try reassembler.accept(emptyChunks[0]) == Data())
    }

    @Test("Oversized message is rejected")
    func oversized() throws {
        let reassembler = BleChunkReassembler()
        var chunk = BleChunkCodec.bigEndian(1)
        chunk += BleChunkCodec.bigEndian(0)
        chunk += BleChunkCodec.bigEndian(1)
        let oversized = Data(chunk) + Data(repeating: 0, count: BleChunkCodec.maxReassembledBytes + 1)
        #expect(throws: BleChunkError.messageTooLarge(BleChunkCodec.maxReassembledBytes + 1)) {
            _ = try reassembler.accept(oversized)
        }
        #expect(reassembler.pendingMessageIds.isEmpty)

        #expect(throws: BleChunkError.payloadTooLarge(BleChunkCodec.maxReassembledBytes + 1)) {
            _ = try BleChunkCodec.chunks(
                Data(repeating: 0, count: BleChunkCodec.maxReassembledBytes + 1),
                messageId: 1
            )
        }
    }

    @Test("Incomplete messages expire after 10 seconds")
    func expiry() throws {
        let clock = ManualClock()
        let reassembler = BleChunkReassembler(clock: { clock.now })
        let chunks = try BleChunkCodec.chunks(
            Data(repeating: 0x33, count: 300),
            messageId: 4,
            maxChunkBytes: 100
        )
        #expect(try reassembler.accept(chunks[0]) == nil)
        #expect(try reassembler.accept(chunks[1]) == nil)
        #expect(reassembler.pendingMessageIds == [4])

        clock.advance(by: BleChunkReassembler.staleInterval)
        #expect(reassembler.purgeExpired() == 1)
        #expect(reassembler.pendingMessageIds.isEmpty)
        // The late final chunk cannot complete the expired message.
        #expect(try reassembler.accept(chunks[2]) == nil)
    }

    @Test("Duplicate, inconsistent and malformed chunks are rejected")
    func malformed() throws {
        let reassembler = BleChunkReassembler()
        let chunks = try BleChunkCodec.chunks(
            Data(repeating: 0x44, count: 200),
            messageId: 5,
            maxChunkBytes: 100
        )
        _ = try reassembler.accept(chunks[0])
        #expect(throws: BleChunkError.duplicateChunk(0)) {
            _ = try reassembler.accept(chunks[0])
        }

        var wrongTotal = chunks[1]
        wrongTotal[5] = 0x09
        #expect(throws: BleChunkError.inconsistentTotalChunks(expected: 2, actual: 9)) {
            _ = try reassembler.accept(wrongTotal)
        }

        #expect(throws: BleChunkError.truncatedHeader(3)) {
            _ = try reassembler.accept(Data([0, 1, 0]))
        }
        #expect(throws: BleChunkError.invalidTotalChunks) {
            _ = try reassembler.accept(Data([0, 1, 0, 0, 0, 0]))
        }
        #expect(throws: BleChunkError.invalidChunkIndex(index: 2, total: 2)) {
            _ = try reassembler.accept(Data([0, 1, 0, 2, 0, 2]))
        }
    }
}

// MARK: - LAN endpoint hints

@Suite("LAN endpoint hints")
struct LanEndpointHintTests {
    private func hintData(_ json: String) -> Data {
        var data = Data([LanEndpointHint.magic])
        data.append(Data(json.utf8))
        return data
    }

    @Test("Default LAN port and magic are stable")
    func constants() {
        #expect(AirBridgeDefaults.defaultPort == 47821)
        #expect(LanEndpointHint.magic == 0x4C)
    }

    @Test("Encode/decode round-trips with a fixed byte layout")
    func roundTrip() throws {
        let hint = try LanEndpointHint(hosts: ["192.168.1.7", "10.0.0.5"], port: 47821)
        let encoded = try hint.encode()
        #expect(encoded.first == 0x4C)
        #expect(
            Data(encoded.dropFirst())
                == Data(#"{"hosts":["192.168.1.7","10.0.0.5"],"port":47821}"#.utf8)
        )
        #expect(try LanEndpointHint.decode(encoded) == hint)
    }

    @Test("An empty host list still round-trips")
    func emptyHosts() throws {
        let hint = try LanEndpointHint(hosts: [], port: 47821)
        #expect(try LanEndpointHint.decode(try hint.encode()) == hint)
    }

    @Test("Constructor rejects invalid input")
    func constructorValidation() {
        #expect(throws: LanEndpointHintError.invalidPort(0)) {
            try LanEndpointHint(hosts: ["192.168.1.7"], port: 0)
        }
        #expect(throws: LanEndpointHintError.invalidHost("127.0.0.1")) {
            try LanEndpointHint(hosts: ["127.0.0.1"], port: 47821)
        }
        #expect(throws: LanEndpointHintError.tooManyHosts(9)) {
            try LanEndpointHint(
                hosts: (1...9).map { "192.168.1.\($0)" },
                port: 47821
            )
        }
    }

    @Test("Decode rejects malformed or unsafe hints")
    func decodeRejects() {
        #expect(throws: LanEndpointHintError.empty) {
            try LanEndpointHint.decode(Data())
        }
        #expect(throws: LanEndpointHintError.invalidMagic(0x46)) {
            try LanEndpointHint.decode(Data([0x46]) + Data("{}".utf8))
        }
        #expect(throws: LanEndpointHintError.malformedPayload) {
            try LanEndpointHint.decode(hintData("not json"))
        }
        #expect(throws: LanEndpointHintError.malformedPayload) {
            try LanEndpointHint.decode(hintData(#"{"hosts":"192.168.1.7","port":47821}"#))
        }
        #expect(throws: LanEndpointHintError.malformedPayload) {
            try LanEndpointHint.decode(hintData(#"{"hosts":[1],"port":47821}"#))
        }
        #expect(throws: LanEndpointHintError.malformedPayload) {
            try LanEndpointHint.decode(hintData(#"{"hosts":["192.168.1.7"],"port":true}"#))
        }
        #expect(throws: LanEndpointHintError.malformedPayload) {
            try LanEndpointHint.decode(hintData(#"{"hosts":["192.168.1.7"],"port":"47821"}"#))
        }
        #expect(throws: LanEndpointHintError.invalidPort(0)) {
            try LanEndpointHint.decode(hintData(#"{"hosts":["192.168.1.7"],"port":0}"#))
        }
        #expect(throws: LanEndpointHintError.invalidPort(65536)) {
            try LanEndpointHint.decode(hintData(#"{"hosts":["192.168.1.7"],"port":65536}"#))
        }
        for host in ["127.0.0.1", "169.254.10.2", "8.8.8.8", "::1"] {
            #expect(throws: LanEndpointHintError.invalidHost(host)) {
                try LanEndpointHint.decode(
                    hintData(#"{"hosts":["\#(host)"],"port":47821}"#)
                )
            }
        }
        let nineHosts = (1...9).map { "192.168.1.\($0)" }
        let json = "{\"hosts\":[\(nineHosts.map { "\"\($0)\"" }.joined(separator: ","))],\"port\":47821}"
        #expect(throws: LanEndpointHintError.tooManyHosts(9)) {
            try LanEndpointHint.decode(hintData(json))
        }
    }

    @Test("Only RFC 1918 IPv4 addresses count as private")
    func rfc1918() {
        for address in [
            "10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.255.254",
            "192.168.0.1", "192.168.255.255"
        ] {
            #expect(LanAddressMatcher.isPrivateIPv4(address), "\(address) should be private")
        }
        for address in [
            "172.15.255.255", "172.32.0.0", "11.0.0.1", "192.169.0.1",
            "127.0.0.1", "169.254.1.1", "8.8.8.8", "0.0.0.0", "255.255.255.255",
            "192.168.1", "192.168.1.256", "192.168.01.1",
            "::1", "fe80::1", "example.com", ""
        ] {
            #expect(!LanAddressMatcher.isPrivateIPv4(address), "\(address) should not be private")
        }
    }

    @Test("Slash-24 comparison needs two valid IPv4 addresses")
    func slash24() {
        #expect(LanAddressMatcher.sharesSlash24("192.168.1.7", "192.168.1.200"))
        #expect(!LanAddressMatcher.sharesSlash24("192.168.1.7", "192.168.2.7"))
        #expect(!LanAddressMatcher.sharesSlash24("192.168.1.7", "not-an-ip"))
    }

    @Test("Candidates prefer the local /24, keep the rest and deduplicate")
    func prioritize() {
        #expect(
            LanAddressMatcher.prioritizeCandidates(
                remoteHosts: ["10.0.0.5", "192.168.1.9", "10.0.0.5", "172.16.4.4", "8.8.8.8"],
                localHosts: ["192.168.1.20"]
            ) == ["192.168.1.9", "10.0.0.5", "172.16.4.4"]
        )
        // No private local address: suppress every probe.
        #expect(
            LanAddressMatcher.prioritizeCandidates(
                remoteHosts: ["192.168.1.9", "10.0.0.5"],
                localHosts: []
            ).isEmpty
        )
        #expect(
            LanAddressMatcher.prioritizeCandidates(
                remoteHosts: ["192.168.1.9"],
                localHosts: ["127.0.0.1", "8.8.8.8"]
            ).isEmpty
        )
    }

    @Test("Without Bonjour, the bulk address comes from the live connection, then the hint")
    func fallbackEndpoint() throws {
        let hint = try LanEndpointHint(hosts: ["10.0.0.5", "192.168.1.9"], port: 50000)
        let local = ["192.168.1.20"]

        // The live control connection's address wins, on the hint's port.
        let fromSession = LanAddressMatcher.fallbackEndpoint(
            sessionHost: "192.168.1.5", hint: hint, localHosts: local
        )
        #expect(fromSession?.host == "192.168.1.5")
        #expect(fromSession?.port == 50000)

        // No hint: the live connection on the default port.
        let defaultPort = LanAddressMatcher.fallbackEndpoint(
            sessionHost: "192.168.1.5", hint: nil, localHosts: local
        )
        #expect(defaultPort?.host == "192.168.1.5")
        #expect(defaultPort?.port == AirBridgeDefaults.defaultPort)

        // No live connection: the hint host on the local /24.
        let fromHint = LanAddressMatcher.fallbackEndpoint(
            sessionHost: nil, hint: hint, localHosts: local
        )
        #expect(fromHint?.host == "192.168.1.9")
        #expect(fromHint?.port == 50000)

        // Nothing to go on, or no local network: no address.
        #expect(LanAddressMatcher.fallbackEndpoint(sessionHost: nil, hint: nil, localHosts: local) == nil)
        #expect(LanAddressMatcher.fallbackEndpoint(sessionHost: "", hint: nil, localHosts: local) == nil)
        #expect(LanAddressMatcher.fallbackEndpoint(sessionHost: nil, hint: hint, localHosts: []) == nil)
    }
}
