import CryptoKit
import Foundation
import Security

// MARK: - Roles and rooms

/// Deterministic relay role (PROTOCOL §15.1).
public enum RelayRole: String, CaseIterable, Codable, Sendable {
    case initiator
    case responder

    public var peerRole: RelayRole { self == .initiator ? .responder : .initiator }
}

public enum RelayError: Error, Equatable, Sendable {
    case invalidFingerprint(String)
    case identicalDevice
    case emptyFrame
    case unknownFrameType(UInt8)
    case invalidDataLength(Int)
    case malformedControlFrame(RelayFrameType)
}

/// A blinded relay room derived from the two pinned certificate fingerprints (PROTOCOL §15.1).
public struct RelayRoom: Equatable, Sendable {
    public static let roomIdPrefix = "airbridge-room-v1:"

    public let roomId: String
    public let role: RelayRole
    public let localDeviceId: UUID
    public let peerDeviceId: UUID
    public let localFingerprint: String
    public let peerFingerprint: String

    public init(
        localDeviceId: UUID,
        localFingerprint: String,
        peerDeviceId: UUID,
        peerFingerprint: String
    ) throws {
        try Self.validateFingerprint(localFingerprint)
        try Self.validateFingerprint(peerFingerprint)
        let local = localDeviceId.uuidString.lowercased()
        let peer = peerDeviceId.uuidString.lowercased()
        guard local != peer else { throw RelayError.identicalDevice }
        self.roomId = try Self.roomId(fingerprintA: localFingerprint, fingerprintB: peerFingerprint)
        self.role = local < peer ? .initiator : .responder
        self.localDeviceId = localDeviceId
        self.peerDeviceId = peerDeviceId
        self.localFingerprint = localFingerprint
        self.peerFingerprint = peerFingerprint
    }

    /// `SHA256_hex("airbridge-room-v1:" + min(fpA, fpB) + ":" + max(fpA, fpB))`.
    public static func roomId(fingerprintA: String, fingerprintB: String) throws -> String {
        try validateFingerprint(fingerprintA)
        try validateFingerprint(fingerprintB)
        let low = min(fingerprintA, fingerprintB)
        let high = max(fingerprintA, fingerprintB)
        return SHA256Hash.hex("\(roomIdPrefix)\(low):\(high)")
    }

    /// Deterministic role for a pair of device IDs.
    public static func role(localDeviceId: UUID, peerDeviceId: UUID) -> RelayRole {
        localDeviceId.uuidString.lowercased() < peerDeviceId.uuidString.lowercased()
            ? .initiator
            : .responder
    }

    /// `/v1/relay?room=<roomId>&role=<role>` (PROTOCOL §16.1).
    public var websocketPath: String {
        "/v1/relay?room=\(roomId)&role=\(role.rawValue)"
    }

    private static func validateFingerprint(_ value: String) throws {
        guard Hex.isValid(value, count: 64) else {
            throw RelayError.invalidFingerprint(value)
        }
    }
}

// MARK: - Relay frames

/// Binary relay WebSocket frame types (PROTOCOL §16.1).
public enum RelayFrameType: UInt8, CaseIterable, Sendable {
    case peerReady = 0x01
    case data = 0x02
    case peerLeft = 0x03
}

public enum RelayFrame: Equatable, Sendable {
    public static let maxDataBytes = 1_100_000

    case peerReady
    case data(Data)
    case peerLeft

    public var frameType: RelayFrameType {
        switch self {
        case .peerReady: return .peerReady
        case .data: return .data
        case .peerLeft: return .peerLeft
        }
    }

    public func encoded() throws -> Data {
        switch self {
        case .peerReady:
            return Data([RelayFrameType.peerReady.rawValue])
        case .peerLeft:
            return Data([RelayFrameType.peerLeft.rawValue])
        case .data(let payload):
            guard !payload.isEmpty, payload.count <= Self.maxDataBytes else {
                throw RelayError.invalidDataLength(payload.count)
            }
            return Data([RelayFrameType.data.rawValue]) + payload
        }
    }

