import Foundation

// MARK: - Canonical JSON

/// RFC 8785-style canonical JSON for the ASCII, integer-only values used by AirBridge v1.
///
/// Foundation's `.sortedKeys` orders ASCII keys deterministically and `.withoutEscapingSlashes`
/// matches JCS string escaping for the characters that occur in protocol values.
public enum CanonicalJSON {
    public static func encoder() -> JSONEncoder {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        return encoder
    }

    public static func encode<T: Encodable>(_ value: T) throws -> Data {
        try encoder().encode(value)
    }

    public static func string<T: Encodable>(_ value: T) throws -> String {
        String(decoding: try encode(value), as: UTF8.self)
    }
}

// MARK: - Errors

public enum ProtocolError: Error, Equatable, Sendable, CustomStringConvertible {
    case unsupportedVersion(Int)
    case unknownPacketType(String)
    case extraField(String)
    case invalidField(String)
    case invalidPayload(String)

    public var description: String {
        switch self {
        case .unsupportedVersion(let version):
            return "unsupported protocol version \(version)"
        case .unknownPacketType(let type):
            return "unknown packet type \(type)"
        case .extraField(let field):
            return "unexpected field \(field)"
        case .invalidField(let field):
            return "invalid field \(field)"
        case .invalidPayload(let reason):
            return "invalid payload: \(reason)"
        }
    }
}

// MARK: - Coding helpers

enum StrictCoding {
    private struct AnyCodingKey: CodingKey {
        var stringValue: String
        var intValue: Int?

        init?(stringValue: String) {
            self.stringValue = stringValue
            intValue = nil
        }

        init?(intValue: Int) {
            stringValue = String(intValue)
            self.intValue = intValue
        }
    }

    static func ensureOnly<K: CodingKey>(
        _ container: KeyedDecodingContainer<K>,
        allowed: Set<String>
    ) throws {
        for key in container.allKeys where !allowed.contains(key.stringValue) {
            throw ProtocolError.extraField(key.stringValue)
        }
    }

    static func ensureOnly(_ decoder: Decoder, allowed: Set<String>) throws {
        let container = try decoder.container(keyedBy: AnyCodingKey.self)
        for key in container.allKeys where !allowed.contains(key.stringValue) {
            throw ProtocolError.extraField(key.stringValue)
        }
    }
}

extension KeyedDecodingContainer {
    func decodeCanonicalUUID(forKey key: Key) throws -> UUID {
        let raw = try decode(String.self, forKey: key)
        guard let uuid = UUID(uuidString: raw), raw == uuid.uuidString.lowercased() else {
            throw ProtocolError.invalidField(key.stringValue)
        }
        return uuid
    }
}

extension KeyedEncodingContainer {
    mutating func encodeCanonicalUUID(_ uuid: UUID, forKey key: Key) throws {
        try encode(uuid.uuidString.lowercased(), forKey: key)
    }
}

enum ProtocolValidation {
    static func byteCount(in range: ClosedRange<Int>, _ value: String) -> Bool {
        range.contains(value.utf8.count)
    }

    static func isLowercaseHex(_ value: String, count: Int) -> Bool {
        guard value.utf8.count == count else { return false }
        for scalar in value.unicodeScalars {
            switch scalar.value {
            case 0x30...0x39, 0x61...0x66:
                continue
            default:
                return false
            }
        }
        return true
    }

    static func requireText(
        _ value: String,
        in range: ClosedRange<Int>,
        field: String
    ) throws {
        guard byteCount(in: range, value) else {
            throw ProtocolError.invalidField(field)
        }
    }

    static func requireHex(_ value: String, count: Int, field: String) throws {
        guard isLowercaseHex(value, count: count) else {
            throw ProtocolError.invalidField(field)
        }
    }
}

// MARK: - Shared enums

public enum DeviceOS: String, Codable, CaseIterable, Sendable {
    case macos
    case android
}

public enum PairRejectReason: String, Codable, Sendable {
    case declined
    case badToken = "bad_token"
    case busy
    case timeout
}

public enum CallState: String, Codable, Sendable {
    case ringing
    case active
    case ended
}

public enum CallAction: String, Codable, Sendable {
    case silence
    case reject
    case answer
    case hangUp = "hang_up"
}

public enum RingAction: String, Codable, Sendable {
    case start
    case stop
}

public enum FileRejectReason: String, Codable, Sendable {
    case declined
    case busy
    case tooLarge = "too_large"
    case error
}

public enum FileFetchStatus: String, Codable, Equatable, Sendable, CaseIterable {
    case awaitingApproval = "awaiting_approval"
    case denied
    case unavailable
}

public enum RemoteActionKind: String, Codable, Equatable, Sendable, CaseIterable {
    case shortcut
    case app
    case script
}

public enum RemoteSystemCommand: String, Codable, Equatable, Sendable, CaseIterable {
    case playPause = "play_pause"
    case nextTrack = "next_track"
    case prevTrack = "prev_track"
    case volumeUp = "volume_up"
    case volumeDown = "volume_down"
    case muteToggle = "mute_toggle"
    case brightnessUp = "brightness_up"
    case brightnessDown = "brightness_down"
    case lockScreen = "lock_screen"
    case sleepMac = "sleep_mac"
}

public enum RemoteInputKind: String, Codable, Equatable, Sendable, CaseIterable {
    case move
    case click
    case mouseDown = "mouse_down"
    case mouseUp = "mouse_up"
    case scroll
    case text
    case key
}

public enum RemoteMouseButton: String, Codable, Equatable, Sendable, CaseIterable {
    case left
    case right
}

public enum RemoteKey: String, Codable, Equatable, Sendable, CaseIterable {
    case `return`
    case escape
    case tab
    case delete
    case space
    case up
    case down
    case left
    case right
    case a
    case c
    case f
    case l
    case q
    case r
    case s
    case t
    case v
    case w
    case x
    case z
}

public enum RemoteKeyModifier: String, Codable, Equatable, Sendable, CaseIterable {
    case cmd
    case shift
    case opt
    case ctrl
}

public enum RemoteResultStatus: String, Codable, Equatable, Sendable, CaseIterable {
    case awaitingApproval = "awaiting_approval"
    case ok
    case failed
    case denied
    case disabled
    case lanRequired = "lan_required"
    case permissionRequired = "permission_required"
    case notFound = "not_found"
}

public enum CallDialStatus: String, Codable, Equatable, Sendable, CaseIterable {
    case dialing, disabled, noPermission = "no_permission", invalidNumber = "invalid_number", busy
}

// MARK: - Packet type

public enum PacketType: String, Codable, CaseIterable, Sendable {
    case ping
    case pong
    case pairRequest = "pair_request"
    case pairAccept = "pair_accept"
    case pairReject = "pair_reject"
    case deviceStatus = "device_status"
    case clipboardSet = "clipboard_set"
    case notificationPost = "notification_post"
    case notificationDismiss = "notification_dismiss"
    case notificationReply = "notification_reply"
    case callState = "call_state"
    case callAction = "call_action"
    case fileOffer = "file_offer"
    case fileAccept = "file_accept"
    case fileReject = "file_reject"
    case fileComplete = "file_complete"
    case openUrl = "open_url"
    case ringDevice = "ring_device"
    case fileCancel = "file_cancel"
    case fileSearchRequest = "file_search_request"
    case fileSearchResults = "file_search_results"
    case fileFetchRequest = "file_fetch_request"
    case fileFetchStatus = "file_fetch_status"
    case fsListRequest = "fs_list_request"
    case fsListResponse = "fs_list_response"
    case fsReadRequest = "fs_read_request"
    case fsMkdirRequest = "fs_mkdir_request"
    case fsOpResponse = "fs_op_response"
    case remoteCapabilitiesRequest = "remote_capabilities_request"
    case remoteCapabilities = "remote_capabilities"
    case remoteSystemControl = "remote_system_control"
    case remoteInput = "remote_input"
    case remoteActionRun = "remote_action_run"
    case remoteResult = "remote_result"
    case callDial = "call_dial"
    case callDialStatus = "call_dial_status"
    case missedCallsRequest = "missed_calls_request"
    case missedCall = "missed_call"
}

// MARK: - Payload: ping / pong

public struct PingPayload: Codable, Equatable, Sendable {
    public var nonce: String

    public init(nonce: String) {
        self.nonce = nonce
    }

    private enum CodingKeys: String, CodingKey {
        case nonce
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(container, allowed: ["nonce"])
        nonce = try container.decode(String.self, forKey: .nonce)
        try ProtocolValidation.requireText(nonce, in: 1...64, field: "nonce")
    }
}

public struct PongPayload: Codable, Equatable, Sendable {
    public var nonce: String

    public init(nonce: String) {
        self.nonce = nonce
    }

    private enum CodingKeys: String, CodingKey {
        case nonce
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(container, allowed: ["nonce"])
        nonce = try container.decode(String.self, forKey: .nonce)
        try ProtocolValidation.requireText(nonce, in: 1...64, field: "nonce")
    }
}

// MARK: - Payload: pairing

public struct PairRequestPayload: Equatable, Sendable {
    public var deviceId: UUID
    public var name: String
    public var os: DeviceOS
    public var fp: String
    public var token: String

    public init(deviceId: UUID, name: String, os: DeviceOS, fp: String, token: String) {
        self.deviceId = deviceId
        self.name = name
        self.os = os
        self.fp = fp
        self.token = token
    }

