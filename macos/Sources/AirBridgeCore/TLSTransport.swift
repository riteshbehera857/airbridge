import Foundation
import Network
import Security

// MARK: - Configuration

public enum PeerVerification: Sendable {
    /// Pairing mode. A non-nil fingerprint pins the peer's certificate (scanner side).
    /// `nil` accepts any presented certificate and lets the pairing payload verify the
    /// claimed fingerprint against the presented one (QR host side).
    case pairing(expectedFingerprint: String?)
    /// Trusted mode: the peer certificate must be pinned in the TrustStore.
    case trusted(any TrustStore)
}

public enum ALPN {
    public static let airBridgeV1 = "airbridge/1"
}

public enum TLSTransportError: Error, Equatable, Sendable {
    case listenerFailed(String)
    case connectionFailed(String)
    case timeout
    case identityUnavailable
    case alpnNotNegotiated
    case certificateRejected(String)
    case missingPeerCertificate
    case invalidChannel(UInt8)
    case closed
    case sendFailed(String)
    case frame(FrameCodecError)
}

extension TLSTransportError: LocalizedError {
    public var errorDescription: String? {
        switch self {
        case .listenerFailed(let reason): return "listener failed: \(reason)"
        case .connectionFailed(let reason): return "connection failed: \(reason)"
        case .timeout: return "operation timed out"
        case .identityUnavailable: return "TLS identity unavailable"
        case .alpnNotNegotiated: return "ALPN airbridge/1 was not negotiated"
        case .certificateRejected(let fingerprint): return "certificate rejected: \(fingerprint)"
        case .missingPeerCertificate: return "peer did not present a certificate"
        case .invalidChannel(let value): return "invalid channel discriminator \(value)"
        case .closed: return "connection closed"
        case .sendFailed(let reason): return "send failed: \(reason)"
        case .frame(let error): return "frame error: \(error.message)"
        }
    }
}

// MARK: - One-shot continuation helpers

/// Resumes a continuation exactly once, even when a timeout and a network callback race.
final class OneShot<T: Sendable>: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<T, any Error>?

    init(_ continuation: CheckedContinuation<T, any Error>) {
        self.continuation = continuation
    }

    @discardableResult
    func resume(_ result: Result<T, any Error>) -> Bool {
        lock.lock()
        let continuation = self.continuation
        self.continuation = nil
        lock.unlock()
        guard let continuation else { return false }
        continuation.resume(with: result)
        return true
    }
}

final class AsyncGate<T: Sendable>: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<T, any Error>?
    private var result: Result<T, any Error>?

    func wait(timeout: TimeInterval? = nil) async throws -> T {
        try await withCheckedThrowingContinuation { continuation in
            lock.lock()
            if let result {
                lock.unlock()
                continuation.resume(with: result)
                return
            }
            self.continuation = continuation
            lock.unlock()

            if let timeout {
                DispatchQueue.global().asyncAfter(deadline: .now() + timeout) { [weak self] in
                    self?.resolve(.failure(TLSTransportError.timeout))
                }
            }
        }
    }

    func resolve(_ result: Result<T, any Error>) {
        lock.lock()
        guard self.result == nil else {
            lock.unlock()
            return
        }
        self.result = result
        let continuation = self.continuation
        self.continuation = nil
        lock.unlock()
        continuation?.resume(with: result)
    }
}

// MARK: - TLS options

