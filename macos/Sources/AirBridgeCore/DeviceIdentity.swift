import CryptoKit
import Foundation
import Security

// MARK: - Device identity

/// A per-installation ECDSA P-256 identity with a self-signed X.509 v3 certificate
/// (PROTOCOL §12.1). The certificate is the device's long-term identity.
public struct DeviceIdentity: Sendable {
    public let deviceId: UUID
    public let privateKey: P256.Signing.PrivateKey
    public let certificateDER: Data
    public let notBefore: Date
    public let notAfter: Date

    public var publicKey: P256.Signing.PublicKey { privateKey.publicKey }

    /// Lowercase 64-hex SHA-256 of the DER certificate.
    public var fingerprint: String { SHA256Hash.hex(certificateDER) }

    /// First 16 hex characters, used only as a UI hint in mDNS TXT records.
    public var fingerprintPrefix: String { String(fingerprint.prefix(16)) }

    public init(
        deviceId: UUID = UUID(),
        commonName: String? = nil,
        notBefore: Date = Date().addingTimeInterval(-300),
        validityYears: Int = 10
    ) throws {
        let key = P256.Signing.PrivateKey()
        let notAfter = Calendar(identifier: .gregorian)
            .date(byAdding: .year, value: validityYears, to: notBefore)
            ?? notBefore.addingTimeInterval(TimeInterval(60 * 60 * 24 * 365 * validityYears))
        let serial = try Self.randomSerial()
        let certificate = X509CertificateBuilder.selfSigned(
            deviceId: deviceId,
            commonName: commonName ?? deviceId.uuidString.lowercased(),
            publicKey: key.publicKey,
            privateKey: key,
            serial: serial,
            notBefore: notBefore,
            notAfter: notAfter
        )
        self.deviceId = deviceId
        self.privateKey = key
        self.certificateDER = certificate
        self.notBefore = notBefore
        self.notAfter = notAfter
    }

    public init(
        deviceId: UUID,
        privateKey: P256.Signing.PrivateKey,
        certificateDER: Data,
        notBefore: Date,
        notAfter: Date
    ) {
        self.deviceId = deviceId
        self.privateKey = privateKey
        self.certificateDER = certificateDER
        self.notBefore = notBefore
        self.notAfter = notAfter
    }

    private static func randomSerial() throws -> Data {
        var bytes = [UInt8](repeating: 0, count: 16)
        let status = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        guard status == errSecSuccess else {
            throw DeviceIdentityError.randomGenerationFailed(status)
        }
        // Keep the serial positive and short.
        bytes[0] &= 0x7f
        if bytes[0] == 0 { bytes[0] = 1 }
        return Data(bytes)
    }

    // MARK: Security framework bridging

    public var secCertificate: SecCertificate? {
        SecCertificateCreateWithData(nil, certificateDER as CFData)
    }

    public var secPrivateKey: SecKey? {
        let attributes: [String: Any] = [
            kSecAttrKeyClass as String: kSecAttrKeyClassPrivate,
            kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom
        ]
        var error: Unmanaged<CFError>?
        return SecKeyCreateWithData(
            privateKey.x963Representation as CFData,
            attributes as CFDictionary,
            &error
        )
    }

    /// In-memory `SecIdentity` (no keychain round-trip) suitable for Network.framework TLS.
    public func secIdentity() throws -> SecIdentity {
        guard let certificate = secCertificate else {
            throw DeviceIdentityError.invalidCertificate
        }
        guard let key = secPrivateKey else {
            throw DeviceIdentityError.invalidPrivateKey
        }
        guard let identity = SecIdentityCreate(nil, certificate, key) else {
            throw DeviceIdentityError.identityCreationFailed
        }
        return identity
    }

    public func tlsIdentity() throws -> TLSIdentity {
        try TLSIdentity(secIdentity: secIdentity(), certificateDER: certificateDER)
    }
}

public enum DeviceIdentityError: Error, Equatable, Sendable {
    case randomGenerationFailed(Int32)
    case invalidCertificate
    case invalidPrivateKey
    case identityCreationFailed
    case importFailed(Int32)
    case noIdentityInPKCS12
    /// The secret store returned data, but it is not a usable identity.
    case storedIdentityCorrupt
}

// MARK: - PKCS#12 import

