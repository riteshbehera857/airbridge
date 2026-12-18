import Foundation

// MARK: - Pairing URI

/// `airbridge://pair?...` QR payload (PROTOCOL §5.1).
public struct PairingURI: Equatable, Sendable {
    public let v: Int
    public let id: UUID
    public let name: String
    public let host: String
    public let port: UInt16
    public let fp: String
    public let token: String

    public init(
        v: Int = 1,
        id: UUID,
        name: String,
        host: String,
        port: UInt16,
        fp: String,
        token: String
    ) throws {
        guard v == 1 else { throw PairingURIError.unsupportedVersion }
        guard port > 0 else { throw PairingURIError.invalidPort }
        guard Hex.isValid(fp, count: 64) else { throw PairingURIError.invalidFingerprint }
        guard Hex.isValid(token, count: 32) else { throw PairingURIError.invalidToken }
        try Self.validateName(name)
        try Self.validateHost(host)
        self.v = v
        self.id = id
        self.name = name
        self.host = host
        self.port = port
        self.fp = fp
        self.token = token
    }

    public init(string: String) throws {
        guard !string.contains("#") else { throw PairingURIError.malformedURI }
        guard let schemeSeparator = string.range(of: "://") else {
            throw PairingURIError.malformedURI
        }
        let scheme = String(string[..<schemeSeparator.lowerBound])
        guard scheme.lowercased() == "airbridge" else {
            throw PairingURIError.badScheme
        }
        let remainder = String(string[schemeSeparator.upperBound...])
        let components = remainder.split(
            separator: "?",
            maxSplits: 1,
            omittingEmptySubsequences: false
        )
        let authority = String(components[0])
        guard authority.lowercased() == "pair" else {
            throw PairingURIError.badAuthority
        }
        guard components.count == 2 else {
            throw PairingURIError.missingParameter("v")
        }

        var parameters: [String: String] = [:]
        for item in components[1].split(separator: "&", omittingEmptySubsequences: true) {
            let pieces = item.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            guard pieces.count == 2 else { throw PairingURIError.malformedURI }
            let key = try Self.percentDecode(String(pieces[0]))
            let value = try Self.percentDecode(String(pieces[1]))
            guard parameters[key] == nil else {
                throw PairingURIError.duplicateParameter(key)
            }
            parameters[key] = value
        }

        for required in ["v", "id", "name", "host", "port", "fp", "token"] {
            guard parameters[required] != nil else {
                throw PairingURIError.missingParameter(required)
            }
        }

        guard let version = Int(parameters["v"] ?? "") else {
            throw PairingURIError.malformedURI
        }
        guard version == 1 else {
            throw PairingURIError.unsupportedVersion
        }

        guard let idString = parameters["id"],
              let id = UUID(uuidString: idString),
              idString == id.uuidString.lowercased()
        else {
            throw PairingURIError.invalidDeviceId
        }

        let name = parameters["name"] ?? ""
        try Self.validateName(name)

        let host = parameters["host"] ?? ""
        try Self.validateHost(host)

        let portString = parameters["port"] ?? ""
        guard !portString.isEmpty,
              portString.unicodeScalars.allSatisfy({ ("0"..."9").contains($0) }),
              !(portString.count > 1 && portString.first == "0"),
              let port = UInt16(portString),
              port > 0
        else {
            throw PairingURIError.invalidPort
        }

        let fp = parameters["fp"] ?? ""
        guard Hex.isValid(fp, count: 64) else {
            throw PairingURIError.invalidFingerprint
        }

        let token = parameters["token"] ?? ""
        guard Hex.isValid(token, count: 32) else {
            throw PairingURIError.invalidToken
        }

        self.v = version
        self.id = id
        self.name = name
        self.host = host
        self.port = port
        self.fp = fp
        self.token = token
    }

    /// Canonical QR string with parameters in the order used by the golden vectors.
    public var string: String {
        var out = "airbridge://pair?v=1"
        out += "&id=\(id.uuidString.lowercased())"
        out += "&name=\(Self.percentEncode(name))"
        out += "&host=\(Self.percentEncode(host))"
        out += "&port=\(port)"
        out += "&fp=\(fp)"
        out += "&token=\(token)"
        return out
    }

