import Foundation
import Testing
@testable import AirBridgeCore

private final class SearchCacheClockBox: @unchecked Sendable {
    private let lock = NSLock()
    private var current: Date

    init(_ date: Date) {
        current = date
    }

    var now: Date {
        get {
            lock.lock()
            defer { lock.unlock() }
            return current
        }
        set {
            lock.lock()
            current = newValue
            lock.unlock()
        }
    }

    func advance(by interval: TimeInterval) {
        lock.lock()
        current = current.addingTimeInterval(interval)
        lock.unlock()
    }
}

@Suite("File search engine")
struct FileSearchEngineTests {
    @Test("Parser extracts keywords, extension, recency and send intent")
    func parserNaturalLanguageResumeRequest() throws {
        let fixedDate = Date(timeIntervalSince1970: 1_800_000_000)
        let parsed = NaturalFileQuery.parse(
            "Hey could you please find my resume pdf from last week and send it over to my phone via AirBridge",
            now: fixedDate
        )

        #expect(parsed.keywords == ["resume"])
        #expect(parsed.extensions == ["pdf"])
        #expect(parsed.wantsSendIntent == true)
        #expect(parsed.modifiedAfter == fixedDate.addingTimeInterval(-7 * 24 * 3600))
    }

    @Test("Parser extracts image extensions and today's recency for screenshots")
    func parserScreenshotsFromToday() throws {
        let fixedDate = Date(timeIntervalSince1970: 1_800_000_000)
        let parsed = NaturalFileQuery.parse("screenshots from today", now: fixedDate)

        #expect(parsed.keywords.isEmpty)
        #expect(parsed.extensions.contains("png"))
        #expect(parsed.extensions.contains("jpg"))
        #expect(parsed.extensions == ["png", "jpg", "jpeg", "heic", "webp", "gif"])
        let modifiedAfter = try #require(parsed.modifiedAfter)
        #expect(abs(modifiedAfter.timeIntervalSince(fixedDate.addingTimeInterval(-24 * 3600))) < 1)
    }

    @Test("Parser handles a direct filename extension")
    func parserDirectExtensionHandling() throws {
        let fixedDate = Date(timeIntervalSince1970: 1_800_000_000)
        let parsed = NaturalFileQuery.parse("budget.xlsx", now: fixedDate)

        #expect(parsed.keywords == ["budget"])
        #expect(parsed.extensions == ["xlsx"])
        #expect(parsed.modifiedAfter == nil)
        #expect(parsed.wantsSendIntent == false)
    }

    @Test("Ranking prefers an exact stem match and filters by extension")
    func rankingPrefersExactStemMatch() throws {
        let root = try makeTemporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }

        _ = try writeFile(named: "resume.pdf", in: root)
        _ = try writeFile(named: "old_resume_draft.pdf", in: root)
        _ = try writeFile(named: "notes.txt", in: root)

        let results = LocalFileSearcher.search(
            query: "resume pdf",
            in: [root],
            limit: 10,
            useSpotlight: false
        )

