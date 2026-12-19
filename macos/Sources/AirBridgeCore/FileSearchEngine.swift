import Foundation
import UniformTypeIdentifiers

// MARK: - Natural-language query parser

public struct NaturalFileQuery: Equatable, Sendable {
    public var keywords: [String]
    public var extensions: Set<String>
    public var modifiedAfter: Date?
    public var wantsSendIntent: Bool

    public init(
        keywords: [String],
        extensions: Set<String> = [],
        modifiedAfter: Date? = nil,
        wantsSendIntent: Bool = false
    ) {
        self.keywords = keywords
        self.extensions = extensions
        self.modifiedAfter = modifiedAfter
        self.wantsSendIntent = wantsSendIntent
    }

    private static let fillerWords: Set<String> = [
        "hey", "could", "you", "please", "find", "search", "for", "this", "my",
        "local", "mac", "macbook", "file", "files", "from", "and", "send", "me",
        "it", "over", "to", "phone", "via", "airbridge", "the", "a", "an", "in",
        "on", "get", "fetch", "grab", "called", "named", "show", "recent"
    ]

    private static let sendIntentWords: Set<String> = [
        "send", "fetch", "grab", "over"
    ]

    private static let timeFillerWords: Set<String> = [
        "today", "yesterday", "last", "this", "week", "month"
    ]

    private static let extensionSynonyms: [String: [String]] = [
        "pdf": ["pdf"],
        "pdfs": ["pdf"],
        "video": ["mp4", "mov", "mkv", "m4v", "webm", "avi"],
        "videos": ["mp4", "mov", "mkv", "m4v", "webm", "avi"],
        "movie": ["mp4", "mov", "mkv", "m4v", "webm", "avi"],
        "movies": ["mp4", "mov", "mkv", "m4v", "webm", "avi"],
        "clip": ["mp4", "mov", "mkv", "m4v", "webm", "avi"],
        "clips": ["mp4", "mov", "mkv", "m4v", "webm", "avi"],
        "photo": ["png", "jpg", "jpeg", "heic", "webp", "gif"],
        "photos": ["png", "jpg", "jpeg", "heic", "webp", "gif"],
        "image": ["png", "jpg", "jpeg", "heic", "webp", "gif"],
        "images": ["png", "jpg", "jpeg", "heic", "webp", "gif"],
        "picture": ["png", "jpg", "jpeg", "heic", "webp", "gif"],
        "pictures": ["png", "jpg", "jpeg", "heic", "webp", "gif"],
        "screenshot": ["png", "jpg", "jpeg", "heic", "webp", "gif"],
        "screenshots": ["png", "jpg", "jpeg", "heic", "webp", "gif"],
        "doc": ["doc", "docx", "pages", "rtf", "txt", "md"],
        "docs": ["doc", "docx", "pages", "rtf", "txt", "md"],
        "document": ["doc", "docx", "pages", "rtf", "txt", "md"],
        "documents": ["doc", "docx", "pages", "rtf", "txt", "md"],
        "word": ["doc", "docx", "pages", "rtf", "txt", "md"],
        "excel": ["xls", "xlsx", "numbers", "csv", "tsv"],
        "sheet": ["xls", "xlsx", "numbers", "csv", "tsv"],
        "sheets": ["xls", "xlsx", "numbers", "csv", "tsv"],
        "spreadsheet": ["xls", "xlsx", "numbers", "csv", "tsv"],
        "spreadsheets": ["xls", "xlsx", "numbers", "csv", "tsv"],
        "csv": ["csv"],
        "slides": ["ppt", "pptx", "key"],
        "slide": ["ppt", "pptx", "key"],
        "ppt": ["ppt", "pptx", "key"],
        "pptx": ["ppt", "pptx", "key"],
        "presentation": ["ppt", "pptx", "key"],
        "presentations": ["ppt", "pptx", "key"],
        "keynote": ["ppt", "pptx", "key"],
        "audio": ["mp3", "m4a", "wav", "aac", "flac", "ogg"],
        "music": ["mp3", "m4a", "wav", "aac", "flac", "ogg"],
        "recording": ["mp3", "m4a", "wav", "aac", "flac", "ogg"],
        "recordings": ["mp3", "m4a", "wav", "aac", "flac", "ogg"],
        "voice": ["mp3", "m4a", "wav", "aac", "flac", "ogg"],
        "zip": ["zip", "tar", "gz", "7z", "rar"],
        "archive": ["zip", "tar", "gz", "7z", "rar"],
        "archives": ["zip", "tar", "gz", "7z", "rar"]
    ]

