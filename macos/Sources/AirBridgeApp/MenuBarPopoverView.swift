import AppKit
import SwiftUI
import UniformTypeIdentifiers
import AirBridgeCore

struct MenuBarPopoverView: View {
    private var _controller = EnvironmentObject<AppController>()
    private var controller: AppController { _controller.wrappedValue }

    private var _openSettings = Environment(\.openSettings)
    private var openSettings: OpenSettingsAction { _openSettings.wrappedValue }

    private var _isDropTargeted = State(initialValue: false)
    private var isDropTargeted: Bool {
        get { _isDropTargeted.wrappedValue }
        nonmutating set { _isDropTargeted.wrappedValue = newValue }
    }

    var body: some View {
        VStack(spacing: 0) {
            header
            Divider().padding(.horizontal, 16)

            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    quickActionsRow
                    dropZone
                    transfersSection
                    notificationsSection
                    clipboardHistorySection
                    if let error = controller.lastError {
                        Text(error)
                            .font(.caption)
                            .foregroundStyle(.red)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
                .padding(16)
            }
            .frame(maxHeight: 470)

            Divider()
            footer
        }
        .frame(width: 380)
        .sheet(isPresented: isPairingSheetPresented) {
            PairingSheetView().environmentObject(controller)
        }
    }

    private var isPairingSheetPresented: Binding<Bool> {
        Binding(
            get: { controller.isPairingSheetPresented },
            set: { controller.isPairingSheetPresented = $0 }
        )
    }

    private var transportModeBinding: Binding<TransportMode> {
        Binding(
            get: { controller.transportMode },
            set: { controller.setTransportMode($0) }
        )
    }

    // MARK: Header

    private var header: some View {
        VStack(spacing: 10) {
            HStack(spacing: 12) {
                ZStack {
                    Circle()
                        .fill(statusColor.opacity(0.14))
                        .frame(width: 38, height: 38)
                    Image(
                        systemName: controller.status.isConnected
                            ? "iphone"
                            : "antenna.radiowaves.left.and.right"
                    )
                    .font(.system(size: 16, weight: .medium))
                    .foregroundStyle(statusColor)
                }

                VStack(alignment: .leading, spacing: 1) {
                    Text(controller.peerName ?? "No phone connected")
                        .font(.headline)
                        .lineLimit(1)
                    HStack(spacing: 6) {
                        Text(controller.status.title)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        if let transport = controller.activeTransport {
                            Label(transport.displayLabel, systemImage: transport.systemImage)
                                .font(.caption2.weight(.semibold))
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(Capsule().fill(Color.accentColor.opacity(0.12)))
                                .foregroundStyle(Color.accentColor)
                                .lineLimit(1)
                                .help("Active transport")
                            if controller.transportMode == .auto,
                               transport == .relay || transport == .bluetooth {
                                Button("Try LAN") {
                                    controller.checkLanNow()
                                }
                                .buttonStyle(.link)
                                .font(.caption2.weight(.medium))
                                .lineLimit(1)
                                .help("Retry direct Wi-Fi connection now")
                            }
                        }
                    }
                }

                Spacer(minLength: 6)

                if let level = controller.deviceStatus.batteryLevel {
                    batteryBadge(level)
                }
            }

            Picker("Transport", selection: transportModeBinding) {
                ForEach(TransportMode.allCases) { mode in
                    Text(mode.displayLabel).tag(mode)
                }
            }
            .pickerStyle(.segmented)
            .labelsHidden()
            .controlSize(.small)
        }
        .padding(16)
    }

    private func batteryBadge(_ level: Int) -> some View {
        HStack(spacing: 4) {
            if controller.deviceStatus.isCharging {
                Image(systemName: "bolt.fill")
                    .foregroundStyle(.green)
            }
            Image(systemName: batterySymbol(level))
            Text("\(level)%")
                .monospacedDigit()
        }
        .font(.caption.weight(.semibold))
        .padding(.horizontal, 8)
        .padding(.vertical, 4)
        .background(Capsule().fill(.quaternary))
        .help(controller.deviceStatus.isCharging ? "Charging" : "On battery")
    }

    private func batterySymbol(_ level: Int) -> String {
        switch level {
        case 88...: return "battery.100"
        case 63...: return "battery.75"
        case 38...: return "battery.50"
        case 13...: return "battery.25"
        default: return "battery.0"
        }
    }

    private var statusColor: Color {
        switch controller.status {
        case .connected: return .green
        case .searching: return .orange
        case .stopped: return .secondary
        }
    }

