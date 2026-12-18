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

    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            HStack {
                Label("Pair with Android", systemImage: "qrcode")
                    .font(.title3.weight(.semibold))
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
                RoundedRectangle(cornerRadius: 16, style: .continuous)
                    .fill(.white)
                if let qrImage {
                    Image(decorative: qrImage, scale: 1)
                        .resizable()
                        .interpolation(.none)
                        .frame(width: 212, height: 212)
                        .padding(10)
                } else {
                    ProgressView()
                }
            }
            .frame(width: 232, height: 232)
            .overlay(
                RoundedRectangle(cornerRadius: 16, style: .continuous)
                    .strokeBorder(Color.primary.opacity(0.08))
            )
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
                } label: {
                    Image(systemName: "doc.on.doc")
                }
                .buttonStyle(.borderless)
                .help("Copy pairing link")
            }
            .padding(10)
            .background(Color.primary.opacity(0.04), in: RoundedRectangle(cornerRadius: 9))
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
                .tint(expired ? .red : .accentColor)
        }
    }

    private func pendingRequestCard(_ pending: PendingPairRequest) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Label("Pairing request", systemImage: "iphone.gen3")
                .font(.caption.weight(.semibold))
                .foregroundStyle(.secondary)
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
            }
        }
        .padding(12)
        .background(Color.accentColor.opacity(0.08), in: RoundedRectangle(cornerRadius: 12))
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
        filter.correctionLevel = "M"
        guard let output = filter.outputImage else { return nil }
        let context = CIContext()
        return context.createCGImage(output, from: output.extent)
    }
}