    private enum CodingKeys: String, CodingKey {
        case deviceId, name, os, fp, token
    }
}

extension PairRequestPayload: Codable {
    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(container, allowed: ["deviceId", "name", "os", "fp", "token"])
        deviceId = try container.decodeCanonicalUUID(forKey: .deviceId)
        name = try container.decode(String.self, forKey: .name)
        os = try container.decode(DeviceOS.self, forKey: .os)
        fp = try container.decode(String.self, forKey: .fp)
        token = try container.decode(String.self, forKey: .token)
        try ProtocolValidation.requireText(name, in: 1...64, field: "name")
        try ProtocolValidation.requireHex(fp, count: 64, field: "fp")
        try ProtocolValidation.requireHex(token, count: 32, field: "token")
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(deviceId, forKey: .deviceId)
        try container.encode(name, forKey: .name)
        try container.encode(os, forKey: .os)
        try container.encode(fp, forKey: .fp)
        try container.encode(token, forKey: .token)
    }
}

public struct PairAcceptPayload: Equatable, Sendable {
    public var deviceId: UUID
    public var name: String
    public var os: DeviceOS
    public var fp: String

    public init(deviceId: UUID, name: String, os: DeviceOS, fp: String) {
        self.deviceId = deviceId
        self.name = name
        self.os = os
        self.fp = fp
    }

    private enum CodingKeys: String, CodingKey {
        case deviceId, name, os, fp
    }
}

extension PairAcceptPayload: Codable {
    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(container, allowed: ["deviceId", "name", "os", "fp"])
        deviceId = try container.decodeCanonicalUUID(forKey: .deviceId)
        name = try container.decode(String.self, forKey: .name)
        os = try container.decode(DeviceOS.self, forKey: .os)
        fp = try container.decode(String.self, forKey: .fp)
        try ProtocolValidation.requireText(name, in: 1...64, field: "name")
        try ProtocolValidation.requireHex(fp, count: 64, field: "fp")
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(deviceId, forKey: .deviceId)
        try container.encode(name, forKey: .name)
        try container.encode(os, forKey: .os)
        try container.encode(fp, forKey: .fp)
    }
}

public struct PairRejectPayload: Codable, Equatable, Sendable {
    public var reason: PairRejectReason

    public init(reason: PairRejectReason) {
        self.reason = reason
    }

    private enum CodingKeys: String, CodingKey {
        case reason
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(container, allowed: ["reason"])
        reason = try container.decode(PairRejectReason.self, forKey: .reason)
    }
}

// MARK: - Payload: device status

public struct BatteryStatus: Codable, Equatable, Sendable {
    public var level: Int
    public var charging: Bool

    public init(level: Int, charging: Bool) {
        self.level = level
        self.charging = charging
    }

    private enum CodingKeys: String, CodingKey {
        case level, charging
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(container, allowed: ["level", "charging"])
        level = try container.decode(Int.self, forKey: .level)
        charging = try container.decode(Bool.self, forKey: .charging)
        guard (0...100).contains(level) else {
            throw ProtocolError.invalidField("battery.level")
        }
    }
}

public struct DeviceStatusPayload: Codable, Equatable, Sendable {
    public var battery: BatteryStatus
    public var clipboardSync: Bool
    public var notificationSync: Bool

    public init(battery: BatteryStatus, clipboardSync: Bool, notificationSync: Bool) {
        self.battery = battery
        self.clipboardSync = clipboardSync
        self.notificationSync = notificationSync
    }

    private enum CodingKeys: String, CodingKey {
        case battery, clipboardSync, notificationSync
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(
            container,
            allowed: ["battery", "clipboardSync", "notificationSync"]
        )
        battery = try container.decode(BatteryStatus.self, forKey: .battery)
        clipboardSync = try container.decode(Bool.self, forKey: .clipboardSync)
        notificationSync = try container.decode(Bool.self, forKey: .notificationSync)
    }
}

// MARK: - Payload: clipboard

public struct ClipboardSetPayload: Codable, Equatable, Sendable {
    public var text: String
    public var sha256: String

    public init(text: String, sha256: String) {
        self.text = text
        self.sha256 = sha256
    }

    /// Creates a payload with the SHA-256 of the UTF-8 text filled in.
    public init(text: String) {
        self.text = text
        sha256 = SHA256Hash.hex(text)
    }

    public func hasValidHash() -> Bool {
        sha256 == SHA256Hash.hex(text)
    }

    private enum CodingKeys: String, CodingKey {
        case text, sha256
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(container, allowed: ["text", "sha256"])
        text = try container.decode(String.self, forKey: .text)
        sha256 = try container.decode(String.self, forKey: .sha256)
        guard text.utf8.count <= FrameCodec.maxControlFrameSize else {
            throw ProtocolError.invalidField("text")
        }
        try ProtocolValidation.requireHex(sha256, count: 64, field: "sha256")
    }
}

// MARK: - Payload: notifications

public struct NotificationPostPayload: Codable, Equatable, Sendable {
    public var key: String
    public var app: String
    public var title: String
    public var text: String
    public var postedAt: Int64
    public var replyable: Bool

    public init(
        key: String,
        app: String,
        title: String,
        text: String,
        postedAt: Int64,
        replyable: Bool
    ) {
        self.key = key
        self.app = app
        self.title = title
        self.text = text
        self.postedAt = postedAt
        self.replyable = replyable
    }

    private enum CodingKeys: String, CodingKey {
        case key, app, title, text, postedAt, replyable
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(
            container,
            allowed: ["key", "app", "title", "text", "postedAt", "replyable"]
        )
        key = try container.decode(String.self, forKey: .key)
        app = try container.decode(String.self, forKey: .app)
        title = try container.decode(String.self, forKey: .title)
        text = try container.decode(String.self, forKey: .text)
        postedAt = try container.decode(Int64.self, forKey: .postedAt)
        replyable = try container.decode(Bool.self, forKey: .replyable)
        try ProtocolValidation.requireText(key, in: 1...256, field: "key")
        try ProtocolValidation.requireText(app, in: 1...128, field: "app")
        try ProtocolValidation.requireText(title, in: 0...512, field: "title")
        try ProtocolValidation.requireText(text, in: 0...4096, field: "text")
        guard postedAt >= 0, postedAt <= ProtocolLimits.maxSafeInteger else {
            throw ProtocolError.invalidField("postedAt")
        }
    }
}

public struct NotificationDismissPayload: Codable, Equatable, Sendable {
    public var key: String

    public init(key: String) {
        self.key = key
    }

    private enum CodingKeys: String, CodingKey {
        case key
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(container, allowed: ["key"])
        key = try container.decode(String.self, forKey: .key)
        try ProtocolValidation.requireText(key, in: 1...256, field: "key")
    }
}

public struct NotificationReplyPayload: Codable, Equatable, Sendable {
    public var key: String
    public var text: String

    public init(key: String, text: String) {
        self.key = key
        self.text = text
    }

    private enum CodingKeys: String, CodingKey {
        case key, text
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(container, allowed: ["key", "text"])
        key = try container.decode(String.self, forKey: .key)
        text = try container.decode(String.self, forKey: .text)
        try ProtocolValidation.requireText(key, in: 1...256, field: "key")
        try ProtocolValidation.requireText(text, in: 1...4096, field: "text")
    }
}

// MARK: - Payload: calls

public struct CallStatePayload: Codable, Equatable, Sendable {
    public var state: CallState
    public var number: String?
    public var contact: String?

    public init(state: CallState, number: String? = nil, contact: String? = nil) {
        self.state = state
        self.number = number
        self.contact = contact
    }

    private enum CodingKeys: String, CodingKey {
        case state, number, contact
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(container, allowed: ["state", "number", "contact"])
        state = try container.decode(CallState.self, forKey: .state)
        number = try container.decodeIfPresent(String.self, forKey: .number)
        contact = try container.decodeIfPresent(String.self, forKey: .contact)
        if let number {
            try ProtocolValidation.requireText(number, in: 1...32, field: "number")
        }
        if let contact {
            try ProtocolValidation.requireText(contact, in: 1...128, field: "contact")
        }
    }
}

public struct CallActionPayload: Codable, Equatable, Sendable {
    public var action: CallAction

    public init(action: CallAction) {
        self.action = action
    }

    private enum CodingKeys: String, CodingKey {
        case action
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(container, allowed: ["action"])
        action = try container.decode(CallAction.self, forKey: .action)
    }
}

// MARK: - Payload: files

public struct OfferedFile: Equatable, Sendable {
    public var fileId: UUID
    public var name: String
    public var size: Int64
    public var sha256: String

    public init(fileId: UUID, name: String, size: Int64, sha256: String) {
        self.fileId = fileId
        self.name = name
        self.size = size
        self.sha256 = sha256
    }

    private enum CodingKeys: String, CodingKey {
        case fileId, name, size, sha256
    }
}

extension OfferedFile: Codable {
    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(container, allowed: ["fileId", "name", "size", "sha256"])
        fileId = try container.decodeCanonicalUUID(forKey: .fileId)
        name = try container.decode(String.self, forKey: .name)
        size = try container.decode(Int64.self, forKey: .size)
        sha256 = try container.decode(String.self, forKey: .sha256)
        try ProtocolValidation.requireText(name, in: 1...255, field: "name")
        guard (0...ProtocolLimits.maxSafeInteger).contains(size) else {
            throw ProtocolError.invalidField("size")
        }
        try ProtocolValidation.requireHex(sha256, count: 64, field: "sha256")
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(fileId, forKey: .fileId)
        try container.encode(name, forKey: .name)
        try container.encode(size, forKey: .size)
        try container.encode(sha256, forKey: .sha256)
    }
}

