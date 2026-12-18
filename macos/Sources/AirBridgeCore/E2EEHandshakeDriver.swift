import CryptoKit
import Foundation

// MARK: - Handshake driver

/// Drives one E2EE handshake (PROTOCOL §15.2) on top of an arbitrary transport.
///
/// The driver is deliberately transport-agnostic: the relay WebSocket and the
/// BLE peripheral both feed plaintext `DATA`/chunk payloads into `receive(_:)`
/// and forward the returned `hello`/`hello_ack` reply over the same transport.
/// Once a handshake completes it returns the established ``E2EESession`` plus
/// the pinned ``TrustedPeer`` that the session belongs to.
internal struct E2EEHandshakeState {
    enum Outcome {
        /// The handshake completed. `reply` is the `hello_ack` that must be sent
        /// back to the initiator before encrypted records are exchanged.
        case established(reply: Data?, session: E2EESession, peer: TrustedPeer)
    }

    let role: RelayRole
    private let ephemeralKey: P256.KeyAgreement.PrivateKey
    private let nonce: Data
    private var localHello: E2EEHandshake?

    /// Creates a fresh handshake: new ephemeral ECDH key and a fresh 32-byte nonce.
    init(role: RelayRole) {
        self.role = role
        self.ephemeralKey = P256.KeyAgreement.PrivateKey()
        self.nonce = SecureRandom.bytes(count: E2EEHandshake.nonceLength)
    }

    /// Initiator: builds and remembers the signed `hello` message.
    mutating func makeInitiatorHello(identity: DeviceIdentity) throws -> Data {
        guard role == .initiator else { throw E2EEError.unexpectedMessageType }
        let hello = try E2EEHandshake.makeInitiatorHello(
            identity: identity,
            ephemeralKey: ephemeralKey,
            nonce: nonce
        )
        localHello = hello
        return try hello.encoded()
    }

    /// Processes one plaintext handshake message from the peer.
    mutating func receive(
        _ payload: Data,
        identity: DeviceIdentity,
        trustStore: any TrustStore
    ) throws -> Outcome {
        let message = try E2EEHandshake.decode(payload)

        switch (role, message.messageType) {
        case (.responder, .hello):
            let peerEphemeral = try message.verifyInitiatorHello(trustStore: trustStore)
            let reply = try E2EEHandshake.makeResponderHelloAck(
                identity: identity,
                ephemeralKey: ephemeralKey,
                nonce: nonce,
                hello: message
            )
            let peer = try trustedPeer(deviceId: message.deviceId, in: trustStore)
            let session = try E2EESession(
                role: .responder,
                localDeviceId: identity.deviceId,
                peerDeviceId: message.deviceId,
                initiatorDeviceId: message.deviceId,
                responderDeviceId: identity.deviceId,
                localEphemeralKey: ephemeralKey,
                peerEphemeralPublicKey: peerEphemeral,
                initiatorNonce: message.nonce,
                responderNonce: nonce
            )
            return .established(reply: try reply.encoded(), session: session, peer: peer)

        case (.initiator, .helloAck):
            guard let localHello else { throw E2EEError.unexpectedMessageType }
            let peerEphemeral = try message.verifyResponderHelloAck(
                hello: localHello,
                trustStore: trustStore
            )
            let peer = try trustedPeer(deviceId: message.deviceId, in: trustStore)
            let session = try E2EESession(
                role: .initiator,
                localDeviceId: identity.deviceId,
                peerDeviceId: message.deviceId,
                initiatorDeviceId: identity.deviceId,
                responderDeviceId: message.deviceId,
                localEphemeralKey: ephemeralKey,
                peerEphemeralPublicKey: peerEphemeral,
                initiatorNonce: nonce,
                responderNonce: message.nonce
            )
            return .established(reply: nil, session: session, peer: peer)

        default:
            throw E2EEError.unexpectedMessageType
        }
    }

    private func trustedPeer(deviceId: UUID, in trustStore: any TrustStore) throws -> TrustedPeer {
        guard let peer = try trustStore.peer(deviceId: deviceId) else {
            throw E2EEError.untrustedCertificate
        }
        return peer
    }

    /// Handshake messages are JSON objects; encrypted records start with `0x01`.
    static func isHandshakeMessage(_ payload: Data) -> Bool {
        payload.first == UInt8(ascii: "{")
    }
}
