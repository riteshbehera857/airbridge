import Foundation
import Testing

@testable import AirBridgeCore

/// The Mac's side of phone updates: what it bundles, what it offers, when it sends.
@Suite("Phone updates")
struct PhoneUpdateTests {
    private let transferId = UUID()

    private func directory(apk: Data?, info: String?) throws -> URL {
        let url = FileManager.default.temporaryDirectory
            .appendingPathComponent("phone-update-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        if let apk {
            try apk.write(to: url.appendingPathComponent(PhoneUpdatePackage.apkName))
        }
        if let info {
            try Data(info.utf8).write(to: url.appendingPathComponent(PhoneUpdatePackage.infoName))
        }
        return url
    }

    private func package(versionCode: Int = 200) throws -> PhoneUpdatePackage {
        let url = try directory(
            apk: Data("apk".utf8),
            info: "{\"versionCode\":\(versionCode),\"versionName\":\"0.1.0-b\"}"
        )
        return try #require(PhoneUpdatePackage.load(from: url))
    }

    private func status(
        _ state: UpdateState,
        versionCode: Int = 100,
        error: String? = nil
    ) -> UpdateStatusPayload {
        UpdateStatusPayload(versionCode: versionCode, versionName: "0.1.0-a", state: state, error: error)
    }

    @Test("A bundled APK is described by its size and hash")
    func loadsTheBundledPackage() throws {
        let package = try package()
        #expect(package.versionCode == 200)
        #expect(package.versionName == "0.1.0-b")
        #expect(package.size == 3)
        #expect(package.sha256 == SHA256Hash.hex(Data("apk".utf8)))
        #expect(package.apkURL.lastPathComponent == PhoneUpdatePackage.apkName)
    }

    @Test("A missing or broken bundle offers nothing")
    func ignoresABrokenBundle() throws {
        let info = "{\"versionCode\":200,\"versionName\":\"x\"}"
        let broken: [(Data?, String?)] = [
            (nil, nil),
            (nil, info),
            (Data("apk".utf8), nil),
            (Data("apk".utf8), "not json"),
            (Data("apk".utf8), "{\"versionCode\":0,\"versionName\":\"x\"}"),
            (Data("apk".utf8), "{\"versionCode\":200,\"versionName\":\"\"}"),
            (Data(), info)
        ]
        for (apk, info) in broken {
            #expect(PhoneUpdatePackage.load(from: try directory(apk: apk, info: info)) == nil)
        }
    }

    @Test("The offer describes the bundled build")
    func offers() throws {
        let package = try package()
        let state = PhoneUpdateState(package: package)
        #expect(
            state.offer(requested: true)
                == UpdateOfferPayload(
                    versionCode: 200,
                    versionName: "0.1.0-b",
                    size: 3,
                    sha256: package.sha256,
                    requested: true
                )
        )
        #expect(PhoneUpdateState().offer(requested: false) == nil)
    }

    @Test("A request is served once, and only for the bundled build")
    func servesRequests() throws {
        let package = try package()
        var state = PhoneUpdateState(package: package)
        let request = UpdateRequestPayload(transferId: transferId, sha256: package.sha256)
        #expect(state.accept(request) == package)
        #expect(state.accept(request) == nil)

        let stale = UpdateRequestPayload(transferId: UUID(), sha256: String(repeating: "0", count: 64))
        #expect(state.accept(stale) == nil)
        var empty = PhoneUpdateState()
        #expect(empty.accept(request) == nil)
    }

    @Test("The summary follows what the phone reports")
    func summarises() throws {
        #expect(PhoneUpdateState().summary == .noPackage)

        var state = PhoneUpdateState(package: try package())
        #expect(state.summary == .phoneUnknown)

        let expected: [(UpdateState, PhoneUpdateState.Summary)] = [
            (.available, .available),
            (.downloading, .sending),
            (.ready, .confirmOnPhone),
            (.installing, .installing),
            // "Current" about an older offer, then the Mac was rebuilt.
            (.current, .available)
        ]
        for (reported, summary) in expected {
            state.apply(status(reported))
            #expect(state.summary == summary, "\(reported)")
        }

        state.apply(status(.current, versionCode: 200))
        #expect(state.summary == .upToDate)
        state.apply(status(.available, versionCode: 300))
        #expect(state.summary == .upToDate)
    }

    @Test("The update can be started only when something can happen")
    func canStart() throws {
        var state = PhoneUpdateState(package: try package())
        #expect(!state.canStart)
        state.apply(status(.available))
        #expect(state.canStart)
        state.apply(status(.downloading))
        #expect(!state.canStart)
        state.apply(status(.ready))
        #expect(state.canStart)
        state.apply(status(.failed, error: "download_failed"))
        #expect(state.canStart)
        state.apply(status(.current, versionCode: 200))
        #expect(!state.canStart)
    }

    @Test("Every failure the phone reports has its own wording")
    func failureMessages() throws {
        let codes = [
            "signature_mismatch", "package_mismatch", "not_newer", "hash_mismatch", "invalid_apk",
            "download_failed", "no_space", "install_cancelled", "install_blocked", "incompatible",
            "install_failed"
        ]
        let messages = codes.map { PhoneUpdateState.message(forError: $0) }
        #expect(Set(messages).count == codes.count)
        #expect(PhoneUpdateState.message(forError: "signature_mismatch").contains("different key"))
        #expect(PhoneUpdateState.message(forError: "a_code_added_later").contains("a_code_added_later"))

        var state = PhoneUpdateState(package: try package())
        state.apply(status(.failed, error: "signature_mismatch"))
        #expect(state.summary == .failed(PhoneUpdateState.message(forError: "signature_mismatch")))
    }
}
