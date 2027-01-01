import Foundation
import UniformTypeIdentifiers

public struct MacStorageRoot: Equatable, Sendable {
    public var id: String
    public var name: String
    public var url: URL
    public var writable: Bool

    public init(id: String, name: String, url: URL, writable: Bool) {
        self.id = id
        self.name = name
        self.url = url
        self.writable = writable
    }
}

public enum MacStorageError: Error, Equatable, Sendable, LocalizedError {
    case invalidPath
    case forbidden
    case notFound
    case notADirectory
    case notAFile
    case readOnly
    case ioFailure(String)

    public var errorDescription: String? {
        switch self {
        case .invalidPath:
            return "Invalid path"
        case .forbidden:
            return "Access to this path is blocked"
        case .notFound:
            return "Item not found"
        case .notADirectory:
            return "Path is not a directory"
        case .notAFile:
            return "Path is not a file"
        case .readOnly:
            return "Write access is disabled on this Mac"
        case .ioFailure(let message):
            return message.isEmpty ? "File operation failed" : message
        }
    }
}

public struct MacStorageEngine: Sendable {
    public static let maxListEntries = 500
    public static let maxVirtualPathBytes = 1024
    public static let maxEntryNameBytes = 255

    private static let blockedDirectoryNames: Set<String> = [
        ".ssh", ".gnupg", ".aws", ".kube"
    ]

    private static let blockedFileNames: Set<String> = [
        "id_rsa", "id_ed25519"
    ]

    private static let blockedExtensions: Set<String> = [
        "keychain-db", "p12", "pem"
    ]

    public let roots: [MacStorageRoot]
    public let writable: Bool

    public init(
        fullStorageAccess: Bool,
        homeDirectory: URL = FileManager.default.homeDirectoryForCurrentUser,
        volumesDirectory: URL = URL(fileURLWithPath: "/Volumes", isDirectory: true),
        customDirectories: [URL] = [],
        writable: Bool = true
    ) {
        self.writable = writable
        var builtRoots: [MacStorageRoot] = []

        if fullStorageAccess {
            let homeURL = homeDirectory.standardizedFileURL
            builtRoots.append(
                MacStorageRoot(id: "home", name: "Home", url: homeURL, writable: writable)
            )
            builtRoots.append(
                contentsOf: Self.discoverMountedVolumes(
                    in: volumesDirectory,
                    writable: writable
                )
            )
        } else {
            for (index, dir) in customDirectories.enumerated() {
                let standardized = dir.standardizedFileURL
                let name = standardized.lastPathComponent.isEmpty
                    ? standardized.path
                    : standardized.lastPathComponent
                builtRoots.append(
                    MacStorageRoot(
                        id: "dir/\(index)",
                        name: name,
                        url: standardized,
                        writable: writable
                    )
                )
            }
        }

        self.roots = builtRoots
    }

    // MARK: - Resolution

    public func resolve(_ virtualPath: String) throws -> (root: MacStorageRoot, url: URL) {
        let normalized = try validateVirtualPath(virtualPath)
        guard let (root, relativeComponents) = matchRoot(for: normalized) else {
            throw MacStorageError.notFound
        }

        if Self.isBlockedSensitivePath(relativeComponents: relativeComponents) {
            throw MacStorageError.forbidden
        }

        let resolvedRoot = root.url.resolvingSymlinksInPath().standardizedFileURL
        var candidateURL = root.url
        for component in relativeComponents {
            candidateURL = candidateURL.appendingPathComponent(component)
        }
        let resolvedCandidate = candidateURL.resolvingSymlinksInPath().standardizedFileURL

        guard Self.isContained(resolvedCandidate, within: resolvedRoot) else {
            throw MacStorageError.forbidden
        }

        let resolvedRelative = Self.relativeComponents(of: resolvedCandidate, from: resolvedRoot)
        if Self.isBlockedSensitivePath(relativeComponents: resolvedRelative) {
            throw MacStorageError.forbidden
        }

        return (root: root, url: resolvedCandidate)
    }

    // MARK: - Operations