    // MARK: Quick actions

    private var quickActionsRow: some View {
        HStack(spacing: 8) {
            Button {
                controller.toggleRingPhone()
            } label: {
                Label(
                    controller.isRingingPeer ? "Stop Ringing" : "Ring Phone",
                    systemImage: controller.isRingingPeer
                        ? "bell.slash.fill"
                        : "bell.and.waves.left.and.right"
                )
                .font(.callout.weight(.medium))
                .frame(maxWidth: .infinity)
                .padding(.vertical, 8)
                .foregroundStyle(controller.isRingingPeer ? Color.orange : Color.primary)
                .background(
                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .fill(
                            controller.isRingingPeer
                                ? Color.orange.opacity(0.14)
                                : Color.primary.opacity(0.04)
                        )
                )
            }
            .buttonStyle(.plain)
            .disabled(!controller.status.isConnected)
            .help(
                controller.isRingingPeer
                    ? "Stop ringing your phone"
                    : "Ring your phone to locate it"
            )

            Button {
                controller.openClipboardUrlOnPhone()
            } label: {
                Label("Open Link", systemImage: "safari")
                    .font(.callout.weight(.medium))
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 8)
                    .background(
                        RoundedRectangle(cornerRadius: 10, style: .continuous)
                            .fill(Color.primary.opacity(0.04))
                    )
            }
            .buttonStyle(.plain)
            .disabled(!controller.status.isConnected)
            .help("Open the copied http:// or https:// link on your phone")
        }
        .opacity(controller.status.isConnected ? 1 : 0.55)
    }

    // MARK: Drop zone

    private var dropZone: some View {
        VStack(spacing: 7) {
            Image(systemName: isDropTargeted ? "arrow.down.circle.fill" : "arrow.down.doc")
                .font(.system(size: 24, weight: .medium))
                .foregroundStyle(isDropTargeted ? Color.accentColor : .secondary)
            Text(isDropTargeted ? "Drop to send" : "Drop files here to send")
                .font(.callout.weight(.medium))
            Button("Send File…") { controller.pickFilesToSend() }
                .controlSize(.small)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 16)
        .background(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .fill(isDropTargeted ? Color.accentColor.opacity(0.12) : Color.primary.opacity(0.03))
        )
        .overlay(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .strokeBorder(
                    isDropTargeted ? Color.accentColor : Color.secondary.opacity(0.35),
                    style: StrokeStyle(lineWidth: 1.5, dash: [6, 5])
                )
        )
        .onDrop(
            of: [UTType.fileURL],
            isTargeted: _isDropTargeted.projectedValue
        ) { providers in
            controller.handleDroppedFiles(providers)
        }
        .disabled(!controller.status.isConnected)
        .opacity(controller.status.isConnected ? 1 : 0.55)
        .help(
            controller.status.isConnected
                ? "Send files to your phone"
                : "Connect a phone to send files"
        )
    }

    // MARK: Transfers

    @ViewBuilder
    private var transfersSection: some View {
        if !controller.transfers.isEmpty {
            sectionHeader("Transfers", systemImage: "arrow.up.arrow.down")
            ForEach(Array(controller.transfers.prefix(4))) { item in
                TransferRow(item: item)
            }
        }
    }

    // MARK: Notifications

    @ViewBuilder
    private var notificationsSection: some View {
        let mirrored = controller.notifications.notifications
        if !mirrored.isEmpty {
            sectionHeader("Notifications", systemImage: "bell")
            ForEach(Array(mirrored.suffix(3).reversed())) { notification in
                NotificationRow(notification: notification)
            }
        }
    }

    // MARK: Clipboard history

    @ViewBuilder
    private var clipboardHistorySection: some View {
        let entries = Array(controller.clipboardHistory.filter { !$0.isExpired() }.prefix(5))
        if !entries.isEmpty {
            HStack {
                sectionHeader("Clipboard History", systemImage: "doc.on.clipboard")
                Spacer()
                Button("Clear") {
                    controller.clearClipboardHistory()
                }
                .buttonStyle(.link)
                .font(.caption2)
            }
            ForEach(entries) { entry in
                ClipboardHistoryRow(entry: entry)
            }
        }
    }

    private func sectionHeader(_ title: String, systemImage: String) -> some View {
        Label(title, systemImage: systemImage)
            .font(.caption.weight(.semibold))
            .foregroundStyle(.secondary)
            .textCase(.uppercase)
    }

    // MARK: Footer

    private var footer: some View {
        HStack(spacing: 0) {
            FooterButton(title: "Pair", systemImage: "qrcode") {
                controller.beginPairing()
            }
            FooterButton(title: "Clipboard", systemImage: "doc.on.clipboard") {
                controller.sendClipboard()
            }
            .disabled(!controller.status.isConnected)
            FooterButton(title: "Settings", systemImage: "gearshape") {
                NSApplication.shared.activate()
                openSettings()
            }
            FooterButton(title: "Quit", systemImage: "power") {
                controller.quit()
            }
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 6)
    }
}

