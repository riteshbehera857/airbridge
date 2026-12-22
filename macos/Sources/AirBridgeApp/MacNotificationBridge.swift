import Foundation
import UserNotifications
import AirBridgeCore

/// Mirrors Android notifications into Notification Center and forwards quick replies
/// and dismissals back to the phone.
///
/// `UNUserNotificationCenter` requires a real app bundle. When the executable runs
/// unpackaged (`swift run`, or a bare binary), every entry point degrades to a no-op
/// instead of trapping in `UNUserNotificationCenter.current()`.
@MainActor
final class MacNotificationBridge: NSObject, UNUserNotificationCenterDelegate {
    private enum Category {
        static let plain = "AIRBRIDGE_NOTIFICATION"
        static let replyable = "AIRBRIDGE_NOTIFICATION_REPLYABLE"
        static let fileReceived = "AIRBRIDGE_FILE_RECEIVED"
        static let missedCall = "AIRBRIDGE_MISSED_CALL"
        static let replyAction = "AIRBRIDGE_REPLY"
        static let dismissAction = "AIRBRIDGE_DISMISS"
        static let openAction = "AIRBRIDGE_FILE_OPEN"
        static let revealAction = "AIRBRIDGE_FILE_REVEAL"
        static let callBackAction = "AIRBRIDGE_CALL_BACK"
        static let keyField = "airbridge.notification.key"
        static let filePathField = "airbridge.file.path"
        static let callBackNumberField = "airbridge.callBack.number"
    }

    /// Called with `(notification key, reply text)` after an inline reply.
    var onReply: (@MainActor (String, String) -> Void)?
    /// Called with the notification key when the user dismisses a banner.
    var onDismiss: (@MainActor (String) -> Void)?
    /// Called with the received file URL when the user chooses Open (or clicks the banner).
    var onOpenFile: (@MainActor (URL) -> Void)?
    /// Called with the received file URL when the user chooses Reveal in Finder.
    var onRevealFile: (@MainActor (URL) -> Void)?
    /// Called with the normalized phone number when the user taps Call back.
    var onCallBack: (@MainActor (String) -> Void)?

    private(set) var isAvailable: Bool
    private var started = false

    override init() {
        isAvailable = Self.isRunningInAppBundle
        super.init()
    }

    /// True only when the process is a `.app` with a bundle identifier, which is
    /// what `UNUserNotificationCenter` needs to exist at all.
    static var isRunningInAppBundle: Bool {
        guard Bundle.main.bundleIdentifier != nil else { return false }
        return Bundle.main.bundleURL.pathExtension == "app"
    }

    func start() {
        guard isAvailable, !started else { return }
        started = true

        let center = UNUserNotificationCenter.current()
        center.delegate = self

        let dismiss = UNNotificationAction(
            identifier: Category.dismissAction,
            title: "Dismiss",
            options: []
        )
        let reply = UNTextInputNotificationAction(
            identifier: Category.replyAction,
            title: "Reply",
            options: [],
            textInputButtonTitle: "Send",
            textInputPlaceholder: "Reply…"
        )
        let open = UNNotificationAction(
            identifier: Category.openAction,
            title: "Open",
            options: [.foreground]
        )
        let reveal = UNNotificationAction(
            identifier: Category.revealAction,
            title: "Reveal in Finder",
            options: [.foreground]
        )
        let callBack = UNNotificationAction(
            identifier: Category.callBackAction,
            title: "Call back",
            options: []
        )
        center.setNotificationCategories([
            UNNotificationCategory(
                identifier: Category.replyable,
                actions: [reply, dismiss],
                intentIdentifiers: [],
                options: []
            ),
            UNNotificationCategory(
                identifier: Category.plain,
                actions: [dismiss],
                intentIdentifiers: [],
                options: []
            ),
            UNNotificationCategory(
                identifier: Category.fileReceived,
                actions: [open, reveal],
                intentIdentifiers: [],
                options: []
            ),
            UNNotificationCategory(
                identifier: Category.missedCall,
                actions: [callBack],
                intentIdentifiers: [],
                options: []
            )
        ])

        Task {
            _ = try? await center.requestAuthorization(options: [.alert, .sound, .badge])
        }
    }