public enum FileTransferPurpose: String, Codable, CaseIterable, Sendable {
    case file
    case clipboardImage = "clipboard_image"
    case cameraCapture = "camera_capture"
    case storageFetch = "storage_fetch"
}

public struct FileOfferPayload: Equatable, Sendable {
    public var transferId: UUID
    public var files: [OfferedFile]
    public var purpose: FileTransferPurpose
    public var destinationPath: String?

    public init(
        transferId: UUID,
        files: [OfferedFile],
        purpose: FileTransferPurpose = .file,
        destinationPath: String? = nil
    ) {
        self.transferId = transferId
        self.files = files
        self.purpose = purpose
        self.destinationPath = destinationPath
    }

    private enum CodingKeys: String, CodingKey {
        case transferId, files, purpose, destinationPath
    }
}

extension FileOfferPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(
            decoder,
            allowed: ["transferId", "files", "purpose", "destinationPath"]
        )
        let container = try decoder.container(keyedBy: CodingKeys.self)
        transferId = try container.decodeCanonicalUUID(forKey: .transferId)
        files = try container.decode([OfferedFile].self, forKey: .files)
        if container.contains(.purpose) {
            if try container.decodeNil(forKey: .purpose) {
                throw ProtocolError.invalidField("purpose")
            }
            purpose = try container.decode(FileTransferPurpose.self, forKey: .purpose)
        } else {
            purpose = .file
        }
        if container.contains(.destinationPath) {
            if try container.decodeNil(forKey: .destinationPath) {
                throw ProtocolError.invalidField("destinationPath")
            }
            let value = try container.decode(String.self, forKey: .destinationPath)
            try ProtocolValidation.requireText(value, in: 1...1024, field: "destinationPath")
            destinationPath = value
        } else {
            destinationPath = nil
        }
        guard (1...256).contains(files.count) else {
            throw ProtocolError.invalidField("files")
        }
        guard Set(files.map(\.fileId)).count == files.count else {
            throw ProtocolError.invalidField("files.fileId")
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(transferId, forKey: .transferId)
        try container.encode(files, forKey: .files)
        if purpose != .file {
            try container.encode(purpose, forKey: .purpose)
        }
        try container.encodeIfPresent(destinationPath, forKey: .destinationPath)
    }
}

public struct AcceptedFile: Equatable, Sendable {
    public var fileId: UUID
    public var transferToken: String
    public var resumeOffset: Int64?

    public init(fileId: UUID, transferToken: String, resumeOffset: Int64? = nil) {
        self.fileId = fileId
        self.transferToken = transferToken
        self.resumeOffset = resumeOffset
    }

    private enum CodingKeys: String, CodingKey {
        case fileId, transferToken, resumeOffset
    }
}

extension AcceptedFile: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["fileId", "transferToken", "resumeOffset"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        fileId = try container.decodeCanonicalUUID(forKey: .fileId)
        transferToken = try container.decode(String.self, forKey: .transferToken)
        try ProtocolValidation.requireHex(transferToken, count: 32, field: "transferToken")
        if container.contains(.resumeOffset) {
            if try container.decodeNil(forKey: .resumeOffset) {
                throw ProtocolError.invalidField("resumeOffset")
            }
            let offset = try container.decode(Int64.self, forKey: .resumeOffset)
            guard (0...ProtocolLimits.maxSafeInteger).contains(offset) else {
                throw ProtocolError.invalidField("resumeOffset")
            }
            resumeOffset = offset > 0 ? offset : nil
        } else {
            resumeOffset = nil
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(fileId, forKey: .fileId)
        try container.encode(transferToken, forKey: .transferToken)
        if let resumeOffset, resumeOffset > 0 {
            try container.encode(resumeOffset, forKey: .resumeOffset)
        }
    }
}

public struct FileAcceptPayload: Equatable, Sendable {
    public var transferId: UUID
    public var files: [AcceptedFile]

    public init(transferId: UUID, files: [AcceptedFile]) {
        self.transferId = transferId
        self.files = files
    }

    private enum CodingKeys: String, CodingKey {
        case transferId, files
    }
}

extension FileAcceptPayload: Codable {
    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(container, allowed: ["transferId", "files"])
        transferId = try container.decodeCanonicalUUID(forKey: .transferId)
        files = try container.decode([AcceptedFile].self, forKey: .files)
        guard (1...256).contains(files.count) else {
            throw ProtocolError.invalidField("files")
        }
        guard Set(files.map(\.fileId)).count == files.count else {
            throw ProtocolError.invalidField("files.fileId")
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(transferId, forKey: .transferId)
        try container.encode(files, forKey: .files)
    }
}

public struct FileRejectPayload: Equatable, Sendable {
    public var transferId: UUID
    public var reason: FileRejectReason

    public init(transferId: UUID, reason: FileRejectReason) {
        self.transferId = transferId
        self.reason = reason
    }

    private enum CodingKeys: String, CodingKey {
        case transferId, reason
    }
}

extension FileRejectPayload: Codable {
    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(container, allowed: ["transferId", "reason"])
        transferId = try container.decodeCanonicalUUID(forKey: .transferId)
        reason = try container.decode(FileRejectReason.self, forKey: .reason)
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(transferId, forKey: .transferId)
        try container.encode(reason, forKey: .reason)
    }
}

public struct FileCompletePayload: Equatable, Sendable {
    public var transferId: UUID
    public var fileId: UUID
    public var ok: Bool
    public var sha256: String?
    public var error: String?

    public init(
        transferId: UUID,
        fileId: UUID,
        ok: Bool,
        sha256: String? = nil,
        error: String? = nil
    ) {
        self.transferId = transferId
        self.fileId = fileId
        self.ok = ok
        self.sha256 = sha256
        self.error = error
    }

    private enum CodingKeys: String, CodingKey {
        case transferId, fileId, ok, sha256, error
    }
}

extension FileCompletePayload: Codable {
    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(
            container,
            allowed: ["transferId", "fileId", "ok", "sha256", "error"]
        )
        transferId = try container.decodeCanonicalUUID(forKey: .transferId)
        fileId = try container.decodeCanonicalUUID(forKey: .fileId)
        ok = try container.decode(Bool.self, forKey: .ok)
        sha256 = try container.decodeIfPresent(String.self, forKey: .sha256)
        error = try container.decodeIfPresent(String.self, forKey: .error)
        if let sha256 {
            try ProtocolValidation.requireHex(sha256, count: 64, field: "sha256")
        }
        if let error {
            try ProtocolValidation.requireText(error, in: 1...256, field: "error")
        }
        if ok {
            guard sha256 != nil else {
                throw ProtocolError.invalidPayload("file_complete ok requires sha256")
            }
        } else {
            guard error != nil else {
                throw ProtocolError.invalidPayload("file_complete failure requires error")
            }
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(transferId, forKey: .transferId)
        try container.encodeCanonicalUUID(fileId, forKey: .fileId)
        try container.encode(ok, forKey: .ok)
        try container.encodeIfPresent(sha256, forKey: .sha256)
        try container.encodeIfPresent(error, forKey: .error)
    }
}

public struct FileCancelPayload: Equatable, Sendable {
    public var transferId: UUID
    public var reason: String?

    public init(transferId: UUID, reason: String? = nil) {
        self.transferId = transferId
        self.reason = reason
    }

    private enum CodingKeys: String, CodingKey {
        case transferId, reason
    }
}

extension FileCancelPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["transferId", "reason"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        transferId = try container.decodeCanonicalUUID(forKey: .transferId)
        if container.contains(.reason) {
            if try container.decodeNil(forKey: .reason) {
                throw ProtocolError.invalidField("reason")
            }
            let value = try container.decode(String.self, forKey: .reason)
            try ProtocolValidation.requireText(value, in: 1...256, field: "reason")
            reason = value
        } else {
            reason = nil
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(transferId, forKey: .transferId)
        try container.encodeIfPresent(reason, forKey: .reason)
    }
}

// MARK: - Payload: file search

public struct FileSearchRequestPayload: Equatable, Sendable {
    public var requestId: UUID
    public var query: String
    public var limit: Int?

    public init(requestId: UUID, query: String, limit: Int? = nil) {
        self.requestId = requestId
        self.query = query
        self.limit = limit
    }

    private enum CodingKeys: String, CodingKey {
        case requestId, query, limit
    }
}

extension FileSearchRequestPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["requestId", "query", "limit"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        requestId = try container.decodeCanonicalUUID(forKey: .requestId)
        query = try container.decode(String.self, forKey: .query)
        try ProtocolValidation.requireText(query, in: 1...256, field: "query")
        if container.contains(.limit) {
            if try container.decodeNil(forKey: .limit) {
                throw ProtocolError.invalidField("limit")
            }
            let value = try container.decode(Int.self, forKey: .limit)
            guard (1...25).contains(value) else {
                throw ProtocolError.invalidField("limit")
            }
            limit = value
        } else {
            limit = nil
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(requestId, forKey: .requestId)
        try container.encode(query, forKey: .query)
        try container.encodeIfPresent(limit, forKey: .limit)
    }
}