/// Imports a PKCS#12 identity into the process's keychain and returns it for TLS.
public enum PKCS12Loader {
    /// - Note: `SecPKCS12Import` places the imported items in the default keychain.
    public static func identity(from data: Data, password: String) throws -> TLSIdentity {
        let options: [String: Any] = [kSecImportExportPassphrase as String: password]
        var items: CFArray?
        let status = SecPKCS12Import(data as CFData, options as CFDictionary, &items)
        guard status == errSecSuccess else {
            throw DeviceIdentityError.importFailed(status)
        }
        guard let array = items as? [[String: Any]],
              let first = array.first,
              let identityValue = first[kSecImportItemIdentity as String]
        else {
            throw DeviceIdentityError.noIdentityInPKCS12
        }
        let secIdentity = identityValue as! SecIdentity
        var certificate: SecCertificate?
        SecIdentityCopyCertificate(secIdentity, &certificate)
        guard let certificate else {
            throw DeviceIdentityError.noIdentityInPKCS12
        }
        let der = SecCertificateCopyData(certificate) as Data
        return TLSIdentity(secIdentity: secIdentity, certificateDER: der)
    }
}

// MARK: - Secret storage

public enum SecretStoreError: Error, Equatable, Sendable {
    case keychain(Int32)
}

public protocol SecretDataStore: Sendable {
    func read(key: String) throws -> Data?
    func write(_ data: Data, key: String) throws
    func delete(key: String) throws
}

/// Generic-password storage in the macOS Keychain for private key material.
public final class KeychainSecretDataStore: SecretDataStore, @unchecked Sendable {
    public let service: String
    public let accessGroup: String?

    public init(service: String = "dev.airbridge.identity", accessGroup: String? = nil) {
        self.service = service
        self.accessGroup = accessGroup
    }

    private func query(key: String) -> [String: Any] {
        var query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: key
        ]
        if let accessGroup {
            query[kSecAttrAccessGroup as String] = accessGroup
        }
        return query
    }

    public func read(key: String) throws -> Data? {
        var query = query(key: key)
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = result as? Data else {
            throw SecretStoreError.keychain(status)
        }
        return data
    }

    public func write(_ data: Data, key: String) throws {
        let query = query(key: key)
        let update: [String: Any] = [kSecValueData as String: data]
        let updateStatus = SecItemUpdate(query as CFDictionary, update as CFDictionary)
        if updateStatus == errSecSuccess { return }
        guard updateStatus == errSecItemNotFound else {
            throw SecretStoreError.keychain(updateStatus)
        }
        var add = query
        add[kSecValueData as String] = data
        let addStatus = SecItemAdd(add as CFDictionary, nil)
        guard addStatus == errSecSuccess else {
            throw SecretStoreError.keychain(addStatus)
        }
    }

    public func delete(key: String) throws {
        let status = SecItemDelete(query(key: key) as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw SecretStoreError.keychain(status)
        }
    }
}

public final class InMemorySecretDataStore: SecretDataStore, @unchecked Sendable {
    private let lock = NSLock()
    private var values: [String: Data] = [:]

    public init() {}

    public func read(key: String) throws -> Data? {
        lock.lock()
        defer { lock.unlock() }
        return values[key]
    }

    public func write(_ data: Data, key: String) throws {
        lock.lock()
        defer { lock.unlock() }
        values[key] = data
    }

    public func delete(key: String) throws {
        lock.lock()
        defer { lock.unlock() }
        values.removeValue(forKey: key)
    }
}

/// Serializes the long-term identity into a `SecretDataStore` (Keychain by default).
public final class IdentityStore: @unchecked Sendable {
    private struct StoredIdentity: Codable {
        var deviceId: String
        var certificateDER: Data
        var privateKeyRaw: Data
        var notBefore: Double
        var notAfter: Double
    }

    private let storage: any SecretDataStore
    private let account: String

    public init(
        storage: any SecretDataStore = KeychainSecretDataStore(),
        account: String = "device-identity"
    ) {
        self.storage = storage
        self.account = account
    }

    public func save(_ identity: DeviceIdentity) throws {
        let stored = StoredIdentity(
            deviceId: identity.deviceId.uuidString.lowercased(),
            certificateDER: identity.certificateDER,
            privateKeyRaw: identity.privateKey.rawRepresentation,
            notBefore: identity.notBefore.timeIntervalSince1970,
            notAfter: identity.notAfter.timeIntervalSince1970
        )
        try storage.write(try CanonicalJSON.encode(stored), key: account)
    }

