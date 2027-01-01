import Foundation
import AirBridgeCore

// MARK: - Connection

/// Coarse connection state used by the menu bar and popover.
enum ConnectionStatus: Equatable, Sendable {
    case stopped
    case searching
    case connected

    var isConnected: Bool { self == .connected }

    var menuBarSymbol: String {
        switch self {
        case .stopped: return "wifi.slash"
        case .searching: return "antenna.radiowaves.left.and.right"
        case .connected: return "iphone"
        }
    }

    var title: String {
        switch self {
        case .stopped: return "Offline"
        case .searching: return "Searching for phone"
        case .connected: return "Connected"
        }
    }
}

// MARK: - Transport

/// Which link currently carries control/continuity traffic.
///
/// Priority in Auto mode is LAN mTLS first, then the blind relay, then nearby Bluetooth.
enum ActiveTransport: String, CaseIterable, Equatable, Sendable {
    case lan
    case relay
    case bluetooth

    var displayLabel: String {
        switch self {
        case .lan: return "LAN"
        case .relay: return "Relay"
        case .bluetooth: return "Bluetooth"
        }
    }

    var systemImage: String {
        switch self {
        case .lan: return "wifi"
        case .relay: return "cloud"
        case .bluetooth: return "dot.radiowaves.left.and.right"
        }
    }
}

/// User-selected transport routing mode.
enum TransportMode: String, CaseIterable, Identifiable, Sendable {
    case auto
    case lan
    case relay
    case bluetooth

    var id: String { rawValue }

    var displayLabel: String {
        switch self {
        case .auto: return "Auto"
        case .lan: return "LAN"
        case .relay: return "Relay"
        case .bluetooth: return "BLE"
        }
    }
}

// MARK: - File transfers

struct TransferItem: Identifiable, Equatable, Sendable {
    enum Direction: Equatable, Sendable {
        case incoming
        case outgoing
    }

    enum State: Equatable, Sendable {
        case offered
        case accepted
        case transferring
        case awaitingConfirmation
        case reconnecting(attempt: Int, maxAttempts: Int)
        case completed
        case cancelled
        case failed(String)
    }

    let id: UUID
    var direction: Direction
    var title: String
    var state: State
    var filesDone: Int
    var filesTotal: Int
    var bytesTransferred: Int64 = 0
    var totalBytes: Int64 = 0
    var bytesPerSecond: Int64 = 0
    var startedAt: Date = Date()
    var localURL: URL?
    var updatedAt: Date

    init(
        id: UUID,
        direction: Direction,
        title: String,
        state: State,
        filesDone: Int = 0,
        filesTotal: Int,
        bytesTransferred: Int64 = 0,
        totalBytes: Int64 = 0,
        bytesPerSecond: Int64 = 0,
        startedAt: Date = Date(),
        localURL: URL? = nil
    ) {
        self.id = id
        self.direction = direction
        self.title = title
        self.state = state
        self.filesDone = filesDone
        self.filesTotal = filesTotal
        self.bytesTransferred = bytesTransferred
        self.totalBytes = totalBytes
        self.bytesPerSecond = bytesPerSecond
        self.startedAt = startedAt
        self.localURL = localURL
        self.updatedAt = Date()
    }

    var isActive: Bool {
        switch state {
        case .offered, .accepted, .transferring, .awaitingConfirmation, .reconnecting: return true
        case .completed, .cancelled, .failed: return false
        }
    }

    var canCancel: Bool {
        switch state {
        case .accepted, .transferring, .awaitingConfirmation, .reconnecting: return true
        case .offered, .completed, .cancelled, .failed: return false
        }
    }

    var progress: Double? {
        switch state {
        case .transferring, .awaitingConfirmation, .reconnecting, .completed:
            if totalBytes > 0 {
                return min(1, max(0, Double(bytesTransferred) / Double(totalBytes)))
            }
            guard filesTotal > 0 else { return nil }
            return min(1, Double(filesDone) / Double(filesTotal))
        default:
            return nil
        }
    }

