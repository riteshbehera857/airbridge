import Foundation
import Network

// MARK: - TXT record

/// Validated mDNS TXT payload for `_airbridge._tcp.` (PROTOCOL §2).
public struct AirBridgeServiceInfo: Equatable, Sendable {
    public static let serviceType = "_airbridge._tcp."
    public static let domain = "local."

    public var version: Int
    public var deviceId: UUID
    public var name: String
    public var os: DeviceOS
    /// First 16 lowercase hex characters of the certificate fingerprint (UI hint only).
    public var fingerprintPrefix: String

    public init(
        version: Int = 1,
        deviceId: UUID,
        name: String,
        os: DeviceOS,
        fingerprintPrefix: String
    ) throws {
        guard version == 1 else { throw ServiceTXTError.invalidValue("v") }
        guard (1...64).contains(name.utf8.count), !name.contains("\0") else {
            throw ServiceTXTError.invalidValue("name")
        }
        guard Hex.isValid(fingerprintPrefix, count: 16) else {
            throw ServiceTXTError.invalidValue("fp")
        }
        self.version = version
        self.deviceId = deviceId
        self.name = name
        self.os = os
        self.fingerprintPrefix = fingerprintPrefix
    }

    public init(identity: DeviceIdentity, name: String) throws {
        try self.init(
            deviceId: identity.deviceId,
            name: name,
            os: .macos,
            fingerprintPrefix: identity.fingerprintPrefix
        )
    }

    public var txtDictionary: [String: String] {
        [
            "v": String(version),
            "id": deviceId.uuidString.lowercased(),
            "name": name,
            "os": os.rawValue,
            "fp": fingerprintPrefix
        ]
    }

    public var nwTXTRecord: NWTXTRecord {
        NWTXTRecord(txtDictionary)
    }

    /// DNS-SD wire encoding: a sequence of length-prefixed `key=value` strings.
    public var txtRecordData: Data {
        var data = Data()
        for key in ["v", "id", "name", "os", "fp"] {
            let item = Data("\(key)=\(txtDictionary[key] ?? "")".utf8)
            precondition(item.count <= 255, "TXT entry exceeds 255 bytes")
            data.append(UInt8(item.count))
            data.append(item)
        }
        return data
    }

    public init(txtDictionary: [String: String]) throws {
        func required(_ key: String) throws -> String {
            guard let value = txtDictionary[key] else {
                throw ServiceTXTError.missingKey(key)
            }
            return value
        }
        let versionString = try required("v")
        guard versionString == "1" else { throw ServiceTXTError.invalidValue("v") }
        let idString = try required("id")
        guard let deviceId = UUID(uuidString: idString),
              idString == deviceId.uuidString.lowercased()
        else {
            throw ServiceTXTError.invalidValue("id")
        }
        let name = try required("name")
        guard let os = DeviceOS(rawValue: try required("os")) else {
            throw ServiceTXTError.invalidValue("os")
        }
        let fingerprintPrefix = try required("fp")

        try self.init(
            version: 1,
            deviceId: deviceId,
            name: name,
            os: os,
            fingerprintPrefix: fingerprintPrefix
        )
    }

    public init(txtRecordData: Data) throws {
        var entries: [(String, String)] = []
        var index = txtRecordData.startIndex
        while index < txtRecordData.endIndex {
            let length = Int(txtRecordData[index])
            index = txtRecordData.index(after: index)
            guard txtRecordData.distance(from: index, to: txtRecordData.endIndex) >= length else {
                throw ServiceTXTError.malformedRecord
            }
            let end = txtRecordData.index(index, offsetBy: length)
            let item = txtRecordData[index..<end]
            index = end

            guard let string = String(data: item, encoding: .utf8),
                  let separator = string.firstIndex(of: "=")
            else {
                throw ServiceTXTError.malformedRecord
            }
            entries.append((
                String(string[..<separator]),
                String(string[string.index(after: separator)...])
            ))
        }

        var dictionary: [String: String] = [:]
        for (key, value) in entries {
            guard dictionary[key] == nil else {
                throw ServiceTXTError.duplicateKey(key)
            }
            dictionary[key] = value
        }
        try self.init(txtDictionary: dictionary)
    }
}

public enum ServiceTXTError: Error, Equatable, Sendable {
    case missingKey(String)
    case duplicateKey(String)
    case invalidValue(String)
    case malformedRecord
}

// MARK: - Discovered service

