import AppKit
import SwiftUI
import AirBridgeCore

struct SettingsView: View {
    private var _controller = EnvironmentObject<AppController>()
    private var controller: AppController { _controller.wrappedValue }

    private var _peerToUnpair = State<TrustedPeer?>(initialValue: nil)
    private var peerToUnpair: TrustedPeer? {
        get { _peerToUnpair.wrappedValue }
        nonmutating set { _peerToUnpair.wrappedValue = newValue }
    }

    private var _copiedField = State<String?>(initialValue: nil)
    private var copiedField: String? {
        get { _copiedField.wrappedValue }
        nonmutating set { _copiedField.wrappedValue = newValue }
    }

    private var _isAddActionSheetPresented = State(initialValue: false)
    private var isAddActionSheetPresented: Bool {
        get { _isAddActionSheetPresented.wrappedValue }
        nonmutating set { _isAddActionSheetPresented.wrappedValue = newValue }
    }

    var body: some View {
        Form {
            Section("General") {
                Toggle(
                    "Launch at Login",
                    isOn: Binding(
                        get: { controller.launchAtLogin },
                        set: { controller.setLaunchAtLogin($0) }
                    )
                )
                .disabled(!controller.canConfigureLaunchAtLogin)

                if !controller.canConfigureLaunchAtLogin {
                    Text("Available when running the packaged AirBridge.app bundle.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                LabeledContent("Finder Integration") {
                    Text("Right-click files or links in Finder → Services → Send via AirBridge")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.trailing)
                }
            }

            Section("Behavior") {
                Toggle(
                    "Auto-accept files from trusted devices",
                    isOn: binding(\.autoAcceptTrustedFiles)
                )
                Toggle("Auto-copy OTP codes", isOn: binding(\.autoCopyOtp))
                Toggle("Clipboard sync", isOn: binding(\.clipboardSyncEnabled))
            }

            Section("Phone Calls") {
                Text("Click a phone number anywhere on your Mac to call it from your phone. Missed calls from your phone show up as notifications.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
                LabeledContent("Phone links open in", value: controller.telHandlerName ?? "Unknown")
                if Bundle.main.bundleURL.pathExtension == "app" {
                    if !controller.airBridgeHandlesPhoneLinks {
                        Button("Use AirBridge for phone links") {
                            controller.makeAirBridgeDefaultForPhoneLinks()
                        }
                    }
                } else {
                    Text("Available when running the packaged AirBridge.app bundle.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }

            Section("Connectivity (Off-LAN)") {
                Toggle(
                    "Nearby Bluetooth (Offline Continuity)",
                    isOn: binding(\.bleFallbackEnabled)
                )
                if controller.bleFallbackEnabled {
                    LabeledContent("Bluetooth") {
                        Text(
                            controller.trustedPeers.isEmpty
                                ? "Pair a phone first"
                                : controller.bluetoothState.displayName
                        )
                        .foregroundStyle(.secondary)
                    }
                }

                Toggle("Blind E2EE Relay Server", isOn: binding(\.relayEnabled))
                if controller.relayEnabled {
                    LabeledContent("Relay Server URL") {
                        TextField("wss://relay.example.com", text: binding(\.relayURL))
                            .textFieldStyle(.roundedBorder)
                            .frame(maxWidth: 260)
                    }
                    if !controller.relayURLIsValid {
                        Text("Enter a ws:// or wss:// URL.")
                            .font(.caption)
                            .foregroundStyle(.red)
                    }
                    Text(
                        "The relay only sees an opaque room ID and end-to-end encrypted payloads. It cannot read your clipboard, notifications or calls."
                    )
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
                }
            }

            Section("Files") {
                LabeledContent("Downloads folder") {
                    HStack(spacing: 8) {
                        Text(controller.downloadsDirectory.path)
                            .lineLimit(1)
                            .truncationMode(.middle)
                            .foregroundStyle(.secondary)
                        Button("Choose…") { controller.chooseDownloadsDirectory() }
                    }
                }
            }

            Section("Mac Storage Access") {
                Toggle(
                    "Full Mac storage access (Home & External Drives)",
                    isOn: binding(\.fullStorageAccessEnabled)
                )
                Toggle(
                    "Allow phone to upload files & create folders",
                    isOn: binding(\.storageWriteEnabled)
                )
                LabeledContent("Full Disk Access") {
                    Button("Open Privacy Settings…") {
                        controller.openFullDiskAccessSettings()
                    }
                }
                Text("Grant Full Disk Access to AirBridge in Privacy & Security so your phone can browse Desktop, Documents, and external drives.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }

            Section("Remote File Search") {
                Toggle(
                    "Allow phone to search and fetch files",
                    isOn: binding(\.remoteFileSearchEnabled)
                )
                Text("Your phone can search these folders and ask this Mac to send a file. Hidden files and keys are never shared.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                if controller.remoteFileSearchEnabled {
                    Toggle("Ask before sending files", isOn: binding(\.remoteFetchRequiresApproval))
                    Text("Your Mac asks you to allow or deny each file your phone requests. Requests you don't answer within a minute are denied.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    if controller.searchableDirectories.isEmpty {
                        Text("No folders selected")
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(controller.searchableDirectories, id: \.self) { url in
                            HStack(spacing: 8) {
                                VStack(alignment: .leading, spacing: 1) {
                                    Text(url.lastPathComponent)
                                    Text((url.path as NSString).abbreviatingWithTildeInPath)
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                                Spacer()
                                Button {
                                    controller.removeSearchableDirectory(url)
                                } label: {
                                    Image(systemName: "minus.circle")
                                }
                                .buttonStyle(.borderless)
                                .help("Remove folder")
                            }
                        }
                    }
                    HStack {
                        Button("Add Folder…") { controller.addSearchableDirectory() }
                        Button("Reset") { controller.resetSearchableDirectories() }
                    }
                }
            }

            Section("Mac Remote") {
                Toggle(
                    "Allow phone to control this Mac",
                    isOn: remotePolicyBinding(\.enabled)
                )

                if controller.macRemotePolicy.enabled {
                    accessibilityStatusRow

                    Toggle(
                        "Quick controls (media, volume, brightness, lock/sleep)",
                        isOn: remotePolicyBinding(\.quickControlsEnabled)
                    )
                    Toggle(
                        "Trackpad & keyboard",
                        isOn: remotePolicyBinding(\.inputEnabled)
                    )
                    Toggle(
                        "Trackpad LAN only",
                        isOn: remotePolicyBinding(\.inputLanOnly)
                    )
                    .disabled(!controller.macRemotePolicy.inputEnabled)

                    Toggle(
                        "Run Actions",
                        isOn: remotePolicyBinding(\.actionsEnabled)
                    )
                    Toggle(
                        "Ask before Lock & Sleep",
                        isOn: remotePolicyBinding(\.sensitiveSystemActionsRequireApproval)
                    )
                    Toggle(
                        "Limit Sleep & raw shell to LAN only",
                        isOn: remotePolicyBinding(\.sensitiveSystemActionsLanOnly)
                    )

                    Toggle(
                        "Allow raw shell commands (always asks)",
                        isOn: remotePolicyBinding(\.rawShellEnabled)
                    )
                    if controller.macRemotePolicy.rawShellEnabled {
                        Text("Warning: Your phone can request arbitrary zsh commands. Every command always requires approval on this Mac.")
                            .font(.caption)
                            .foregroundStyle(.orange)
                            .fixedSize(horizontal: false, vertical: true)
                    }

                    if controller.macRemotePolicy.actions.isEmpty {
                        Text("No remote actions configured.")
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(controller.macRemotePolicy.actions) { action in
                            remoteActionRow(action)
                        }
                    }

                    HStack {
                        Button("Add Action…") {
                            isAddActionSheetPresented = true
                        }
                    }
                }
            }

            Section("This Mac") {
                LabeledContent("Name", value: controller.deviceName)
                LabeledContent("Device ID") {
                    HStack(spacing: 6) {
                        Text(controller.identity.deviceId.uuidString)
                            .font(.caption.monospaced())
                            .textSelection(.enabled)
                        copyButton(value: controller.identity.deviceId.uuidString, field: "deviceId", help: "Copy Device ID")
                    }
                }
                LabeledContent("Certificate") {
                    HStack(spacing: 6) {
                        Text(String(controller.identity.fingerprint.prefix(16)) + "…")
                            .font(.caption.monospaced())
                            .textSelection(.enabled)
                        copyButton(value: controller.identity.fingerprint, field: "fingerprint", help: "Copy full certificate fingerprint")
                    }
                }
            }

            Section("Trusted Devices") {
                if controller.trustedPeers.isEmpty {
                    Text("No devices are paired yet.")
                        .foregroundStyle(.secondary)
                } else {
                    ForEach(controller.trustedPeers) { peer in
                        HStack(spacing: 10) {
                            Image(systemName: peer.os == .android ? "iphone" : "laptopcomputer")
                                .foregroundStyle(.secondary)
                            VStack(alignment: .leading, spacing: 1) {
                                Text(peer.name)
                                Text(peer.deviceId.uuidString)
                                    .font(.caption2.monospaced())
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            Button("Unpair", role: .destructive) {
                                peerToUnpair = peer
                            }
                            .controlSize(.small)
                        }
                        .padding(.vertical, 2)
                    }
                }
            }
        }
        .formStyle(.grouped)
        .frame(width: 540, height: 610)
        .onAppear {
            controller.refreshAccessibilityStatus()
        }
        .sheet(isPresented: _isAddActionSheetPresented.projectedValue) {
            AddRemoteActionSheet(
                onCancel: { isAddActionSheetPresented = false },
                onAdd: { action in
                    controller.addRemoteAction(action)
                    isAddActionSheetPresented = false
                }
            )
        }
        .confirmationDialog(
            "Unpair \(peerToUnpair?.name ?? "device")?",
            isPresented: isUnpairDialogPresented,
            titleVisibility: .visible
        ) {
            Button("Unpair", role: .destructive) {
                if let peer = peerToUnpair {
                    controller.unpair(peer)
                }
                peerToUnpair = nil
            }
            Button("Cancel", role: .cancel) {
                peerToUnpair = nil
            }
        } message: {
            Text("This removes the pinned certificate and disconnects the device. You can pair it again anytime using a QR code.")
        }
    }

    private var isUnpairDialogPresented: Binding<Bool> {
        Binding(
            get: { peerToUnpair != nil },
            set: { if !$0 { peerToUnpair = nil } }
        )
    }

    private func copyButton(value: String, field: String, help: String) -> some View {
        let isCopied = copiedField == field
        return Button {
            let pasteboard = NSPasteboard.general
            pasteboard.clearContents()
            pasteboard.setString(value, forType: .string)
            copiedField = field
            Task { @MainActor in
                try? await Task.sleep(for: .seconds(1.5))
                if copiedField == field {
                    copiedField = nil
                }
            }
        } label: {
            Image(systemName: isCopied ? "checkmark" : "doc.on.doc")
                .font(.caption)
                .foregroundStyle(isCopied ? MacTheme.brandTeal : .secondary)
        }
        .buttonStyle(.borderless)
        .help(isCopied ? "Copied" : help)
    }

    private func binding<T>(
        _ keyPath: ReferenceWritableKeyPath<AppController, T>
    ) -> Binding<T> {
        let controller = self.controller
        return Binding(
            get: { controller[keyPath: keyPath] },
            set: { controller[keyPath: keyPath] = $0 }
        )
    }

    private func remotePolicyBinding<T>(
        _ keyPath: WritableKeyPath<MacRemotePolicyConfig, T>
    ) -> Binding<T> {
        let controller = self.controller
        return Binding(
            get: { controller.macRemotePolicy[keyPath: keyPath] },
            set: { controller.macRemotePolicy[keyPath: keyPath] = $0 }
        )
    }

    @ViewBuilder
    private var accessibilityStatusRow: some View {
        if controller.accessibilityGranted {
            HStack(spacing: 8) {
                Image(systemName: "checkmark.circle.fill")
                    .foregroundStyle(.green)
                Text("Accessibility granted")
                    .font(.callout)
                Spacer()
            }
        } else {
            VStack(alignment: .leading, spacing: 8) {
                HStack(alignment: .top, spacing: 8) {
                    Image(systemName: "exclamationmark.triangle.fill")
                        .foregroundStyle(.orange)
                    Text("Accessibility permission needed for trackpad, keyboard, and media keys")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                HStack(spacing: 8) {
                    Button("Grant Access…") {
                        controller.requestAccessibilityPermission()
                    }
                    .controlSize(.small)
                    Button("Recheck") {
                        controller.refreshAccessibilityStatus()
                    }
                    .controlSize(.small)
                }
            }
            .padding(.vertical, 2)
        }
    }

    private func remoteActionRow(_ action: MacRemoteActionConfig) -> some View {
        HStack(spacing: 8) {
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Text(action.name)
                        .lineLimit(1)
                    remoteBadge(action.kind.displayLabel, tint: MacTheme.brandTeal)
                    if action.requiresApproval {
                        remoteBadge("Approval", tint: .orange)
                    }
                    if action.lanOnly {
                        remoteBadge("LAN", tint: .blue)
                    }
                }
                Text(action.target)
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
                    .truncationMode(.middle)
            }
            Spacer()
            Button {
                controller.removeRemoteAction(id: action.id)
            } label: {
                Image(systemName: "minus.circle")
            }
            .buttonStyle(.borderless)
            .help("Remove action")
        }
        .padding(.vertical, 2)
    }

    private func remoteBadge(_ title: String, tint: Color) -> some View {
        Text(title)
            .font(.caption2.weight(.medium))
            .foregroundStyle(tint)
            .padding(.horizontal, 6)
            .padding(.vertical, 1)
            .background(tint.opacity(0.14), in: Capsule())
    }
}

private extension RemoteActionKind {
    var displayLabel: String {
        switch self {
        case .shortcut: return "Shortcut"
        case .app: return "App"
        case .script: return "Script"
        }
    }

    var targetLabel: String {
        switch self {
        case .shortcut: return "Shortcut name"
        case .app: return "App name"
        case .script: return "Shell command"
        }
    }

    var targetPlaceholder: String {
        switch self {
        case .shortcut: return "e.g. Focus Mode"
        case .app: return "e.g. Spotify"
        case .script: return "e.g. pmset displaysleepnow"
        }
    }
}

private struct AddRemoteActionSheet: View {
    let onCancel: () -> Void
    let onAdd: (MacRemoteActionConfig) -> Void

    private var _name = State(initialValue: "")
    private var name: String {
        get { _name.wrappedValue }
        nonmutating set { _name.wrappedValue = newValue }
    }

    private var _kind = State<RemoteActionKind>(initialValue: .shortcut)
    private var kind: RemoteActionKind {
        get { _kind.wrappedValue }
        nonmutating set { _kind.wrappedValue = newValue }
    }

    private var _target = State(initialValue: "")
    private var target: String {
        get { _target.wrappedValue }
        nonmutating set { _target.wrappedValue = newValue }
    }

    private var _requiresApproval = State(initialValue: false)
    private var requiresApproval: Bool {
        get { _requiresApproval.wrappedValue }
        nonmutating set { _requiresApproval.wrappedValue = newValue }
    }

    private var _lanOnly = State(initialValue: false)
    private var lanOnly: Bool {
        get { _lanOnly.wrappedValue }
        nonmutating set { _lanOnly.wrappedValue = newValue }
    }

    private var trimmedName: String {
        name.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private var trimmedTarget: String {
        target.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private var nameIsTooLong: Bool {
        trimmedName.utf8.count > 64
    }

    private var canAdd: Bool {
        !trimmedName.isEmpty && !nameIsTooLong && !trimmedTarget.isEmpty
    }

    // Explicit init: Swift 6.3 and older make the memberwise init private because of the
    // private wrappers above, so the settings view could not create this sheet.
    init(
        onCancel: @escaping () -> Void,
        onAdd: @escaping (MacRemoteActionConfig) -> Void
    ) {
        self.onCancel = onCancel
        self.onAdd = onAdd
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text("Add Remote Action")
                .font(.headline)

            Form {
                TextField("Name", text: _name.projectedValue, prompt: Text("e.g. Sleep Display"))
                if nameIsTooLong {
                    Text("Name must be 64 UTF-8 bytes or fewer.")
                        .font(.caption)
                        .foregroundStyle(.red)
                }

                Picker("Kind", selection: _kind.projectedValue) {
                    ForEach(RemoteActionKind.allCases, id: \.self) { item in
                        Text(item.displayLabel).tag(item)
                    }
                }

                TextField(
                    kind.targetLabel,
                    text: _target.projectedValue,
                    prompt: Text(kind.targetPlaceholder)
                )

                Toggle("Ask before running", isOn: _requiresApproval.projectedValue)
                Toggle("LAN only", isOn: _lanOnly.projectedValue)
            }
            .formStyle(.grouped)
            .fixedSize(horizontal: false, vertical: true)

            HStack {
                Spacer()
                Button("Cancel", role: .cancel, action: onCancel)
                    .keyboardShortcut(.cancelAction)
                Button("Add") {
                    onAdd(MacRemoteActionConfig(
                        name: trimmedName,
                        kind: kind,
                        target: trimmedTarget,
                        requiresApproval: requiresApproval,
                        lanOnly: lanOnly
                    ))
                }
                .buttonStyle(.borderedProminent)
                .tint(MacTheme.brandTeal)
                .disabled(!canAdd)
                .keyboardShortcut(.defaultAction)
            }
        }
        .padding(20)
        .frame(width: 420)
    }
}
