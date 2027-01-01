import AppKit
import Foundation

// MARK: - Clipboard

@MainActor
public protocol ClipboardPasteboard: AnyObject {
    var changeCount: Int { get }
    /// True when the source app marked the content as secret or short-lived.
    var isPrivate: Bool { get }
    func readString() -> String?
    func writeString(_ string: String)
    func readImagePNG() -> Data?
    func writeImagePNG(_ data: Data)
}

public extension ClipboardPasteboard {
    var isPrivate: Bool { false }
    func readImagePNG() -> Data? { nil }
    func writeImagePNG(_ data: Data) {}
}

@MainActor
public final class SystemClipboardPasteboard: ClipboardPasteboard {
    /// The nspasteboard.org markers that password managers put on what they copy.
    private static let privateTypes: Set<NSPasteboard.PasteboardType> = [
        NSPasteboard.PasteboardType("org.nspasteboard.ConcealedType"),
        NSPasteboard.PasteboardType("org.nspasteboard.TransientType")
    ]

    private let pasteboard: NSPasteboard

    public init(pasteboard: NSPasteboard = .general) {
        self.pasteboard = pasteboard
    }

    public var changeCount: Int { pasteboard.changeCount }

    public var isPrivate: Bool {
        !Self.privateTypes.isDisjoint(with: pasteboard.types ?? [])
    }

    public func readString() -> String? {
        pasteboard.string(forType: .string)
    }

    public func writeString(_ string: String) {
        pasteboard.clearContents()
        pasteboard.setString(string, forType: .string)
    }

    public func readImagePNG() -> Data? {
        if pasteboard.types?.contains(.fileURL) == true {
            return nil
        }
        if let png = pasteboard.data(forType: .png), !png.isEmpty {
            return png
        }
        if let tiff = pasteboard.data(forType: .tiff),
           let rep = NSBitmapImageRep(data: tiff),
           let png = rep.representation(using: .png, properties: [:]),
           !png.isEmpty {
            return png
        }
        return nil
    }

    public func writeImagePNG(_ data: Data) {
        pasteboard.clearContents()
        pasteboard.setData(data, forType: .png)
    }
}

/// Polls the pasteboard's change count, suppressing echoes of text or images written by the peer.
@MainActor
public final class ClipboardMonitor {
    public static let maxClipboardImageBytes = 10 * 1024 * 1024

    public var onChange: (@MainActor @Sendable (String) -> Void)?
    public var onImageChange: (@MainActor @Sendable (Data) -> Void)?

    public let echoGuard: ClipboardEchoGuard
    private let pasteboard: any ClipboardPasteboard
    private let pollInterval: TimeInterval
    private var lastChangeCount: Int
    private var timer: Timer?

    public init(
        pasteboard: any ClipboardPasteboard = SystemClipboardPasteboard(),
        echoGuard: ClipboardEchoGuard = ClipboardEchoGuard(),
        pollInterval: TimeInterval = 0.5
    ) {
        self.pasteboard = pasteboard
        self.echoGuard = echoGuard
        self.pollInterval = max(0.05, pollInterval)
        self.lastChangeCount = pasteboard.changeCount
    }

    public var isRunning: Bool { timer != nil }

    public func start() {
        guard timer == nil else { return }
        let timer = Timer.scheduledTimer(withTimeInterval: pollInterval, repeats: true) { [weak self] _ in
            _ = MainActor.assumeIsolated {
                self?.pollOnce()
            }
        }
        RunLoop.main.add(timer, forMode: .common)
        self.timer = timer
    }

    public func stop() {
        timer?.invalidate()
        timer = nil
    }

    /// Reads the pasteboard once. Sends only genuinely new, non-private, non-echo text or PNG
    /// image data.
    @discardableResult
    public func pollOnce() -> String? {
        let current = pasteboard.changeCount
        guard current != lastChangeCount else { return nil }
        lastChangeCount = current
        guard !pasteboard.isPrivate else { return nil }
        if let text = pasteboard.readString(), !text.isEmpty {
            guard !echoGuard.shouldSuppress(text) else { return nil }
            echoGuard.record(text)
            onChange?(text)
            return text
        }
        if let imageData = pasteboard.readImagePNG(),
           !imageData.isEmpty,
           imageData.count <= Self.maxClipboardImageBytes {
            let hash = SHA256Hash.hex(imageData)
            guard !echoGuard.shouldSuppress(hash: hash) else { return nil }
            echoGuard.record(hash: hash)
            onImageChange?(imageData)
        }
        return nil
    }

