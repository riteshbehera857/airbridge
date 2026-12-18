import SwiftUI
import AirBridgeCore

struct SettingsView: View {
    private var _controller = EnvironmentObject<AppController>()
    private var controller: AppController { _controller.wrappedValue }

    var body: some View {
        Form {
            Section("Behavior") {
                Toggle(
                    "Auto-accept files from trusted devices",
                    isOn: binding(\.autoAcceptTrustedFiles)
                )
                Toggle("Auto-copy OTP codes", isOn: binding(\.autoCopyOtp))
                Toggle("Clipboard sync", isOn: binding(\.clipboardSyncEnabled))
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

            Section("This Mac") {
                LabeledContent("Name", value: controller.deviceName)
                LabeledContent("Device ID") {
                    Text(controller.identity.deviceId.uuidString)
                        .font(.caption.monospaced())
                        .textSelection(.enabled)
                }
                LabeledContent("Certificate") {
                    Text(String(controller.identity.fingerprint.prefix(16)) + "…")
                        .font(.caption.monospaced())
                        .textSelection(.enabled)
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
                                controller.unpair(peer)
                            }
                            .controlSize(.small)
                        }
                        .padding(.vertical, 2)
                    }
                }
            }
        }
        .formStyle(.grouped)
        .frame(width: 540, height: 560)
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