// MARK: - Transfer row

private struct TransferRow: View {
    private var _controller = EnvironmentObject<AppController>()
    private var controller: AppController { _controller.wrappedValue }

    let item: TransferItem

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 8) {
                Image(
                    systemName: item.direction == .incoming ? "arrow.down.circle" : "arrow.up.circle"
                )
                .foregroundStyle(.secondary)
                Text(item.title)
                    .font(.callout.weight(.medium))
                    .lineLimit(1)
                Spacer(minLength: 4)
                Text(item.statusText)
                    .font(.caption)
                    .foregroundStyle(statusColor)
                    .lineLimit(1)
                if item.canCancel {
                    Button {
                        controller.cancelTransfer(item.id)
                    } label: {
                        Image(systemName: "xmark.circle")
                            .foregroundStyle(.secondary)
                    }
                    .buttonStyle(.plain)
                    .help("Cancel transfer")
                }
            }

            if let progress = item.progress, item.isActive {
                ProgressView(value: progress)
                    .progressViewStyle(.linear)
            } else if item.isActive {
                ProgressView()
                    .controlSize(.small)
            }

            if let telemetry = item.formattedTelemetry {
                Text(telemetry)
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .monospacedDigit()
                    .lineLimit(1)
            }

            if item.state == .offered || (item.state == .completed && item.localURL != nil) {
                HStack(spacing: 8) {
                    if item.state == .offered {
                        Button("Accept") { controller.acceptTransfer(item.id) }
                        Button("Decline") { controller.declineTransfer(item.id) }
                    }
                    if item.state == .completed, item.localURL != nil {
                        Button("Open") { controller.openTransfer(item) }
                        Button {
                            controller.revealTransferInFinder(item)
                        } label: {
                            Label("Reveal in Finder", systemImage: "folder")
                        }
                    }
                }
                .controlSize(.small)
            }
        }
        .padding(10)
        .background(Color.primary.opacity(0.04), in: RoundedRectangle(cornerRadius: 10))
    }

    private var statusColor: Color {
        switch item.state {
        case .failed: return .red
        case .completed: return .green
        case .cancelled: return .secondary
        default: return .secondary
        }
    }
}

// MARK: - Notification row

private struct NotificationRow: View {
    private var _controller = EnvironmentObject<AppController>()
    private var controller: AppController { _controller.wrappedValue }

    private var _replyText = State(initialValue: "")
    private var replyText: String {
        get { _replyText.wrappedValue }
        nonmutating set { _replyText.wrappedValue = newValue }
    }

    let notification: MirroredNotification

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .top, spacing: 8) {
                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 6) {
                        Text(notification.app)
                            .font(.caption2.weight(.semibold))
                            .foregroundStyle(.secondary)
                        Text(timeLabel)
                            .font(.caption2)
                            .foregroundStyle(.tertiary)
                    }
                    if !notification.title.isEmpty {
                        Text(notification.title)
                            .font(.callout.weight(.semibold))
                            .lineLimit(1)
                    }
                    if !notification.text.isEmpty {
                        Text(notification.text)
                            .font(.callout)
                            .foregroundStyle(.secondary)
                            .lineLimit(2)
                    }
                }
                Spacer(minLength: 4)
                Button {
                    controller.dismissNotification(notification)
                } label: {
                    Image(systemName: "xmark.circle.fill")
                        .foregroundStyle(.tertiary)
                }
                .buttonStyle(.plain)
                .help("Dismiss on the phone too")
            }

            if notification.replyable {
                HStack(spacing: 6) {
                    TextField("Reply…", text: _replyText.projectedValue)
                        .textFieldStyle(.roundedBorder)
                        .controlSize(.small)
                        .onSubmit(sendReply)
                    Button("Send", action: sendReply)
                        .controlSize(.small)
                        .disabled(
                            replyText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                        )
                }
            }
        }
        .padding(10)
        .background(Color.primary.opacity(0.04), in: RoundedRectangle(cornerRadius: 10))
    }

    private func sendReply() {
        controller.reply(to: notification, text: replyText)
        replyText = ""
    }

    private var timeLabel: String {
        Date(timeIntervalSince1970: TimeInterval(notification.postedAt) / 1000)
            .formatted(date: .omitted, time: .shortened)
    }
}