public struct FileSearchResult: Equatable, Sendable {
    public var resultId: UUID
    public var name: String
    public var folder: String
    public var size: Int64
    public var modifiedAt: Int64
    public var mime: String?

    public init(
        resultId: UUID,
        name: String,
        folder: String,
        size: Int64,
        modifiedAt: Int64,
        mime: String? = nil
    ) {
        self.resultId = resultId
        self.name = name
        self.folder = folder
        self.size = size
        self.modifiedAt = modifiedAt
        self.mime = mime
    }

    private enum CodingKeys: String, CodingKey {
        case resultId, name, folder, size, modifiedAt, mime
    }
}

extension FileSearchResult: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(
            decoder,
            allowed: ["resultId", "name", "folder", "size", "modifiedAt", "mime"]
        )
        let container = try decoder.container(keyedBy: CodingKeys.self)
        resultId = try container.decodeCanonicalUUID(forKey: .resultId)
        name = try container.decode(String.self, forKey: .name)
        folder = try container.decode(String.self, forKey: .folder)
        size = try container.decode(Int64.self, forKey: .size)
        modifiedAt = try container.decode(Int64.self, forKey: .modifiedAt)
        try ProtocolValidation.requireText(name, in: 1...255, field: "name")
        try ProtocolValidation.requireText(folder, in: 1...256, field: "folder")
        guard (0...ProtocolLimits.maxSafeInteger).contains(size) else {
            throw ProtocolError.invalidField("size")
        }
        guard (0...ProtocolLimits.maxSafeInteger).contains(modifiedAt) else {
            throw ProtocolError.invalidField("modifiedAt")
        }
        if container.contains(.mime) {
            if try container.decodeNil(forKey: .mime) {
                throw ProtocolError.invalidField("mime")
            }
            let value = try container.decode(String.self, forKey: .mime)
            try ProtocolValidation.requireText(value, in: 1...128, field: "mime")
            mime = value
        } else {
            mime = nil
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(resultId, forKey: .resultId)
        try container.encode(name, forKey: .name)
        try container.encode(folder, forKey: .folder)
        try container.encode(size, forKey: .size)
        try container.encode(modifiedAt, forKey: .modifiedAt)
        try container.encodeIfPresent(mime, forKey: .mime)
    }
}

public struct FileSearchResultsPayload: Equatable, Sendable {
    public var requestId: UUID
    public var results: [FileSearchResult]
    public var error: String?

    public init(requestId: UUID, results: [FileSearchResult], error: String? = nil) {
        self.requestId = requestId
        self.results = results
        self.error = error
    }

    private enum CodingKeys: String, CodingKey {
        case requestId, results, error
    }
}

extension FileSearchResultsPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["requestId", "results", "error"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        requestId = try container.decodeCanonicalUUID(forKey: .requestId)
        results = try container.decode([FileSearchResult].self, forKey: .results)
        guard results.count <= 25 else {
            throw ProtocolError.invalidField("results")
        }
        if container.contains(.error) {
            if try container.decodeNil(forKey: .error) {
                throw ProtocolError.invalidField("error")
            }
            let value = try container.decode(String.self, forKey: .error)
            try ProtocolValidation.requireText(value, in: 1...256, field: "error")
            error = value
        } else {
            error = nil
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(requestId, forKey: .requestId)
        try container.encode(results, forKey: .results)
        try container.encodeIfPresent(error, forKey: .error)
    }
}

public struct FileFetchRequestPayload: Equatable, Sendable {
    public var resultId: UUID

    public init(resultId: UUID) {
        self.resultId = resultId
    }

    private enum CodingKeys: String, CodingKey {
        case resultId
    }
}

extension FileFetchRequestPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["resultId"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        resultId = try container.decodeCanonicalUUID(forKey: .resultId)
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(resultId, forKey: .resultId)
    }
}

public struct FileFetchStatusPayload: Equatable, Sendable {
    public var resultId: UUID
    public var status: FileFetchStatus

    public init(resultId: UUID, status: FileFetchStatus) {
        self.resultId = resultId
        self.status = status
    }

    private enum CodingKeys: String, CodingKey {
        case resultId, status
    }
}

extension FileFetchStatusPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["resultId", "status"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        resultId = try container.decodeCanonicalUUID(forKey: .resultId)
        status = try container.decode(FileFetchStatus.self, forKey: .status)
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(resultId, forKey: .resultId)
        try container.encode(status, forKey: .status)
    }
}

// MARK: - Payload: full Mac file storage access

public struct FsEntry: Equatable, Sendable {
    public var path: String
    public var name: String
    public var isDirectory: Bool
    public var size: Int64
    public var modifiedAt: Int64
    public var mime: String?
    public var childCount: Int64?

    public init(
        path: String,
        name: String,
        isDirectory: Bool,
        size: Int64,
        modifiedAt: Int64,
        mime: String? = nil,
        childCount: Int64? = nil
    ) {
        self.path = path
        self.name = name
        self.isDirectory = isDirectory
        self.size = size
        self.modifiedAt = modifiedAt
        self.mime = mime
        self.childCount = childCount
    }

    private enum CodingKeys: String, CodingKey {
        case path, name, isDirectory, size, modifiedAt, mime, childCount
    }
}

extension FsEntry: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(
            decoder,
            allowed: ["path", "name", "isDirectory", "size", "modifiedAt", "mime", "childCount"]
        )
        let container = try decoder.container(keyedBy: CodingKeys.self)
        path = try container.decode(String.self, forKey: .path)
        name = try container.decode(String.self, forKey: .name)
        isDirectory = try container.decode(Bool.self, forKey: .isDirectory)
        size = try container.decode(Int64.self, forKey: .size)
        modifiedAt = try container.decode(Int64.self, forKey: .modifiedAt)
        try ProtocolValidation.requireText(path, in: 1...1024, field: "path")
        try ProtocolValidation.requireText(name, in: 1...255, field: "name")
        guard (0...ProtocolLimits.maxSafeInteger).contains(size) else {
            throw ProtocolError.invalidField("size")
        }
        guard (0...ProtocolLimits.maxSafeInteger).contains(modifiedAt) else {
            throw ProtocolError.invalidField("modifiedAt")
        }
        if container.contains(.mime) {
            if try container.decodeNil(forKey: .mime) {
                throw ProtocolError.invalidField("mime")
            }
            let value = try container.decode(String.self, forKey: .mime)
            try ProtocolValidation.requireText(value, in: 1...128, field: "mime")
            mime = value
        } else {
            mime = nil
        }
        if container.contains(.childCount) {
            if try container.decodeNil(forKey: .childCount) {
                throw ProtocolError.invalidField("childCount")
            }
            let value = try container.decode(Int64.self, forKey: .childCount)
            guard (0...ProtocolLimits.maxSafeInteger).contains(value) else {
                throw ProtocolError.invalidField("childCount")
            }
            childCount = value
        } else {
            childCount = nil
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(path, forKey: .path)
        try container.encode(name, forKey: .name)
        try container.encode(isDirectory, forKey: .isDirectory)
        try container.encode(size, forKey: .size)
        try container.encode(modifiedAt, forKey: .modifiedAt)
        try container.encodeIfPresent(mime, forKey: .mime)
        try container.encodeIfPresent(childCount, forKey: .childCount)
    }
}

public struct FsListRequestPayload: Equatable, Sendable {
    public var requestId: UUID
    public var path: String?
    public var includeHidden: Bool?

    public init(requestId: UUID, path: String? = nil, includeHidden: Bool? = nil) {
        self.requestId = requestId
        self.path = path
        self.includeHidden = includeHidden
    }

    private enum CodingKeys: String, CodingKey {
        case requestId, path, includeHidden
    }
}

extension FsListRequestPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["requestId", "path", "includeHidden"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        requestId = try container.decodeCanonicalUUID(forKey: .requestId)
        if container.contains(.path) {
            if try container.decodeNil(forKey: .path) {
                throw ProtocolError.invalidField("path")
            }
            let value = try container.decode(String.self, forKey: .path)
            try ProtocolValidation.requireText(value, in: 1...1024, field: "path")
            path = value
        } else {
            path = nil
        }
        if container.contains(.includeHidden) {
            if try container.decodeNil(forKey: .includeHidden) {
                throw ProtocolError.invalidField("includeHidden")
            }
            includeHidden = try container.decode(Bool.self, forKey: .includeHidden)
        } else {
            includeHidden = nil
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(requestId, forKey: .requestId)
        try container.encodeIfPresent(path, forKey: .path)
        try container.encodeIfPresent(includeHidden, forKey: .includeHidden)
    }
}

public struct FsListResponsePayload: Equatable, Sendable {
    public var requestId: UUID
    public var path: String
    public var entries: [FsEntry]
    public var writable: Bool
    public var error: String?

    public init(
        requestId: UUID,
        path: String,
        entries: [FsEntry],
        writable: Bool,
        error: String? = nil
    ) {
        self.requestId = requestId
        self.path = path
        self.entries = entries
        self.writable = writable
        self.error = error
    }

    private enum CodingKeys: String, CodingKey {
        case requestId, path, entries, writable, error
    }
}