enum TLSMeaning {
    static func options(
        identity: TLSIdentity,
        verification: PeerVerification
    ) throws -> NWProtocolTLS.Options {
        let options = NWProtocolTLS.Options()
        let secOptions = options.securityProtocolOptions
        sec_protocol_options_set_min_tls_protocol_version(secOptions, .TLSv12)
        sec_protocol_options_add_tls_application_protocol(secOptions, ALPN.airBridgeV1)
        sec_protocol_options_set_tls_renegotiation_enabled(secOptions, false)

        guard let secIdentity = sec_identity_create(identity.secIdentity) else {
            throw TLSTransportError.identityUnavailable
        }
        sec_protocol_options_set_local_identity(secOptions, secIdentity)
        sec_protocol_options_set_peer_authentication_required(secOptions, true)

        sec_protocol_options_set_verify_block(secOptions, { metadata, _, complete in
            var leafDER: Data?
            sec_protocol_metadata_access_peer_certificate_chain(metadata) { certificate in
                guard leafDER == nil else { return }
                let secCertificate = sec_certificate_copy_ref(certificate).takeRetainedValue()
                leafDER = SecCertificateCopyData(secCertificate) as Data
            }
            guard let leafDER else {
                complete(false)
                return
            }
            let fingerprint = SHA256Hash.hex(leafDER)
            switch verification {
            case .pairing(let expected):
                if let expected {
                    complete(SecureCompare.equals(expected, fingerprint))
                } else {
                    complete(true)
                }
            case .trusted(let store):
                let trusted = (try? store.isTrusted(certificateSha256: fingerprint)) ?? false
                complete(trusted)
            }
        }, DispatchQueue.global(qos: .userInitiated))

        return options
    }
}

// MARK: - Connection

/// One TLS connection carrying exactly one channel.
public final class TLSConnection: @unchecked Sendable {
    public let connection: NWConnection

    /// Fingerprint of the peer's leaf certificate. Computed on demand because the
    /// server-side handler receives the connection before its TLS handshake completes.
    public var peerCertificateFingerprint: String? {
        Self.peerFingerprint(of: connection)
    }

    private let lock = NSLock()
    private var frameDecoder = FrameDecoder()

    init(connection: NWConnection) {
        self.connection = connection
    }

    // MARK: Channel discriminator

    /// Initiator side: sends the one-byte channel discriminator.
    public func sendChannel(_ channel: ChannelDiscriminator) async throws {
        try await send(Data([channel.rawValue]))
    }

    /// Responder side: reads and validates the one-byte channel discriminator.
    public func receiveChannel(timeout: TimeInterval = 5) async throws -> ChannelDiscriminator {
        let byte = try await receiveExactly(1, timeout: timeout)
        guard Self.negotiatedALPN(of: connection) == ALPN.airBridgeV1 else {
            throw TLSTransportError.alpnNotNegotiated
        }
        guard let value = byte.first, let channel = ChannelDiscriminator(rawValue: value) else {
            throw TLSTransportError.invalidChannel(byte.first ?? 0)
        }
        return channel
    }

    // MARK: Raw I/O