    public static func parse(_ raw: String, now: Date = Date()) -> NaturalFileQuery {
        let lower = raw.lowercased()
        let rawPieces = lower.split(whereSeparator: { $0.isWhitespace })
            .map { trimOuterPunctuation(String($0)) }
            .filter { !$0.isEmpty }

        let alphaWords = lower
            .components(separatedBy: CharacterSet.alphanumerics.inverted)
            .filter { !$0.isEmpty }

        let wantsSendIntent = alphaWords.contains { sendIntentWords.contains($0) }

        let normalizedPhrase = alphaWords.joined(separator: " ")
        var modifiedAfter: Date?
        var stripTimeTokens = false
        if containsPhrase(normalizedPhrase, "last month") || containsPhrase(normalizedPhrase, "this month") {
            modifiedAfter = now.addingTimeInterval(-31 * 24 * 3600)
            stripTimeTokens = true
        } else if containsPhrase(normalizedPhrase, "last week") || containsPhrase(normalizedPhrase, "this week") {
            modifiedAfter = now.addingTimeInterval(-7 * 24 * 3600)
            stripTimeTokens = true
        } else if alphaWords.contains("yesterday") {
            modifiedAfter = now.addingTimeInterval(-48 * 3600)
            stripTimeTokens = true
        } else if alphaWords.contains("today") {
            modifiedAfter = now.addingTimeInterval(-24 * 3600)
            stripTimeTokens = true
        } else if alphaWords.contains("month") {
            modifiedAfter = now.addingTimeInterval(-31 * 24 * 3600)
            stripTimeTokens = true
        } else if alphaWords.contains("week") {
            modifiedAfter = now.addingTimeInterval(-7 * 24 * 3600)
            stripTimeTokens = true
        }

        var extensions = Set<String>()
        var keywords: [String] = []
        var seenKeywords = Set<String>()

        func appendKeyword(_ candidate: String) {
            let clean = candidate.trimmingCharacters(in: CharacterSet.alphanumerics.inverted)
            guard !clean.isEmpty else { return }
            guard !fillerWords.contains(clean) else { return }
            guard !stripTimeTokens || !timeFillerWords.contains(clean) else { return }
            guard seenKeywords.insert(clean).inserted else { return }
            keywords.append(clean)
        }

        for piece in rawPieces {
            if piece.hasPrefix("."), piece.count >= 2 {
                let ext = String(piece.dropFirst())
                if isExtensionToken(ext) {
                    extensions.insert(ext)
                    continue
                }
            }

            if let dotIndex = piece.lastIndex(of: "."), dotIndex != piece.startIndex {
                let stem = String(piece[..<dotIndex])
                let ext = String(piece[piece.index(after: dotIndex)...])
                if isExtensionToken(ext), ext.count <= 6 {
                    extensions.insert(ext)
                    for sub in stem.components(separatedBy: CharacterSet.alphanumerics.inverted) {
                        appendKeyword(sub)
                    }
                    continue
                }
            }

            let subTokens = piece.components(separatedBy: CharacterSet.alphanumerics.inverted)
                .filter { !$0.isEmpty }
            for token in subTokens {
                if let mapped = extensionSynonyms[token] {
                    extensions.formUnion(mapped)
                    continue
                }
                appendKeyword(token)
            }
        }

        return NaturalFileQuery(
            keywords: keywords,
            extensions: extensions,
            modifiedAfter: modifiedAfter,
            wantsSendIntent: wantsSendIntent
        )
    }