extension FsListResponsePayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(
            decoder,
            allowed: ["requestId", "path", "entries", "writable", "error"]
        )
        let container = try decoder.container(keyedBy: CodingKeys.self)
        requestId = try container.decodeCanonicalUUID(forKey: .requestId)
        path = try container.decode(String.self, forKey: .path)
        try ProtocolValidation.requireText(path, in: 0...1024, field: "path")
        entries = try container.decode([FsEntry].self, forKey: .entries)
        guard entries.count <= 500 else {
            throw ProtocolError.invalidField("entries")
        }
        writable = try container.decode(Bool.self, forKey: .writable)
        if container.contains(.error) {
            if try container.decodeNil(forKey: .error) {
                throw ProtocolError.invalidField("error")
            }
            let value = try container.decode(String.self, forKey: .error)
            try ProtocolValidation.requireText(value, in: 1...256, field: "error")
            error = value
        } else {
            error = nil
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(requestId, forKey: .requestId)
        try container.encode(path, forKey: .path)
        try container.encode(entries, forKey: .entries)
        try container.encode(writable, forKey: .writable)
        try container.encodeIfPresent(error, forKey: .error)
    }
}

public struct FsReadRequestPayload: Equatable, Sendable {
    public var requestId: UUID
    public var path: String
    public var transferId: UUID

    public init(requestId: UUID, path: String, transferId: UUID) {
        self.requestId = requestId
        self.path = path
        self.transferId = transferId
    }

    private enum CodingKeys: String, CodingKey {
        case requestId, path, transferId
    }
}

extension FsReadRequestPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["requestId", "path", "transferId"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        requestId = try container.decodeCanonicalUUID(forKey: .requestId)
        path = try container.decode(String.self, forKey: .path)
        try ProtocolValidation.requireText(path, in: 1...1024, field: "path")
        transferId = try container.decodeCanonicalUUID(forKey: .transferId)
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(requestId, forKey: .requestId)
        try container.encode(path, forKey: .path)
        try container.encodeCanonicalUUID(transferId, forKey: .transferId)
    }
}

public struct FsMkdirRequestPayload: Equatable, Sendable {
    public var requestId: UUID
    public var parentPath: String
    public var name: String

    public init(requestId: UUID, parentPath: String, name: String) {
        self.requestId = requestId
        self.parentPath = parentPath
        self.name = name
    }

    private enum CodingKeys: String, CodingKey {
        case requestId, parentPath, name
    }
}

extension FsMkdirRequestPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["requestId", "parentPath", "name"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        requestId = try container.decodeCanonicalUUID(forKey: .requestId)
        parentPath = try container.decode(String.self, forKey: .parentPath)
        name = try container.decode(String.self, forKey: .name)
        try ProtocolValidation.requireText(parentPath, in: 1...1024, field: "parentPath")
        try ProtocolValidation.requireText(name, in: 1...255, field: "name")
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(requestId, forKey: .requestId)
        try container.encode(parentPath, forKey: .parentPath)
        try container.encode(name, forKey: .name)
    }
}

public struct FsOpResponsePayload: Equatable, Sendable {
    public var requestId: UUID
    public var ok: Bool
    public var entry: FsEntry?
    public var error: String?

    public init(
        requestId: UUID,
        ok: Bool,
        entry: FsEntry? = nil,
        error: String? = nil
    ) {
        self.requestId = requestId
        self.ok = ok
        self.entry = entry
        self.error = error
    }

    private enum CodingKeys: String, CodingKey {
        case requestId, ok, entry, error
    }
}

extension FsOpResponsePayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["requestId", "ok", "entry", "error"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        requestId = try container.decodeCanonicalUUID(forKey: .requestId)
        ok = try container.decode(Bool.self, forKey: .ok)
        if container.contains(.entry) {
            if try container.decodeNil(forKey: .entry) {
                throw ProtocolError.invalidField("entry")
            }
            entry = try container.decode(FsEntry.self, forKey: .entry)
        } else {
            entry = nil
        }
        if container.contains(.error) {
            if try container.decodeNil(forKey: .error) {
                throw ProtocolError.invalidField("error")
            }
            let value = try container.decode(String.self, forKey: .error)
            try ProtocolValidation.requireText(value, in: 1...256, field: "error")
            error = value
        } else {
            error = nil
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(requestId, forKey: .requestId)
        try container.encode(ok, forKey: .ok)
        try container.encodeIfPresent(entry, forKey: .entry)
        try container.encodeIfPresent(error, forKey: .error)
    }
}

// MARK: - Payload: device actions

// MARK: - Payload: Mac Remote

public struct RemoteActionSummary: Equatable, Sendable {
    public var actionId: UUID
    public var name: String
    public var kind: RemoteActionKind
    public var requiresApproval: Bool
    public var lanOnly: Bool

    public init(
        actionId: UUID,
        name: String,
        kind: RemoteActionKind,
        requiresApproval: Bool,
        lanOnly: Bool
    ) {
        self.actionId = actionId
        self.name = name
        self.kind = kind
        self.requiresApproval = requiresApproval
        self.lanOnly = lanOnly
    }

    private enum CodingKeys: String, CodingKey {
        case actionId, name, kind, requiresApproval, lanOnly
    }
}

extension RemoteActionSummary: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(
            decoder,
            allowed: ["actionId", "name", "kind", "requiresApproval", "lanOnly"]
        )
        let container = try decoder.container(keyedBy: CodingKeys.self)
        actionId = try container.decodeCanonicalUUID(forKey: .actionId)
        name = try container.decode(String.self, forKey: .name)
        try ProtocolValidation.requireText(name, in: 1...64, field: "name")
        kind = try container.decode(RemoteActionKind.self, forKey: .kind)
        requiresApproval = try container.decode(Bool.self, forKey: .requiresApproval)
        lanOnly = try container.decode(Bool.self, forKey: .lanOnly)
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(actionId, forKey: .actionId)
        try container.encode(name, forKey: .name)
        try container.encode(kind, forKey: .kind)
        try container.encode(requiresApproval, forKey: .requiresApproval)
        try container.encode(lanOnly, forKey: .lanOnly)
    }
}

public struct RemoteCapabilitiesRequestPayload: Equatable, Sendable {
    public init() {}
}

extension RemoteCapabilitiesRequestPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: [])
    }

    public func encode(to encoder: Encoder) throws {
        _ = encoder.container(keyedBy: EmptyCodingKeys.self)
    }

    private enum EmptyCodingKeys: CodingKey {}
}

public struct RemoteCapabilitiesPayload: Equatable, Sendable {
    public var enabled: Bool
    public var accessibilityGranted: Bool
    public var quickControlsEnabled: Bool
    public var inputEnabled: Bool
    public var inputLanOnly: Bool
    public var actionsEnabled: Bool
    public var rawShellEnabled: Bool
    public var actions: [RemoteActionSummary]

    public init(
        enabled: Bool,
        accessibilityGranted: Bool,
        quickControlsEnabled: Bool,
        inputEnabled: Bool,
        inputLanOnly: Bool,
        actionsEnabled: Bool,
        rawShellEnabled: Bool,
        actions: [RemoteActionSummary]
    ) {
        self.enabled = enabled
        self.accessibilityGranted = accessibilityGranted
        self.quickControlsEnabled = quickControlsEnabled
        self.inputEnabled = inputEnabled
        self.inputLanOnly = inputLanOnly
        self.actionsEnabled = actionsEnabled
        self.rawShellEnabled = rawShellEnabled
        self.actions = actions
    }

    private enum CodingKeys: String, CodingKey {
        case enabled
        case accessibilityGranted
        case quickControlsEnabled
        case inputEnabled
        case inputLanOnly
        case actionsEnabled
        case rawShellEnabled
        case actions
    }
}

extension RemoteCapabilitiesPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(
            decoder,
            allowed: [
                "enabled",
                "accessibilityGranted",
                "quickControlsEnabled",
                "inputEnabled",
                "inputLanOnly",
                "actionsEnabled",
                "rawShellEnabled",
                "actions",
            ]
        )
        let container = try decoder.container(keyedBy: CodingKeys.self)
        enabled = try container.decode(Bool.self, forKey: .enabled)
        accessibilityGranted = try container.decode(Bool.self, forKey: .accessibilityGranted)
        quickControlsEnabled = try container.decode(Bool.self, forKey: .quickControlsEnabled)
        inputEnabled = try container.decode(Bool.self, forKey: .inputEnabled)
        inputLanOnly = try container.decode(Bool.self, forKey: .inputLanOnly)
        actionsEnabled = try container.decode(Bool.self, forKey: .actionsEnabled)
        rawShellEnabled = try container.decode(Bool.self, forKey: .rawShellEnabled)
        actions = try container.decode([RemoteActionSummary].self, forKey: .actions)
        guard actions.count <= 50 else {
            throw ProtocolError.invalidField("actions")
        }
    }
}

public struct RemoteSystemControlPayload: Equatable, Sendable {
    public var requestId: UUID
    public var command: RemoteSystemCommand

    public init(requestId: UUID, command: RemoteSystemCommand) {
        self.requestId = requestId
        self.command = command
    }

    private enum CodingKeys: String, CodingKey {
        case requestId, command
    }
}

extension RemoteSystemControlPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["requestId", "command"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        requestId = try container.decodeCanonicalUUID(forKey: .requestId)
        command = try container.decode(RemoteSystemCommand.self, forKey: .command)
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(requestId, forKey: .requestId)
        try container.encode(command, forKey: .command)
    }
}

public struct RemoteInputPayload: Equatable, Sendable {
    public var kind: RemoteInputKind
    public var dx: Int?
    public var dy: Int?
    public var button: RemoteMouseButton?
    public var count: Int?
    public var text: String?
    public var key: RemoteKey?
    public var modifiers: [RemoteKeyModifier]?