    public static func decode(_ frame: Data) throws -> RelayFrame {
        let bytes = [UInt8](frame)
        guard let first = bytes.first else { throw RelayError.emptyFrame }
        guard let type = RelayFrameType(rawValue: first) else {
            throw RelayError.unknownFrameType(first)
        }
        switch type {
        case .peerReady:
            guard bytes.count == 1 else { throw RelayError.malformedControlFrame(type) }
            return .peerReady
        case .peerLeft:
            guard bytes.count == 1 else { throw RelayError.malformedControlFrame(type) }
            return .peerLeft
        case .data:
            let payload = Data(bytes.dropFirst())
            guard !payload.isEmpty, payload.count <= maxDataBytes else {
                throw RelayError.invalidDataLength(payload.count)
            }
            return .data(payload)
        }
    }
}

// MARK: - Errors

public enum E2EEError: Error, Equatable, Sendable {
    case malformedHandshake(String)
    case unexpectedMessageType
    case untrustedCertificate
    case invalidCertificate
    case invalidSignature
    case invalidEphemeralKey
    case invalidKeyMaterial
    case malformedRecord
    case counterReplay
    case counterOverflow
    case authenticationFailed
}

// MARK: - Handshake

/// One plaintext handshake message carried inside a relay DATA frame or BLE chunk
/// (PROTOCOL §15.2).
public struct E2EEHandshake: Equatable, Sendable {
    public enum MessageType: String, Sendable {
        case hello
        case helloAck = "hello_ack"
    }

    public static let signedPrefixInit = "airbridge-e2ee-v1|init|"
    public static let signedPrefixResp = "airbridge-e2ee-v1|resp|"
    public static let nonceLength = 32
    public static let uncompressedPublicKeyLength = 65

    public let messageType: MessageType
    public let deviceId: UUID
    public let ephemeralPublicKey: Data
    public let nonce: Data
    public let certificateDER: Data
    public let signature: Data

    public init(
        messageType: MessageType,
        deviceId: UUID,
        ephemeralPublicKey: Data,
        nonce: Data,
        certificateDER: Data,
        signature: Data
    ) throws {
        guard ephemeralPublicKey.count == Self.uncompressedPublicKeyLength,
              ephemeralPublicKey.first == 0x04
        else {
            throw E2EEError.invalidEphemeralKey
        }
        guard nonce.count == Self.nonceLength else {
            throw E2EEError.malformedHandshake("nonce")
        }
        guard !certificateDER.isEmpty, !signature.isEmpty else {
            throw E2EEError.malformedHandshake("certDer/sig")
        }
        self.messageType = messageType
        self.deviceId = deviceId
        self.ephemeralPublicKey = ephemeralPublicKey
        self.nonce = nonce
        self.certificateDER = certificateDER
        self.signature = signature
    }

    // MARK: Encoding

    private static let fieldNames: Set<String> = [
        "t", "deviceId", "ephemeralPub", "nonce", "certDer", "sig"
    ]

    public func encoded() throws -> Data {
        let object: [String: Any] = [
            "t": messageType.rawValue,
            "deviceId": deviceId.uuidString.lowercased(),
            "ephemeralPub": ephemeralPublicKey.base64EncodedString(),
            "nonce": nonce.base64EncodedString(),
            "certDer": certificateDER.base64EncodedString(),
            "sig": signature.base64EncodedString()
        ]
        return try JSONSerialization.data(withJSONObject: object, options: [.sortedKeys])
    }

    public static func decode(_ data: Data) throws -> E2EEHandshake {
        let object: [String: Any]
        do {
            guard let parsed = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
                throw E2EEError.malformedHandshake("not an object")
            }
            object = parsed
        } catch let error as E2EEError {
            throw error
        } catch {
            throw E2EEError.malformedHandshake("invalid JSON")
        }

