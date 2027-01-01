import Foundation
import Testing
@testable import AirBridgeCore

@Suite("MacStorageEngine")
struct MacStorageEngineTests {
    private func makeFixture() throws -> (base: URL, home: URL, volumes: URL, outside: URL) {
        let fm = FileManager.default
        let base = fm.temporaryDirectory
            .appendingPathComponent("airbridge-storage-tests-\(UUID().uuidString)", isDirectory: true)
        let home = base.appendingPathComponent("home", isDirectory: true)
        let volumes = base.appendingPathComponent("Volumes", isDirectory: true)
        let outside = base.appendingPathComponent("outside", isDirectory: true)

        try fm.createDirectory(at: home.appendingPathComponent("Documents"), withIntermediateDirectories: true)
        try fm.createDirectory(at: home.appendingPathComponent("Library/Keychains"), withIntermediateDirectories: true)
        try fm.createDirectory(at: home.appendingPathComponent(".ssh"), withIntermediateDirectories: true)
        try fm.createDirectory(at: volumes.appendingPathComponent("BackupDrive"), withIntermediateDirectories: true)
        try fm.createDirectory(at: outside, withIntermediateDirectories: true)

        // Root symlink simulating /Volumes/Macintosh HD -> /
        try fm.createSymbolicLink(
            at: volumes.appendingPathComponent("Macintosh HD"),
            withDestinationURL: URL(fileURLWithPath: "/", isDirectory: true)
        )
        // Hidden folder inside Volumes should be skipped.
        try fm.createDirectory(at: volumes.appendingPathComponent(".Trashes"), withIntermediateDirectories: true)

        try Data("secret".utf8).write(to: home.appendingPathComponent(".ssh/id_rsa"))
        try Data("key".utf8).write(to: home.appendingPathComponent("Documents/server.pem"))
        try Data("cert".utf8).write(to: home.appendingPathComponent("Documents/client.p12"))
        try Data("kc".utf8).write(to: home.appendingPathComponent("Library/Keychains/login.keychain-db"))
        try Data("outside".utf8).write(to: outside.appendingPathComponent("secret.txt"))
        try Data("pdf".utf8).write(to: home.appendingPathComponent("Documents/zeta.pdf"))
        try Data("txt".utf8).write(to: home.appendingPathComponent("Documents/alpha.txt"))
        try fm.createDirectory(
            at: home.appendingPathComponent("Documents/Projects"),
            withIntermediateDirectories: true
        )
        try Data("hidden".utf8).write(to: home.appendingPathComponent("Documents/.hidden"))

        // Symlink escaping home into outside/.
        try fm.createSymbolicLink(
            at: home.appendingPathComponent("Documents/escape.txt"),
            withDestinationURL: outside.appendingPathComponent("secret.txt")
        )
        // Symlink pointing to sensitive .ssh/id_rsa inside home.
        try fm.createSymbolicLink(
            at: home.appendingPathComponent("Documents/innocent_link"),
            withDestinationURL: home.appendingPathComponent(".ssh/id_rsa")
        )

        return (base, home, volumes, outside)
    }