    public init(
        kind: RemoteInputKind,
        dx: Int? = nil,
        dy: Int? = nil,
        button: RemoteMouseButton? = nil,
        count: Int? = nil,
        text: String? = nil,
        key: RemoteKey? = nil,
        modifiers: [RemoteKeyModifier]? = nil
    ) {
        self.kind = kind
        self.dx = dx
        self.dy = dy
        self.button = button
        self.count = count
        self.text = text
        self.key = key
        self.modifiers = modifiers
    }

    private enum CodingKeys: String, CodingKey {
        case kind, dx, dy, button, count, text, key, modifiers
    }
}

extension RemoteInputPayload: Codable {
    public init(from decoder: Decoder) throws {
        let allowed: Set<String> = ["kind", "dx", "dy", "button", "count", "text", "key", "modifiers"]
        try StrictCoding.ensureOnly(decoder, allowed: allowed)
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let kind = try container.decode(RemoteInputKind.self, forKey: .kind)
        self.kind = kind

        func forbid(_ key: CodingKeys) throws {
            if container.contains(key) {
                throw ProtocolError.extraField(key.rawValue)
            }
        }

        func decodeNonNullOptional<T: Decodable>(_ type: T.Type, forKey key: CodingKeys) throws -> T? {
            guard container.contains(key) else { return nil }
            if try container.decodeNil(forKey: key) {
                throw ProtocolError.invalidField(key.rawValue)
            }
            return try container.decode(type, forKey: key)
        }

        switch kind {
        case .move, .scroll:
            try forbid(.button)
            try forbid(.count)
            try forbid(.text)
            try forbid(.key)
            try forbid(.modifiers)
            let dx = try container.decode(Int.self, forKey: .dx)
            let dy = try container.decode(Int.self, forKey: .dy)
            guard (-4096...4096).contains(dx) else {
                throw ProtocolError.invalidField("dx")
            }
            guard (-4096...4096).contains(dy) else {
                throw ProtocolError.invalidField("dy")
            }
            self.dx = dx
            self.dy = dy

        case .click:
            try forbid(.dx)
            try forbid(.dy)
            try forbid(.text)
            try forbid(.key)
            try forbid(.modifiers)
            button = try decodeNonNullOptional(RemoteMouseButton.self, forKey: .button)
            if let count = try decodeNonNullOptional(Int.self, forKey: .count) {
                guard (1...3).contains(count) else {
                    throw ProtocolError.invalidField("count")
                }
                self.count = count
            }

        case .mouseDown, .mouseUp:
            try forbid(.dx)
            try forbid(.dy)
            try forbid(.count)
            try forbid(.text)
            try forbid(.key)
            try forbid(.modifiers)
            button = try decodeNonNullOptional(RemoteMouseButton.self, forKey: .button)

        case .text:
            try forbid(.dx)
            try forbid(.dy)
            try forbid(.button)
            try forbid(.count)
            try forbid(.key)
            try forbid(.modifiers)
            let text = try container.decode(String.self, forKey: .text)
            try ProtocolValidation.requireText(text, in: 1...512, field: "text")
            self.text = text

        case .key:
            try forbid(.dx)
            try forbid(.dy)
            try forbid(.button)
            try forbid(.count)
            try forbid(.text)
            key = try container.decode(RemoteKey.self, forKey: .key)
            if let modifiers = try decodeNonNullOptional([RemoteKeyModifier].self, forKey: .modifiers) {
                guard (1...4).contains(modifiers.count), Set(modifiers).count == modifiers.count else {
                    throw ProtocolError.invalidField("modifiers")
                }
                self.modifiers = modifiers
            }
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(kind, forKey: .kind)
        switch kind {
        case .move, .scroll:
            try container.encode(dx, forKey: .dx)
            try container.encode(dy, forKey: .dy)
        case .click:
            try container.encodeIfPresent(button, forKey: .button)
            try container.encodeIfPresent(count, forKey: .count)
        case .mouseDown, .mouseUp:
            try container.encodeIfPresent(button, forKey: .button)
        case .text:
            try container.encode(text, forKey: .text)
        case .key:
            try container.encode(key, forKey: .key)
            if let modifiers, !modifiers.isEmpty {
                try container.encode(modifiers, forKey: .modifiers)
            }
        }
    }
}

public struct RemoteActionRunPayload: Equatable, Sendable {
    public var requestId: UUID
    public var actionId: UUID?
    public var voiceQuery: String?
    public var rawCommand: String?

    public init(
        requestId: UUID,
        actionId: UUID? = nil,
        voiceQuery: String? = nil,
        rawCommand: String? = nil
    ) {
        self.requestId = requestId
        self.actionId = actionId
        self.voiceQuery = voiceQuery
        self.rawCommand = rawCommand
    }

    private enum CodingKeys: String, CodingKey {
        case requestId, actionId, voiceQuery, rawCommand
    }
}

extension RemoteActionRunPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(
            decoder,
            allowed: ["requestId", "actionId", "voiceQuery", "rawCommand"]
        )
        let container = try decoder.container(keyedBy: CodingKeys.self)
        requestId = try container.decodeCanonicalUUID(forKey: .requestId)

        let hasActionId = container.contains(.actionId)
        let hasVoiceQuery = container.contains(.voiceQuery)
        let hasRawCommand = container.contains(.rawCommand)

        let presentCount = (hasActionId ? 1 : 0) + (hasVoiceQuery ? 1 : 0) + (hasRawCommand ? 1 : 0)
        guard presentCount == 1 else {
            throw ProtocolError.invalidPayload(
                "remote_action_run requires exactly one of actionId, voiceQuery, or rawCommand"
            )
        }

        if hasActionId {
            if try container.decodeNil(forKey: .actionId) {
                throw ProtocolError.invalidField("actionId")
            }
            actionId = try container.decodeCanonicalUUID(forKey: .actionId)
        }
        if hasVoiceQuery {
            if try container.decodeNil(forKey: .voiceQuery) {
                throw ProtocolError.invalidField("voiceQuery")
            }
            let value = try container.decode(String.self, forKey: .voiceQuery)
            try ProtocolValidation.requireText(value, in: 1...256, field: "voiceQuery")
            voiceQuery = value
        }
        if hasRawCommand {
            if try container.decodeNil(forKey: .rawCommand) {
                throw ProtocolError.invalidField("rawCommand")
            }
            let value = try container.decode(String.self, forKey: .rawCommand)
            try ProtocolValidation.requireText(value, in: 1...512, field: "rawCommand")
            rawCommand = value
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(requestId, forKey: .requestId)
        if let actionId {
            try container.encodeCanonicalUUID(actionId, forKey: .actionId)
        }
        try container.encodeIfPresent(voiceQuery, forKey: .voiceQuery)
        try container.encodeIfPresent(rawCommand, forKey: .rawCommand)
    }
}

public struct RemoteResultPayload: Equatable, Sendable {
    public var requestId: UUID
    public var status: RemoteResultStatus
    public var output: String?
    public var exitCode: Int?

    public init(
        requestId: UUID,
        status: RemoteResultStatus,
        output: String? = nil,
        exitCode: Int? = nil
    ) {
        self.requestId = requestId
        self.status = status
        self.output = output
        self.exitCode = exitCode
    }

    private enum CodingKeys: String, CodingKey {
        case requestId, status, output, exitCode
    }
}

extension RemoteResultPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(
            decoder,
            allowed: ["requestId", "status", "output", "exitCode"]
        )
        let container = try decoder.container(keyedBy: CodingKeys.self)
        requestId = try container.decodeCanonicalUUID(forKey: .requestId)
        status = try container.decode(RemoteResultStatus.self, forKey: .status)
        if container.contains(.output) {
            if try container.decodeNil(forKey: .output) {
                throw ProtocolError.invalidField("output")
            }
            let value = try container.decode(String.self, forKey: .output)
            try ProtocolValidation.requireText(value, in: 1...4096, field: "output")
            output = value
        } else {
            output = nil
        }
        if container.contains(.exitCode) {
            if try container.decodeNil(forKey: .exitCode) {
                throw ProtocolError.invalidField("exitCode")
            }
            let value = try container.decode(Int.self, forKey: .exitCode)
            guard (-255...255).contains(value) else {
                throw ProtocolError.invalidField("exitCode")
            }
            exitCode = value
        } else {
            exitCode = nil
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(requestId, forKey: .requestId)
        try container.encode(status, forKey: .status)
        try container.encodeIfPresent(output, forKey: .output)
        try container.encodeIfPresent(exitCode, forKey: .exitCode)
    }
}

// MARK: - Payload: device actions

public struct OpenUrlPayload: Codable, Equatable, Sendable {
    public var url: String
    public var title: String?

    public init(url: String, title: String? = nil) {
        self.url = url
        self.title = title
    }

    public static func isValidHttpUrl(_ value: String) -> Bool {
        guard ProtocolValidation.byteCount(in: 1...2048, value) else { return false }
        for scalar in value.unicodeScalars {
            if scalar.value <= 0x1F || scalar.value == 0x7F || scalar.properties.isWhitespace {
                return false
            }
        }
        guard let components = URLComponents(string: value),
              let scheme = components.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              let host = components.host,
              !host.isEmpty,
              URL(string: value) != nil
        else { return false }
        return true
    }