        guard Set(object.keys) == fieldNames else {
            throw E2EEError.malformedHandshake("fields")
        }
        guard let typeRaw = object["t"] as? String,
              let messageType = MessageType(rawValue: typeRaw)
        else {
            throw E2EEError.malformedHandshake("t")
        }
        guard let deviceIdString = object["deviceId"] as? String,
              let deviceId = UUID(uuidString: deviceIdString),
              deviceIdString == deviceId.uuidString.lowercased()
        else {
            throw E2EEError.malformedHandshake("deviceId")
        }
        guard let ephemeralString = object["ephemeralPub"] as? String,
              let ephemeralPublicKey = Data(base64Encoded: ephemeralString),
              ephemeralPublicKey.count == uncompressedPublicKeyLength,
              ephemeralPublicKey.first == 0x04
        else {
            throw E2EEError.invalidEphemeralKey
        }
        guard let nonceString = object["nonce"] as? String,
              let nonce = Data(base64Encoded: nonceString),
              nonce.count == nonceLength
        else {
            throw E2EEError.malformedHandshake("nonce")
        }
        guard let certString = object["certDer"] as? String,
              let certificateDER = Data(base64Encoded: certString),
              !certificateDER.isEmpty
        else {
            throw E2EEError.malformedHandshake("certDer")
        }
        guard let sigString = object["sig"] as? String,
              let signature = Data(base64Encoded: sigString),
              !signature.isEmpty
        else {
            throw E2EEError.malformedHandshake("sig")
        }
        return try E2EEHandshake(
            messageType: messageType,
            deviceId: deviceId,
            ephemeralPublicKey: ephemeralPublicKey,
            nonce: nonce,
            certificateDER: certificateDER,
            signature: signature
        )
    }

    // MARK: Signed bytes

    public func initiatorSignedBytes() -> Data {
        var out = Data(Self.signedPrefixInit.utf8)
        out.append(Data(deviceId.uuidString.lowercased().utf8))
        out.append(ephemeralPublicKey)
        out.append(nonce)
        return out
    }

    public func responderSignedBytes(
        initiatorEphemeralPublicKey: Data,
        initiatorNonce: Data
    ) -> Data {
        var out = Data(Self.signedPrefixResp.utf8)
        out.append(Data(deviceId.uuidString.lowercased().utf8))
        out.append(ephemeralPublicKey)
        out.append(initiatorEphemeralPublicKey)
        out.append(initiatorNonce)
        out.append(nonce)
        return out
    }

    // MARK: Creation

    public static func makeInitiatorHello(
        identity: DeviceIdentity,
        ephemeralKey: P256.KeyAgreement.PrivateKey,
        nonce: Data = SecureRandom.bytes(count: nonceLength)
    ) throws -> E2EEHandshake {
        let ephemeralPublicKey = ephemeralKey.publicKey.x963Representation
        let unsigned = try E2EEHandshake(
            messageType: .hello,
            deviceId: identity.deviceId,
            ephemeralPublicKey: ephemeralPublicKey,
            nonce: nonce,
            certificateDER: identity.certificateDER,
            signature: Data([0x00])
        )
        let signature = try identity.privateKey
            .signature(for: unsigned.initiatorSignedBytes())
            .derRepresentation
        return try E2EEHandshake(
            messageType: .hello,
            deviceId: identity.deviceId,
            ephemeralPublicKey: ephemeralPublicKey,
            nonce: nonce,
            certificateDER: identity.certificateDER,
            signature: signature
        )
    }

    public static func makeResponderHelloAck(
        identity: DeviceIdentity,
        ephemeralKey: P256.KeyAgreement.PrivateKey,
        nonce: Data = SecureRandom.bytes(count: nonceLength),
        hello: E2EEHandshake
    ) throws -> E2EEHandshake {
        guard hello.messageType == .hello else { throw E2EEError.unexpectedMessageType }
        let ephemeralPublicKey = ephemeralKey.publicKey.x963Representation
        let unsigned = try E2EEHandshake(
            messageType: .helloAck,
            deviceId: identity.deviceId,
            ephemeralPublicKey: ephemeralPublicKey,
            nonce: nonce,
            certificateDER: identity.certificateDER,
            signature: Data([0x00])
        )
        let signedBytes = unsigned.responderSignedBytes(
            initiatorEphemeralPublicKey: hello.ephemeralPublicKey,
            initiatorNonce: hello.nonce
        )
        let signature = try identity.privateKey.signature(for: signedBytes).derRepresentation
        return try E2EEHandshake(
            messageType: .helloAck,
            deviceId: identity.deviceId,
            ephemeralPublicKey: ephemeralPublicKey,
            nonce: nonce,
            certificateDER: identity.certificateDER,
            signature: signature
        )
    }

    // MARK: Verification

    public func verifyInitiatorHello(
        trustStore: any TrustStore
    ) throws -> P256.KeyAgreement.PublicKey {
        guard messageType == .hello else { throw E2EEError.unexpectedMessageType }
        try verifyPinnedCertificate(trustStore: trustStore)
        try verifySignature(over: initiatorSignedBytes())
        return try ephemeralPublicKeyObject()
    }

    public func verifyResponderHelloAck(
        hello: E2EEHandshake,
        trustStore: any TrustStore
    ) throws -> P256.KeyAgreement.PublicKey {
        guard messageType == .helloAck, hello.messageType == .hello else {
            throw E2EEError.unexpectedMessageType
        }
        try verifyPinnedCertificate(trustStore: trustStore)
        try verifySignature(
            over: responderSignedBytes(
                initiatorEphemeralPublicKey: hello.ephemeralPublicKey,
                initiatorNonce: hello.nonce
            )
        )
        return try ephemeralPublicKeyObject()
    }

    private func ephemeralPublicKeyObject() throws -> P256.KeyAgreement.PublicKey {
        do {
            return try P256.KeyAgreement.PublicKey(x963Representation: ephemeralPublicKey)
        } catch {
            throw E2EEError.invalidEphemeralKey
        }
    }

    private func verifyPinnedCertificate(trustStore: any TrustStore) throws {
        guard let peer = try trustStore.peer(deviceId: deviceId) else {
            throw E2EEError.untrustedCertificate
        }
        guard SecureCompare.equals(peer.certificateSha256, SHA256Hash.hex(certificateDER)) else {
            throw E2EEError.untrustedCertificate
        }
    }

    private func verifySignature(over signedBytes: Data) throws {
        guard let certificate = SecCertificateCreateWithData(nil, certificateDER as CFData),
              let publicKey = SecCertificateCopyKey(certificate)
        else {
            throw E2EEError.invalidCertificate
        }
        var error: Unmanaged<CFError>?
        let valid = SecKeyVerifySignature(
            publicKey,
            .ecdsaSignatureMessageX962SHA256,
            signedBytes as CFData,
            signature as CFData,
            &error
        )
        guard valid else { throw E2EEError.invalidSignature }
    }
}

