import Foundation
import Security

// MARK: - Trusted peer

/// One pinned peer, persisted as `deviceId -> certificate + metadata` (PROTOCOL §5.3).
public struct TrustedPeer: Equatable, Sendable, Identifiable {
    public var deviceId: UUID
    public var certificateSha256: String
    public var name: String
    public var os: DeviceOS
    public var pairedAt: Int64
    public var lastSeenAt: Int64

    public var id: UUID { deviceId }

    public init(
        deviceId: UUID,
        certificateSha256: String,
        name: String,
        os: DeviceOS,
        pairedAt: Int64,
        lastSeenAt: Int64
    ) {
        self.deviceId = deviceId
        self.certificateSha256 = certificateSha256
        self.name = name
        self.os = os
        self.pairedAt = pairedAt
        self.lastSeenAt = lastSeenAt
    }
}

extension TrustedPeer: Codable {
    private enum CodingKeys: String, CodingKey {
        case deviceId, certificateSha256, name, os, pairedAt, lastSeenAt
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(
            container,
            allowed: ["deviceId", "certificateSha256", "name", "os", "pairedAt", "lastSeenAt"]
        )
        deviceId = try container.decodeCanonicalUUID(forKey: .deviceId)
        certificateSha256 = try container.decode(String.self, forKey: .certificateSha256)
        name = try container.decode(String.self, forKey: .name)
        os = try container.decode(DeviceOS.self, forKey: .os)
        pairedAt = try container.decode(Int64.self, forKey: .pairedAt)
        lastSeenAt = try container.decode(Int64.self, forKey: .lastSeenAt)
        try ProtocolValidation.requireHex(certificateSha256, count: 64, field: "certificateSha256")
        try ProtocolValidation.requireText(name, in: 1...64, field: "name")
        guard pairedAt >= 0, lastSeenAt >= 0 else {
            throw ProtocolError.invalidField("timestamps")
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(deviceId, forKey: .deviceId)
        try container.encode(certificateSha256, forKey: .certificateSha256)
        try container.encode(name, forKey: .name)
        try container.encode(os, forKey: .os)
        try container.encode(pairedAt, forKey: .pairedAt)
        try container.encode(lastSeenAt, forKey: .lastSeenAt)
    }
}

// MARK: - Errors

public enum TrustStoreError: Error, Equatable, Sendable {
    case corruptedFile(String)
    case ioFailure(String)
    case keychainFailure(Int32)
}

extension TrustStoreError: LocalizedError {
    public var errorDescription: String? {
        switch self {
        case .corruptedFile(let path):
            return "trust store file is corrupted: \(path)"
        case .ioFailure(let message):
            return "trust store I/O failure: \(message)"
        case .keychainFailure(let status):
            return "trust store keychain failure: \(status)"
        }
    }
}

// MARK: - Protocol

public protocol TrustStore: Sendable {
    func allPeers() throws -> [TrustedPeer]
    func peer(deviceId: UUID) throws -> TrustedPeer?
    func peer(certificateSha256: String) throws -> TrustedPeer?
    func save(_ peer: TrustedPeer) throws
    func remove(deviceId: UUID) throws
    func updateLastSeen(deviceId: UUID, at timestamp: Int64) throws
}

public extension TrustStore {
    func peer(certificateSha256: String) throws -> TrustedPeer? {
        try allPeers().first { $0.certificateSha256 == certificateSha256 }
    }

    func isTrusted(deviceId: UUID, certificateSha256: String) throws -> Bool {
        guard let peer = try peer(deviceId: deviceId) else { return false }
        return peer.certificateSha256 == certificateSha256
    }

    func isTrusted(certificateSha256: String) throws -> Bool {
        try peer(certificateSha256: certificateSha256) != nil
    }

    func updateLastSeen(deviceId: UUID, at timestamp: Int64) throws {
        guard var peer = try peer(deviceId: deviceId) else { return }
        peer.lastSeenAt = max(peer.lastSeenAt, timestamp)
        try save(peer)
    }
}

// MARK: - File trust store

/// JSON-backed trust store with atomic writes and `0600` permissions.
public final class FileTrustStore: TrustStore, @unchecked Sendable {
    private struct FileContents: Codable {
        var version: Int
        var peers: [TrustedPeer]

        init(peers: [TrustedPeer]) {
            version = 1
            self.peers = peers
        }
    }

    public let fileURL: URL
    private let lock = NSLock()

    public init(fileURL: URL) {
        self.fileURL = fileURL
    }

    public convenience init(directory: URL) {
        self.init(fileURL: directory.appendingPathComponent("truststore.json"))
    }

    public func allPeers() throws -> [TrustedPeer] {
        lock.lock()
        defer { lock.unlock() }
        return try loadLocked()
    }

    public func peer(deviceId: UUID) throws -> TrustedPeer? {
        try allPeers().first { $0.deviceId == deviceId }
    }

    public func save(_ peer: TrustedPeer) throws {
        lock.lock()
        defer { lock.unlock() }
        var peers = try loadLocked()
        if let index = peers.firstIndex(where: { $0.deviceId == peer.deviceId }) {
            peers[index] = peer
        } else {
            peers.append(peer)
        }
        try writeLocked(peers)
    }