    @Test("Lists roots with home and mounted volume, skipping root symlink")
    func listsRoots() throws {
        let fixture = try makeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.base) }

        let engine = MacStorageEngine(
            fullStorageAccess: true,
            homeDirectory: fixture.home,
            volumesDirectory: fixture.volumes,
            customDirectories: [],
            writable: true
        )

        let listing = try engine.list(path: nil)
        #expect(listing.path == "")
        #expect(!listing.writable)
        #expect(listing.entries.map(\.path) == ["home", "vol/BackupDrive"])
        #expect(listing.entries.map(\.name) == ["Home", "BackupDrive"])
        #expect(listing.entries.allSatisfy { $0.isDirectory })
    }

    @Test("Lists directory sorted folders-first, case-insensitive, hiding dotfiles and secrets")
    func listsDirectorySortedAndFiltered() throws {
        let fixture = try makeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.base) }

        let engine = MacStorageEngine(
            fullStorageAccess: true,
            homeDirectory: fixture.home,
            volumesDirectory: fixture.volumes,
            writable: true
        )

        let listing = try engine.list(path: "home/Documents", includeHidden: false)
        #expect(listing.path == "home/Documents")
        #expect(listing.writable)
        #expect(listing.entries.map(\.name) == ["Projects", "alpha.txt", "zeta.pdf"])
        #expect(listing.entries[0].isDirectory)
        #expect(listing.entries[0].mime == nil)
        #expect(listing.entries[2].mime == "application/pdf")

        let withHidden = try engine.list(path: "home/Documents", includeHidden: true)
        #expect(withHidden.entries.map(\.name) == ["Projects", ".hidden", "alpha.txt", "zeta.pdf"])
    }

    @Test("Rejects traversal, leading slash, empty component, and NUL byte")
    func rejectsInvalidPaths() throws {
        let fixture = try makeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.base) }

        let engine = MacStorageEngine(
            fullStorageAccess: true,
            homeDirectory: fixture.home,
            volumesDirectory: fixture.volumes,
            writable: true
        )

        let invalid = [
            "../outside/secret.txt",
            "home/../outside/secret.txt",
            "home/./Documents",
            "/etc/passwd",
            "home//Documents",
            "home/Documents/",
            "home/Doc\0uments",
        ]
        for path in invalid {
            #expect(throws: MacStorageError.invalidPath, "expected invalidPath for \(path)") {
                _ = try engine.resolve(path)
            }
        }
    }

    @Test("Rejects symlink escape outside root")
    func rejectsSymlinkEscape() throws {
        let fixture = try makeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.base) }

        let engine = MacStorageEngine(
            fullStorageAccess: true,
            homeDirectory: fixture.home,
            volumesDirectory: fixture.volumes,
            writable: true
        )

        #expect(throws: MacStorageError.forbidden) {
            _ = try engine.resolveReadableFile(path: "home/Documents/escape.txt")
        }
    }

    @Test("Blocks ultra-sensitive secrets directly and via symlink")
    func blocksSensitiveSecrets() throws {
        let fixture = try makeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.base) }

        let engine = MacStorageEngine(
            fullStorageAccess: true,
            homeDirectory: fixture.home,
            volumesDirectory: fixture.volumes,
            writable: true
        )

        let blocked = [
            "home/.ssh",
            "home/.ssh/id_rsa",
            "home/.gnupg/pubring.kbx",
            "home/.aws/credentials",
            "home/.kube/config",
            "home/Library/Keychains",
            "home/Library/Keychains/login.keychain-db",
            "home/Documents/server.pem",
            "home/Documents/client.p12",
            "home/Documents/innocent_link",
        ]
        for path in blocked {
            #expect(throws: MacStorageError.forbidden, "expected forbidden for \(path)") {
                _ = try engine.resolve(path)
            }
        }
    }

    @Test("Creates directory with sanitized name and rejects hidden/empty/traversal names")
    func createDirectoryBehavior() throws {
        let fixture = try makeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.base) }

        let engine = MacStorageEngine(
            fullStorageAccess: true,
            homeDirectory: fixture.home,
            volumesDirectory: fixture.volumes,
            writable: true
        )

        let created = try engine.createDirectory(parentPath: "home/Documents", name: "  CON  ")
        #expect(created.name == "_CON")
        #expect(created.path == "home/Documents/_CON")
        #expect(created.isDirectory)

        var isDir: ObjCBool = false
        let exists = FileManager.default.fileExists(
            atPath: fixture.home.appendingPathComponent("Documents/_CON").path,
            isDirectory: &isDir
        )
        #expect(exists && isDir.boolValue)

        for badName in ["", "   ", ".", "..", ".hidden", "../escape", "a/b", "a\\b"] {
            #expect(throws: MacStorageError.invalidPath, "expected invalidPath for '\(badName)'") {
                _ = try engine.createDirectory(parentPath: "home/Documents", name: badName)
            }
        }
    }

    @Test("Rejects writes when read-only")
    func readOnlyRejectsWrites() throws {
        let fixture = try makeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.base) }

        let engine = MacStorageEngine(
            fullStorageAccess: true,
            homeDirectory: fixture.home,
            volumesDirectory: fixture.volumes,
            writable: false
        )

        let listing = try engine.list(path: "home/Documents")
        #expect(!listing.writable)

        #expect(throws: MacStorageError.readOnly) {
            _ = try engine.resolveWritableDirectory(path: "home/Documents")
        }
        #expect(throws: MacStorageError.readOnly) {
            _ = try engine.createDirectory(parentPath: "home/Documents", name: "NewFolder")
        }
    }

    @Test("Custom directory mode exposes dir/i roots only")
    func customDirectoryMode() throws {
        let fixture = try makeFixture()
        defer { try? FileManager.default.removeItem(at: fixture.base) }

        let docs = fixture.home.appendingPathComponent("Documents", isDirectory: true)
        let engine = MacStorageEngine(
            fullStorageAccess: false,
            homeDirectory: fixture.home,
            volumesDirectory: fixture.volumes,
            customDirectories: [docs],
            writable: true
        )

        let roots = try engine.list(path: nil)
        #expect(roots.entries.map(\.path) == ["dir/0"])
        #expect(roots.entries.map(\.name) == ["Documents"])

        let resolved = try engine.resolveReadableFile(path: "dir/0/alpha.txt")
        #expect(resolved.lastPathComponent == "alpha.txt")

        #expect(throws: MacStorageError.notFound) {
            _ = try engine.resolve("home/Documents/alpha.txt")
        }
    }
}