    /// Returns nil only when nothing is stored. Throws the store's own error when it can't be
    /// read, and `DeviceIdentityError.storedIdentityCorrupt` when its data can't be used.
    public func load() throws -> DeviceIdentity? {
        guard let data = try storage.read(key: account) else { return nil }
        guard let stored = try? JSONDecoder().decode(StoredIdentity.self, from: data),
              let deviceId = UUID(uuidString: stored.deviceId),
              let key = try? P256.Signing.PrivateKey(rawRepresentation: stored.privateKeyRaw),
              SecCertificateCreateWithData(nil, stored.certificateDER as CFData) != nil
        else {
            throw DeviceIdentityError.storedIdentityCorrupt
        }
        return DeviceIdentity(
            deviceId: deviceId,
            privateKey: key,
            certificateDER: stored.certificateDER,
            notBefore: Date(timeIntervalSince1970: stored.notBefore),
            notAfter: Date(timeIntervalSince1970: stored.notAfter)
        )
    }

    /// Returns the stored identity, or creates and saves one when nothing is stored.
    ///
    /// Paired phones pin this identity, so any other failure throws and leaves the stored item
    /// alone. Damaged data is kept too: it may have been written by a newer version.
    public func loadOrCreate(commonName: String) throws -> DeviceIdentity {
        if let existing = try load() { return existing }
        let created = try DeviceIdentity(commonName: commonName)
        try save(created)
        return created
    }

    public func delete() throws {
        try storage.delete(key: account)
    }
}

// MARK: - TLS identity wrapper

/// A `SecIdentity` plus the certificate bytes and fingerprint needed for pinning.
public final class TLSIdentity: @unchecked Sendable {
    public let secIdentity: SecIdentity
    public let certificateDER: Data
    public let fingerprint: String

    public init(secIdentity: SecIdentity, certificateDER: Data) {
        self.secIdentity = secIdentity
        self.certificateDER = certificateDER
        self.fingerprint = SHA256Hash.hex(certificateDER)
    }
}

// MARK: - X.509 v3 certificate builder

enum X509CertificateBuilder {
    static func selfSigned(
        deviceId: UUID,
        commonName: String,
        publicKey: P256.Signing.PublicKey,
        privateKey: P256.Signing.PrivateKey,
        serial: Data,
        notBefore: Date,
        notAfter: Date
    ) -> Data {
        let signatureAlgorithm = DER.sequence([DER.oid("1.2.840.10045.4.3.2")])

        let name = DER.sequence([
            DER.set([
                DER.sequence([
                    DER.oid("2.5.4.3"), // id-at-commonName
                    DER.utf8String(commonName)
                ])
            ])
        ])

        let validity = DER.sequence([
            time(notBefore),
            time(notAfter)
        ])

        let subjectPublicKeyInfo = DER.sequence([
            DER.sequence([
                DER.oid("1.2.840.10045.2.1"), // id-ecPublicKey
                DER.oid("1.2.840.10045.3.1.7") // prime256v1
            ]),
            DER.bitString(publicKey.x963Representation)
        ])

        let keyIdentifier = Data(Insecure.SHA1.hash(data: publicKey.x963Representation))

        let extensions = DER.sequence([
            extensionValue(
                oid: "2.5.29.19", // basicConstraints
                critical: true,
                value: DER.sequence([])
            ),
            extensionValue(
                oid: "2.5.29.15", // keyUsage
                critical: true,
                value: DER.bitString(Data([0x80]), unusedBits: 7) // digitalSignature
            ),
            extensionValue(
                oid: "2.5.29.37", // extendedKeyUsage
                critical: false,
                value: DER.sequence([
                    DER.oid("1.3.6.1.5.5.7.3.1"), // serverAuth
                    DER.oid("1.3.6.1.5.5.7.3.2") // clientAuth
                ])
            ),
            extensionValue(
                oid: "2.5.29.14", // subjectKeyIdentifier
                critical: false,
                value: DER.octetString(keyIdentifier)
            )
        ])

        let tbsCertificate = DER.sequence([
            DER.context(0, DER.integer(2)), // version v3
            DER.integer(magnitude: serial),
            signatureAlgorithm,
            name,
            validity,
            name,
            subjectPublicKeyInfo,
            DER.context(3, extensions)
        ])

        let signature = try! privateKey.signature(for: tbsCertificate)
        return DER.sequence([
            tbsCertificate,
            signatureAlgorithm,
            DER.bitString(signature.derRepresentation)
        ])
    }

    private static func extensionValue(oid: String, critical: Bool, value: Data) -> Data {
        var items: [Data] = [DER.oid(oid)]
        if critical {
            items.append(DER.boolean(true))
        }
        items.append(DER.octetString(value))
        return DER.sequence(items)
    }

    private static func time(_ date: Date) -> Data {
        let year = Calendar(identifier: .gregorian)
            .component(.year, from: date)
        return year >= 2050 ? DER.generalizedTime(date) : DER.utcTime(date)
    }
}
