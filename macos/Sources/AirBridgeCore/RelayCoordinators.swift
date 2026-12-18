import AppKit
import Foundation

// MARK: - Clipboard

@MainActor
public protocol ClipboardPasteboard: AnyObject {
    var changeCount: Int { get }
    func readString() -> String?
    func writeString(_ string: String)
}

@MainActor
public final class SystemClipboardPasteboard: ClipboardPasteboard {
    private let pasteboard: NSPasteboard

    public init(pasteboard: NSPasteboard = .general) {
        self.pasteboard = pasteboard
    }

    public var changeCount: Int { pasteboard.changeCount }

    public func readString() -> String? {
        pasteboard.string(forType: .string)
    }

    public func writeString(_ string: String) {
        pasteboard.clearContents()
        pasteboard.setString(string, forType: .string)
    }
}

/// Polls the pasteboard's change count, suppressing echoes of text written by the peer.
@MainActor
public final class ClipboardMonitor {
    public var onChange: (@MainActor @Sendable (String) -> Void)?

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

    /// Reads the pasteboard once. Sends only genuinely new, non-echo text.
    @discardableResult
    public func pollOnce() -> String? {
        let current = pasteboard.changeCount
        guard current != lastChangeCount else { return nil }
        lastChangeCount = current
        guard let text = pasteboard.readString(), !text.isEmpty else { return nil }
        guard !echoGuard.shouldSuppress(text) else { return nil }
        echoGuard.record(text)
        onChange?(text)
        return text
    }

    /// Applies text received from the peer without re-broadcasting it.
    public func applyRemote(_ text: String) {
        guard !echoGuard.shouldSuppress(text) else { return }
        echoGuard.record(text)
        pasteboard.writeString(text)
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

    /// Silence/reject is only meaningful while a call is present.
    public func action(_ action: CallAction) -> CallActionPayload? {
        guard isActive else { return nil }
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