public struct DiscoveredService: Equatable, Sendable, Identifiable {
    public var name: String
    public var type: String
    public var domain: String
    public var endpoint: NWEndpoint
    public var txt: AirBridgeServiceInfo?

    public var id: String { "\(name).\(type)\(domain)" }

    public init(
        name: String,
        type: String,
        domain: String,
        endpoint: NWEndpoint,
        txt: AirBridgeServiceInfo?
    ) {
        self.name = name
        self.type = type
        self.domain = domain
        self.endpoint = endpoint
        self.txt = txt
    }

    init?(result: NWBrowser.Result) {
        guard case let .service(name, type, domain, _) = result.endpoint else {
            return nil
        }
        var txt: AirBridgeServiceInfo?
        if case let .bonjour(record) = result.metadata {
            var dictionary: [String: String] = [:]
            for key in ["v", "id", "name", "os", "fp"] {
                dictionary[key] = record[key]
            }
            txt = try? AirBridgeServiceInfo(txtDictionary: dictionary)
        }
        self.init(
            name: name,
            type: type,
            domain: domain,
            endpoint: result.endpoint,
            txt: txt
        )
    }
}

// MARK: - Browser

/// Browses `_airbridge._tcp.` advertisements with NWBrowser.
public final class BonjourBrowser: @unchecked Sendable {
    public typealias UpdateHandler = @Sendable ([DiscoveredService]) -> Void

    private let browser: NWBrowser
    private let queue = DispatchQueue(label: "dev.airbridge.bonjour.browser")
    private let lock = NSLock()
    private var handler: UpdateHandler?

    public init(
        type: String = AirBridgeServiceInfo.serviceType,
        domain: String = AirBridgeServiceInfo.domain
    ) {
        browser = NWBrowser(for: .bonjour(type: type, domain: domain), using: .tcp)
    }

    public func start(handler: @escaping UpdateHandler) {
        lock.lock()
        self.handler = handler
        lock.unlock()

        browser.browseResultsChangedHandler = { [weak self] results, _ in
            guard let self else { return }
            let services = results.compactMap { DiscoveredService(result: $0) }
                .sorted { $0.name < $1.name }
            self.currentHandler()?(services)
        }
        browser.start(queue: queue)
    }

    public func stop() {
        browser.cancel()
        lock.lock()
        handler = nil
        lock.unlock()
    }

    private func currentHandler() -> UpdateHandler? {
        lock.lock()
        defer { lock.unlock() }
        return handler
    }
}

// MARK: - Advertiser

/// Standalone `_airbridge._tcp.` advertiser backed by NWListener.
/// The TLS listener can instead attach `AirBridgeServiceInfo.nwListenerService` directly.
public final class BonjourAdvertiser: @unchecked Sendable {
    private let listener: NWListener
    private let queue = DispatchQueue(label: "dev.airbridge.bonjour.advertiser")
    private let onConnection: (@Sendable (NWConnection) -> Void)?

    public init(
        info: AirBridgeServiceInfo,
        port: UInt16,
        onConnection: (@Sendable (NWConnection) -> Void)? = nil
    ) throws {
        guard let nwPort = NWEndpoint.Port(rawValue: port) else {
            throw NWError.posix(.EINVAL)
        }
        listener = try NWListener(using: .tcp, on: nwPort)
        listener.service = NWListener.Service(
            name: Self.bonjourName(info.name),
            type: AirBridgeServiceInfo.serviceType,
            domain: AirBridgeServiceInfo.domain,
            txtRecord: info.txtRecordData
        )
        self.onConnection = onConnection
    }

    public var port: UInt16? { listener.port?.rawValue }

    public func start() {
        listener.newConnectionHandler = { [onConnection] connection in
            if let onConnection {
                onConnection(connection)
            } else {
                connection.cancel()
            }
        }
        listener.start(queue: queue)
    }

    public func stop() {
        listener.cancel()
    }

    /// DNS-SD instance names are limited to 63 UTF-8 bytes.
    static func bonjourName(_ name: String) -> String {
        var result = ""
        var used = 0
        for scalar in name.unicodeScalars {
            let width = String(scalar).utf8.count
            if used + width > 63 { break }
            result.unicodeScalars.append(scalar)
            used += width
        }
        return result.isEmpty ? "AirBridge" : result
    }
}

public extension AirBridgeServiceInfo {
    var nwListenerService: NWListener.Service {
        NWListener.Service(
            name: BonjourAdvertiser.bonjourName(name),
            type: Self.serviceType,
            domain: Self.domain,
            txtRecord: txtRecordData
        )
    }
}