    public func send(_ data: Data, timeout: TimeInterval? = nil) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
            let once = OneShot(continuation)
            connection.send(content: data, completion: .contentProcessed { error in
                if let error {
                    once.resume(
                        .failure(TLSTransportError.sendFailed(error.localizedDescription))
                    )
                } else {
                    once.resume(.success(()))
                }
            })
            if let timeout {
                DispatchQueue.global().asyncAfter(deadline: .now() + timeout) {
                    once.resume(.failure(TLSTransportError.timeout))
                }
            }
        }
    }

    /// Reads at least one byte (or up to `maxLength`), throwing on EOF.
    public func receive(maxLength: Int = 65_536, timeout: TimeInterval? = nil) async throws -> Data {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Data, any Error>) in
            let once = OneShot(continuation)
            connection.receive(
                minimumIncompleteLength: 1,
                maximumLength: maxLength
            ) { data, _, isComplete, error in
                if let error {
                    once.resume(
                        .failure(TLSTransportError.connectionFailed(error.localizedDescription))
                    )
                    return
                }
                if let data, !data.isEmpty {
                    once.resume(.success(data))
                    return
                }
                if isComplete {
                    once.resume(.failure(TLSTransportError.closed))
                    return
                }
                once.resume(.failure(TLSTransportError.closed))
            }
            if let timeout {
                DispatchQueue.global().asyncAfter(deadline: .now() + timeout) {
                    once.resume(.failure(TLSTransportError.timeout))
                }
            }
        }
    }

    /// Reads exactly `count` bytes. `timeout` is an idle timeout applied to each read.
    public func receiveExactly(_ count: Int, timeout: TimeInterval? = nil) async throws -> Data {
        guard count > 0 else { return Data() }
        var collected = Data()
        collected.reserveCapacity(count)
        while collected.count < count {
            let chunk = try await receive(maxLength: count - collected.count, timeout: timeout)
            collected.append(chunk)
        }
        return collected
    }

    // MARK: Control framing

    public func sendControl(_ payload: Data) async throws {
        do {
            try await send(FrameCodec.encodeFrame(payload))
        } catch let error as FrameCodecError {
            throw TLSTransportError.frame(error)
        }
    }

    public func send(_ envelope: ControlEnvelope) async throws {
        try await sendControl(try envelope.canonicalJSON())
    }

    public func receiveControlFrame(timeout: TimeInterval? = nil) async throws -> Data {
        while true {
            if let frame = try nextBufferedFrame() {
                return frame
            }
            let chunk = try await receive(timeout: timeout)
            appendToBuffer(chunk)
        }
    }

    /// Receives the next envelope. Envelopes with an unknown `type` are skipped
    /// (PROTOCOL §4); a known type with an invalid payload still throws.
    public func receiveEnvelope(timeout: TimeInterval? = nil) async throws -> ControlEnvelope {
        while true {
            let frame = try await receiveControlFrame(timeout: timeout)
            if let envelope = try ControlEnvelope.decodeIfKnown(from: frame) {
                return envelope
            }
        }
    }

    public func close() {
        connection.cancel()
    }

    // MARK: Buffered framing state

    private func appendToBuffer(_ data: Data) {
        lock.lock()
        frameDecoder.append(data)
        lock.unlock()
    }

    private func nextBufferedFrame() throws -> Data? {
        lock.lock()
        defer { lock.unlock() }
        do {
            return try frameDecoder.nextFrame()
        } catch let error as FrameCodecError {
            throw TLSTransportError.frame(error)
        }
    }

    // MARK: Peer certificate

    static func peerFingerprint(of connection: NWConnection) -> String? {
        guard let metadata = connection.metadata(definition: NWProtocolTLS.definition)
            as? NWProtocolTLS.Metadata
        else {
            return nil
        }
        var leafDER: Data?
        sec_protocol_metadata_access_peer_certificate_chain(metadata.securityProtocolMetadata) {
            certificate in
            guard leafDER == nil else { return }
            let secCertificate = sec_certificate_copy_ref(certificate).takeRetainedValue()
            leafDER = SecCertificateCopyData(secCertificate) as Data
        }
        return leafDER.map { SHA256Hash.hex($0) }
    }

    static func negotiatedALPN(of connection: NWConnection) -> String? {
        guard let metadata = connection.metadata(definition: NWProtocolTLS.definition)
            as? NWProtocolTLS.Metadata
        else {
            return nil
        }
        guard let protocolPointer = sec_protocol_metadata_get_negotiated_protocol(
            metadata.securityProtocolMetadata
        ) else {
            return nil
        }
        return String(cString: protocolPointer)
    }
}

// MARK: - Listener

/// TLS server: one listener, mutual authentication, certificate pinning.
public final class TLSListener: @unchecked Sendable {
    public typealias ConnectionHandler = @Sendable (TLSConnection) -> Void

    public let listener: NWListener
    private let queue: DispatchQueue
    private let handler: ConnectionHandler

