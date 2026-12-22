import AppKit
import SwiftUI
import UniformTypeIdentifiers
import AirBridgeCore

private enum PopoverTab: String, CaseIterable, Identifiable {
    case transfers
    case notifications
    case clipboard

    var id: String { rawValue }

    var title: String {
        switch self {
        case .transfers: return "Transfers"
        case .notifications: return "Notifications"
        case .clipboard: return "Clipboard"
        }
    }

    var systemImage: String {
        switch self {
        case .transfers: return "arrow.up.arrow.down"
        case .notifications: return "bell"
        case .clipboard: return "doc.on.clipboard"
        }
    }
}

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

    private var _selectedTab = State(initialValue: PopoverTab.transfers)
    private var selectedTab: PopoverTab {
        get { _selectedTab.wrappedValue }
        nonmutating set { _selectedTab.wrappedValue = newValue }
    }

    var body: some View {
        VStack(spacing: 0) {
            VStack(spacing: 12) {
                heroHeaderCard
                quickActionsRow
                if controller.status.isConnected {
                    dialRow
                }
                dropZone
                if let error = controller.lastError {
                    errorBanner(error)
                }
                tabBar
            }
            .padding(.horizontal, 14)
            .padding(.top, 14)
            .padding(.bottom, 10)

            Divider().padding(.horizontal, 14)

            ScrollView {
                VStack(alignment: .leading, spacing: 8) {
                    tabContent
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
            }
            .frame(minHeight: 160, maxHeight: 280)

            Divider()
            footer
        }
        .frame(width: 400)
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

    private var activeClipboardEntries: [ClipboardHistoryEntry] {
        Array(controller.clipboardHistory.filter { !$0.isExpired() }.prefix(15))
    }

    private var mirroredNotificationsNewestFirst: [MirroredNotification] {
        Array(controller.notifications.notifications.reversed())
    }

    private func count(for tab: PopoverTab) -> Int {
        switch tab {
        case .transfers: return controller.transfers.count
        case .notifications: return controller.notifications.notifications.count
        case .clipboard: return activeClipboardEntries.count
        }
    }

    // MARK: Hero Header Card

    private var heroHeaderCard: some View {
        VStack(spacing: 11) {
            HStack(spacing: 11) {
                ZStack {
                    Circle()
                        .fill(statusBadgeBackground)
                        .frame(width: 40, height: 40)
                    Image(
                        systemName: controller.status.isConnected
                            ? "iphone"
                            : "antenna.radiowaves.left.and.right"
                    )
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundStyle(statusColor)
                }

                VStack(alignment: .leading, spacing: 3) {
                    Text(controller.peerName ?? "No phone connected")
                        .font(.system(size: 14, weight: .semibold))
                        .lineLimit(1)

                    HStack(spacing: 6) {
                        Circle()
                            .fill(statusColor)
                            .frame(width: 6, height: 6)
                        Text(controller.status.title)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)

                        if let transport = controller.activeTransport {
                            transportPill(transport)
                            if controller.transportMode == .auto,
                               transport == .relay || transport == .bluetooth {
                                Button {
                                    controller.checkLanNow()
                                } label: {
                                    Text("Try LAN")
                                        .font(.caption2.weight(.semibold))
                                        .padding(.horizontal, 6)
                                        .padding(.vertical, 2)
                                        .background(
                                            Capsule().fill(MacTheme.subtleFill)
                                        )
                                        .foregroundStyle(MacTheme.brandTeal)
                                }
                                .buttonStyle(.plain)
                                .lineLimit(1)
                                .help("Retry direct Wi-Fi connection now")
                            }
                        }
                    }
                }

                Spacer(minLength: 4)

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
        .padding(12)
        .background(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .fill(controller.status.isConnected ? MacTheme.brandTeal.opacity(0.09) : MacTheme.subtleFill)
        )
        .overlay(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .strokeBorder(
                    controller.status.isConnected ? MacTheme.brandTeal.opacity(0.22) : MacTheme.cardBorder,
                    lineWidth: 1
                )
        )
    }

    private func transportPill(_ transport: ActiveTransport) -> some View {
        let palette = MacTheme.transportColors(for: transport)
        return Label(transport.displayLabel, systemImage: transport.systemImage)
            .font(.caption2.weight(.semibold))
            .padding(.horizontal, 6)
            .padding(.vertical, 2)
            .background(Capsule().fill(palette.container))
            .foregroundStyle(palette.content)
            .lineLimit(1)
            .help("Active transport")
    }

    private func batteryBadge(_ level: Int) -> some View {
        HStack(spacing: 3) {
            if controller.deviceStatus.isCharging {
                Image(systemName: "bolt.fill")
                    .font(.caption2)
                    .foregroundStyle(MacTheme.brandTeal)
            }
            Image(systemName: batterySymbol(level))
                .font(.caption)
            Text("\(level)%")
                .font(.caption.weight(.semibold))
                .monospacedDigit()
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 4)
        .background(Capsule().fill(MacTheme.cardBackground))
        .overlay(Capsule().strokeBorder(MacTheme.cardBorder, lineWidth: 1))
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
        case .connected: return MacTheme.brandTeal
        case .searching: return .orange
        case .stopped: return .secondary
        }
    }

    private var statusBadgeBackground: Color {
        switch controller.status {
        case .connected: return MacTheme.brandTeal.opacity(0.18)
        case .searching: return Color.orange.opacity(0.15)
        case .stopped: return Color.secondary.opacity(0.14)
        }
    }

    // MARK: 4-Button Quick Actions Bar

    private var quickActionsRow: some View {
        let connected = controller.status.isConnected
        return HStack(spacing: 8) {
            QuickActionTile(
                title: "Send File",
                systemImage: "arrow.up.doc",
                isActive: false
            ) {
                controller.pickFilesToSend()
            }
            .disabled(!connected)
            .help("Choose files to send to your phone")

            QuickActionTile(
                title: "Clipboard",
                systemImage: "doc.on.clipboard",
                isActive: false
            ) {
                controller.sendClipboard()
            }
            .disabled(!connected)
            .help("Send your Mac clipboard to your phone")

            QuickActionTile(
                title: "Open Link",
                systemImage: "safari",
                isActive: false
            ) {
                controller.openClipboardUrlOnPhone()
            }
            .disabled(!connected)
            .help("Open the copied http:// or https:// link on your phone")

            QuickActionTile(
                title: controller.isRingingPeer ? "Stop" : "Ring Phone",
                systemImage: controller.isRingingPeer
                    ? "bell.slash.fill"
                    : "bell.and.waves.left.and.right",
                isActive: controller.isRingingPeer,
                activeTint: .orange
            ) {
                controller.toggleRingPhone()
            }
            .disabled(!connected)
            .help(
                controller.isRingingPeer
                    ? "Stop ringing your phone"
                    : "Ring your phone to locate it"
            )
        }
        .opacity(connected ? 1 : 0.5)
    }

    private var dialRow: some View {
        HStack(spacing: 8) {
            TextField(
                "Phone number",
                text: Binding(
                    get: { controller.dialInput },
                    set: { controller.dialInput = $0 }
                )
            )
            .textFieldStyle(.roundedBorder)
            .onSubmit {
                controller.dial(rawInput: controller.dialInput)
            }

            Button {
                controller.dial(rawInput: controller.dialInput)
            } label: {
                Label("Call", systemImage: "phone.fill")
            }
            .disabled(
                controller.dialInput
                    .trimmingCharacters(in: .whitespacesAndNewlines)
                    .isEmpty
            )
            .help("Call this number from your phone")
        }
    }

    // MARK: Compact AirDrop Drop Zone

    private var dropZone: some View {
        let connected = controller.status.isConnected
        return HStack(spacing: 10) {
            ZStack {
                RoundedRectangle(cornerRadius: 8, style: .continuous)
                    .fill(isDropTargeted ? MacTheme.brandTeal.opacity(0.2) : MacTheme.subtleFill)
                    .frame(width: 30, height: 30)
                Image(systemName: isDropTargeted ? "arrow.down.circle.fill" : "arrow.down.doc")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(isDropTargeted ? MacTheme.brandTeal : .secondary)
            }

            VStack(alignment: .leading, spacing: 1) {
                Text(isDropTargeted ? "Release to send files" : "Drop files here to send")
                    .font(.callout.weight(.medium))
                    .foregroundStyle(isDropTargeted ? MacTheme.brandTeal : .primary)
                Text("Supports multiple files over direct LAN or relay")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }

            Spacer(minLength: 4)

            Button("Browse…") { controller.pickFilesToSend() }
                .controlSize(.small)
                .disabled(!connected)
        }
        .padding(.horizontal, 11)
        .padding(.vertical, 9)
        .background(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .fill(isDropTargeted ? MacTheme.brandTeal.opacity(0.11) : MacTheme.cardBackground)
        )
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .strokeBorder(
                    isDropTargeted ? MacTheme.brandTeal : Color.secondary.opacity(0.32),
                    style: StrokeStyle(lineWidth: isDropTargeted ? 1.8 : 1.2, dash: [5, 4])
                )
        )
        .animation(.easeOut(duration: 0.14), value: isDropTargeted)
        .onDrop(
            of: [UTType.fileURL],
            isTargeted: _isDropTargeted.projectedValue
        ) { providers in
            controller.handleDroppedFiles(providers)
        }
        .disabled(!connected)
        .opacity(connected ? 1 : 0.55)
        .help(connected ? "Drop one or more files to send to your phone" : "Connect a phone to send files")
    }

    // MARK: Error Banner

    private func errorBanner(_ error: String) -> some View {
        HStack(spacing: 8) {
            Image(systemName: "exclamationmark.triangle.fill")
                .font(.caption)
                .foregroundStyle(.red)
            Text(error)
                .font(.caption)
                .foregroundStyle(.primary)
                .lineLimit(2)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 4)
            Button {
                controller.dismissLastError()
            } label: {
                Image(systemName: "xmark")
                    .font(.caption2.weight(.semibold))
                    .foregroundStyle(.secondary)
                    .frame(width: 18, height: 18)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .help("Dismiss error")
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 7)
        .background(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .fill(Color.red.opacity(0.10))
        )
        .overlay(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .strokeBorder(Color.red.opacity(0.24), lineWidth: 1)
        )
    }

    // MARK: Tab Bar

    private var tabBar: some View {
        HStack(spacing: 4) {
            ForEach(PopoverTab.allCases) { tab in
                let isSelected = selectedTab == tab
                let badgeCount = count(for: tab)
                Button {
                    selectedTab = tab
                } label: {
                    HStack(spacing: 5) {
                        Text(tab.title)
                            .font(.caption.weight(isSelected ? .semibold : .medium))
                            .lineLimit(1)
                        if badgeCount > 0 {
                            Text("\(badgeCount)")
                                .font(.caption2.weight(.semibold))
                                .monospacedDigit()
                                .padding(.horizontal, 5)
                                .padding(.vertical, 1)
                                .background(
                                    Capsule().fill(
                                        isSelected ? MacTheme.brandTeal.opacity(0.18) : Color.primary.opacity(0.08)
                                    )
                                )
                                .foregroundStyle(isSelected ? MacTheme.brandTeal : .secondary)
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 5)
                    .background(
                        RoundedRectangle(cornerRadius: 7, style: .continuous)
                            .fill(isSelected ? MacTheme.cardBackground : Color.clear)
                            .shadow(
                                color: isSelected ? Color.black.opacity(0.06) : Color.clear,
                                radius: 2,
                                x: 0,
                                y: 1
                            )
                    )
                    .foregroundStyle(isSelected ? Color.primary : Color.secondary)
                }
                .buttonStyle(.plain)
            }
        }
        .padding(3)
        .background(
            RoundedRectangle(cornerRadius: 9, style: .continuous)
                .fill(MacTheme.subtleFill)
        )
    }

    // MARK: Tab Content

    @ViewBuilder
    private var tabContent: some View {
        switch selectedTab {
        case .transfers:
            if controller.transfers.isEmpty {
                emptyState(
                    systemImage: "arrow.up.arrow.down.circle",
                    title: "No transfers yet",
                    subtitle: "Drop files above or right-click files in Finder → Services → Send via AirBridge."
                )
            } else {
                ForEach(controller.transfers) { item in
                    TransferRow(item: item)
                }
            }

        case .notifications:
            let mirrored = mirroredNotificationsNewestFirst
            if mirrored.isEmpty {
                emptyState(
                    systemImage: "bell.slash",
                    title: "All caught up",
                    subtitle: "Mirrored notifications from your phone will appear here for quick reply and dismiss."
                )
            } else {
                ForEach(mirrored) { notification in
                    NotificationRow(notification: notification)
                }
            }

        case .clipboard:
            let entries = activeClipboardEntries
            if entries.isEmpty {
                emptyState(
                    systemImage: "doc.on.clipboard",
                    title: "Clipboard history is empty",
                    subtitle: "Copied text, images, and OTP codes synced with your phone will appear here."
                )
            } else {
                HStack {
                    Text("\(entries.count) recent \(entries.count == 1 ? "item" : "items")")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                    Spacer()
                    Button("Clear") {
                        controller.clearClipboardHistory()
                    }
                    .buttonStyle(.link)
                    .font(.caption2.weight(.medium))
                }
                .padding(.bottom, 2)

                ForEach(entries) { entry in
                    ClipboardHistoryRow(entry: entry)
                }
            }
        }
    }

    private func emptyState(systemImage: String, title: String, subtitle: String) -> some View {
        VStack(spacing: 6) {
            Image(systemName: systemImage)
                .font(.system(size: 24, weight: .light))
                .foregroundStyle(.tertiary)
            Text(title)
                .font(.callout.weight(.medium))
                .foregroundStyle(.secondary)
            Text(subtitle)
                .font(.caption)
                .foregroundStyle(.tertiary)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 16)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 28)
    }

    // MARK: Footer

    private var footer: some View {
        HStack(spacing: 6) {
            FooterButton(title: "Pair", systemImage: "qrcode") {
                controller.beginPairing()
            }
            FooterButton(title: "Settings", systemImage: "gearshape") {
                NSApplication.shared.activate()
                openSettings()
            }
            FooterButton(title: "Quit", systemImage: "power") {
                controller.quit()
            }
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 7)
    }
}

