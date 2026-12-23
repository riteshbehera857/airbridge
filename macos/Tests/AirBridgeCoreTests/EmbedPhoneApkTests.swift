import Foundation
import Testing

@testable import AirBridgeCore

/// `scripts/embed-phone-apk.sh` writes what `PhoneUpdatePackage` reads.
@Suite("Bundling the phone app")
struct EmbedPhoneApkTests {
    private static let script = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .appendingPathComponent("scripts/embed-phone-apk.sh")

    private func emptyDirectory() throws -> URL {
        let url = FileManager.default.temporaryDirectory
            .appendingPathComponent("embed apk \(UUID().uuidString)")
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        return url
    }

    /// What Gradle leaves in `app/build/outputs/apk/debug`.
    private func gradleOutput(versionName: String = "0.1.0-20261223.0705") throws -> URL {
        let url = try emptyDirectory()
        try Data("apk".utf8).write(to: url.appendingPathComponent("app-debug.apk"))
        let metadata = """
        {"version": 3, "applicationId": "dev.airbridge.app", "elements": [
          {"type": "SINGLE", "versionCode": 30781500, "versionName": "\(versionName)",
           "outputFile": "app-debug.apk"}
        ]}
        """
        try Data(metadata.utf8).write(to: url.appendingPathComponent("output-metadata.json"))
        return url
    }

    private func embed(into resources: URL, from apkDirectory: URL) throws -> Int32 {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/bin/bash")
        process.arguments = [Self.script.path, resources.path, apkDirectory.path]
        process.standardOutput = FileHandle.nullDevice
        process.standardError = FileHandle.nullDevice
        try process.run()
        process.waitUntilExit()
        return process.terminationStatus
    }

    @Test("A built APK goes into the bundle with its version")
    func embedsTheApk() throws {
        let resources = try emptyDirectory()
        #expect(try embed(into: resources, from: gradleOutput()) == 0)

        let package = try #require(PhoneUpdatePackage.load(from: resources))
        #expect(package.versionCode == 30_781_500)
        #expect(package.versionName == "0.1.0-20261223.0705")
        #expect(package.sha256 == SHA256Hash.hex(Data("apk".utf8)))
    }

    @Test("With no APK built the script succeeds and bundles nothing")
    func toleratesNoApk() throws {
        let resources = try emptyDirectory()
        #expect(try embed(into: resources, from: emptyDirectory()) == 0)
        #expect(try FileManager.default.contentsOfDirectory(atPath: resources.path).isEmpty)
    }

    @Test("Output that does not describe an APK fails the build")
    func refusesBrokenOutput() throws {
        let missingFile = try gradleOutput()
        try FileManager.default.removeItem(at: missingFile.appendingPathComponent("app-debug.apk"))
        let strangeName = try gradleOutput(versionName: "a\\\"b")

        for source in [missingFile, strangeName] {
            let resources = try emptyDirectory()
            #expect(try embed(into: resources, from: source) != 0)
            #expect(PhoneUpdatePackage.load(from: resources) == nil)
        }
    }
}
