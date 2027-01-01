import Foundation
import Security
import Testing
@testable import AirBridgeCore

/// Records writes and can refuse reads or writes, like a keychain after a Deny click.
private final class FakeSecretStore: SecretDataStore, @unchecked Sendable {
    var value: Data?
    var readError: SecretStoreError?
    var writeError: SecretStoreError?
    private(set) var writeCount = 0

    init(value: Data? = nil) {
        self.value = value
    }

    func read(key: String) throws -> Data? {
        if let readError { throw readError }
        return value
    }

    func write(_ data: Data, key: String) throws {
        writeCount += 1
        if let writeError { throw writeError }
        value = data
    }

    func delete(key: String) throws {
        value = nil
    }
}

@Suite("Loading or creating the device identity")
struct IdentityStoreLoadOrCreateTests {
    /// The bytes `IdentityStore` saves for `identity`.
    private func storedBytes(for identity: DeviceIdentity) throws -> Data {
        let storage = FakeSecretStore()
        try IdentityStore(storage: storage).save(identity)
        return try #require(storage.value)
    }

    @Test("Nothing stored: creates an identity and saves it")
    func createsWhenNothingIsStored() throws {
        let storage = FakeSecretStore()
        let store = IdentityStore(storage: storage)

        let created = try store.loadOrCreate(commonName: "Test Mac")
        #expect(storage.writeCount == 1)

        let reloaded = try store.loadOrCreate(commonName: "Test Mac")
        #expect(reloaded.deviceId == created.deviceId)
        #expect(reloaded.fingerprint == created.fingerprint)
        #expect(storage.writeCount == 1)
    }

    @Test("An existing identity is returned unchanged")
    func returnsExistingIdentity() throws {
        let paired = try DeviceIdentity()
        let bytes = try storedBytes(for: paired)
        let storage = FakeSecretStore(value: bytes)

        let loaded = try IdentityStore(storage: storage).loadOrCreate(commonName: "Test Mac")
        #expect(loaded.deviceId == paired.deviceId)
        #expect(loaded.fingerprint == paired.fingerprint)
        #expect(loaded.privateKey.rawRepresentation == paired.privateKey.rawRepresentation)
        #expect(storage.writeCount == 0)
        #expect(storage.value == bytes)
    }

    @Test(
        "A refused or failed read never replaces the stored identity",
        arguments: [errSecAuthFailed, errSecUserCanceled, errSecInteractionNotAllowed]
    )
    func readErrorDoesNotWrite(status: OSStatus) throws {
        let paired = try DeviceIdentity()
        let bytes = try storedBytes(for: paired)
        // Writing would succeed: that is what lost the pairing.
        let storage = FakeSecretStore(value: bytes)
        storage.readError = .keychain(status)
        let store = IdentityStore(storage: storage)

        #expect(throws: SecretStoreError.keychain(status)) {
            try store.loadOrCreate(commonName: "Test Mac")
        }
        #expect(storage.writeCount == 0)
        #expect(storage.value == bytes)

        // Once access is allowed, the paired identity is still there.
        storage.readError = nil
        #expect(try store.loadOrCreate(commonName: "Test Mac").fingerprint == paired.fingerprint)
    }

    @Test(
        "Damaged data is reported and left alone",
        arguments: ["not json", "deviceId", "privateKeyRaw", "certificateDER"]
    )
    func corruptDataDoesNotWrite(damage: String) throws {
        var bytes = Data(damage.utf8)
        if damage != "not json" {
            let valid = try storedBytes(for: DeviceIdentity())
            var fields = try #require(
                try JSONSerialization.jsonObject(with: valid) as? [String: Any]
            )
            // Valid base64, but not a UUID, a P-256 key or a certificate.
            fields[damage] = "AAAA"
            bytes = try JSONSerialization.data(withJSONObject: fields)
        }
        let storage = FakeSecretStore(value: bytes)

        #expect(throws: DeviceIdentityError.storedIdentityCorrupt) {
            try IdentityStore(storage: storage).loadOrCreate(commonName: "Test Mac")
        }
        #expect(storage.writeCount == 0)
        #expect(storage.value == bytes)
    }

    @Test("A new identity that cannot be saved is an error, not a throwaway identity")
    func saveErrorIsReported() {
        let storage = FakeSecretStore()
        storage.writeError = .keychain(errSecInteractionNotAllowed)

        #expect(throws: SecretStoreError.keychain(errSecInteractionNotAllowed)) {
            try IdentityStore(storage: storage).loadOrCreate(commonName: "Test Mac")
        }
        #expect(storage.value == nil)
    }
}
