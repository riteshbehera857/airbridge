import AirBridgeCore
import SwiftUI

// Updating the paired phone from the app this Mac carries (PROTOCOL §8.6).

extension PhoneUpdateState.Summary {
    var title: String {
        switch self {
        case .noPackage: return "No phone app in this build"
        case .phoneUnknown: return "Waiting for the phone to say which version it runs"
        case .upToDate: return "The phone is up to date"
        case .available: return "A phone update is available"
        case .sending: return "Sending the update to the phone…"
        case .confirmOnPhone: return "Confirm the install on the phone"
        case .installing: return "The phone is installing the update…"
        case .failed(let message): return message
        }
    }
}

/// The popover row shown while the phone runs an older build than the Mac carries.
struct PhoneUpdateBanner: View {
    private var _controller = EnvironmentObject<AppController>()
    private var controller: AppController { _controller.wrappedValue }

    private var isShown: Bool {
        switch controller.phoneUpdate.summary {
        case .noPackage, .phoneUnknown, .upToDate: return false
        // The phone drops off while it replaces the app.
        case .installing: return true
        case .available, .sending, .confirmOnPhone, .failed: return controller.status == .connected
        }
    }

    var body: some View {
        if isShown {
            HStack(spacing: 8) {
                Image(systemName: "arrow.down.app.fill")
                    .font(.caption)
                    .foregroundStyle(MacTheme.brandTeal)
                Text(controller.phoneUpdate.summary.title)
                    .font(.caption)
                    .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 4)
                if controller.canUpdatePhone {
                    Button("Update Phone") { controller.updatePhone() }
                        .controlSize(.small)
                }
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 7)
            .background(
                RoundedRectangle(cornerRadius: 10, style: .continuous)
                    .fill(MacTheme.brandTeal.opacity(0.10))
            )
            .overlay(
                RoundedRectangle(cornerRadius: 10, style: .continuous)
                    .strokeBorder(MacTheme.brandTeal.opacity(0.24), lineWidth: 1)
            )
        }
    }
}

/// Settings → Phone app.
struct PhoneUpdateSection: View {
    private var _controller = EnvironmentObject<AppController>()
    private var controller: AppController { _controller.wrappedValue }

    var body: some View {
        Section("Phone app") {
            if let package = controller.phoneUpdate.package {
                LabeledContent("Version in this Mac app", value: package.versionName)
                LabeledContent(
                    "Version on the phone",
                    value: controller.phoneUpdate.phone?.versionName ?? "Not reported yet"
                )
                HStack(spacing: 8) {
                    Text(controller.phoneUpdate.summary.title)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Spacer()
                    Button("Update Phone") { controller.updatePhone() }
                        .disabled(!controller.canUpdatePhone)
                }
            } else {
                Text("This build carries no phone app. Build the Android app, then run macos/scripts/build-app.sh.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
    }
}
