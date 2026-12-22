import AppKit
import SwiftUI
import AirBridgeCore

enum CallHUDMode: Equatable {
    case ringing(silenced: Bool, answering: Bool)
    case active(since: Date)
    case calling(number: String)
    case failed(message: String)

    var showsCloseButton: Bool {
        switch self {
        case .active, .calling, .failed:
            return true
        case .ringing:
            return false
        }
    }

    var isFailed: Bool {
        if case .failed = self { return true }
        return false
    }
}

/// Floating, non-activating call banner shown while the phone is ringing or on a call.
@MainActor
final class IncomingCallHUD {
    private var panel: NSPanel?
    private var hostingView: NSHostingView<IncomingCallHUDView>?

    func show(
        callerName: String,
        number: String?,
        mode: CallHUDMode,
        onAction: @escaping @MainActor (CallAction) -> Void,
        onDismiss: @escaping @MainActor () -> Void
    ) {
        let view = IncomingCallHUDView(
            callerName: callerName,
            number: number,
            mode: mode,
            onAction: onAction,
            onDismiss: onDismiss
        )

        if let panel, let hostingView {
            hostingView.rootView = view
            panel.orderFrontRegardless()
            return
        }

        let hosting = NSHostingView(rootView: view)
        hosting.frame = NSRect(x: 0, y: 0, width: 420, height: 128)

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
    let mode: CallHUDMode
    let onAction: @MainActor (CallAction) -> Void
    let onDismiss: @MainActor () -> Void

    private var iconSymbol: String {
        switch mode {
        case .ringing:
            return "phone.fill"
        case .active:
            return "phone.connection.fill"
        case .calling:
            return "phone.arrow.up.right.fill"
        case .failed:
            return "exclamationmark.triangle.fill"
        }
    }

    private var iconBackground: Color {
        switch mode {
        case .failed:
            return .orange
        case .ringing, .active, .calling:
            return .green
        }
    }

    private static func elapsedText(from since: Date, to date: Date) -> String {
        let seconds = max(0, Int(date.timeIntervalSince(since)))
        let hours = seconds / 3600
        let minutes = (seconds % 3600) / 60
        let remainingSeconds = seconds % 60
        if hours > 0 {
            return String(format: "%d:%02d:%02d", hours, minutes, remainingSeconds)
        }
        return String(format: "%d:%02d", minutes, remainingSeconds)
    }

    var body: some View {
        HStack(spacing: 14) {
            ZStack {
                Circle()
                    .fill(iconBackground.gradient)
                    .frame(width: 44, height: 44)
                Image(systemName: iconSymbol)
                    .font(.system(size: 19, weight: .semibold))
                    .foregroundStyle(.white)
            }

            VStack(alignment: .leading, spacing: 2) {
                switch mode {
                case .ringing:
                    Text("Incoming call")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                case .active(let since):
                    TimelineView(.periodic(from: since, by: 1)) { context in
                        Text("On call \(Self.elapsedText(from: since, to: context.date))")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                case .calling:
                    Text("Calling from your phone")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                case .failed:
                    Text("Couldn't start the call")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                if case .failed = mode {
                    Text(callerName)
                        .font(.subheadline)
                        .foregroundStyle(.primary)
                        .lineLimit(2)
                } else {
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
            }

            Spacer(minLength: 8)

            HStack(spacing: 8) {
                switch mode {
                case .ringing(let silenced, let answering):
                    CallHUDButton(
                        title: answering ? "Answering" : "Answer",
                        symbol: "phone.fill",
                        tint: .green,
                        disabled: answering
                    ) {
                        onAction(.answer)
                    }
                    CallHUDButton(
                        title: silenced ? "Silenced" : "Silence",
                        symbol: "bell.slash.fill",
                        tint: .secondary,
                        disabled: silenced
                    ) {
                        onAction(.silence)
                    }
                    CallHUDButton(
                        title: "Reject",
                        symbol: "phone.down.fill",
                        tint: .red,
                        disabled: false
                    ) {
                        onAction(.reject)
                    }
                case .active:
                    CallHUDButton(
                        title: "Hang up",
                        symbol: "phone.down.fill",
                        tint: .red,
                        disabled: false
                    ) {
                        onAction(.hangUp)
                    }
                case .calling, .failed:
                    EmptyView()
                }
            }
        }
        .padding(16)
        .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .strokeBorder(Color.primary.opacity(0.08))
        )
        .overlay(alignment: .topTrailing) {
            if mode.showsCloseButton {
                Button {
                    onDismiss()
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundStyle(.secondary)
                        .frame(width: 22, height: 22)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .help("Hide")
                .accessibilityLabel("Hide call banner")
                .padding(6)
            }
        }
        .padding(8)
    }
}

private struct CallHUDButton: View {
    let title: String
    let symbol: String
    let tint: Color
    let disabled: Bool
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
        .disabled(disabled)
        .opacity(disabled ? 0.45 : 1)
    }
}
