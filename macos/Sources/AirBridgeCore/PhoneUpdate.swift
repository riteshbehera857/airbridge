import Foundation

// The Mac's side of phone updates (PROTOCOL §8.6): the APK the app bundle carries, what to tell the
// phone about it, and what the phone has said back.

/// The phone app that `build-app.sh` put into the Mac app's resources.
public struct PhoneUpdatePackage: Equatable, Sendable {
    public static let apkName = "AirBridgePhone.apk"
    public static let infoName = "AirBridgePhone.json"

    public var apkURL: URL
    public var versionCode: Int
    public var versionName: String
    public var size: Int64
    public var sha256: String

    private struct Info: Decodable {
        var versionCode: Int
        var versionName: String
    }

    /// Reads the package in `directory`, hashing the APK. `nil` when there is none to offer.
    public static func load(from directory: URL) -> PhoneUpdatePackage? {
        let apkURL = directory.appendingPathComponent(apkName)
        guard let data = try? Data(contentsOf: directory.appendingPathComponent(infoName)),
              let info = try? JSONDecoder().decode(Info.self, from: data),
              (1...UpdateLimits.maxVersionCode).contains(info.versionCode),
              (1...UpdateLimits.maxVersionNameBytes).contains(info.versionName.utf8.count),
              let attributes = try? FileManager.default.attributesOfItem(atPath: apkURL.path),
              let size = (attributes[.size] as? NSNumber)?.int64Value,
              (1...UpdateLimits.maxApkBytes).contains(size)
        else { return nil }
        let sha256 = FileTransferService.hashFile(at: apkURL)
        guard !sha256.isEmpty else { return nil }
        return PhoneUpdatePackage(
            apkURL: apkURL,
            versionCode: info.versionCode,
            versionName: info.versionName,
            size: size,
            sha256: sha256
        )
    }
}

/// What the Mac knows about updating the paired phone.
public struct PhoneUpdateState: Equatable, Sendable {
    public enum Summary: Equatable, Sendable {
        /// This build of the Mac app carries no phone app.
        case noPackage
        /// No phone has reported its version yet.
        case phoneUnknown
        case upToDate
        case available
        case sending
        case confirmOnPhone
        case installing
        case failed(String)
    }

    public var package: PhoneUpdatePackage?
    /// The latest report from the phone.
    public private(set) var phone: UpdateStatusPayload?
    private var served: Set<UUID> = []

    public init(package: PhoneUpdatePackage? = nil) {
        self.package = package
    }

    /// The `update_offer` to send, or `nil` when there is nothing to offer.
    public func offer(requested: Bool) -> UpdateOfferPayload? {
        package.map {
            UpdateOfferPayload(
                versionCode: $0.versionCode,
                versionName: $0.versionName,
                size: $0.size,
                sha256: $0.sha256,
                requested: requested
            )
        }
    }

    public mutating func apply(_ status: UpdateStatusPayload) {
        phone = status
    }

    /// The package to send for this request. `nil` for another build or a repeated request.
    public mutating func accept(_ request: UpdateRequestPayload) -> PhoneUpdatePackage? {
        guard let package, package.sha256 == request.sha256,
              served.insert(request.transferId).inserted
        else { return nil }
        return package
    }

    public var summary: Summary {
        guard let package else { return .noPackage }
        guard let phone else { return .phoneUnknown }
        if phone.versionCode >= package.versionCode { return .upToDate }
        switch phone.state {
        // "current" from an older phone build means it was said about an earlier, older offer.
        case .current, .available: return .available
        case .downloading: return .sending
        case .ready: return .confirmOnPhone
        case .installing: return .installing
        case .failed: return .failed(Self.message(forError: phone.error ?? "install_failed"))
        }
    }

    /// Whether asking the phone to update can do anything now.
    public var canStart: Bool {
        switch summary {
        case .available, .confirmOnPhone, .failed: return true
        case .noPackage, .phoneUnknown, .upToDate, .sending, .installing: return false
        }
    }

    public static func message(forError code: String) -> String {
        switch code {
        case "signature_mismatch":
            return "The phone won't install this update: it is signed with a different key than "
                + "the installed app. Build the APK on the computer that built the installed one."
        case "package_mismatch": return "The bundled file is not the AirBridge app."
        case "not_newer": return "The phone already has this version or a newer one."
        case "hash_mismatch": return "The update reached the phone damaged. Try again."
        case "invalid_apk": return "The phone could not read the bundled APK."
        case "download_failed": return "The update didn't reach the phone. Try again."
        case "no_space": return "The phone doesn't have enough free space for the update."
        case "install_cancelled": return "The install was cancelled on the phone."
        case "install_blocked": return "Android blocked the install. Check the phone."
        case "incompatible": return "This version doesn't run on that phone."
        case "install_failed": return "Android couldn't install the update."
        default: return "The phone couldn't update (\(code))."
        }
    }
}