    private enum CodingKeys: String, CodingKey {
        case url, title
    }

    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["url", "title"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        url = try container.decode(String.self, forKey: .url)
        title = try container.decodeIfPresent(String.self, forKey: .title)
        try ProtocolValidation.requireText(url, in: 1...2048, field: "url")
        guard Self.isValidHttpUrl(url) else {
            throw ProtocolError.invalidField("url")
        }
        if let title {
            try ProtocolValidation.requireText(title, in: 1...256, field: "title")
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(url, forKey: .url)
        try container.encodeIfPresent(title, forKey: .title)
    }
}

public struct RingDevicePayload: Codable, Equatable, Sendable {
    public var action: RingAction

    public init(action: RingAction) {
        self.action = action
    }

    private enum CodingKeys: String, CodingKey {
        case action
    }

    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["action"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        action = try container.decode(RingAction.self, forKey: .action)
    }
}

// MARK: - Payload: click-to-call

public struct CallDialPayload: Equatable, Sendable {
    public var requestId: UUID
    public var number: String

    public init(requestId: UUID, number: String) {
        self.requestId = requestId
        self.number = number
    }

    private enum CodingKeys: String, CodingKey {
        case requestId, number
    }
}

extension CallDialPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["requestId", "number"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        requestId = try container.decodeCanonicalUUID(forKey: .requestId)
        number = try container.decode(String.self, forKey: .number)
        try ProtocolValidation.requireText(number, in: 1...32, field: "number")
        for scalar in number.unicodeScalars where scalar.value <= 0x1F || scalar.value == 0x7F {
            throw ProtocolError.invalidField("number")
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(requestId, forKey: .requestId)
        try container.encode(number, forKey: .number)
    }
}

public struct CallDialStatusPayload: Equatable, Sendable {
    public var requestId: UUID
    public var status: CallDialStatus

    public init(requestId: UUID, status: CallDialStatus) {
        self.requestId = requestId
        self.status = status
    }

    private enum CodingKeys: String, CodingKey {
        case requestId, status
    }
}

extension CallDialStatusPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["requestId", "status"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        requestId = try container.decodeCanonicalUUID(forKey: .requestId)
        status = try container.decode(CallDialStatus.self, forKey: .status)
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeCanonicalUUID(requestId, forKey: .requestId)
        try container.encode(status, forKey: .status)
    }
}

public struct MissedCallsRequestPayload: Equatable, Sendable {
    public var since: Int64

    public init(since: Int64) {
        self.since = since
    }

    private enum CodingKeys: String, CodingKey {
        case since
    }
}

extension MissedCallsRequestPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["since"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        since = try container.decode(Int64.self, forKey: .since)
        guard (0...ProtocolLimits.maxSafeInteger).contains(since) else {
            throw ProtocolError.invalidField("since")
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(since, forKey: .since)
    }
}

public struct MissedCallPayload: Equatable, Sendable {
    public var id: String
    public var at: Int64
    public var number: String?
    public var contact: String?

    public init(id: String, at: Int64, number: String? = nil, contact: String? = nil) {
        self.id = id
        self.at = at
        self.number = number
        self.contact = contact
    }

    private enum CodingKeys: String, CodingKey {
        case id, at, number, contact
    }
}

extension MissedCallPayload: Codable {
    public init(from decoder: Decoder) throws {
        try StrictCoding.ensureOnly(decoder, allowed: ["id", "at", "number", "contact"])
        let container = try decoder.container(keyedBy: CodingKeys.self)
        id = try container.decode(String.self, forKey: .id)
        at = try container.decode(Int64.self, forKey: .at)
        try ProtocolValidation.requireText(id, in: 1...64, field: "id")
        guard (0...ProtocolLimits.maxSafeInteger).contains(at) else {
            throw ProtocolError.invalidField("at")
        }
        if container.contains(.number) {
            if try container.decodeNil(forKey: .number) {
                throw ProtocolError.invalidField("number")
            }
            let value = try container.decode(String.self, forKey: .number)
            try ProtocolValidation.requireText(value, in: 1...32, field: "number")
            number = value
        } else {
            number = nil
        }
        if container.contains(.contact) {
            if try container.decodeNil(forKey: .contact) {
                throw ProtocolError.invalidField("contact")
            }
            let value = try container.decode(String.self, forKey: .contact)
            try ProtocolValidation.requireText(value, in: 1...128, field: "contact")
            contact = value
        } else {
            contact = nil
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(id, forKey: .id)
        try container.encode(at, forKey: .at)
        try container.encodeIfPresent(number, forKey: .number)
        try container.encodeIfPresent(contact, forKey: .contact)
    }
}

// MARK: - Payload union

public enum PacketPayload: Equatable, Sendable {
    case ping(PingPayload)
    case pong(PongPayload)
    case pairRequest(PairRequestPayload)
    case pairAccept(PairAcceptPayload)
    case pairReject(PairRejectPayload)
    case deviceStatus(DeviceStatusPayload)
    case clipboardSet(ClipboardSetPayload)
    case notificationPost(NotificationPostPayload)
    case notificationDismiss(NotificationDismissPayload)
    case notificationReply(NotificationReplyPayload)
    case callState(CallStatePayload)
    case callAction(CallActionPayload)
    case fileOffer(FileOfferPayload)
    case fileAccept(FileAcceptPayload)
    case fileReject(FileRejectPayload)
    case fileComplete(FileCompletePayload)
    case openUrl(OpenUrlPayload)
    case ringDevice(RingDevicePayload)
    case fileCancel(FileCancelPayload)
    case fileSearchRequest(FileSearchRequestPayload)
    case fileSearchResults(FileSearchResultsPayload)
    case fileFetchRequest(FileFetchRequestPayload)
    case fileFetchStatus(FileFetchStatusPayload)
    case fsListRequest(FsListRequestPayload)
    case fsListResponse(FsListResponsePayload)
    case fsReadRequest(FsReadRequestPayload)
    case fsMkdirRequest(FsMkdirRequestPayload)
    case fsOpResponse(FsOpResponsePayload)
    case remoteCapabilitiesRequest(RemoteCapabilitiesRequestPayload)
    case remoteCapabilities(RemoteCapabilitiesPayload)
    case remoteSystemControl(RemoteSystemControlPayload)
    case remoteInput(RemoteInputPayload)
    case remoteActionRun(RemoteActionRunPayload)
    case remoteResult(RemoteResultPayload)
    case callDial(CallDialPayload)
    case callDialStatus(CallDialStatusPayload)
    case missedCallsRequest(MissedCallsRequestPayload)
    case missedCall(MissedCallPayload)

    public var type: PacketType {
        switch self {
        case .ping: return .ping
        case .pong: return .pong
        case .pairRequest: return .pairRequest
        case .pairAccept: return .pairAccept
        case .pairReject: return .pairReject
        case .deviceStatus: return .deviceStatus
        case .clipboardSet: return .clipboardSet
        case .notificationPost: return .notificationPost
        case .notificationDismiss: return .notificationDismiss
        case .notificationReply: return .notificationReply
        case .callState: return .callState
        case .callAction: return .callAction
        case .fileOffer: return .fileOffer
        case .fileAccept: return .fileAccept
        case .fileReject: return .fileReject
        case .fileComplete: return .fileComplete
        case .openUrl: return .openUrl
        case .ringDevice: return .ringDevice
        case .fileCancel: return .fileCancel
        case .fileSearchRequest: return .fileSearchRequest
        case .fileSearchResults: return .fileSearchResults
        case .fileFetchRequest: return .fileFetchRequest
        case .fileFetchStatus: return .fileFetchStatus
        case .fsListRequest: return .fsListRequest
        case .fsListResponse: return .fsListResponse
        case .fsReadRequest: return .fsReadRequest
        case .fsMkdirRequest: return .fsMkdirRequest
        case .fsOpResponse: return .fsOpResponse
        case .remoteCapabilitiesRequest: return .remoteCapabilitiesRequest
        case .remoteCapabilities: return .remoteCapabilities
        case .remoteSystemControl: return .remoteSystemControl
        case .remoteInput: return .remoteInput
        case .remoteActionRun: return .remoteActionRun
        case .remoteResult: return .remoteResult
        case .callDial: return .callDial
        case .callDialStatus: return .callDialStatus
        case .missedCallsRequest: return .missedCallsRequest
        case .missedCall: return .missedCall
        }
    }
}

// MARK: - Envelope

public struct ControlEnvelope: Equatable, Sendable {
    public static let protocolVersion = 1

    public var v: Int
    public var id: UUID
    public var ts: Int64
    public var payload: PacketPayload

    public var type: PacketType { payload.type }

    public init(
        id: UUID = UUID(),
        ts: Int64 = Int64((Date().timeIntervalSince1970 * 1000).rounded(.down)),
        payload: PacketPayload
    ) {
        v = Self.protocolVersion
        self.id = id
        self.ts = ts
        self.payload = payload
    }

    public func canonicalJSON() throws -> Data {
        try CanonicalJSON.encode(self)
    }

