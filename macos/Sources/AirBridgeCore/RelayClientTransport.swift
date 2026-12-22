import Foundation

// MARK: - Errors

public enum RelayTransportError: Error, Equatable, Sendable, LocalizedError {
    case invalidBaseURL
    case notConnected
    case handshakeFailed
    case unexpectedTextFrame
    case frameTooLarge(Int)

    public var errorDescription: String? {
        switch self {
        case .invalidBaseURL:
            return "The relay server URL is not a valid ws:// or wss:// URL"
        case .notConnected:
            return "The E2EE relay session is not connected"
        case .handshakeFailed:
            return "The E2EE handshake with the peer failed"
        case .unexpectedTextFrame:
            return "The relay sent a text frame; only binary frames are used"
        case .frameTooLarge(let bytes):
            return "A relay payload of \(bytes) bytes is too large"
        }
    }
}

// MARK: - Relay client transport

/// Blind relay WebSocket client (PROTOCOL §15 and §16.1).
///
/// The relay only ever sees the opaque room ID and E2EE ciphertext. This actor
/// owns the WebSocket, runs the E2EE handshake, re-seals outgoing control
/// envelopes and reconnects with exponential backoff (2 s … 30 s) until stopped.
public actor RelayClientTransport {
    public typealias ConnectedHandler = @Sendable (TrustedPeer) -> Void
    public typealias DisconnectedHandler = @Sendable () -> Void
    public typealias EnvelopeHandler = @Sendable (ControlEnvelope, TrustedPeer) -> Void
    public typealias BinaryPayloadHandler = @Sendable (Data, TrustedPeer) -> Void

    public static let initialBackoff: TimeInterval = 2
    public static let maximumBackoff: TimeInterval = 30

    private let identity: DeviceIdentity
    private let trustStore: any TrustStore
    private let peer: TrustedPeer
    private let baseURL: URL
    private let session: URLSession
    private let onConnected: ConnectedHandler?
    private let onDisconnected: DisconnectedHandler?
    private let onEnvelope: EnvelopeHandler?
    private let onBinaryPayload: BinaryPayloadHandler?

    private var socket: URLSessionWebSocketTask?
    private var runTask: Task<Void, Never>?
    private var runGeneration: UInt64 = 0
    private var stopped = true
    private var handshake: E2EEHandshakeState?
    private var e2ee: E2EESession?
    private var connectedPeer: TrustedPeer?

    /// Serializes record sealing + WebSocket writes so AEAD counters never reorder.
    private var sendTail: Task<Void, Error>?
    private var sendGeneration: UInt64 = 0

    public init(
        identity: DeviceIdentity,
        trustStore: any TrustStore,
        peer: TrustedPeer,
        baseURL: URL,
        onConnected: ConnectedHandler? = nil,
        onDisconnected: DisconnectedHandler? = nil,
        onEnvelope: EnvelopeHandler? = nil,
        onBinaryPayload: BinaryPayloadHandler? = nil
    ) {
        self.identity = identity
        self.trustStore = trustStore
        self.peer = peer
        self.baseURL = baseURL
        self.onConnected = onConnected
        self.onDisconnected = onDisconnected
        self.onEnvelope = onEnvelope
        self.onBinaryPayload = onBinaryPayload

        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = 300
        configuration.timeoutIntervalForResource = 0
        configuration.waitsForConnectivity = false
        self.session = URLSession(configuration: configuration)
    }

    // MARK: Public state

    /// True once the E2EE handshake completed and records can be exchanged.
    public var isConnected: Bool { e2ee != nil }

    public var activePeer: TrustedPeer? { connectedPeer }

    // MARK: Lifecycle

    /// Starts connecting and keeps reconnecting until ``stop()`` is called.
    public func start() {
        guard runTask == nil else { return }
        stopped = false
        runGeneration &+= 1
        let generation = runGeneration
        runTask = Task.detached { [weak self] in
            await self?.run(generation: generation)
        }
    }

    public func stop() {
        stopped = true
        runGeneration &+= 1
        runTask?.cancel()
        runTask = nil
        closeSocket()
        handshake = nil
        finishConnection()
    }

    private func run(generation: UInt64) async {
        var backoff = Self.initialBackoff
        while !stopped && !Task.isCancelled {
            let established: Bool
            do {
                established = try await runOnce()
            } catch {
                established = false
            }
            closeSocket()
            finishConnection()
            handshake = nil

            if stopped || Task.isCancelled { break }
            try? await Task.sleep(for: .seconds(backoff))
            if stopped || Task.isCancelled { break }
            backoff = established
                ? Self.initialBackoff
                : min(backoff * 2, Self.maximumBackoff)
        }
        if runGeneration == generation {
            runTask = nil
        }
    }

    /// One WebSocket lifetime. Returns true when the E2EE session was established.
    private func runOnce() async throws -> Bool {
        let room = try RelayRoom(
            localDeviceId: identity.deviceId,
            localFingerprint: identity.fingerprint,
            peerDeviceId: peer.deviceId,
            peerFingerprint: peer.certificateSha256
        )
        let url = try Self.websocketURL(baseURL: baseURL, room: room)

        let task = session.webSocketTask(with: url)
        task.maximumMessageSize = RelayFrame.maxDataBytes + 1
        socket = task
        handshake = E2EEHandshakeState(role: room.role)
        e2ee = nil
        connectedPeer = nil
        task.resume()

        let pingTask = Task {
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(25))
                if Task.isCancelled { break }
                task.sendPing { _ in }
            }
        }
        defer { pingTask.cancel() }

        var established = false
        while !stopped && !Task.isCancelled {
            let message = try await task.receive()
            let data: Data
            switch message {
            case .data(let payload):
                data = payload
            case .string:
                throw RelayTransportError.unexpectedTextFrame
            @unknown default:
                throw RelayTransportError.handshakeFailed
            }

            switch try RelayFrame.decode(data) {
            case .peerReady:
                try await peerReady(room: room)
            case .peerLeft:
                handshake = E2EEHandshakeState(role: room.role)
                finishConnection()
            case .data(let payload):
                if try await handleData(payload) {
                    established = true
                }
            }
        }
        return established
    }

    private func closeSocket() {
        socket?.cancel(with: .goingAway, reason: nil)
        socket = nil
    }

    // MARK: Handshake and records

    private func peerReady(room: RelayRoom) async throws {
        if e2ee != nil {
            finishConnection()
        }
        var state = E2EEHandshakeState(role: room.role)
        handshake = state
        guard room.role == .initiator else {
            return
        }
        let hello = try state.makeInitiatorHello(identity: identity)
        handshake = state
        try await sendFrame(.data(hello))
    }

    /// Returns true when this payload completed the handshake.
    private func handleData(_ payload: Data) async throws -> Bool {
        if var session = e2ee, let peer = connectedPeer {
            let plaintext = try session.open(payload)
            e2ee = session
            // Binary plaintext is either a relay file chunk (0x46) or a LAN
            // endpoint hint (0x4C); both go to the binary handler.
            if plaintext.first == RelayFileChunk.magic || plaintext.first == LanEndpointHint.magic {
                onBinaryPayload?(plaintext, peer)
                return false
            }
            guard let envelope = try ControlEnvelope.decodeIfKnown(from: plaintext) else { return false }
            onEnvelope?(envelope, peer)
            return false
        }

        guard var state = handshake else { throw RelayTransportError.handshakeFailed }
        do {
            let outcome = try state.receive(
                payload,
                identity: identity,
                trustStore: trustStore
            )
            handshake = nil
            switch outcome {
            case .established(let reply, let session, let peer):
                if let reply {
                    try await sendFrame(.data(reply))
                }
                e2ee = session
                connectedPeer = peer
                onConnected?(peer)
                return true
            }
        } catch {
            handshake = nil
            throw error
        }
    }

    private func finishConnection() {
        let wasConnected = connectedPeer != nil
        e2ee = nil
        connectedPeer = nil
        if wasConnected {
            onDisconnected?()
        }
    }

    // MARK: Sending

    /// Seals one control envelope and sends it as a relay `DATA` frame.
    public func send(_ envelope: ControlEnvelope) async throws {
        try await enqueueSend { try envelope.canonicalJSON() }
    }

    /// Seals an arbitrary plaintext (for example a `RelayFileChunk`) into one relay
    /// `DATA` record. It shares the serialized send path with ``send(_:)`` so AEAD
    /// counters never reorder.
    public func sendRawPayload(_ data: Data) async throws {
        try await enqueueSend { data }
    }

    private func enqueueSend(_ plaintext: @escaping @Sendable () throws -> Data) async throws {
        sendGeneration &+= 1
        let generation = sendGeneration
        let previous = sendTail
        let task = Task.detached { [weak self] in
            _ = try? await previous?.value
            guard let self else { throw RelayTransportError.notConnected }
            try await self.performSend(plaintext)
        }
        sendTail = task
        do {
            try await task.value
        } catch {
            if sendGeneration == generation { sendTail = nil }
            throw error
        }
        if sendGeneration == generation { sendTail = nil }
    }

    private func performSend(_ makePlaintext: @Sendable () throws -> Data) async throws {
        guard var session = e2ee, let socket else {
            throw RelayTransportError.notConnected
        }
        let plaintext = try makePlaintext()
        let record = try session.seal(plaintext)
        e2ee = session
        let frame = try RelayFrame.data(record).encoded()
        guard frame.count <= RelayFrame.maxDataBytes + 1 else {
            throw RelayTransportError.frameTooLarge(frame.count)
        }
        try await socket.send(.data(frame))
    }

    private func sendFrame(_ frame: RelayFrame) async throws {
        guard let socket else { throw RelayTransportError.notConnected }
        try await socket.send(.data(try frame.encoded()))
    }

    // MARK: URL

    /// Builds `<baseURL>/v1/relay?room=<64-hex>&role=<initiator|responder>`.
    static func websocketURL(baseURL: URL, room: RelayRoom) throws -> URL {
        guard var components = URLComponents(url: baseURL, resolvingAgainstBaseURL: false) else {
            throw RelayTransportError.invalidBaseURL
        }
        switch components.scheme?.lowercased() {
        case "ws", "wss":
            break
        case "http":
            components.scheme = "ws"
        case "https":
            components.scheme = "wss"
        default:
            throw RelayTransportError.invalidBaseURL
        }
        guard let host = components.host, !host.isEmpty else {
            throw RelayTransportError.invalidBaseURL
        }
        var path = components.path
        while path.hasSuffix("/") { path.removeLast() }
        components.path = path + "/v1/relay"
        components.queryItems = [
            URLQueryItem(name: "room", value: room.roomId),
            URLQueryItem(name: "role", value: room.role.rawValue)
        ]
        guard let url = components.url else { throw RelayTransportError.invalidBaseURL }
        return url
    }
}
