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