    private static func trimOuterPunctuation(_ value: String) -> String {
        var start = value.startIndex
        var end = value.endIndex
        while start < end {
            let ch = value[start]
            if ch == "." || ch.isLetter || ch.isNumber {
                break
            }
            start = value.index(after: start)
        }
        while end > start {
            let prev = value.index(before: end)
            let ch = value[prev]
            if ch.isLetter || ch.isNumber {
                break
            }
            end = prev
        }
        return String(value[start..<end])
    }

    private static func containsPhrase(_ normalized: String, _ phrase: String) -> Bool {
        let padded = " \(normalized) "
        return padded.contains(" \(phrase) ")
    }

    private static func isExtensionToken(_ value: String) -> Bool {
        guard (1...10).contains(value.count) else { return false }
        return value.unicodeScalars.allSatisfy { scalar in
            (0x30...0x39).contains(scalar.value) || (0x61...0x7A).contains(scalar.value)
        }
    }
}

// MARK: - Search match model

public struct LocalFileSearchMatch: Equatable, Sendable {
    public var url: URL
    public var name: String
    public var folder: String
    public var size: Int64
    public var modifiedAt: Int64
    public var mime: String?
    public var score: Int

    public init(
        url: URL,
        name: String,
        folder: String,
        size: Int64,
        modifiedAt: Int64,
        mime: String?,
        score: Int
    ) {
        self.url = url
        self.name = name
        self.folder = folder
        self.size = size
        self.modifiedAt = modifiedAt
        self.mime = mime
        self.score = score
    }
}

// MARK: - Safe local file searcher

public enum LocalFileSearcher {
    private static let maxWalkDepth = 4
    private static let maxWalkEntries = 5_000
    private static let spotlightTimeoutSeconds: TimeInterval = 3.0
    private static let maxSpotlightOutputBytes = 256 * 1024

    private static let excludedDirectoryNames: Set<String> = [
        "node_modules", ".git", ".build", "deriveddata"
    ]

    private static let sensitiveExactNames: Set<String> = [
        "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa", ".env",
        "keychain", "credentials", "secrets"
    ]

    private static let sensitiveSubstrings: [String] = [
        "id_rsa", "id_ed25519", ".env", "keychain", "credentials", "secrets"
    ]

    private static let sensitiveExtensions: Set<String> = [
        "pem", "p12", "key", "pfx", "jks", "keystore", "kdbx", "keychain", "keychain-db"
    ]

    /// Validates that `url` resolves strictly inside one of `roots`, is a regular file,
    /// contains no hidden or excluded path components, and does not match sensitive names/extensions.
    public static func isSafeCandidate(_ url: URL, within roots: [URL]) -> URL? {
        guard !roots.isEmpty else { return nil }
        let resolved = url.resolvingSymlinksInPath().standardizedFileURL
        let resolvedPath = resolved.path

        var matchedRoot: URL?
        for root in roots {
            let resolvedRoot = root.resolvingSymlinksInPath().standardizedFileURL
            let rootPath = resolvedRoot.path
            let prefix = rootPath.hasSuffix("/") ? rootPath : rootPath + "/"
            if resolvedPath.hasPrefix(prefix), resolvedPath.count > prefix.count {
                matchedRoot = resolvedRoot
                break
            }
        }
        guard let root = matchedRoot else { return nil }

        let rootPrefix = root.path.hasSuffix("/") ? root.path : root.path + "/"
        let relativePath = String(resolvedPath.dropFirst(rootPrefix.count))
        let components = relativePath.split(separator: "/").map(String.init)
        guard !components.isEmpty else { return nil }

        for component in components {
            if component.hasPrefix(".") { return nil }
            if excludedDirectoryNames.contains(component.lowercased()) { return nil }
        }

        let originalName = url.lastPathComponent
        if originalName.hasPrefix(".") { return nil }

        if isSensitiveFileName(resolved.lastPathComponent) || isSensitiveFileName(originalName) {
            return nil
        }

        guard let values = try? resolved.resourceValues(forKeys: [.isRegularFileKey, .isDirectoryKey]),
              values.isRegularFile == true,
              values.isDirectory != true
        else { return nil }

        return resolved
    }