    // MARK: Validation

    static func validateName(_ name: String) throws {
        guard (1...64).contains(name.utf8.count), !name.contains("\0") else {
            throw PairingURIError.invalidName
        }
    }

    static func validateHost(_ host: String) throws {
        guard !host.isEmpty, host.utf8.count <= 253 else {
            throw PairingURIError.invalidHost
        }
        if host.hasPrefix("[") {
            guard host.hasSuffix("]"), host.count > 2 else {
                throw PairingURIError.invalidHost
            }
            let inner = host.dropFirst().dropLast()
            guard inner.contains(":") else { throw PairingURIError.invalidHost }
            guard inner.unicodeScalars.allSatisfy({
                CharacterSet(charactersIn: "0123456789abcdefABCDEF:.").contains($0)
            }) else {
                throw PairingURIError.invalidHost
            }
        } else {
            for scalar in host.unicodeScalars {
                if CharacterSet.whitespacesAndNewlines.contains(scalar)
                    || CharacterSet.controlCharacters.contains(scalar)
                    || "/?#@".unicodeScalars.contains(scalar)
                {
                    throw PairingURIError.invalidHost
                }
            }
        }
    }

    // MARK: Percent coding (RFC 3986)

    static func percentEncode(_ value: String) -> String {
        let unreserved = Set("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~".utf8)
        let digits = Array("0123456789ABCDEF")
        var out = String()
        for byte in value.utf8 {
            if unreserved.contains(byte) {
                out.append(Character(UnicodeScalar(byte)))
            } else {
                out.append("%")
                out.append(digits[Int(byte >> 4)])
                out.append(digits[Int(byte & 0x0f)])
            }
        }
        return out
    }

    static func percentDecode(_ value: String) throws -> String {
        let bytes = Array(value.utf8)
        var decoded: [UInt8] = []
        decoded.reserveCapacity(bytes.count)
        var index = 0
        while index < bytes.count {
            if bytes[index] == 0x25 { // '%'
                guard index + 2 < bytes.count,
                      let high = hexNibble(bytes[index + 1]),
                      let low = hexNibble(bytes[index + 2])
                else {
                    throw PairingURIError.invalidPercentEncoding
                }
                decoded.append((high << 4) | low)
                index += 3
            } else {
                decoded.append(bytes[index])
                index += 1
            }
        }
        guard let string = String(bytes: decoded, encoding: .utf8) else {
            throw PairingURIError.invalidPercentEncoding
        }
        return string
    }

    private static func hexNibble(_ byte: UInt8) -> UInt8? {
        switch byte {
        case 0x30...0x39: return byte - 0x30
        case 0x41...0x46: return byte - 0x41 + 10
        case 0x61...0x66: return byte - 0x61 + 10
        default: return nil
        }
    }
}

public enum PairingURIError: Error, Equatable, Sendable {
    case malformedURI
    case badScheme
    case badAuthority
    case unsupportedVersion
    case missingParameter(String)
    case duplicateParameter(String)
    case invalidPort
    case invalidFingerprint
    case invalidToken
    case invalidDeviceId
    case invalidName
    case invalidHost
    case invalidPercentEncoding

    /// Descriptive identifier matching the golden-vector `error` labels.
    public var label: String {
        switch self {
        case .malformedURI: return "malformed_uri"
        case .badScheme: return "bad_scheme"
        case .badAuthority: return "bad_authority"
        case .unsupportedVersion: return "unsupported_version"
        case .missingParameter: return "missing_parameter"
        case .duplicateParameter: return "duplicate_parameter"
        case .invalidPort: return "invalid_port"
        case .invalidFingerprint: return "invalid_fingerprint"
        case .invalidToken: return "invalid_token"
        case .invalidDeviceId: return "invalid_device_id"
        case .invalidName: return "invalid_name"
        case .invalidHost: return "invalid_host"
        case .invalidPercentEncoding: return "invalid_percent_encoding"
        }
    }
}