        #expect(results.first?.name == "resume.pdf")
        #expect(!results.contains { $0.name == "notes.txt" })
        #expect(results.allSatisfy { $0.url.pathExtension.lowercased() == "pdf" })
    }

    @Test("Recency filter excludes files older than the requested window")
    func recencyFilterExcludesOldFiles() throws {
        let root = try makeTemporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }

        let now = Date()
        _ = try writeFile(named: "resume.pdf", in: root)
        let oldFile = try writeFile(named: "old_resume.pdf", in: root)
        try FileManager.default.setAttributes(
            [.modificationDate: now.addingTimeInterval(-30 * 24 * 3600)],
            ofItemAtPath: oldFile.path
        )

        let results = LocalFileSearcher.search(
            query: "resume from last week",
            in: [root],
            limit: 10,
            now: now,
            useSpotlight: false
        )

        #expect(results.contains { $0.name == "resume.pdf" })
        #expect(!results.contains { $0.name == "old_resume.pdf" })
    }

    @Test("Filler-only queries return no results")
    func fillerOnlyQueriesReturnNoResults() throws {
        let root = try makeTemporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }

        _ = try writeFile(named: "item.txt", in: root)
        _ = try writeFile(named: "memo.pdf", in: root)
        _ = try writeFile(named: "todo.md", in: root)

        #expect(
            LocalFileSearcher.search(query: "send it to me", in: [root], useSpotlight: false).isEmpty
        )
        #expect(
            LocalFileSearcher.search(
                query: "hey could you please find my file",
                in: [root],
                useSpotlight: false
            ).isEmpty
        )
    }

    @Test("Hidden and sensitive files are never returned")
    func sensitiveAndHiddenFilesAreExcluded() throws {
        let root = try makeTemporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }

        let safeFile = try writeFile(named: "resume.pdf", in: root)
        let sensitiveFiles = [
            try writeFile(named: ".env", in: root),
            try writeFile(named: "id_rsa", in: root),
            try writeFile(named: "server.pem", in: root),
            try writeFile(named: ".ssh/resume.pdf", in: root),
            try writeFile(named: "node_modules/resume.pdf", in: root),
            try writeFile(named: "resume.pem", in: root)
        ]

        #expect(LocalFileSearcher.isSafeCandidate(safeFile, within: [root]) != nil)
        for file in sensitiveFiles {
            #expect(
                LocalFileSearcher.isSafeCandidate(file, within: [root]) == nil,
                "expected \(file.lastPathComponent) to be unsafe"
            )
        }

        let results = LocalFileSearcher.search(
            query: "resume pdf",
            in: [root],
            limit: 10,
            useSpotlight: false
        )
        #expect(results.map(\.name) == ["resume.pdf"])
    }

    @Test("A symlink pointing outside the root is excluded")
    func symlinkPointingOutsideRootIsExcluded() throws {
        let root = try makeTemporaryRoot()
        defer { try? FileManager.default.removeItem(at: root) }
        let outsideRoot = try makeTemporaryRoot()
        defer { try? FileManager.default.removeItem(at: outsideRoot) }

        _ = try writeFile(named: "resume.pdf", in: root)
        let outsideFile = try writeFile(named: "outside_resume.pdf", in: outsideRoot)
        let link = root.appendingPathComponent("linked_resume.pdf")
        try FileManager.default.createSymbolicLink(at: link, withDestinationURL: outsideFile)

        #expect(LocalFileSearcher.isSafeCandidate(link, within: [root]) == nil)
        #expect(LocalFileSearcher.isSafeCandidate(outsideFile, within: [root]) == nil)

        let results = LocalFileSearcher.search(
            query: "resume pdf",
            in: [root],
            limit: 10,
            useSpotlight: false
        )
        #expect(results.map(\.name) == ["resume.pdf"])
        #expect(!results.contains { $0.name == "linked_resume.pdf" })
    }

    @Test("Result cache resolves stored ids until they expire")
    func resultCacheExpiry() throws {
        let box = SearchCacheClockBox(Date(timeIntervalSince1970: 1_800_000_000))
        let cache = SearchResultCache(ttl: 600, capacity: 2, clock: { box.now })
        let url = URL(fileURLWithPath: "/tmp/resume.pdf")

        let resultId = cache.store(url: url)
        #expect(cache.resolve(resultId: resultId) == url)
        #expect(cache.count == 1)

        box.advance(by: 601)
        #expect(cache.resolve(resultId: resultId) == nil)
        #expect(cache.count == 0)
    }

    @Test("Result cache evicts the oldest entry beyond capacity")
    func resultCacheEvictsOldestBeyondCapacity() throws {
        let box = SearchCacheClockBox(Date(timeIntervalSince1970: 1_800_000_000))
        let cache = SearchResultCache(ttl: 600, capacity: 2, clock: { box.now })
        let first = URL(fileURLWithPath: "/tmp/first.pdf")
        let second = URL(fileURLWithPath: "/tmp/second.pdf")
        let third = URL(fileURLWithPath: "/tmp/third.pdf")

        let firstId = cache.store(url: first)
        let secondId = cache.store(url: second)
        let thirdId = cache.store(url: third)

        #expect(cache.count == 2)
        #expect(cache.resolve(resultId: firstId) == nil)
        #expect(cache.resolve(resultId: secondId) == second)
        #expect(cache.resolve(resultId: thirdId) == third)
    }

    @Test("Result cache resolves unknown ids to nil")
    func resultCacheUnknownId() throws {
        let box = SearchCacheClockBox(Date(timeIntervalSince1970: 1_800_000_000))
        let cache = SearchResultCache(ttl: 600, capacity: 2, clock: { box.now })

        _ = cache.store(url: URL(fileURLWithPath: "/tmp/resume.pdf"))
        #expect(cache.resolve(resultId: UUID()) == nil)
    }

    private func makeTemporaryRoot() throws -> URL {
        let root = FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        return root
    }

    private func writeFile(named name: String, in root: URL) throws -> URL {
        let url = root.appendingPathComponent(name)
        try FileManager.default.createDirectory(
            at: url.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        try Data([UInt8]("test".utf8)).write(to: url)
        return url
    }
}