    public static func search(
        query rawQuery: String,
        in roots: [URL],
        limit: Int = 10,
        now: Date = Date(),
        useSpotlight: Bool = true
    ) -> [LocalFileSearchMatch] {
        let clampedLimit = max(1, min(limit, 25))
        let trimmed = rawQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !roots.isEmpty else { return [] }

        let parsed = NaturalFileQuery.parse(trimmed, now: now)
        if parsed.keywords.isEmpty && parsed.extensions.isEmpty && parsed.modifiedAfter == nil {
            return []
        }
        let effectiveKeywords = parsed.keywords

        guard !effectiveKeywords.isEmpty || !parsed.extensions.isEmpty || parsed.modifiedAfter != nil else {
            return []
        }

        let resolvedRoots = roots.map { $0.resolvingSymlinksInPath().standardizedFileURL }
        let homeURL = FileManager.default.homeDirectoryForCurrentUser.resolvingSymlinksInPath().standardizedFileURL

        var candidatesByPath: [String: (url: URL, fromSpotlight: Bool)] = [:]

        if useSpotlight {
            let spotlightURLs = runSpotlight(
                keywords: effectiveKeywords,
                extensions: parsed.extensions,
                in: resolvedRoots
            )
            for url in spotlightURLs {
                if let safe = isSafeCandidate(url, within: resolvedRoots) {
                    candidatesByPath[safe.path] = (url: safe, fromSpotlight: true)
                }
            }
        }

        let walkedURLs = walkDirectories(roots: resolvedRoots)
        for url in walkedURLs {
            if let safe = isSafeCandidate(url, within: resolvedRoots) {
                if candidatesByPath[safe.path] == nil {
                    candidatesByPath[safe.path] = (url: safe, fromSpotlight: false)
                }
            }
        }

        var matches: [LocalFileSearchMatch] = []
        matches.reserveCapacity(min(candidatesByPath.count, 32))

        for entry in candidatesByPath.values {
            guard let values = try? entry.url.resourceValues(
                forKeys: [.fileSizeKey, .contentModificationDateKey, .isRegularFileKey]
            ), values.isRegularFile == true else {
                continue
            }

            let modifiedDate = values.contentModificationDate ?? Date(timeIntervalSince1970: 0)
            if let cutoff = parsed.modifiedAfter, modifiedDate < cutoff {
                continue
            }

            let name = entry.url.lastPathComponent
            guard !name.isEmpty, name.utf8.count <= 255 else { continue }

            let ext = entry.url.pathExtension.lowercased()
            if !parsed.extensions.isEmpty && !parsed.extensions.contains(ext) {
                continue
            }

            guard let score = computeScore(
                name: name,
                keywords: effectiveKeywords,
                extensions: parsed.extensions,
                fromSpotlight: entry.fromSpotlight
            ) else {
                continue
            }

            let folder = formatFolder(for: entry.url, roots: resolvedRoots, home: homeURL)
            let size = Int64(max(0, min(Int64(values.fileSize ?? 0), ProtocolLimits.maxSafeInteger)))
            let modifiedMs = Int64(
                max(
                    0,
                    min(
                        Int64((modifiedDate.timeIntervalSince1970 * 1000).rounded(.down)),
                        ProtocolLimits.maxSafeInteger
                    )
                )
            )
            let mime: String?
            if !ext.isEmpty,
               let preferred = UTType(filenameExtension: ext)?.preferredMIMEType,
               !preferred.isEmpty,
               preferred.utf8.count <= 128 {
                mime = preferred
            } else {
                mime = nil
            }

            matches.append(
                LocalFileSearchMatch(
                    url: entry.url,
                    name: name,
                    folder: folder,
                    size: size,
                    modifiedAt: modifiedMs,
                    mime: mime,
                    score: score
                )
            )
        }

        matches.sort { lhs, rhs in
            if lhs.score != rhs.score { return lhs.score > rhs.score }
            if lhs.modifiedAt != rhs.modifiedAt { return lhs.modifiedAt > rhs.modifiedAt }
            return lhs.name.localizedStandardCompare(rhs.name) == .orderedAscending
        }

        return Array(matches.prefix(clampedLimit))
    }