// MARK: - Session

/// The symmetric E2EE session established after a successful handshake (PROTOCOL §15.3/§15.4).
public struct E2EESession: Sendable {
    public static let recordVersion: UInt8 = 0x01
    public static let tagLength = 16
    public static let counterLength = 8
    public static let recordOverhead = 1 + counterLength + tagLength

    public let role: RelayRole
    public let localDeviceId: UUID
    public let peerDeviceId: UUID
    public let initiatorDeviceId: UUID
    public let responderDeviceId: UUID

    private let sendKey: SymmetricKey
    private let receiveKey: SymmetricKey
    private var sendCounter: UInt64 = 0
    private var lastReceivedCounter: UInt64 = 0

    // MARK: Key schedule

    /// HKDF-SHA256 (RFC 5869) as specified in PROTOCOL §15.3.
    public static func deriveKeys(
        sharedSecret: Data,
        initiatorNonce: Data,
        responderNonce: Data,
        initiatorDeviceId: UUID,
        responderDeviceId: UUID
    ) throws -> (keyInitToResp: Data, keyRespToInit: Data) {
        guard sharedSecret.count == 32,
              initiatorNonce.count == E2EEHandshake.nonceLength,
              responderNonce.count == E2EEHandshake.nonceLength
        else {
            throw E2EEError.invalidKeyMaterial
        }
        let low = min(
            initiatorDeviceId.uuidString.lowercased(),
            responderDeviceId.uuidString.lowercased()
        )
        let high = max(
            initiatorDeviceId.uuidString.lowercased(),
            responderDeviceId.uuidString.lowercased()
        )
        let info = Data("airbridge-e2ee-v1|\(low)|\(high)".utf8)
        let salt = initiatorNonce + responderNonce
        let okm = hkdfSHA256(
            inputKeyMaterial: sharedSecret,
            salt: salt,
            info: info,
            outputByteCount: 64
        )
        return (okm.prefix(32), okm.suffix(32))
    }