    var formattedTelemetry: String? {
        switch state {
        case .transferring, .awaitingConfirmation:
            guard totalBytes > 0 else { return nil }
            let done = Self.formatBytes(min(bytesTransferred, totalBytes))
            let total = Self.formatBytes(totalBytes)
            if state == .transferring, bytesPerSecond > 0 {
                return "\(done) / \(total) · \(Self.formatBytes(bytesPerSecond))/s"
            }
            return "\(done) / \(total)"
        case .completed:
            guard totalBytes > 0 else { return nil }
            return Self.formatBytes(totalBytes)
        default:
            return nil
        }
    }

    private static func formatBytes(_ count: Int64) -> String {
        guard count > 0 else { return "0 B" }
        let formatter = ByteCountFormatter()
        formatter.countStyle = .file
        formatter.allowedUnits = [.useBytes, .useKB, .useMB, .useGB]
        formatter.includesUnit = true
        formatter.isAdaptive = true
        return formatter.string(fromByteCount: count)
    }

    var statusText: String {
        switch state {
        case .offered:
            return "Waiting for your approval"
        case .accepted:
            return "Starting…"
        case .transferring:
            let verb = direction == .incoming ? "Receiving" : "Sending"
            return filesTotal > 1 ? "\(verb) \(filesDone + 1) of \(filesTotal)" : "\(verb)…"
        case .awaitingConfirmation:
            return "Waiting for phone…"
        case .reconnecting(let attempt, let maxAttempts):
            return "Reconnecting & resuming (\(attempt)/\(maxAttempts))…"
        case .completed:
            return direction == .incoming ? "Received" : "Sent"
        case .cancelled:
            return "Cancelled"
        case .failed(let message):
            return message
        }
    }
}

// MARK: - Pairing

struct PendingPairRequest: Identifiable, Equatable, Sendable {
    let id: UUID
    let deviceId: UUID
    let name: String
    let os: DeviceOS
    let fingerprint: String

    init(deviceId: UUID, name: String, os: DeviceOS, fingerprint: String) {
        id = UUID()
        self.deviceId = deviceId
        self.name = name
        self.os = os
        self.fingerprint = fingerprint
    }
}

// MARK: - Clipboard history

struct ClipboardHistoryEntry: Identifiable, Equatable, Sendable {
    enum Kind: Equatable, Sendable {
        case text
        case otp
        case image
    }

    enum Direction: Equatable, Sendable {
        case incoming
        case outgoing
    }

    let id: UUID
    let kind: Kind
    let direction: Direction
    let text: String?
    let imageURL: URL?
    let createdAt: Date
    let expiresAt: Date?
    var pinned: Bool

    init(
        id: UUID = UUID(),
        kind: Kind,
        direction: Direction,
        text: String? = nil,
        imageURL: URL? = nil,
        createdAt: Date = Date(),
        expiresAt: Date? = nil,
        pinned: Bool = false
    ) {
        self.id = id
        self.kind = kind
        self.direction = direction
        self.text = text
        self.imageURL = imageURL
        self.createdAt = createdAt
        self.expiresAt = expiresAt
        self.pinned = pinned
    }

    func isExpired(now: Date = Date()) -> Bool {
        guard let expiresAt else { return false }
        return now >= expiresAt
    }
}

// MARK: - Errors

enum AppError: Error, LocalizedError, Equatable {
    case notConnected
    case peerUnavailable
    case untrustedPeer
    case listenerUnavailable
    case timeout
    case transferRejected(String?)
    case notificationUnavailable
    case identityUnreachable
    case identityDamaged

    var errorDescription: String? {
        switch self {
        case .notConnected: return "No phone is connected"
        case .peerUnavailable: return "No paired phone is nearby"
        case .untrustedPeer: return "The phone's certificate is not trusted"
        case .listenerUnavailable: return "The local listener is not ready"
        case .timeout: return "The phone did not respond in time"
        case .transferRejected(let reason): return "Transfer declined: \(reason ?? "declined")"
        case .notificationUnavailable: return "Notifications are unavailable in this build"
        case .identityUnreachable:
            return "AirBridge is offline: it can't reach its keychain item. "
                + "Quit, reopen it and choose Always Allow."
        case .identityDamaged:
            return "AirBridge is offline: its keychain item is damaged. Delete "
                + "dev.airbridge.identity in Keychain Access, reopen AirBridge and pair again."
        }
    }
}
