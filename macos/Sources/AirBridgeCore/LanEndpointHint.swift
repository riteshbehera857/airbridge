import Foundation

// MARK: - Defaults

public enum AirBridgeDefaults {
    /// The stable TCP port the Mac tries to bind for LAN connections (PROTOCOL §16.1).
    public static let defaultPort: UInt16 = 47821
}

// MARK: - Errors

public enum LanEndpointHintError: Error, Equatable, Sendable, LocalizedError {
    case empty
    case invalidMagic(UInt8)
    case malformedPayload
    case tooManyHosts(Int)
    case invalidHost(String)
    case invalidPort(Int)

    public var errorDescription: String? {
        switch self {
        case .empty:
            return "LAN endpoint hint is empty"
        case .invalidMagic(let value):
            return String(
                format: "LAN endpoint hint magic is 0x%02x, expected 0x4c",
                value
            )
        case .malformedPayload:
            return "LAN endpoint hint payload is not valid JSON"
        case .tooManyHosts(let count):
            return "LAN endpoint hint has \(count) hosts; at most \(LanEndpointHint.maxHosts) are allowed"
        case .invalidHost(let host):
            return "LAN endpoint hint host \(host) is not a private IPv4 address"
        case .invalidPort(let port):
            return "LAN endpoint hint port \(port) is outside 1...65535"
        }
    }
}

// MARK: - Hint

/// Encrypted LAN reachability hint carried as E2EE plaintext (PROTOCOL §16.1).
///
/// ```
/// [0x4C][UTF-8 JSON {"hosts":["192.168.1.7"],"port":47821}]
/// ```
///
/// `hosts` lists up to eight private RFC 1918 IPv4 addresses the sender is
/// reachable on; `port` is the sender's LAN listener port (1...65535). The hint
/// is advisory: a receiver still verifies the address and probes the endpoint.
public struct LanEndpointHint: Equatable, Sendable {
    public static let magic: UInt8 = 0x4C
    public static let maxHosts = 8

    public let hosts: [String]
    public let port: UInt16

    public init(hosts: [String], port: UInt16) throws {
        guard port > 0 else { throw LanEndpointHintError.invalidPort(Int(port)) }
        guard hosts.count <= Self.maxHosts else {
            throw LanEndpointHintError.tooManyHosts(hosts.count)
        }
        for host in hosts where !LanAddressMatcher.isPrivateIPv4(host) {
            throw LanEndpointHintError.invalidHost(host)
        }
        self.hosts = hosts
        self.port = port
    }

    /// `[0x4C]` followed by compact UTF-8 JSON with the fixed key order
    /// `hosts`, `port`. The encoding is byte-for-byte identical on Android.
    public func encode() throws -> Data {
        let hostsJSON = hosts.map { "\"\($0)\"" }.joined(separator: ",")
        let json = "{\"hosts\":[\(hostsJSON)],\"port\":\(port)}"
        return Data([Self.magic]) + Data(json.utf8)
    }

    public static func decode(_ data: Data) throws -> LanEndpointHint {
        guard let first = data.first else { throw LanEndpointHintError.empty }
        guard first == magic else { throw LanEndpointHintError.invalidMagic(first) }

        let body = Data(data.dropFirst())
        guard !body.isEmpty,
              let object = try? JSONSerialization.jsonObject(with: body),
              let dictionary = object as? [String: Any]
        else { throw LanEndpointHintError.malformedPayload }

        guard let rawHosts = dictionary["hosts"] as? [Any] else {
            throw LanEndpointHintError.malformedPayload
        }
        var hosts: [String] = []
        hosts.reserveCapacity(rawHosts.count)
        for item in rawHosts {
            guard let host = item as? String else {
                throw LanEndpointHintError.malformedPayload
            }
            hosts.append(host)
        }

        // A JSON boolean is bridged as NSNumber too; reject it explicitly.
        guard let number = dictionary["port"] as? NSNumber,
              CFGetTypeID(number) != CFBooleanGetTypeID()
        else { throw LanEndpointHintError.malformedPayload }
        let value = number.intValue
        guard number.doubleValue == Double(value), (1...65_535).contains(value) else {
            throw LanEndpointHintError.invalidPort(value)
        }

        return try LanEndpointHint(hosts: hosts, port: UInt16(value))
    }
}