// MARK: - Pairing session

public enum PairingError: Error, Equatable, Sendable {
    case invalidToken
    case expired
    case fingerprintMismatch
    case sessionInactive

    /// `pair_reject.reason` to send for this failure.
    public var rejectReason: PairRejectReason {
        switch self {
        case .invalidToken, .expired, .fingerprintMismatch, .sessionInactive:
            return .badToken
        }
    }
}

/// Host-side pairing state: one 128-bit token, 120-second expiry, single use.
///
/// The clock is injectable so expiry is deterministic in tests. A failed attempt
/// consumes the token (PROTOCOL §5.1) and never touches the TrustStore.
public final class PairingSession: @unchecked Sendable {
    public static let tokenLifetime: TimeInterval = 120

    public let deviceId: UUID
    public let token: String
    public let createdAt: Date
    private let clock: @Sendable () -> Date

    private enum State {
        case active
        case completed
        case failed
    }

    private let lock = NSLock()
    private var state: State = .active

    public init(
        deviceId: UUID,
        token: String = SecureRandom.hexToken(),
        clock: @escaping @Sendable () -> Date = { Date() }
    ) {
        precondition(Hex.isValid(token, count: 32), "pairing token must be 32 lowercase hex characters")
        self.deviceId = deviceId
        self.token = token
        self.clock = clock
        self.createdAt = clock()
    }

    public var expiresAt: Date {
        createdAt.addingTimeInterval(Self.tokenLifetime)
    }

    public func isExpired() -> Bool {
        clock() >= expiresAt
    }

    public var isActive: Bool {
        lock.lock()
        defer { lock.unlock() }
        return state == .active && clock() < expiresAt
    }

    /// Constant-time token comparison.
    public func tokenMatches(_ candidate: String) -> Bool {
        SecureCompare.equals(candidate, token)
    }

    /// Validates a pairing attempt and, on success, persists the peer.
    ///
    /// All checks run before the TrustStore is touched: a wrong or expired token or a
    /// certificate-fingerprint mismatch leaves the store exactly as it was.
    @discardableResult
    public func completePairing(
        peer: TrustedPeer,
        token candidate: String,
        claimedFingerprint: String,
        presentedFingerprint: String,
        trustStore: any TrustStore
    ) throws -> TrustedPeer {
        lock.lock()
        defer { lock.unlock() }

        guard state == .active else { throw PairingError.sessionInactive }

        guard clock() < expiresAt else {
            state = .failed
            throw PairingError.expired
        }
        guard SecureCompare.equals(candidate, token) else {
            state = .failed
            throw PairingError.invalidToken
        }
        guard SecureCompare.equals(claimedFingerprint, presentedFingerprint) else {
            state = .failed
            throw PairingError.fingerprintMismatch
        }
        guard SecureCompare.equals(peer.certificateSha256, presentedFingerprint) else {
            state = .failed
            throw PairingError.fingerprintMismatch
        }

        do {
            try trustStore.save(peer)
        } catch {
            state = .failed
            throw error
        }
        state = .completed
        return peer
    }

    /// Non-mutating check used by callers that want to display a prompt before pairing.
    /// Does not consume the token on success; failures still invalidate the session.
    public func validate(
        token candidate: String,
        claimedFingerprint: String,
        presentedFingerprint: String
    ) throws {
        lock.lock()
        defer { lock.unlock() }

        guard state == .active else { throw PairingError.sessionInactive }
        guard clock() < expiresAt else {
            state = .failed
            throw PairingError.expired
        }
        guard SecureCompare.equals(candidate, token) else {
            state = .failed
            throw PairingError.invalidToken
        }
        guard SecureCompare.equals(claimedFingerprint, presentedFingerprint) else {
            state = .failed
            throw PairingError.fingerprintMismatch
        }
    }

    /// Invalidates the token without a pairing attempt (user declined, timeout, new QR).
    public func invalidate() {
        lock.lock()
        defer { lock.unlock() }
        if state == .active { state = .failed }
    }
}