    // MARK: - Scoring

    private static func computeScore(
        name: String,
        keywords: [String],
        extensions: Set<String>,
        fromSpotlight: Bool
    ) -> Int? {
        let nameLower = name.lowercased()
        let stemLower = URL(fileURLWithPath: name).deletingPathExtension().lastPathComponent.lowercased()
        let nameTokens = Set(
            stemLower
                .components(separatedBy: CharacterSet.alphanumerics.inverted)
                .filter { !$0.isEmpty }
        )

        var score: Int
        if keywords.isEmpty {
            score = 200
        } else {
            let phrase = keywords.joined(separator: " ")
            if nameLower == phrase || stemLower == phrase {
                score = 1_000
            } else {
                let matchedCount = keywords.filter { nameLower.contains($0) }.count
                if matchedCount == keywords.count {
                    if stemLower.hasPrefix(phrase) || nameLower.hasPrefix(keywords[0]) {
                        score = 650
                    } else {
                        score = 500
                    }
                    if keywords.allSatisfy({ nameTokens.contains($0) }) {
                        score += 100
                    }
                } else if matchedCount > 0 {
                    score = 150 * matchedCount
                } else if fromSpotlight {
                    score = 50
                } else {
                    return nil
                }
            }
        }

        if !extensions.isEmpty {
            score += 20
        }
        return score
    }

    // MARK: - Security & formatting helpers

    private static func isSensitiveFileName(_ name: String) -> Bool {
        let lower = name.lowercased()
        if sensitiveExactNames.contains(lower) { return true }
        for needle in sensitiveSubstrings where lower.contains(needle) {
            return true
        }
        let ext = URL(fileURLWithPath: lower).pathExtension
        if !ext.isEmpty, sensitiveExtensions.contains(ext) {
            return true
        }
        return false
    }

    private static func formatFolder(for fileURL: URL, roots: [URL], home: URL) -> String {
        let dirPath = fileURL.deletingLastPathComponent().standardizedFileURL.path
        let homePrefix = home.path.hasSuffix("/") ? home.path : home.path + "/"
        var display: String
        if dirPath == home.path {
            display = "~"
        } else if dirPath.hasPrefix(homePrefix) {
            display = String(dirPath.dropFirst(homePrefix.count))
        } else if let root = roots.first(where: {
            let prefix = $0.path.hasSuffix("/") ? $0.path : $0.path + "/"
            return dirPath == $0.path || dirPath.hasPrefix(prefix)
        }) {
            let rootName = root.lastPathComponent.isEmpty ? "/" : root.lastPathComponent
            if dirPath == root.path {
                display = rootName
            } else {
                let prefix = root.path.hasSuffix("/") ? root.path : root.path + "/"
                let relative = String(dirPath.dropFirst(prefix.count))
                display = relative.isEmpty ? rootName : "\(rootName)/\(relative)"
            }
        } else {
            display = fileURL.deletingLastPathComponent().lastPathComponent
        }
        if display.isEmpty { display = "/" }
        return truncateUTF8(display, maxBytes: 256)
    }

    private static func truncateUTF8(_ value: String, maxBytes: Int) -> String {
        guard value.utf8.count > maxBytes else { return value }
        var bytes = 0
        var endIndex = value.startIndex
        for index in value.indices {
            let scalarBytes = value[index].utf8.count
            if bytes + scalarBytes > maxBytes { break }
            bytes += scalarBytes
            endIndex = value.index(after: index)
        }
        return String(value[..<endIndex])
    }

