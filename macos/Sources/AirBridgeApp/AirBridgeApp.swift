import AppKit
import SwiftUI
import AirBridgeCore

// The CommandLineTools SDK declares SwiftUI property wrappers as macros but does not
// ship the SwiftUIMacros plugin, so dynamic properties are expanded by hand here.

@main
struct AirBridgeApp: App {
    private var _appDelegate = NSApplicationDelegateAdaptor(AirBridgeAppDelegate.self)
    private var _controller: StateObject<AppController>

    init() {
        let controller = AppController()
        _controller = StateObject(wrappedValue: controller)
        AirBridgeAppDelegate.sharedController = controller
        Task { await controller.start() }
    }

    private var controller: AppController { _controller.wrappedValue }

    var body: some Scene {
        MenuBarExtra {
            MenuBarPopoverView()
                .environmentObject(controller)
        } label: {
            MenuBarStatusLabel(controller: controller)
        }
        .menuBarExtraStyle(.window)

        Settings {
            SettingsView()
                .environmentObject(controller)
        }
    }
}

final class AirBridgeAppDelegate: NSObject, NSApplicationDelegate {
    @MainActor static weak var sharedController: AppController?

    weak var controller: AppController?
    private var servicesProvider: AirBridgeServicesProvider?

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApplication.shared.setActivationPolicy(.accessory)
        let activeController = Self.sharedController
        controller = activeController
        if let activeController {
            let provider = AirBridgeServicesProvider(controller: activeController)
            servicesProvider = provider
            NSApplication.shared.servicesProvider = provider
            NSUpdateDynamicServices()
        }
    }

    func application(_ application: NSApplication, open urls: [URL]) {
        Task { @MainActor [weak self] in
            guard let target = self?.controller ?? Self.sharedController else { return }
            var fileAndWebURLs: [URL] = []
            for url in urls {
                if url.scheme?.lowercased() == "tel" {
                    target.dial(rawInput: url.absoluteString)
                } else {
                    fileAndWebURLs.append(url)
                }
            }
            if !fileAndWebURLs.isEmpty {
                target.handleIncomingFinderURLs(fileAndWebURLs)
            }
        }
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        false
    }
}

@MainActor
final class AirBridgeServicesProvider: NSObject {
    private weak var controller: AppController?

    init(controller: AppController) {
        self.controller = controller
        super.init()
    }

    @objc func sendFilesViaAirBridge(
        _ pboard: NSPasteboard,
        userData: String?,
        error: AutoreleasingUnsafeMutablePointer<NSString>
    ) {
        let urls = (pboard.readObjects(
            forClasses: [NSURL.self],
            options: [.urlReadingFileURLsOnly: true]
        ) as? [URL]) ?? []

        guard !urls.isEmpty else {
            error.pointee = "No files were provided to send via AirBridge." as NSString
            return
        }
        guard let controller else {
            error.pointee = "AirBridge is not ready yet." as NSString
            return
        }
        controller.handleIncomingFinderURLs(urls)
    }

    @objc func openLinkViaAirBridge(
        _ pboard: NSPasteboard,
        userData: String?,
        error: AutoreleasingUnsafeMutablePointer<NSString>
    ) {
        guard let urlString = Self.extractHttpUrl(from: pboard) else {
            error.pointee = "Select an http:// or https:// link to open on your phone." as NSString
            return
        }
        guard let controller else {
            error.pointee = "AirBridge is not ready yet." as NSString
            return
        }
        controller.openUrlOnPhone(urlString)
    }

    @objc func callNumberViaAirBridge(
        _ pboard: NSPasteboard,
        userData: String?,
        error: AutoreleasingUnsafeMutablePointer<NSString>
    ) {
        guard let text = pboard.string(forType: .string), !text.isEmpty else {
            error.pointee = "Select a phone number to call on your phone." as NSString
            return
        }
        guard let controller else {
            error.pointee = "AirBridge is not ready yet." as NSString
            return
        }
        controller.dial(rawInput: Self.firstPhoneNumber(in: text) ?? text)
    }

    static func firstPhoneNumber(in text: String) -> String? {
        guard let detector = try? NSDataDetector(types: NSTextCheckingResult.CheckingType.phoneNumber.rawValue) else { return nil }
        let range = NSRange(text.startIndex..., in: text)
        return detector.firstMatch(in: text, options: [], range: range)?.phoneNumber
    }

    private static func extractHttpUrl(from pboard: NSPasteboard) -> String? {
        if let objects = pboard.readObjects(forClasses: [NSURL.self], options: nil) as? [URL],
           let match = objects.first(where: { OpenUrlPayload.isValidHttpUrl($0.absoluteString) }) {
            return match.absoluteString
        }
        if let rawUrl = pboard.string(forType: .URL)?.trimmingCharacters(in: .whitespacesAndNewlines),
           OpenUrlPayload.isValidHttpUrl(rawUrl) {
            return rawUrl
        }
        if let rawText = pboard.string(forType: .string)?.trimmingCharacters(in: .whitespacesAndNewlines) {
            if OpenUrlPayload.isValidHttpUrl(rawText) {
                return rawText
            }
            if let detector = try? NSDataDetector(types: NSTextCheckingResult.CheckingType.link.rawValue) {
                let range = NSRange(rawText.startIndex..., in: rawText)
                for match in detector.matches(in: rawText, options: [], range: range) {
                    if let url = match.url, OpenUrlPayload.isValidHttpUrl(url.absoluteString) {
                        return url.absoluteString
                    }
                }
            }
        }
        return nil
    }
}

/// Menu bar content: connection glyph plus the phone's battery when connected.
private struct MenuBarStatusLabel: View {
    private var _controller: ObservedObject<AppController>

    init(controller: AppController) {
        _controller = ObservedObject(wrappedValue: controller)
    }

    private var controller: AppController { _controller.wrappedValue }

    var body: some View {
        HStack(spacing: 4) {
            Image(systemName: controller.status.menuBarSymbol)
            if controller.status.isConnected, let level = controller.deviceStatus.batteryLevel {
                if controller.deviceStatus.isCharging {
                    Image(systemName: "bolt.fill")
                }
                Text("\(level)%")
                    .monospacedDigit()
            }
        }
    }
}
