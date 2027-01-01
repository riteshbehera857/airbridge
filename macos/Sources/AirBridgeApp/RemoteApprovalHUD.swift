import AppKit
import SwiftUI

/// Floating, non-activating prompt shown while a Mac Remote action awaits approval.
@MainActor
final class RemoteApprovalHUD {
    private var panel: NSPanel?
    private var hostingView: NSHostingView<RemoteApprovalHUDView>?

    func show(
        phoneName: String,
        title: String,
        detail: String,
        onAllow: @escaping @MainActor () -> Void,
        onDeny: @escaping @MainActor () -> Void
    ) {
        let view = RemoteApprovalHUDView(
            phoneName: phoneName,
            title: title,
            detail: detail,
            onAllow: onAllow,
            onDeny: onDeny
        )

        if let panel, let hostingView {
            hostingView.rootView = view
            panel.orderFrontRegardless()
            return
        }

        let hosting = NSHostingView(rootView: view)
        hosting.frame = NSRect(x: 0, y: 0, width: 392, height: 132)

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

// MARK: - View

struct RemoteApprovalHUDView: View {
    let phoneName: String
    let title: String
    let detail: String
    let onAllow: @MainActor () -> Void
    let onDeny: @MainActor () -> Void

    var body: some View {
        HStack(spacing: 14) {
            ZStack {
                Circle()
                    .fill(MacTheme.brandTealContainer)
                    .frame(width: 44, height: 44)
                Image(systemName: "bolt.shield")
                    .font(.system(size: 19, weight: .semibold))
                    .foregroundStyle(MacTheme.brandTeal)
            }

            VStack(alignment: .leading, spacing: 2) {
                Text("\(phoneName) wants to run")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
                Text(title)
                    .font(.headline)
                    .lineLimit(1)
                    .truncationMode(.middle)
                Text(detail)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .lineLimit(2)
                    .truncationMode(.tail)
            }

            Spacer(minLength: 8)

            HStack(spacing: 8) {
                RemoteApprovalHUDButton(
                    title: "Deny",
                    symbol: "xmark",
                    tint: .secondary
                ) {
                    onDeny()
                }
                RemoteApprovalHUDButton(
                    title: "Allow",
                    symbol: "checkmark",
                    tint: MacTheme.brandTeal
                ) {
                    onAllow()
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

private struct RemoteApprovalHUDButton: View {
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
