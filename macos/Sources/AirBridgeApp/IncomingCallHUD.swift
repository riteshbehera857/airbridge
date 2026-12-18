import AppKit
import SwiftUI
import AirBridgeCore

/// Floating, non-activating call banner shown while the phone is ringing.
@MainActor
final class IncomingCallHUD {
    private var panel: NSPanel?
    private var hostingView: NSHostingView<IncomingCallHUDView>?

    func show(
        callerName: String,
        number: String?,
        onAction: @escaping @MainActor (CallAction) -> Void
    ) {
        let view = IncomingCallHUDView(
            callerName: callerName,
            number: number,
            onAction: onAction
        )

        if let panel, let hostingView {
            hostingView.rootView = view
            panel.orderFrontRegardless()
            return
        }

        let hosting = NSHostingView(rootView: view)
        hosting.frame = NSRect(x: 0, y: 0, width: 372, height: 128)

        let panel = CallHUDPanel(
            contentRect: hosting.frame,
            styleMask: [.borderless, .nonactivatingPanel],
            backing: .buffered,
            defer: false
        )
        panel.contentView = hosting
        panel.isOpaque = false
        panel.backgroundColor = .clear
        panel.hasShadow = true
        panel.level = .statusBar
        panel.isFloatingPanel = true
        panel.hidesOnDeactivate = false
        panel.isReleasedWhenClosed = false
        panel.isMovableByWindowBackground = false
        panel.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .stationary]

        self.hostingView = hosting
        self.panel = panel

        position(panel)
        panel.orderFrontRegardless()
    }

    func hide() {
        panel?.orderOut(nil)
    }

    private func position(_ panel: NSPanel) {
        guard let screen = NSScreen.main else { return }
        let visible = screen.visibleFrame
        let size = panel.frame.size
        panel.setFrameOrigin(
            NSPoint(
                x: visible.maxX - size.width - 24,
                y: visible.maxY - size.height - 24
            )
        )
    }
}

/// Borderless panel that can take button clicks without activating the app.
final class CallHUDPanel: NSPanel {
    override var canBecomeKey: Bool { true }
    override var canBecomeMain: Bool { false }
}

// MARK: - View

struct IncomingCallHUDView: View {
    let callerName: String
    let number: String?
    let onAction: @MainActor (CallAction) -> Void

    var body: some View {
        HStack(spacing: 14) {
            ZStack {
                Circle()
                    .fill(Color.green.gradient)
                    .frame(width: 44, height: 44)
                Image(systemName: "phone.fill")
                    .font(.system(size: 19, weight: .semibold))
                    .foregroundStyle(.white)
            }

            VStack(alignment: .leading, spacing: 2) {
                Text("Incoming call")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Text(callerName)
                    .font(.headline)
                    .lineLimit(1)
                if let number, number != callerName {
                    Text(number)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
            }

            Spacer(minLength: 8)

            HStack(spacing: 8) {
                CallHUDButton(
                    title: "Silence",
                    symbol: "bell.slash.fill",
                    tint: .secondary
                ) {
                    onAction(.silence)
                }
                CallHUDButton(
                    title: "Reject",
                    symbol: "phone.down.fill",
                    tint: .red
                ) {
                    onAction(.reject)
                }
            }
        }
        .padding(16)
        .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .strokeBorder(Color.primary.opacity(0.08))
        )
        .padding(8)
    }
}

private struct CallHUDButton: View {
    let title: String
    let symbol: String
    let tint: Color
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            VStack(spacing: 4) {
                Image(systemName: symbol)
                    .font(.system(size: 15, weight: .semibold))
                Text(title)
                    .font(.caption2)
            }
            .frame(width: 58, height: 46)
            .foregroundStyle(tint)
            .background(tint.opacity(0.12), in: RoundedRectangle(cornerRadius: 11, style: .continuous))
        }
        .buttonStyle(.plain)
    }
}