// MARK: - Clipboard history row

private struct ClipboardHistoryRow: View {
    private var _controller = EnvironmentObject<AppController>()
    private var controller: AppController { _controller.wrappedValue }

    let entry: ClipboardHistoryEntry

    var body: some View {
        HStack(spacing: 8) {
            contentPreview
            Spacer(minLength: 4)
            HStack(spacing: 6) {
                Button {
                    controller.copyHistoryEntry(entry)
                } label: {
                    Image(systemName: "doc.on.doc")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                .buttonStyle(.plain)
                .help("Copy to clipboard")

                Button {
                    controller.togglePinHistoryEntry(entry)
                } label: {
                    Image(systemName: entry.pinned ? "pin.fill" : "pin")
                        .font(.caption)
                        .foregroundStyle(entry.pinned ? Color.accentColor : .secondary)
                }
                .buttonStyle(.plain)
                .help(entry.pinned ? "Unpin" : "Pin")

                if controller.status.isConnected {
                    Button {
                        controller.sendHistoryEntry(entry)
                    } label: {
                        Image(systemName: "paperplane")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    .buttonStyle(.plain)
                    .help("Send to phone")
                }
            }
        }
        .padding(10)
        .background(Color.primary.opacity(0.04), in: RoundedRectangle(cornerRadius: 10))
    }

    @ViewBuilder
    private var contentPreview: some View {
        HStack(spacing: 8) {
            switch entry.kind {
            case .image:
                imageThumbnail
                VStack(alignment: .leading, spacing: 2) {
                    Text("Image")
                        .font(.callout.weight(.medium))
                    directionLabel
                }
            case .otp:
                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 6) {
                        Text(entry.text ?? "")
                            .font(.callout.weight(.semibold).monospaced())
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(
                                Capsule().fill(Color.accentColor.opacity(0.14))
                            )
                            .foregroundStyle(Color.accentColor)
                            .lineLimit(1)
                        if let expiresAt = entry.expiresAt {
                            TimelineView(.periodic(from: .now, by: 1)) { context in
                                Text(remainingLabel(until: expiresAt, now: context.date))
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                                    .monospacedDigit()
                            }
                        }
                    }
                    directionLabel
                }
            case .text:
                VStack(alignment: .leading, spacing: 2) {
                    Text(entry.text ?? "")
                        .font(.callout)
                        .lineLimit(2)
                    directionLabel
                }
            }
        }
    }

    @ViewBuilder
    private var imageThumbnail: some View {
        if let url = entry.imageURL, let nsImage = NSImage(contentsOf: url) {
            Image(nsImage: nsImage)
                .resizable()
                .aspectRatio(contentMode: .fill)
                .frame(width: 36, height: 36)
                .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
        } else {
            RoundedRectangle(cornerRadius: 6, style: .continuous)
                .fill(Color.primary.opacity(0.08))
                .frame(width: 36, height: 36)
                .overlay(
                    Image(systemName: "photo")
                        .font(.callout)
                        .foregroundStyle(.secondary)
                )
        }
    }

    private var directionLabel: some View {
        HStack(spacing: 4) {
            Image(systemName: entry.direction == .incoming ? "arrow.down.left" : "arrow.up.right")
            Text(entry.direction == .incoming ? "From phone" : "Sent")
            if entry.pinned {
                Text("· Pinned")
            }
        }
        .font(.caption2)
        .foregroundStyle(.tertiary)
    }

    private func remainingLabel(until expiresAt: Date, now: Date) -> String {
        let remaining = max(0, Int(expiresAt.timeIntervalSince(now).rounded(.up)))
        if remaining >= 60 {
            let minutes = remaining / 60
            let seconds = remaining % 60
            return String(format: "%d:%02d", minutes, seconds)
        }
        return "\(remaining)s"
    }
}

// MARK: - Footer button

private struct FooterButton: View {
    let title: String
    let systemImage: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            VStack(spacing: 3) {
                Image(systemName: systemImage)
                    .font(.system(size: 14, weight: .medium))
                Text(title)
                    .font(.caption2)
            }
            .frame(maxWidth: .infinity)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .foregroundStyle(.secondary)
        .padding(.vertical, 4)
    }
}