    /// Posts (or updates, by identifier) the mirrored notification.
    func post(_ payload: NotificationPostPayload) {
        guard isAvailable, started else { return }

        let content = UNMutableNotificationContent()
        if payload.title.isEmpty {
            content.title = payload.app
        } else {
            content.title = payload.title
            content.subtitle = payload.app
        }
        content.body = payload.text
        content.sound = .default
        content.threadIdentifier = payload.app
        content.userInfo = [Category.keyField: payload.key]
        content.categoryIdentifier = payload.replyable ? Category.replyable : Category.plain

        let request = UNNotificationRequest(
            identifier: payload.key,
            content: content,
            trigger: nil
        )
        UNUserNotificationCenter.current().add(request) { _ in }
    }

    func postFileReceived(transferId: UUID, title: String, fileURL: URL) {
        guard isAvailable, started else { return }

        let content = UNMutableNotificationContent()
        content.title = title
        content.body = "Received \(fileURL.lastPathComponent)"
        content.sound = .default
        content.userInfo = [Category.filePathField: fileURL.path]
        content.categoryIdentifier = Category.fileReceived

        let request = UNNotificationRequest(
            identifier: "file-\(transferId.uuidString.lowercased())",
            content: content,
            trigger: nil
        )
        UNUserNotificationCenter.current().add(request) { _ in }
    }

    func postMissedCall(_ payload: MissedCallPayload, from peerId: UUID, callBackNumber: String?) {
        guard isAvailable, started else { return }

        let content = UNMutableNotificationContent()
        content.title = payload.contact ?? payload.number ?? "Unknown caller"
        let time = DateFormatter.localizedString(
            from: Date(timeIntervalSince1970: Double(payload.at) / 1000),
            dateStyle: .none,
            timeStyle: .short
        )
        content.body = "Missed call · " + time
        content.sound = .default
        if let callBackNumber {
            content.categoryIdentifier = Category.missedCall
            content.userInfo = [Category.callBackNumberField: callBackNumber]
        }

        let request = UNNotificationRequest(
            identifier: "missed-call-\(peerId.uuidString.lowercased())-\(payload.id)",
            content: content,
            trigger: nil
        )
        UNUserNotificationCenter.current().add(request) { _ in }
    }

    func removeDelivered(key: String) {
        guard isAvailable, started else { return }
        let center = UNUserNotificationCenter.current()
        center.removeDeliveredNotifications(withIdentifiers: [key])
        center.removePendingNotificationRequests(withIdentifiers: [key])
    }

    // MARK: UNUserNotificationCenterDelegate

    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        completionHandler([.banner, .sound])
    }

    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        let userInfo = response.notification.request.content.userInfo
        let key = userInfo[Category.keyField] as? String
        let filePath = userInfo[Category.filePathField] as? String
        let callBackNumber = userInfo[Category.callBackNumberField] as? String
        let action = response.actionIdentifier
        let replyText = (response as? UNTextInputNotificationResponse)?.userText

        if let key {
            if action == Category.replyAction, let replyText, !replyText.isEmpty {
                Task { @MainActor in self.onReply?(key, replyText) }
            } else if action == Category.dismissAction || action == UNNotificationDismissActionIdentifier {
                Task { @MainActor in self.onDismiss?(key) }
            }
        } else if let filePath {
            let url = URL(fileURLWithPath: filePath)
            if action == Category.openAction || action == UNNotificationDefaultActionIdentifier {
                Task { @MainActor in self.onOpenFile?(url) }
            } else if action == Category.revealAction {
                Task { @MainActor in self.onRevealFile?(url) }
            }
        } else if action == Category.callBackAction, let callBackNumber {
            Task { @MainActor in self.onCallBack?(callBackNumber) }
        }
        completionHandler()
    }
}
