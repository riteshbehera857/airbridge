import AppKit
import SwiftUI

// The CommandLineTools SDK declares SwiftUI property wrappers as macros but does not
// ship the SwiftUIMacros plugin, so dynamic properties are expanded by hand here.

@main
struct AirBridgeApp: App {
    private var _appDelegate = NSApplicationDelegateAdaptor(AirBridgeAppDelegate.self)
    private var _controller: StateObject<AppController>

    init() {
        let controller = AppController()
        _controller = StateObject(wrappedValue: controller)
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
    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApplication.shared.setActivationPolicy(.accessory)
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        false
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