    // MARK: - Spotlight (/usr/bin/mdfind)

    private static func runSpotlight(
        keywords: [String],
        extensions: Set<String>,
        in roots: [URL]
    ) -> [URL] {
        guard let predicate = buildMDQueryPredicate(keywords: keywords, extensions: extensions) else {
            return []
        }

        let mdfindURL = URL(fileURLWithPath: "/usr/bin/mdfind")
        guard FileManager.default.isExecutableFile(atPath: mdfindURL.path) else {
            return []
        }

        var args: [String] = []
        for root in roots where FileManager.default.fileExists(atPath: root.path) {
            args.append("-onlyin")
            args.append(root.path)
        }
        guard !args.isEmpty else { return [] }
        args.append(predicate)

        let process = Process()
        process.executableURL = mdfindURL
        process.arguments = args

        let pipe = Pipe()
        process.standardOutput = pipe
        process.standardError = FileHandle.nullDevice

        final class OutputBuffer: @unchecked Sendable {
            private let lock = NSLock()
            private var data = Data()
            private var eofSignaled = false
            private let maxBytes: Int

            init(maxBytes: Int) {
                self.maxBytes = maxBytes
            }

            func append(_ chunk: Data) {
                lock.lock()
                if data.count < maxBytes {
                    let remaining = maxBytes - data.count
                    data.append(chunk.prefix(remaining))
                }
                lock.unlock()
            }

            /// Returns `true` exactly once, the first time EOF is reported.
            func markEOF() -> Bool {
                lock.lock()
                defer { lock.unlock() }
                if eofSignaled { return false }
                eofSignaled = true
                return true
            }

            func snapshot() -> Data {
                lock.lock()
                defer { lock.unlock() }
                return data
            }
        }

        let buffer = OutputBuffer(maxBytes: maxSpotlightOutputBytes)
        let readHandle = pipe.fileHandleForReading
        let exitSemaphore = DispatchSemaphore(value: 0)
        let eofSemaphore = DispatchSemaphore(value: 0)

        readHandle.readabilityHandler = { handle in
            let chunk = handle.availableData
            if chunk.isEmpty {
                if buffer.markEOF() {
                    eofSemaphore.signal()
                }
                handle.readabilityHandler = nil
            } else {
                buffer.append(chunk)
            }
        }

        process.terminationHandler = { _ in
            exitSemaphore.signal()
        }

        do {
            try process.run()
        } catch {
            readHandle.readabilityHandler = nil
            return []
        }

        let waitResult = exitSemaphore.wait(timeout: .now() + spotlightTimeoutSeconds)
        if waitResult == .timedOut {
            process.terminate()
            _ = exitSemaphore.wait(timeout: .now() + 0.5)
        }
        _ = eofSemaphore.wait(timeout: .now() + 0.5)
        readHandle.readabilityHandler = nil
        try? readHandle.close()

        let output = String(decoding: buffer.snapshot(), as: UTF8.self)
        return output
            .split(whereSeparator: { $0.isNewline })
            .map { URL(fileURLWithPath: String($0)) }
    }

    private static func buildMDQueryPredicate(
        keywords: [String],
        extensions: Set<String>
    ) -> String? {
        var clauses: [String] = []

        for keyword in keywords {
            let escaped = escapeMDQueryString(keyword)
            guard !escaped.isEmpty else { continue }
            clauses.append("(kMDItemFSName == \"*\(escaped)*\"cd || kMDItemTextContent == \"*\(escaped)*\"cd)")
        }

        if !extensions.isEmpty {
            let extClauses = extensions.sorted().compactMap { ext -> String? in
                let escaped = escapeMDQueryString(ext)
                guard !escaped.isEmpty else { return nil }
                return "kMDItemFSName == \"*.\(escaped)\"c"
            }
            if !extClauses.isEmpty {
                clauses.append("(" + extClauses.joined(separator: " || ") + ")")
            }
        }

        guard !clauses.isEmpty else { return nil }
        return clauses.joined(separator: " && ")
    }

