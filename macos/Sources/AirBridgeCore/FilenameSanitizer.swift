import Foundation

/// Turns untrusted display names into safe basenames (PROTOCOL §9) and resolves collisions.
public enum FilenameSanitizer {
    public static let maxUTF8Bytes = 255
    public static let defaultFallback = "unnamed_file"

    private static let reservedDeviceNames: Set<String> = {
        var names: Set<String> = ["CON", "PRN", "AUX", "NUL"]
        for index in 1...9 {
            names.insert("COM\(index)")
            names.insert("LPT\(index)")
        }
        return names
    }()

    /// - Parameters:
    ///   - raw: untrusted display name from a peer.
    ///   - fallback: used when nothing usable remains.
    ///   - stripsLeadingDots: removes leading dots so names can never look like traversal or
    ///     hidden path tricks. Set to `false` to keep `.hidden` files.
    public static func sanitize(
        _ raw: String,
        fallback: String = defaultFallback,
        stripsLeadingDots: Bool = true
    ) -> String {
        // 1. Windows separators become POSIX ones; keep only the basename.
        let normalized = raw.replacingOccurrences(of: "\\", with: "/")
        var name = normalized.split(separator: "/", omittingEmptySubsequences: false)
            .last
            .map(String.init) ?? ""

        // 2. Drop control characters (includes NUL) and bidi overrides.
        name = String(String.UnicodeScalarView(name.unicodeScalars.filter { !isForbidden($0) }))

        // 3. Trim ASCII whitespace and trailing dots.
        name = trim(name)

        if stripsLeadingDots {
            while name.hasPrefix(".") {
                name.removeFirst()
            }
        }

        // 4. Empty or dot-only names are not usable.
        guard !name.isEmpty, name != ".", name != ".." else {
            return fallback
        }

        // 5. Windows reserved device names get a safe prefix.
        if isReservedDeviceName(name) {
            name = "_" + name
        }

        // 6. Bound the UTF-8 length, keeping the extension when possible.
        name = truncate(name, to: maxUTF8Bytes)

        if name.isEmpty || name == "." || name == ".." {
            return fallback
        }
        return name
    }

    /// Returns a non-colliding URL inside `directory` for the sanitized name.
    public static func availableURL(
        for name: String,
        in directory: URL,
        exists: (URL) -> Bool = { FileManager.default.fileExists(atPath: $0.path) }
    ) -> URL {
        let first = directory.appendingPathComponent(name)
        guard exists(first) else { return first }

        let nsName = name as NSString
        let ext = nsName.pathExtension
        let suffix = ext.isEmpty ? "" : "." + ext
        let stem = suffix.isEmpty ? name : String(name.dropLast(suffix.count))

        var index = 1
        while index < 10_000 {
            let candidateName = truncate("\(stem) (\(index))\(suffix)", to: maxUTF8Bytes)
            let candidate = directory.appendingPathComponent(candidateName)
            if !exists(candidate) { return candidate }
            index += 1
        }
        return directory.appendingPathComponent(truncate("\(stem) (\(UUID().uuidString))\(suffix)", to: maxUTF8Bytes))
    }

    public static func resolvedName(
        for raw: String,
        in directory: URL,
        fallback: String = defaultFallback
    ) -> String {
        let sanitized = sanitize(raw, fallback: fallback)
        return availableURL(for: sanitized, in: directory).lastPathComponent
    }

    // MARK: Helpers

    private static func isForbidden(_ scalar: Unicode.Scalar) -> Bool {
        switch scalar.properties.generalCategory {
        case .control:
            return true
        default:
            break
        }
        switch scalar.value {
        case 0x202A...0x202E, 0x2066...0x2069:
            return true
        default:
            return false
        }
    }

    private static func isASCIIWhitespace(_ character: Character) -> Bool {
        character == " " || character == "\t" || character == "\n"
            || character == "\r" || character == "\u{0B}" || character == "\u{0C}"
    }

    private static func trim(_ input: String) -> String {
        var name = input
        while true {
            while let first = name.first, isASCIIWhitespace(first) {
                name.removeFirst()
            }
            while let last = name.last, isASCIIWhitespace(last) || last == "." {
                name.removeLast()
            }
            if name == "." || name == ".." {
                return name
            }
            if let first = name.first, isASCIIWhitespace(first) {
                continue
            }
            break
        }
        return name
    }

    private static func isReservedDeviceName(_ name: String) -> Bool {
        let stem = name.split(separator: ".", maxSplits: 1, omittingEmptySubsequences: false)
            .first
            .map(String.init) ?? name
        return reservedDeviceNames.contains(stem.uppercased())
    }

    private static func truncate(_ name: String, to maxBytes: Int) -> String {
        guard name.utf8.count > maxBytes else { return name }
        let nsName = name as NSString
        let ext = nsName.pathExtension
        var suffix = ext.isEmpty ? "" : "." + ext
        if suffix.utf8.count >= maxBytes {
            suffix = ""
        }
        let base = suffix.isEmpty ? name : String(name.dropLast(suffix.count))
        let budget = maxBytes - suffix.utf8.count
        var result = ""
        var used = 0
        for scalar in base.unicodeScalars {
            let width = String(scalar).utf8.count
            if used + width > budget { break }
            result.unicodeScalars.append(scalar)
            used += width
        }
        return result + suffix
    }
}