    /// HKDF-SHA256 (RFC 5869) expand/extract helper.
    public static func hkdfSHA256(
        inputKeyMaterial: Data,
        salt: Data,
        info: Data,
        outputByteCount: Int
    ) -> Data {
        let key = HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: inputKeyMaterial),
            salt: salt,
            info: info,
            outputByteCount: outputByteCount
        )
        return key.withUnsafeBytes { Data($0) }
    }

    /// ECDH P-256 shared secret as its 32-byte x-coordinate.
    public static func sharedSecret(
        localEphemeralKey: P256.KeyAgreement.PrivateKey,
        peerEphemeralPublicKey: P256.KeyAgreement.PublicKey
    ) throws -> Data {
        let secret = try localEphemeralKey.sharedSecretFromKeyAgreement(
            with: peerEphemeralPublicKey
        )
        return secret.withUnsafeBytes { Data($0) }
    }

    // MARK: Initialization

    public init(
        role: RelayRole,
        localDeviceId: UUID,
        peerDeviceId: UUID,
        initiatorDeviceId: UUID,
        responderDeviceId: UUID,
        keyInitToResp: Data,
        keyRespToInit: Data
    ) throws {
        guard keyInitToResp.count == 32, keyRespToInit.count == 32 else {
            throw E2EEError.invalidKeyMaterial
        }
        if role == .initiator {
            guard localDeviceId == initiatorDeviceId, peerDeviceId == responderDeviceId else {
                throw E2EEError.invalidKeyMaterial
            }
            self.sendKey = SymmetricKey(data: keyInitToResp)
            self.receiveKey = SymmetricKey(data: keyRespToInit)
        } else {
            guard localDeviceId == responderDeviceId, peerDeviceId == initiatorDeviceId else {
                throw E2EEError.invalidKeyMaterial
            }
            self.sendKey = SymmetricKey(data: keyRespToInit)
            self.receiveKey = SymmetricKey(data: keyInitToResp)
        }
        self.role = role
        self.localDeviceId = localDeviceId
        self.peerDeviceId = peerDeviceId
        self.initiatorDeviceId = initiatorDeviceId
        self.responderDeviceId = responderDeviceId
    }

    public init(
        role: RelayRole,
        localDeviceId: UUID,
        peerDeviceId: UUID,
        initiatorDeviceId: UUID,
        responderDeviceId: UUID,
        sharedSecret: Data,
        initiatorNonce: Data,
        responderNonce: Data
    ) throws {
        let keys = try Self.deriveKeys(
            sharedSecret: sharedSecret,
            initiatorNonce: initiatorNonce,
            responderNonce: responderNonce,
            initiatorDeviceId: initiatorDeviceId,
            responderDeviceId: responderDeviceId
        )
        try self.init(
            role: role,
            localDeviceId: localDeviceId,
            peerDeviceId: peerDeviceId,
            initiatorDeviceId: initiatorDeviceId,
            responderDeviceId: responderDeviceId,
            keyInitToResp: keys.keyInitToResp,
            keyRespToInit: keys.keyRespToInit
        )
    }

    public init(
        role: RelayRole,
        localDeviceId: UUID,
        peerDeviceId: UUID,
        initiatorDeviceId: UUID,
        responderDeviceId: UUID,
        localEphemeralKey: P256.KeyAgreement.PrivateKey,
        peerEphemeralPublicKey: P256.KeyAgreement.PublicKey,
        initiatorNonce: Data,
        responderNonce: Data
    ) throws {
        try self.init(
            role: role,
            localDeviceId: localDeviceId,
            peerDeviceId: peerDeviceId,
            initiatorDeviceId: initiatorDeviceId,
            responderDeviceId: responderDeviceId,
            sharedSecret: Self.sharedSecret(
                localEphemeralKey: localEphemeralKey,
                peerEphemeralPublicKey: peerEphemeralPublicKey
            ),
            initiatorNonce: initiatorNonce,
            responderNonce: responderNonce
        )
    }

    // MARK: Counters

    public var nextSendCounter: UInt64 { sendCounter + 1 }
    public var lastAcceptedCounter: UInt64 { lastReceivedCounter }

    // MARK: Records

    /// Encrypts one record. The counter starts at 1 and increases monotonically.
    public mutating func seal(_ plaintext: Data) throws -> Data {
        guard sendCounter < UInt64.max else { throw E2EEError.counterOverflow }
        let counter = sendCounter + 1
        let counterBytes = Self.bigEndianBytes(counter)
        let nonceData = Data([0x00, 0x00, 0x00, 0x00]) + counterBytes
        let sealed: AES.GCM.SealedBox
        do {
            let nonce = try AES.GCM.Nonce(data: nonceData)
            sealed = try AES.GCM.seal(
                plaintext,
                using: sendKey,
                nonce: nonce,
                authenticating: counterBytes
            )
        } catch {
            throw E2EEError.authenticationFailed
        }
        sendCounter = counter
        return Data([Self.recordVersion]) + counterBytes + sealed.ciphertext + sealed.tag
    }

    /// Decrypts one record, rejecting malformed records, counter 0 and replays.
    public mutating func open(_ record: Data) throws -> Data {
        let bytes = [UInt8](record)
        guard bytes.count >= Self.recordOverhead, bytes[0] == Self.recordVersion else {
            throw E2EEError.malformedRecord
        }
        let counterBytes = Data(bytes[1..<9])
        let counter = Self.uint64(counterBytes)
        guard counter != 0, counter > lastReceivedCounter else {
            throw E2EEError.counterReplay
        }
        let ciphertext = Data(bytes[9..<(bytes.count - Self.tagLength)])
        let tag = Data(bytes[(bytes.count - Self.tagLength)...])
        let nonceData = Data([0x00, 0x00, 0x00, 0x00]) + counterBytes
        let plaintext: Data
        do {
            let nonce = try AES.GCM.Nonce(data: nonceData)
            let box = try AES.GCM.SealedBox(
                nonce: nonce,
                ciphertext: ciphertext,
                tag: tag
            )
            plaintext = try AES.GCM.open(box, using: receiveKey, authenticating: counterBytes)
        } catch {
            throw E2EEError.authenticationFailed
        }
        lastReceivedCounter = counter
        return plaintext
    }

    // MARK: Helpers

    static func bigEndianBytes(_ value: UInt64) -> Data {
        Data([
            UInt8((value >> 56) & 0xff),
            UInt8((value >> 48) & 0xff),
            UInt8((value >> 40) & 0xff),
            UInt8((value >> 32) & 0xff),
            UInt8((value >> 24) & 0xff),
            UInt8((value >> 16) & 0xff),
            UInt8((value >> 8) & 0xff),
            UInt8(value & 0xff)
        ])
    }

    static func uint64(_ data: Data) -> UInt64 {
        data.reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
    }
}
