import AirBridgeCore
import Foundation

/// Offering the bundled phone app to the paired phone (PROTOCOL §8.6).
extension AppController {
    /// Reads the APK that `build-app.sh` put in the bundle. Hashing it stays off the main thread.
    func loadPhoneUpdatePackage() async {
        guard let resources = Bundle.main.resourceURL else { return }
        phoneUpdate.package = await Task.detached(priority: .userInitiated) {
            PhoneUpdatePackage.load(from: resources)
        }.value
    }

    /// Tells the phone on a new LAN or relay link what this Mac carries. A phone without an updater
    /// ignores the packet. Never sent over Bluetooth, which cannot carry the file.
    func offerPhoneUpdate(over send: (ControlEnvelope) async throws -> Void) async {
        guard let offer = phoneUpdate.offer(requested: false) else { return }
        try? await send(ControlEnvelope(payload: .updateOffer(offer)))
    }

    /// Whether asking the phone to update can do anything now.
    var canUpdatePhone: Bool {
        phoneUpdate.canStart && status == .connected && activeTransport != .bluetooth
    }

    /// The user started the update here: the phone downloads it without being asked again.
    func updatePhone() {
        guard let offer = phoneUpdate.offer(requested: true) else { return }
        Task {
            do {
                try await send(.updateOffer(offer))
            } catch {
                report(error: "Updating the phone needs Wi-Fi or Relay")
            }
        }
    }

    /// `peerId` is `nil` for Bluetooth, where neither packet belongs.
    func handlePhoneUpdateStatus(_ report: UpdateStatusPayload, from peerId: UUID?) {
        guard peerId != nil else { return }
        phoneUpdate.apply(report)
    }

    /// Sends the bundled APK under the transfer ID the phone chose, and only to that phone.
    func handlePhoneUpdateRequest(_ request: UpdateRequestPayload, from peerId: UUID?) {
        guard let peerId, peerId == fileLinkPeerId,
              let package = phoneUpdate.accept(request)
        else { return }
        sendFiles([package.apkURL], transferId: request.transferId)
    }
}