    public func list(
        path: String?,
        includeHidden: Bool = false
    ) throws -> (path: String, entries: [FsEntry], writable: Bool) {
        guard let rawPath = path, !rawPath.isEmpty else {
            let rootEntries = roots.compactMap { root -> FsEntry? in
                guard root.id.utf8.count <= Self.maxVirtualPathBytes,
                      !root.name.isEmpty,
                      root.name.utf8.count <= Self.maxEntryNameBytes
                else { return nil }
                return FsEntry(
                    path: root.id,
                    name: root.name,
                    isDirectory: true,
                    size: 0,
                    modifiedAt: Self.modifiedMillis(at: root.url)
                )
            }
            return (path: "", entries: Array(rootEntries.prefix(Self.maxListEntries)), writable: false)
        }

        let normalizedPath = try validateVirtualPath(rawPath)
        let (root, dirURL) = try resolve(normalizedPath)
        let fm = FileManager.default

        var isDirObjC: ObjCBool = false
        guard fm.fileExists(atPath: dirURL.path, isDirectory: &isDirObjC) else {
            throw MacStorageError.notFound
        }
        guard isDirObjC.boolValue else {
            throw MacStorageError.notADirectory
        }

        let keys: [URLResourceKey] = [
            .isDirectoryKey,
            .isRegularFileKey,
            .fileSizeKey,
            .contentModificationDateKey,
            .isSymbolicLinkKey,
            .isHiddenKey
        ]
        let options: FileManager.DirectoryEnumerationOptions = includeHidden ? [] : [.skipsHiddenFiles]
        let children: [URL]
        do {
            children = try fm.contentsOfDirectory(
                at: dirURL,
                includingPropertiesForKeys: keys,
                options: options
            )
        } catch let error as NSError {
            if error.domain == NSCocoaErrorDomain && error.code == NSFileReadNoPermissionError {
                throw MacStorageError.forbidden
            }
            throw MacStorageError.ioFailure(error.localizedDescription)
        }

        let resolvedRoot = root.url.resolvingSymlinksInPath().standardizedFileURL
        let parentRelative = Self.relativeComponents(of: dirURL, from: resolvedRoot)
        var entries: [FsEntry] = []
        entries.reserveCapacity(min(children.count, Self.maxListEntries))

        for child in children {
            let name = child.lastPathComponent
            guard !name.isEmpty, name.utf8.count <= Self.maxEntryNameBytes else { continue }
            if !includeHidden && name.hasPrefix(".") { continue }

            let childRelative = parentRelative + [name]
            if Self.isBlockedSensitivePath(relativeComponents: childRelative) { continue }

            let entryPath = "\(normalizedPath)/\(name)"
            guard entryPath.utf8.count <= Self.maxVirtualPathBytes else { continue }

            let childValues = try? child.resourceValues(forKeys: Set(keys))
            let isSymlink = childValues?.isSymbolicLink == true
            let infoURL: URL
            let isDirectory: Bool
            let size: Int64
            let modifiedDate: Date?

            if isSymlink {
                let resolvedChild = child.resolvingSymlinksInPath().standardizedFileURL
                guard Self.isContained(resolvedChild, within: resolvedRoot) else { continue }
                let resolvedChildRelative = Self.relativeComponents(of: resolvedChild, from: resolvedRoot)
                if Self.isBlockedSensitivePath(relativeComponents: resolvedChildRelative) { continue }
                infoURL = resolvedChild
                let targetValues = try? resolvedChild.resourceValues(
                    forKeys: [.isDirectoryKey, .fileSizeKey, .contentModificationDateKey]
                )
                isDirectory = targetValues?.isDirectory == true
                size = isDirectory ? 0 : Self.clampedSize(targetValues?.fileSize)
                modifiedDate = targetValues?.contentModificationDate ?? childValues?.contentModificationDate
            } else {
                infoURL = child
                isDirectory = childValues?.isDirectory == true
                size = isDirectory ? 0 : Self.clampedSize(childValues?.fileSize)
                modifiedDate = childValues?.contentModificationDate
            }

            let mime = isDirectory ? nil : Self.inferMime(for: infoURL)
            entries.append(
                FsEntry(
                    path: entryPath,
                    name: name,
                    isDirectory: isDirectory,
                    size: size,
                    modifiedAt: Self.clampedMillis(modifiedDate),
                    mime: mime
                )
            )
        }

        entries.sort { lhs, rhs in
            if lhs.isDirectory != rhs.isDirectory {
                return lhs.isDirectory && !rhs.isDirectory
            }
            let cmp = lhs.name.localizedCaseInsensitiveCompare(rhs.name)
            if cmp != .orderedSame {
                return cmp == .orderedAscending
            }
            return lhs.name < rhs.name
        }

        return (
            path: normalizedPath,
            entries: Array(entries.prefix(Self.maxListEntries)),
            writable: root.writable
        )
    }