// MARK: - Quick action tile

private struct QuickActionTile: View {
    let title: String
    let systemImage: String
    let isActive: Bool
    var activeTint: Color = MacTheme.brandTeal
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            VStack(spacing: 5) {
                Image(systemName: systemImage)
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(isActive ? activeTint : MacTheme.brandTeal)
                Text(title)
                    .font(.caption2.weight(.medium))
                    .foregroundStyle(isActive ? activeTint : .primary)
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 9)
            .background(
                RoundedRectangle(cornerRadius: 11, style: .continuous)
                    .fill(isActive ? activeTint.opacity(0.14) : MacTheme.cardBackground)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 11, style: .continuous)
                    .strokeBorder(
                        isActive ? activeTint.opacity(0.35) : MacTheme.cardBorder,
                        lineWidth: 1
                    )
            )
            .contentShape(RoundedRectangle(cornerRadius: 11, style: .continuous))
        }
        .buttonStyle(.plain)
    }
}

// MARK: - Transfer row

private struct TransferRow: View {
    private var _controller = EnvironmentObject<AppController>()
    private var controller: AppController { _controller.wrappedValue }

    let item: TransferItem

    // Explicit init: Swift 6.3 and older make the memberwise init private because of the
    // private wrapper above, so the popover could not create this row.
    init(item: TransferItem) {
        self.item = item
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 8) {
                Image(
                    systemName: item.direction == .incoming ? "arrow.down.circle.fill" : "arrow.up.circle.fill"
                )
                .foregroundStyle(iconColor)
                Text(item.title)
                    .font(.callout.weight(.medium))
                    .lineLimit(1)
                Spacer(minLength: 4)
                Text(item.statusText)
                    .font(.caption2.weight(.medium))
                    .foregroundStyle(statusColor)
                    .lineLimit(1)
                if item.canCancel {
                    Button {
                        controller.cancelTransfer(item.id)
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .foregroundStyle(.secondary)
                    }
                    .buttonStyle(.plain)
                    .help("Cancel transfer")
                }
            }

