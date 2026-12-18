import Foundation

import AirBridgeCore

enum TestSupport {
    /// Repository root derived from this file's location: macos/Tests/AirBridgeCoreTests/<file>.
    static var repoRoot: URL {
        URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent() // AirBridgeCoreTests
            .deletingLastPathComponent() // Tests
            .deletingLastPathComponent() // macos
            .deletingLastPathComponent() // repository root
    }

    static var vectorsDirectory: URL {
        repoRoot.appendingPathComponent("protocol/schemas/vectors")
    }

    static func loadJSON<T: Decodable>(_ type: T.Type, named name: String) throws -> T {
        let url = vectorsDirectory.appendingPathComponent(name)
        let data = try Data(contentsOf: url)
        return try JSONDecoder().decode(T.self, from: data)
    }
}

/// Deterministic, thread-safe clock for expiry tests.
final class ManualClock: @unchecked Sendable {
    private let lock = NSLock()
    private var date: Date

    init(_ date: Date = Date(timeIntervalSince1970: 1_800_000_000)) {
        self.date = date
    }

    var now: Date {
        get {
            lock.lock()
            defer { lock.unlock() }
            return date
        }
        set {
            lock.lock()
            date = newValue
            lock.unlock()
        }
    }

    func advance(by interval: TimeInterval) {
        lock.lock()
        date = date.addingTimeInterval(interval)
        lock.unlock()
    }
}

// MARK: - Vector file shapes
struct PairingVectorFile: Decodable {
    struct Vector: Decodable {
        struct Expected: Decodable {
            let v: Int
            let id: String
            let name: String
            let host: String
            let port: Int
            let fp: String
            let token: String
        }

        let name: String
        let uri: String
        let valid: Bool
        let expected: Expected?
        let error: String?
    }

    let protocolVersion: Int
    let vectors: [Vector]
}

struct ControlVectorFile: Decodable {
    struct Vector: Decodable {
        let name: String
        let type: String
        let envelope: AirBridgeCore.ControlEnvelope
        let canonical: String
    }

    let protocolVersion: Int
    let vectors: [Vector]
}

struct OtpVectorFile: Decodable {
    struct Case: Decodable {
        let name: String
        let text: String
        let expected: String?
    }

    let protocolVersion: Int
    let cases: [Case]
}