    /// Applies text received from the peer without re-broadcasting it.
    public func applyRemote(_ text: String) {
        guard !echoGuard.shouldSuppress(text) else { return }
        echoGuard.record(text)
        pasteboard.writeString(text)
        lastChangeCount = pasteboard.changeCount
    }

    /// Applies PNG image data received from the peer without re-broadcasting it.
    public func applyRemoteImage(_ data: Data) {
        guard !data.isEmpty, data.count <= Self.maxClipboardImageBytes else { return }
        let hash = SHA256Hash.hex(data)
        guard !echoGuard.shouldSuppress(hash: hash) else { return }
        echoGuard.record(hash: hash)
        pasteboard.writeImagePNG(data)
        lastChangeCount = pasteboard.changeCount
    }
}

// MARK: - Notifications

public struct MirroredNotification: Equatable, Sendable, Identifiable {
    public var key: String
    public var app: String
    public var title: String
    public var text: String
    public var postedAt: Int64
    public var replyable: Bool

    public var id: String { key }

    public init(payload: NotificationPostPayload) {
        key = payload.key
        app = payload.app
        title = payload.title
        text = payload.text
        postedAt = payload.postedAt
        replyable = payload.replyable
    }
}

public struct NotificationRelayState: Equatable, Sendable {
    private static let repeatWindowMillis: Int64 = 60_000

    private var byKey: [String: MirroredNotification] = [:]

    public init() {}

    public var notifications: [MirroredNotification] {
        byKey.values.sorted {
            if $0.postedAt != $1.postedAt { return $0.postedAt < $1.postedAt }
            return $0.key < $1.key
        }
    }

    public var count: Int { byKey.count }

    public subscript(key: String) -> MirroredNotification? { byKey[key] }

    /// True when `payload` repeats the title and text of the notification it would replace, posted
    /// within the last minute. Chat apps reuse one key per conversation, so new text is not a
    /// repeat. Neither is the same text much later: it is a new event, such as a second doorbell
    /// ring, and the earlier one may be long dismissed without the phone having said so.
    public func isRepeat(_ payload: NotificationPostPayload) -> Bool {
        guard let existing = byKey[payload.key],
              existing.title == payload.title,
              existing.text == payload.text
        else { return false }
        return (0...Self.repeatWindowMillis).contains(payload.postedAt - existing.postedAt)
    }

    /// Inserts or updates (same key updates the existing notification).
    @discardableResult
    public mutating func apply(_ payload: NotificationPostPayload) -> MirroredNotification {
        let notification = MirroredNotification(payload: payload)
        byKey[payload.key] = notification
        return notification
    }

    @discardableResult
    public mutating func dismiss(key: String) -> MirroredNotification? {
        byKey.removeValue(forKey: key)
    }

    /// Quick-reply payload, only when the notification exists and supports reply.
    public func reply(to key: String, text: String) -> NotificationReplyPayload? {
        guard let notification = byKey[key], notification.replyable else { return nil }
        return NotificationReplyPayload(key: key, text: text)
    }

    public mutating func removeAll() {
        byKey.removeAll()
    }
}

// MARK: - Calls

public struct CallRelayState: Equatable, Sendable {
    public private(set) var state: CallState?
    public private(set) var number: String?
    public private(set) var contact: String?

    public init() {}

    public var isRinging: Bool { state == .ringing }
    public var isActive: Bool { state == .ringing || state == .active }
    public var isOnCall: Bool { state == .active }

    public var displayName: String? {
        if let contact, !contact.isEmpty { return contact }
        if let number, !number.isEmpty { return number }
        return nil
    }

    public mutating func apply(_ payload: CallStatePayload) {
        state = payload.state
        number = payload.number
        contact = payload.contact
    }

    /// Silence and answer are only meaningful while ringing; reject and hang up while ringing or active.
    public func action(_ action: CallAction) -> CallActionPayload? {
        switch action {
        case .silence, .answer:
            guard isRinging else { return nil }
        case .reject, .hangUp:
            guard isActive else { return nil }
        }
        return CallActionPayload(action: action)
    }

    public mutating func clear() {
        state = nil
        number = nil
        contact = nil
    }
}

// MARK: - Device status

public struct DeviceStatusState: Equatable, Sendable {
    public private(set) var battery: BatteryStatus?
    public private(set) var clipboardSync: Bool = false
    public private(set) var notificationSync: Bool = false
    public private(set) var updatedAt: Date?

    public init() {}

    public mutating func apply(_ payload: DeviceStatusPayload, at date: Date = Date()) {
        battery = payload.battery
        clipboardSync = payload.clipboardSync
        notificationSync = payload.notificationSync
        updatedAt = date
    }

    public var batteryLevel: Int? { battery?.level }
    public var isCharging: Bool { battery?.charging ?? false }
}