            if let progress = item.progress, item.isActive {
                ProgressView(value: progress)
                    .progressViewStyle(.linear)
                    .tint(MacTheme.brandTeal)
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
                            .tint(MacTheme.brandTeal)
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
        .background(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .fill(MacTheme.cardBackground)
        )
        .overlay(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .strokeBorder(MacTheme.cardBorder, lineWidth: 1)
        )
    }

    private var iconColor: Color {
        switch item.state {
        case .failed: return .red
        case .completed: return MacTheme.brandTeal
        case .cancelled: return .secondary
        default: return MacTheme.brandTeal.opacity(0.8)
        }
    }

    private var statusColor: Color {
        switch item.state {
        case .failed: return .red
        case .completed: return MacTheme.brandTeal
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

    // Explicit init: Swift 6.3 and older make the memberwise init private because of the
    // private wrapper above, so the popover could not create this row.
    init(notification: MirroredNotification) {
        self.notification = notification
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .top, spacing: 8) {
                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 6) {
                        Text(notification.app)
                            .font(.caption2.weight(.semibold))
                            .foregroundStyle(MacTheme.brandTeal)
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
        .background(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .fill(MacTheme.cardBackground)
        )
        .overlay(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .strokeBorder(MacTheme.cardBorder, lineWidth: 1)
        )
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

    // Explicit init: Swift 6.3 and older make the memberwise init private because of the
    // private wrapper above, so the popover could not create this row.
    init(entry: ClipboardHistoryEntry) {
        self.entry = entry
    }

    var body: some View {
        HStack(spacing: 8) {
            contentPreview
            Spacer(minLength: 4)
            HStack(spacing: 7) {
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
                        .foregroundStyle(entry.pinned ? MacTheme.brandTeal : .secondary)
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
        .background(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .fill(MacTheme.cardBackground)
        )
        .overlay(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .strokeBorder(MacTheme.cardBorder, lineWidth: 1)
        )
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
                            .padding(.horizontal, 7)
                            .padding(.vertical, 2)
                            .background(
                                Capsule().fill(MacTheme.brandTealContainer.opacity(0.65))
                            )
                            .foregroundStyle(MacTheme.brandTeal)
                            .lineLimit(1)
                        if let expiresAt = entry.expiresAt {
                            TimelineView(.periodic(from: .now, by: 1)) { context in
                                Text(remainingLabel(until: expiresAt, now: context.date))
                                    .font(.caption2.weight(.medium))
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
                .fill(MacTheme.subtleFill)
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
            HStack(spacing: 5) {
                Image(systemName: systemImage)
                    .font(.system(size: 12, weight: .medium))
                Text(title)
                    .font(.caption.weight(.medium))
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 5)
            .background(
                RoundedRectangle(cornerRadius: 7, style: .continuous)
                    .fill(Color.clear)
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .foregroundStyle(.secondary)
    }
}