    public init(
        port: UInt16 = 0,
        identity: TLSIdentity,
        verification: PeerVerification,
        serviceInfo: AirBridgeServiceInfo? = nil,
        requiredLocalEndpoint: NWEndpoint? = nil,
        handler: @escaping ConnectionHandler
    ) throws {
        let tlsOptions = try TLSMeaning.options(
            identity: identity,
            verification: verification
        )
        let tcpOptions = NWProtocolTCP.Options()
        tcpOptions.noDelay = true
        let parameters = NWParameters(tls: tlsOptions, tcp: tcpOptions)
        if let requiredLocalEndpoint {
            parameters.requiredLocalEndpoint = requiredLocalEndpoint
        }
        guard let nwPort = NWEndpoint.Port(rawValue: port) ?? NWEndpoint.Port(rawValue: 0) else {
            throw TLSTransportError.listenerFailed("invalid port")
        }
        do {
            listener = try NWListener(using: parameters, on: nwPort)
        } catch {
            throw TLSTransportError.listenerFailed(error.localizedDescription)
        }
        if let serviceInfo {
            listener.service = serviceInfo.nwListenerService
        }
        self.queue = DispatchQueue(label: "dev.airbridge.tls.listener")
        self.handler = handler
    }

    public var port: UInt16? {
        listener.port?.rawValue
    }

    /// Starts the listener and waits until it is ready. Returns the bound port.
    @discardableResult
    public func start(timeout: TimeInterval = 5) async throws -> UInt16 {
        let gate = AsyncGate<UInt16>()
        listener.stateUpdateHandler = { [weak self] state in
            switch state {
            case .ready:
                gate.resolve(.success(self?.listener.port?.rawValue ?? 0))
            case .failed(let error):
                gate.resolve(.failure(TLSTransportError.listenerFailed(error.localizedDescription)))
            case .cancelled:
                gate.resolve(.failure(TLSTransportError.closed))
            default:
                break
            }
        }
        listener.newConnectionHandler = { [handler, queue] connection in
            connection.start(queue: queue)
            handler(TLSConnection(connection: connection))
        }
        listener.start(queue: queue)
        do {
            return try await gate.wait(timeout: timeout)
        } catch {
            listener.cancel()
            throw error
        }
    }

    public func stop() {
        listener.cancel()
    }
}

// MARK: - Client

public enum TLSClient {
    /// Opens a TLS connection and waits for the handshake to complete.
    public static func connect(
        host: String,
        port: UInt16,
        identity: TLSIdentity,
        verification: PeerVerification,
        timeout: TimeInterval = 10
    ) async throws -> TLSConnection {
        guard let nwPort = NWEndpoint.Port(rawValue: port) else {
            throw TLSTransportError.connectionFailed("invalid port \(port)")
        }
        let tlsOptions = try TLSMeaning.options(
            identity: identity,
            verification: verification
        )
        let tcpOptions = NWProtocolTCP.Options()
        tcpOptions.noDelay = true
        let parameters = NWParameters(tls: tlsOptions, tcp: tcpOptions)
        let queue = DispatchQueue(label: "dev.airbridge.tls.client")
        let connection = NWConnection(
            host: NWEndpoint.Host(host),
            port: nwPort,
            using: parameters
        )

        do {
            try await waitUntilReady(connection, queue: queue, timeout: timeout)
            guard TLSConnection.negotiatedALPN(of: connection) == ALPN.airBridgeV1 else {
                connection.cancel()
                throw TLSTransportError.alpnNotNegotiated
            }
            guard TLSConnection.peerFingerprint(of: connection) != nil else {
                connection.cancel()
                throw TLSTransportError.missingPeerCertificate
            }
            return TLSConnection(connection: connection)
        } catch {
            connection.cancel()
            throw error
        }
    }

    static func waitUntilReady(
        _ connection: NWConnection,
        queue: DispatchQueue,
        timeout: TimeInterval
    ) async throws {
        let gate = AsyncGate<Void>()
        connection.stateUpdateHandler = { state in
            switch state {
            case .ready:
                gate.resolve(.success(()))
            case .failed(let error):
                gate.resolve(.failure(TLSTransportError.connectionFailed(error.localizedDescription)))
            case .cancelled:
                gate.resolve(.failure(TLSTransportError.closed))
            default:
                break
            }
        }
        connection.start(queue: queue)
        try await gate.wait(timeout: timeout)
    }
}
