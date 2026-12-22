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
}