// MARK: - Address matching

public enum LanAddressMatcher {
    /// True for a canonical dotted-quad IPv4 address in RFC 1918 space:
    /// 10.0.0.0/8, 172.16.0.0/12 or 192.168.0.0/16. Loopback, link-local,
    /// public addresses and IPv6 are all rejected.
    public static func isPrivateIPv4(_ value: String) -> Bool {
        guard let octets = parseIPv4(value) else { return false }
        switch octets[0] {
        case 10:
            return true
        case 172:
            return (16...31).contains(octets[1])
        case 192:
            return octets[1] == 168
        default:
            return false
        }
    }

    /// True when both addresses are valid IPv4 addresses in the same /24.
    public static func sharesSlash24(_ lhs: String, _ rhs: String) -> Bool {
        guard let a = parseIPv4(lhs), let b = parseIPv4(rhs) else { return false }
        return a[0] == b[0] && a[1] == b[1] && a[2] == b[2]
    }

    /// Orders the peer's advertised hosts for probing.
    ///
    /// Returns `[]` when the local machine has no private IPv4 address: without
    /// one no LAN path can exist, so no probe should be attempted. Otherwise
    /// remote hosts sharing a /24 with a local address come first (they are the
    /// most likely to be directly reachable), followed by the remaining private
    /// remote hosts, deduplicated in their original order.
    public static func prioritizeCandidates(
        remoteHosts: [String],
        localHosts: [String]
    ) -> [String] {
        let localSubnets = Set(
            localHosts.filter(isPrivateIPv4).compactMap { parseIPv4($0).map { Array($0.prefix(3)) } }
        )
        guard !localSubnets.isEmpty else { return [] }

        var seen = Set<String>()
        let remote = remoteHosts.filter { isPrivateIPv4($0) && seen.insert($0).inserted }
        let sameSubnet = remote.filter { host in
            guard let octets = parseIPv4(host) else { return false }
            return localSubnets.contains(Array(octets.prefix(3)))
        }
        let sameSet = Set(sameSubnet)
        return sameSubnet + remote.filter { !sameSet.contains($0) }
    }

    /// Where to open a bulk connection to a peer that Bonjour can't see right now.
    ///
    /// Android often stops answering mDNS for a while (after waking, or when its
    /// service restarts) even though its LAN control connection is still up. The
    /// live connection's address is proven reachable, so it comes first, on the
    /// port from the peer's latest LAN hint or the default port. Without a live
    /// connection, the best hint host for the local network is used. Returns nil
    /// when there is nothing to go on.
    public static func fallbackEndpoint(
        sessionHost: String?,
        hint: LanEndpointHint?,
        localHosts: [String]
    ) -> (host: String, port: UInt16)? {
        let port = hint?.port ?? AirBridgeDefaults.defaultPort
        if let sessionHost, !sessionHost.isEmpty {
            return (sessionHost, port)
        }
        guard let hint,
              let host = prioritizeCandidates(remoteHosts: hint.hosts, localHosts: localHosts).first
        else { return nil }
        return (host, hint.port)
    }

    /// Strict dotted-quad parser. Rejects IPv6, shorthand forms and leading zeros.
    static func parseIPv4(_ value: String) -> [Int]? {
        let parts = value.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return nil }
        var octets: [Int] = []
        octets.reserveCapacity(4)
        for part in parts {
            guard !part.isEmpty,
                  part.count <= 3,
                  part.allSatisfy({ $0.isASCII && $0.isNumber })
            else { return nil }
            guard part.count == 1 || part.first != "0" else { return nil }
            guard let number = Int(part), (0...255).contains(number) else { return nil }
            octets.append(number)
        }
        return octets
    }
}