    public func resolveReadableFile(path: String) throws -> URL {
        let (_, url) = try resolve(path)
        let fm = FileManager.default
        guard fm.fileExists(atPath: url.path) else {
            throw MacStorageError.notFound
        }
        guard let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .isDirectoryKey]),
              values.isRegularFile == true,
              values.isDirectory != true
        else {
            throw MacStorageError.notAFile
        }
        return url
    }

    public func resolveWritableDirectory(path: String) throws -> URL {
        guard writable else { throw MacStorageError.readOnly }
        let (root, url) = try resolve(path)
        guard root.writable else { throw MacStorageError.readOnly }
        let fm = FileManager.default
        var isDirObjC: ObjCBool = false
        guard fm.fileExists(atPath: url.path, isDirectory: &isDirObjC) else {
            throw MacStorageError.notFound
        }
        guard isDirObjC.boolValue else {
            throw MacStorageError.notADirectory
        }
        return url
    }

    public func createDirectory(parentPath: String, name rawName: String) throws -> FsEntry {
        let normalizedParent = try validateVirtualPath(parentPath)
        let parentURL = try resolveWritableDirectory(path: normalizedParent)
        guard let (root, _) = matchRoot(for: normalizedParent) else {
            throw MacStorageError.notFound
        }

        let sanitized = try validateAndSanitizeDirectoryName(rawName)
        let resolvedRoot = root.url.resolvingSymlinksInPath().standardizedFileURL
        let parentRelative = Self.relativeComponents(of: parentURL, from: resolvedRoot)
        if Self.isBlockedSensitivePath(relativeComponents: parentRelative + [sanitized]) {
            throw MacStorageError.forbidden
        }

        let newPath = "\(normalizedParent)/\(sanitized)"
        guard newPath.utf8.count <= Self.maxVirtualPathBytes else {
            throw MacStorageError.invalidPath
        }

        let targetURL = parentURL.appendingPathComponent(sanitized, isDirectory: true)
        let resolvedTarget = targetURL.resolvingSymlinksInPath().standardizedFileURL
        guard Self.isContained(resolvedTarget, within: resolvedRoot) else {
            throw MacStorageError.forbidden
        }

        do {
            try FileManager.default.createDirectory(
                at: targetURL,
                withIntermediateDirectories: false,
                attributes: nil
            )
        } catch let error as NSError {
            if error.domain == NSCocoaErrorDomain && error.code == NSFileWriteNoPermissionError {
                throw MacStorageError.forbidden
            }
            throw MacStorageError.ioFailure(error.localizedDescription)
        }

        return FsEntry(
            path: newPath,
            name: sanitized,
            isDirectory: true,
            size: 0,
            modifiedAt: Self.modifiedMillis(at: targetURL)
        )
    }

    // MARK: - Helpers

    private static func discoverMountedVolumes(
        in volumesDirectory: URL,
        writable: Bool
    ) -> [MacStorageRoot] {
        let fm = FileManager.default
        let keys: [URLResourceKey] = [.isDirectoryKey, .isReadableKey, .isHiddenKey]
        guard let children = try? fm.contentsOfDirectory(
            at: volumesDirectory,
            includingPropertiesForKeys: keys,
            options: [.skipsHiddenFiles]
        ) else { return [] }

        var volumeRoots: [MacStorageRoot] = []
        for entry in children {
            let name = entry.lastPathComponent
            guard !name.isEmpty, !name.hasPrefix(".") else { continue }
            let resolved = entry.resolvingSymlinksInPath().standardizedFileURL
            if resolved.path == "/" { continue }

            let values = try? resolved.resourceValues(forKeys: [.isDirectoryKey, .isReadableKey])
            guard values?.isDirectory == true else { continue }
            guard fm.isReadableFile(atPath: resolved.path) else { continue }

            volumeRoots.append(
                MacStorageRoot(
                    id: "vol/\(name)",
                    name: name,
                    url: resolved,
                    writable: writable
                )
            )
        }

        volumeRoots.sort {
            $0.name.localizedStandardCompare($1.name) == .orderedAscending
        }
        return volumeRoots
    }

    private func validateVirtualPath(_ raw: String) throws -> String {
        guard !raw.isEmpty,
              raw.utf8.count <= Self.maxVirtualPathBytes,
              !raw.hasPrefix("/"),
              !raw.contains("\0"),
              !raw.contains("\\")
        else {
            throw MacStorageError.invalidPath
        }
        let components = raw.split(separator: "/", omittingEmptySubsequences: false)
        for component in components {
            if component.isEmpty || component == "." || component == ".." {
                throw MacStorageError.invalidPath
            }
        }
        return raw
    }

    private func validateAndSanitizeDirectoryName(_ raw: String) throws -> String {
        guard !raw.isEmpty,
              !raw.contains("\0"),
              !raw.contains("/"),
              !raw.contains("\\")
        else {
            throw MacStorageError.invalidPath
        }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              trimmed != ".",
              trimmed != "..",
              !trimmed.hasPrefix(".")
        else {
            throw MacStorageError.invalidPath
        }
        let sanitized = FilenameSanitizer.sanitize(raw, fallback: "", stripsLeadingDots: true)
        guard !sanitized.isEmpty,
              sanitized != ".",
              sanitized != "..",
              !sanitized.hasPrefix("."),
              sanitized.utf8.count <= Self.maxEntryNameBytes
        else {
            throw MacStorageError.invalidPath
        }
        return sanitized
    }

    private func matchRoot(for normalizedPath: String) -> (MacStorageRoot, [String])? {
        for root in roots {
            if normalizedPath == root.id {
                return (root, [])
            }
            let prefix = root.id + "/"
            if normalizedPath.hasPrefix(prefix) {
                let remainder = String(normalizedPath.dropFirst(prefix.count))
                let parts = remainder.split(separator: "/", omittingEmptySubsequences: false).map(String.init)
                return (root, parts)
            }
        }
        return nil
    }

    private static func isContained(_ candidate: URL, within root: URL) -> Bool {
        let rootPath = root.path
        let candidatePath = candidate.path
        if candidatePath == rootPath { return true }
        let prefix = rootPath.hasSuffix("/") ? rootPath : rootPath + "/"
        return candidatePath.hasPrefix(prefix)
    }

    private static func relativeComponents(of candidate: URL, from root: URL) -> [String] {
        let rootPath = root.path
        let candidatePath = candidate.path
        if candidatePath == rootPath { return [] }
        let prefix = rootPath.hasSuffix("/") ? rootPath : rootPath + "/"
        guard candidatePath.hasPrefix(prefix) else { return [] }
        let relative = String(candidatePath.dropFirst(prefix.count))
        return relative.split(separator: "/").map(String.init)
    }

    private static func isBlockedSensitivePath(relativeComponents: [String]) -> Bool {
        let lowered = relativeComponents.map { $0.lowercased() }
        for (index, component) in lowered.enumerated() {
            if blockedDirectoryNames.contains(component) {
                return true
            }
            if blockedFileNames.contains(component) {
                return true
            }
            if component == "keychains" && index > 0 && lowered[index - 1] == "library" {
                return true
            }
            for ext in blockedExtensions where component.hasSuffix("." + ext) {
                return true
            }
        }
        return false
    }

    private static func inferMime(for url: URL) -> String? {
        let ext = url.pathExtension.lowercased()
        guard !ext.isEmpty,
              let preferred = UTType(filenameExtension: ext)?.preferredMIMEType,
              !preferred.isEmpty,
              preferred.utf8.count <= 128
        else { return nil }
        return preferred
    }

    private static func clampedSize(_ raw: Int?) -> Int64 {
        let value = Int64(raw ?? 0)
        return max(0, min(value, ProtocolLimits.maxSafeInteger))
    }

    private static func clampedMillis(_ date: Date?) -> Int64 {
        guard let date else { return 0 }
        let ms = Int64((date.timeIntervalSince1970 * 1000).rounded(.down))
        return max(0, min(ms, ProtocolLimits.maxSafeInteger))
    }

    private static func modifiedMillis(at url: URL) -> Int64 {
        let date = (try? url.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate
        return clampedMillis(date)
    }
}
