import Foundation

// Phone updates delivered by the Mac (PROTOCOL §6.35–6.37, §8.6).

public enum UpdateLimits {
    /// The largest `versionCode` Android accepts.
    public static let maxVersionCode = 2_100_000_000
    /// 1 GiB, far above any build of the phone app.
    public static let maxApkBytes: Int64 = 1_073_741_824
    public static let maxVersionNameBytes = 64
    public static let maxErrorBytes = 64
}

public enum UpdateState: String, Codable, Equatable, Sendable, CaseIterable {
    case current
    case available
    case downloading
    case ready
    case installing
    case failed
}

private func requireVersion(_ versionCode: Int, _ versionName: String) throws {
    guard (1...UpdateLimits.maxVersionCode).contains(versionCode) else {
        throw ProtocolError.invalidField("versionCode")
    }
    try ProtocolValidation.requireText(
        versionName, in: 1...UpdateLimits.maxVersionNameBytes, field: "versionName"
    )
}

public struct UpdateOfferPayload: Equatable, Sendable {
    public var versionCode: Int
    public var versionName: String
    public var size: Int64
    public var sha256: String
    /// True when the user started the update on the Mac.
    public var requested: Bool

    public init(versionCode: Int, versionName: String, size: Int64, sha256: String, requested: Bool) {
        self.versionCode = versionCode
        self.versionName = versionName
        self.size = size
        self.sha256 = sha256
        self.requested = requested
    }

    private enum CodingKeys: String, CodingKey {
        case versionCode, versionName, size, sha256, requested
    }
}

extension UpdateOfferPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(
            decoder, allowed: ["versionCode", "versionName", "size", "sha256", "requested"]
        )
        let container = try decoder.container(keyedBy: CodingKeys.self)
        versionCode = try container.decode(Int.self, forKey: .versionCode)
        versionName = try container.decode(String.self, forKey: .versionName)
        size = try container.decode(Int64.self, forKey: .size)
        sha256 = try container.decode(String.self, forKey: .sha256)
        requested = try container.decode(Bool.self, forKey: .requested)
        try requireVersion(versionCode, versionName)
        guard (1...UpdateLimits.maxApkBytes).contains(size) else {
            throw ProtocolError.invalidField("size")
        }
        try ProtocolValidation.requireHex(sha256, count: 64, field: "sha256")
    }
}

public struct UpdateRequestPayload: Equatable, Sendable {
    public var transferId: UUID
    public var sha256: String

    public init(transferId: UUID, sha256: String) {
        self.transferId = transferId
        self.sha256 = sha256
    }

    private enum CodingKeys: String, CodingKey {
        case transferId, sha256
    }
}

extension UpdateRequestPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["transferId", "sha256"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        transferId = try container.decodeCanonicalUUID(forKey: .transferId)
        sha256 = try container.decode(String.self, forKey: .sha256)
        try ProtocolValidation.requireHex(sha256, count: 64, field: "sha256")
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(transferId, forKey: .transferId)
        try container.encode(sha256, forKey: .sha256)
    }
}

public struct UpdateStatusPayload: Equatable, Sendable {
    public var versionCode: Int
    public var versionName: String
    public var state: UpdateState
    public var error: String?

    public init(versionCode: Int, versionName: String, state: UpdateState, error: String? = nil) {
        self.versionCode = versionCode
        self.versionName = versionName
        self.state = state
        self.error = error
    }

    private enum CodingKeys: String, CodingKey {
        case versionCode, versionName, state, error
    }
}

extension UpdateStatusPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(
            decoder, allowed: ["versionCode", "versionName", "state", "error"]
        )
        let container = try decoder.container(keyedBy: CodingKeys.self)
        versionCode = try container.decode(Int.self, forKey: .versionCode)
        versionName = try container.decode(String.self, forKey: .versionName)
        state = try container.decode(UpdateState.self, forKey: .state)
        // Present means a string: an explicit null is rejected, like other optional fields.
        error = container.contains(.error) ? try container.decode(String.self, forKey: .error) : nil
        try requireVersion(versionCode, versionName)
        if let error {
            try ProtocolValidation.requireText(
                error, in: 1...UpdateLimits.maxErrorBytes, field: "error"
            )
        }
    }
}
