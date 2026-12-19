import AppKit
import CoreImage
import CoreImage.CIFilterBuiltins
import SwiftUI
import AirBridgeCore

/// QR pairing sheet: live code, 120-second countdown, and a copyable URI fallback.
struct PairingSheetView: View {
    private var _controller = EnvironmentObject<AppController>()
    private var controller: AppController { _controller.wrappedValue }

    private var _qrImage = State<CGImage?>(initialValue: nil)
    private var qrImage: CGImage? { _qrImage.wrappedValue }

    private var _didCopyURI = State(initialValue: false)
    private var didCopyURI: Bool {
        get { _didCopyURI.wrappedValue }
        nonmutating set { _didCopyURI.wrappedValue = newValue }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            HStack(spacing: 10) {
                ZStack {
                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .fill(MacTheme.brandTealContainer.opacity(0.65))
                        .frame(width: 34, height: 34)
                    Image(systemName: "qrcode")
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(MacTheme.brandTeal)
                }
                VStack(alignment: .leading, spacing: 1) {
                    Text("Pair with Android")
                        .font(.title3.weight(.semibold))
                    Text("Scan on your local network")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                Button("Done") { controller.endPairing() }
                    .keyboardShortcut(.cancelAction)
            }

            if let pending = controller.pendingPairRequest {
                pendingRequestCard(pending)
            }

            if let uri = controller.pairingURI, let expiresAt = controller.pairingExpiresAt {
                qrSection(uri: uri, expiresAt: expiresAt)
            } else {
                unavailableSection
            }

            Text("Scan the code with AirBridge on your Android phone. Pairing stays on this network.")
                .font(.caption)
                .foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(22)
        .frame(width: 384)
        .onAppear { regenerateQR() }
        .onChange(of: controller.pairingURI) { _, _ in regenerateQR() }
    }

    // MARK: Sections

    private func qrSection(uri: String, expiresAt: Date) -> some View {
        VStack(spacing: 14) {
            ZStack {
                RoundedRectangle(cornerRadius: 18, style: .continuous)
                    .fill(.white)
                if let qrImage {
                    Image(decorative: qrImage, scale: 1)
                        .resizable()
                        .interpolation(.none)
                        .frame(width: 240, height: 240)
                        .padding(16)
                } else {
                    ProgressView()
                }
            }
            .frame(width: 272, height: 272)
            .overlay(
                RoundedRectangle(cornerRadius: 18, style: .continuous)
                    .strokeBorder(MacTheme.cardBorder, lineWidth: 1)
            )
            .shadow(color: Color.black.opacity(0.08), radius: 12, x: 0, y: 4)
            .frame(maxWidth: .infinity)

            TimelineView(.periodic(from: .now, by: 1)) { context in
                countdown(expiresAt: expiresAt, now: context.date)
            }

            HStack(spacing: 8) {
                Text(uri)
                    .font(.caption2.monospaced())
                    .foregroundStyle(.secondary)
                    .lineLimit(2)
                    .truncationMode(.middle)
                    .textSelection(.enabled)
                Spacer(minLength: 4)
                Button {
                    controller.copyPairingURI()
                    didCopyURI = true
                    Task { @MainActor in
                        try? await Task.sleep(for: .seconds(1.5))
                        didCopyURI = false
                    }
                } label: {
                    HStack(spacing: 3) {
                        Image(systemName: didCopyURI ? "checkmark" : "doc.on.doc")
                        if didCopyURI {
                            Text("Copied")
                                .font(.caption2.weight(.semibold))
                        }
                    }
                    .foregroundStyle(didCopyURI ? MacTheme.brandTeal : .secondary)
                }
                .buttonStyle(.borderless)
                .help(didCopyURI ? "Copied pairing link" : "Copy pairing link")
            }
            .padding(10)
            .background(MacTheme.subtleFill, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 10, style: .continuous)
                    .strokeBorder(MacTheme.cardBorder, lineWidth: 1)
            )
        }
    }

    private func countdown(expiresAt: Date, now: Date) -> some View {
        let remaining = max(0, expiresAt.timeIntervalSince(now))
        let expired = remaining <= 0
        return VStack(spacing: 6) {
            HStack(spacing: 6) {
                Image(systemName: expired ? "clock.badge.exclamationmark" : "clock")
                Text(expired ? "Code expired" : "Expires in \(clock(remaining))")
                    .monospacedDigit()
                Spacer()
                Button("Refresh") { controller.refreshPairing() }
                    .controlSize(.small)
                    .disabled(controller.pendingPairRequest != nil)
            }
            .font(.caption)
            .foregroundStyle(expired ? .red : .secondary)

            ProgressView(value: remaining, total: PairingSession.tokenLifetime)
                .progressViewStyle(.linear)
                .tint(expired ? .red : MacTheme.brandTeal)
        }
    }

    private func pendingRequestCard(_ pending: PendingPairRequest) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Label("Pairing request", systemImage: "iphone.gen3")
                .font(.caption.weight(.semibold))
                .foregroundStyle(MacTheme.brandTeal)
            Text(pending.name)
                .font(.headline)
            Text(pending.deviceId.uuidString)
                .font(.caption2.monospaced())
                .foregroundStyle(.secondary)
                .textSelection(.enabled)
            HStack {
                Button("Decline", role: .cancel) { controller.declinePendingPairing() }
                Spacer()
                Button("Pair") { controller.acceptPendingPairing() }
                    .buttonStyle(.borderedProminent)
                    .tint(MacTheme.brandTeal)
            }
        }
        .padding(12)
        .background(MacTheme.brandTeal.opacity(0.09), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .strokeBorder(MacTheme.brandTeal.opacity(0.24), lineWidth: 1)
        )
    }

    private var unavailableSection: some View {
        VStack(spacing: 10) {
            Image(systemName: "qrcode")
                .font(.system(size: 32))
                .foregroundStyle(.tertiary)
            Text("No pairing code is available.")
                .font(.callout)
                .foregroundStyle(.secondary)
            Button("Generate Code") { controller.refreshPairing() }
                .buttonStyle(.borderedProminent)
                .tint(MacTheme.brandTeal)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 24)
    }

    // MARK: Helpers

    private func regenerateQR() {
        _qrImage.wrappedValue = controller.pairingURI.flatMap { QRCode.image(for: $0) }
    }

    private func clock(_ interval: TimeInterval) -> String {
        let total = Int(interval.rounded(.up))
        return String(format: "%d:%02d", total / 60, total % 60)
    }
}

// MARK: - QR rendering

private enum QRCode {
    static func image(for text: String) -> CGImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "L"
        guard let output = filter.outputImage else { return nil }
        let context = CIContext()
        return context.createCGImage(output, from: output.extent)
    }
}