    private static func escapeMDQueryString(_ value: String) -> String {
        var result = ""
        result.reserveCapacity(value.count)
        for scalar in value.unicodeScalars {
            if scalar.value < 0x20 || scalar.value == 0x7F { continue }
            if scalar == "\\" || scalar == "\"" {
                result.append("\\")
            }
            result.unicodeScalars.append(scalar)
        }
        return result
    }

    // MARK: - Bounded directory walk

    private static func walkDirectories(roots: [URL]) -> [URL] {
        let fm = FileManager.default
        var results: [URL] = []
        var visitedEntries = 0
        let keys: [URLResourceKey] = [.isDirectoryKey, .isRegularFileKey, .isSymbolicLinkKey]

        for root in roots {
            guard visitedEntries < maxWalkEntries else { break }
            var stack: [(url: URL, depth: Int)] = [(root, 0)]
            while let current = stack.popLast(), visitedEntries < maxWalkEntries {
                guard let children = try? fm.contentsOfDirectory(
                    at: current.url,
                    includingPropertiesForKeys: keys,
                    options: []
                ) else { continue }

                for child in children {
                    guard visitedEntries < maxWalkEntries else { break }
                    visitedEntries += 1

                    let name = child.lastPathComponent
                    if name.hasPrefix(".") { continue }
                    if excludedDirectoryNames.contains(name.lowercased()) { continue }

                    let values = try? child.resourceValues(forKeys: Set(keys))
                    let isSymlink = values?.isSymbolicLink == true
                    let isDirectory = values?.isDirectory == true

                    if isDirectory && !isSymlink {
                        if current.depth + 1 < maxWalkDepth {
                            stack.append((child, current.depth + 1))
                        }
                    } else {
                        results.append(child)
                    }
                }
            }
        }

        return results
    }
}

// MARK: - Expiring opaque result cache

public final class SearchResultCache: @unchecked Sendable {
    private struct Entry {
        let id: UUID
        let url: URL
        let storedAt: Date
    }

    public let ttl: TimeInterval
    public let capacity: Int
    private let clock: @Sendable () -> Date
    private let lock = NSLock()
    private var entriesById: [UUID: Entry] = [:]
    private var insertionOrder: [UUID] = []

    public init(
        ttl: TimeInterval = 600,
        capacity: Int = 200,
        clock: @escaping @Sendable () -> Date = { Date() }
    ) {
        self.ttl = ttl
        self.capacity = max(1, capacity)
        self.clock = clock
    }

    public var count: Int {
        lock.lock()
        defer { lock.unlock() }
        pruneLocked(now: clock())
        return entriesById.count
    }

    public func store(url: URL) -> UUID {
        lock.lock()
        defer { lock.unlock() }
        let now = clock()
        pruneLocked(now: now)

        let id = UUID()
        entriesById[id] = Entry(id: id, url: url, storedAt: now)
        insertionOrder.append(id)

        while insertionOrder.count > capacity {
            let oldest = insertionOrder.removeFirst()
            entriesById.removeValue(forKey: oldest)
        }
        return id
    }

    public func resolve(resultId: UUID) -> URL? {
        lock.lock()
        defer { lock.unlock() }
        pruneLocked(now: clock())
        return entriesById[resultId]?.url
    }

    public func prune() {
        lock.lock()
        defer { lock.unlock() }
        pruneLocked(now: clock())
    }

    private func pruneLocked(now: Date) {
        let cutoff = now.addingTimeInterval(-ttl)
        var kept: [UUID] = []
        kept.reserveCapacity(insertionOrder.count)
        for id in insertionOrder {
            guard let entry = entriesById[id] else { continue }
            if entry.storedAt <= cutoff {
                entriesById.removeValue(forKey: id)
            } else {
                kept.append(id)
            }
        }
        insertionOrder = kept
    }
}