    public func remove(deviceId: UUID) throws {
        lock.lock()
        defer { lock.unlock() }
        var peers = try loadLocked()
        peers.removeAll { $0.deviceId == deviceId }
        try writeLocked(peers)
    }

    // MARK: Internals

    private func loadLocked() throws -> [TrustedPeer] {
        guard FileManager.default.fileExists(atPath: fileURL.path) else { return [] }
        do {
            let data = try Data(contentsOf: fileURL)
            let contents = try JSONDecoder().decode(FileContents.self, from: data)
            guard contents.version == 1 else {
                throw TrustStoreError.corruptedFile(fileURL.path)
            }
            return contents.peers
        } catch let error as TrustStoreError {
            throw error
        } catch {
            throw TrustStoreError.corruptedFile(fileURL.path)
        }
    }

    private func writeLocked(_ peers: [TrustedPeer]) throws {
        do {
            try FileManager.default.createDirectory(
                at: fileURL.deletingLastPathComponent(),
                withIntermediateDirectories: true
            )
            let data = try CanonicalJSON.encode(FileContents(peers: peers.sorted {
                $0.deviceId.uuidString < $1.deviceId.uuidString
            }))
            try data.write(to: fileURL, options: [.atomic])
            try FileManager.default.setAttributes(
                [.posixPermissions: 0o600],
                ofItemAtPath: fileURL.path
            )
        } catch {
            throw TrustStoreError.ioFailure(error.localizedDescription)
        }
    }
}

// MARK: - Keychain trust store

/// Trust store backed by one generic-password item per peer in the macOS Keychain.
public final class KeychainTrustStore: TrustStore, @unchecked Sendable {
    public let service: String
    private let accessGroup: String?

    public init(service: String = "dev.airbridge.truststore", accessGroup: String? = nil) {
        self.service = service
        self.accessGroup = accessGroup
    }

    private func baseQuery(account: String? = nil) -> [String: Any] {
        var query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service
        ]
        if let account {
            query[kSecAttrAccount as String] = account
        }
        if let accessGroup {
            query[kSecAttrAccessGroup as String] = accessGroup
        }
        return query
    }

    public func allPeers() throws -> [TrustedPeer] {
        var query = baseQuery()
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitAll
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound { return [] }
        guard status == errSecSuccess else { throw TrustStoreError.keychainFailure(status) }
        let items: [Data]
        if let array = result as? [Data] {
            items = array
        } else if let data = result as? Data {
            items = [data]
        } else {
            return []
        }
        return try items.map { try JSONDecoder().decode(TrustedPeer.self, from: $0) }
    }

    public func peer(deviceId: UUID) throws -> TrustedPeer? {
        var query = baseQuery(account: deviceId.uuidString.lowercased())
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = result as? Data else {
            throw TrustStoreError.keychainFailure(status)
        }
        return try JSONDecoder().decode(TrustedPeer.self, from: data)
    }

    public func save(_ peer: TrustedPeer) throws {
        let account = peer.deviceId.uuidString.lowercased()
        let data = try CanonicalJSON.encode(peer)
        let query = baseQuery(account: account)
        let update: [String: Any] = [kSecValueData as String: data]
        let updateStatus = SecItemUpdate(query as CFDictionary, update as CFDictionary)
        if updateStatus == errSecSuccess { return }
        guard updateStatus == errSecItemNotFound else {
            throw TrustStoreError.keychainFailure(updateStatus)
        }
        var add = query
        add[kSecValueData as String] = data
        let addStatus = SecItemAdd(add as CFDictionary, nil)
        guard addStatus == errSecSuccess else {
            throw TrustStoreError.keychainFailure(addStatus)
        }
    }

    public func remove(deviceId: UUID) throws {
        let status = SecItemDelete(
            baseQuery(account: deviceId.uuidString.lowercased()) as CFDictionary
        )
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw TrustStoreError.keychainFailure(status)
        }
    }
}

// MARK: - In-memory trust store

/// Thread-safe in-memory store used by tests and transient sessions.
public final class InMemoryTrustStore: TrustStore, @unchecked Sendable {
    private let lock = NSLock()
    private var peers: [UUID: TrustedPeer]

    public init(peers: [TrustedPeer] = []) {
        self.peers = Dictionary(uniqueKeysWithValues: peers.map { ($0.deviceId, $0) })
    }

    public func allPeers() throws -> [TrustedPeer] {
        lock.lock()
        defer { lock.unlock() }
        return peers.values.sorted { $0.deviceId.uuidString < $1.deviceId.uuidString }
    }

    public func peer(deviceId: UUID) throws -> TrustedPeer? {
        lock.lock()
        defer { lock.unlock() }
        return peers[deviceId]
    }

    public func save(_ peer: TrustedPeer) throws {
        lock.lock()
        defer { lock.unlock() }
        peers[peer.deviceId] = peer
    }

    public func remove(deviceId: UUID) throws {
        lock.lock()
        defer { lock.unlock() }
        peers.removeValue(forKey: deviceId)
    }
}