    public func canonicalJSONString() throws -> String {
        String(decoding: try canonicalJSON(), as: UTF8.self)
    }
}

extension ControlEnvelope: Codable {
    private enum CodingKeys: String, CodingKey {
        case v, id, ts, type, payload
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        try StrictCoding.ensureOnly(container, allowed: ["v", "id", "ts", "type", "payload"])
        v = try container.decode(Int.self, forKey: .v)
        guard v == Self.protocolVersion else {
            throw ProtocolError.unsupportedVersion(v)
        }
        id = try container.decodeCanonicalUUID(forKey: .id)
        ts = try container.decode(Int64.self, forKey: .ts)
        guard ts >= 0, ts <= ProtocolLimits.maxSafeInteger else {
            throw ProtocolError.invalidField("ts")
        }
        let rawType = try container.decode(String.self, forKey: .type)
        guard let type = PacketType(rawValue: rawType) else {
            throw ProtocolError.unknownPacketType(rawType)
        }
        switch type {
        case .ping:
            payload = .ping(try container.decode(PingPayload.self, forKey: .payload))
        case .pong:
            payload = .pong(try container.decode(PongPayload.self, forKey: .payload))
        case .pairRequest:
            payload = .pairRequest(try container.decode(PairRequestPayload.self, forKey: .payload))
        case .pairAccept:
            payload = .pairAccept(try container.decode(PairAcceptPayload.self, forKey: .payload))
        case .pairReject:
            payload = .pairReject(try container.decode(PairRejectPayload.self, forKey: .payload))
        case .deviceStatus:
            payload = .deviceStatus(try container.decode(DeviceStatusPayload.self, forKey: .payload))
        case .clipboardSet:
            payload = .clipboardSet(try container.decode(ClipboardSetPayload.self, forKey: .payload))
        case .notificationPost:
            payload = .notificationPost(
                try container.decode(NotificationPostPayload.self, forKey: .payload)
            )
        case .notificationDismiss:
            payload = .notificationDismiss(
                try container.decode(NotificationDismissPayload.self, forKey: .payload)
            )
        case .notificationReply:
            payload = .notificationReply(
                try container.decode(NotificationReplyPayload.self, forKey: .payload)
            )
        case .callState:
            payload = .callState(try container.decode(CallStatePayload.self, forKey: .payload))
        case .callAction:
            payload = .callAction(try container.decode(CallActionPayload.self, forKey: .payload))
        case .fileOffer:
            payload = .fileOffer(try container.decode(FileOfferPayload.self, forKey: .payload))
        case .fileAccept:
            payload = .fileAccept(try container.decode(FileAcceptPayload.self, forKey: .payload))
        case .fileReject:
            payload = .fileReject(try container.decode(FileRejectPayload.self, forKey: .payload))
        case .fileComplete:
            payload = .fileComplete(try container.decode(FileCompletePayload.self, forKey: .payload))
        case .openUrl:
            payload = .openUrl(try container.decode(OpenUrlPayload.self, forKey: .payload))
        case .ringDevice:
            payload = .ringDevice(try container.decode(RingDevicePayload.self, forKey: .payload))
        case .fileCancel:
            payload = .fileCancel(try container.decode(FileCancelPayload.self, forKey: .payload))
        case .fileSearchRequest:
            payload = .fileSearchRequest(
                try container.decode(FileSearchRequestPayload.self, forKey: .payload)
            )
        case .fileSearchResults:
            payload = .fileSearchResults(
                try container.decode(FileSearchResultsPayload.self, forKey: .payload)
            )
        case .fileFetchRequest:
            payload = .fileFetchRequest(
                try container.decode(FileFetchRequestPayload.self, forKey: .payload)
            )
        case .fileFetchStatus:
            payload = .fileFetchStatus(
                try container.decode(FileFetchStatusPayload.self, forKey: .payload)
            )
        case .fsListRequest:
            payload = .fsListRequest(
                try container.decode(FsListRequestPayload.self, forKey: .payload)
            )
        case .fsListResponse:
            payload = .fsListResponse(
                try container.decode(FsListResponsePayload.self, forKey: .payload)
            )
        case .fsReadRequest:
            payload = .fsReadRequest(
                try container.decode(FsReadRequestPayload.self, forKey: .payload)
            )
        case .fsMkdirRequest:
            payload = .fsMkdirRequest(
                try container.decode(FsMkdirRequestPayload.self, forKey: .payload)
            )
        case .fsOpResponse:
            payload = .fsOpResponse(
                try container.decode(FsOpResponsePayload.self, forKey: .payload)
            )
        case .remoteCapabilitiesRequest:
            payload = .remoteCapabilitiesRequest(
                try container.decode(RemoteCapabilitiesRequestPayload.self, forKey: .payload)
            )
        case .remoteCapabilities:
            payload = .remoteCapabilities(
                try container.decode(RemoteCapabilitiesPayload.self, forKey: .payload)
            )
        case .remoteSystemControl:
            payload = .remoteSystemControl(
                try container.decode(RemoteSystemControlPayload.self, forKey: .payload)
            )
        case .remoteInput:
            payload = .remoteInput(
                try container.decode(RemoteInputPayload.self, forKey: .payload)
            )
        case .remoteActionRun:
            payload = .remoteActionRun(
                try container.decode(RemoteActionRunPayload.self, forKey: .payload)
            )
        case .remoteResult:
            payload = .remoteResult(
                try container.decode(RemoteResultPayload.self, forKey: .payload)
            )
        case .callDial:
            payload = .callDial(
                try container.decode(CallDialPayload.self, forKey: .payload)
            )
        case .callDialStatus:
            payload = .callDialStatus(
                try container.decode(CallDialStatusPayload.self, forKey: .payload)
            )
        case .missedCallsRequest:
            payload = .missedCallsRequest(
                try container.decode(MissedCallsRequestPayload.self, forKey: .payload)
            )
        case .missedCall:
            payload = .missedCall(
                try container.decode(MissedCallPayload.self, forKey: .payload)
            )
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(v, forKey: .v)
        try container.encodeCanonicalUUID(id, forKey: .id)
        try container.encode(ts, forKey: .ts)
        try container.encode(type.rawValue, forKey: .type)
        switch payload {
        case .ping(let value):
            try container.encode(value, forKey: .payload)
        case .pong(let value):
            try container.encode(value, forKey: .payload)
        case .pairRequest(let value):
            try container.encode(value, forKey: .payload)
        case .pairAccept(let value):
            try container.encode(value, forKey: .payload)
        case .pairReject(let value):
            try container.encode(value, forKey: .payload)
        case .deviceStatus(let value):
            try container.encode(value, forKey: .payload)
        case .clipboardSet(let value):
            try container.encode(value, forKey: .payload)
        case .notificationPost(let value):
            try container.encode(value, forKey: .payload)
        case .notificationDismiss(let value):
            try container.encode(value, forKey: .payload)
        case .notificationReply(let value):
            try container.encode(value, forKey: .payload)
        case .callState(let value):
            try container.encode(value, forKey: .payload)
        case .callAction(let value):
            try container.encode(value, forKey: .payload)
        case .fileOffer(let value):
            try container.encode(value, forKey: .payload)
        case .fileAccept(let value):
            try container.encode(value, forKey: .payload)
        case .fileReject(let value):
            try container.encode(value, forKey: .payload)
        case .fileComplete(let value):
            try container.encode(value, forKey: .payload)
        case .openUrl(let value):
            try container.encode(value, forKey: .payload)
        case .ringDevice(let value):
            try container.encode(value, forKey: .payload)
        case .fileCancel(let value):
            try container.encode(value, forKey: .payload)
        case .fileSearchRequest(let value):
            try container.encode(value, forKey: .payload)
        case .fileSearchResults(let value):
            try container.encode(value, forKey: .payload)
        case .fileFetchRequest(let value):
            try container.encode(value, forKey: .payload)
        case .fileFetchStatus(let value):
            try container.encode(value, forKey: .payload)
        case .fsListRequest(let value):
            try container.encode(value, forKey: .payload)
        case .fsListResponse(let value):
            try container.encode(value, forKey: .payload)
        case .fsReadRequest(let value):
            try container.encode(value, forKey: .payload)
        case .fsMkdirRequest(let value):
            try container.encode(value, forKey: .payload)
        case .fsOpResponse(let value):
            try container.encode(value, forKey: .payload)
        case .remoteCapabilitiesRequest(let value):
            try container.encode(value, forKey: .payload)
        case .remoteCapabilities(let value):
            try container.encode(value, forKey: .payload)
        case .remoteSystemControl(let value):
            try container.encode(value, forKey: .payload)
        case .remoteInput(let value):
            try container.encode(value, forKey: .payload)
        case .remoteActionRun(let value):
            try container.encode(value, forKey: .payload)
        case .remoteResult(let value):
            try container.encode(value, forKey: .payload)
        case .callDial(let value):
            try container.encode(value, forKey: .payload)
        case .callDialStatus(let value):
            try container.encode(value, forKey: .payload)
        case .missedCallsRequest(let value):
            try container.encode(value, forKey: .payload)
        case .missedCall(let value):
            try container.encode(value, forKey: .payload)
        }
    }
}

public extension ControlEnvelope {
    static func decode(from data: Data) throws -> ControlEnvelope {
        try JSONDecoder().decode(ControlEnvelope.self, from: data)
    }

    /// Decodes an envelope. Unknown packet types return `nil` (forward compatibility, PROTOCOL §4);
    /// a known type with an invalid payload still throws.
    static func decodeIfKnown(from data: Data) throws -> ControlEnvelope? {
        do {
            return try decode(from: data)
        } catch ProtocolError.unknownPacketType {
            return nil
        }
    }
}

// MARK: - Protocol limits

public enum ProtocolLimits {
    /// Largest integer exactly representable in IEEE-754 double (2^53 - 1).
    public static let maxSafeInteger: Int64 = 9_007_199_254_740_991
}
