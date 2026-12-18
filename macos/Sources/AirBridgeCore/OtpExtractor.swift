import Foundation

/// Reference OTP extractor (PROTOCOL §8.2), tuned to the golden vectors.
public enum OtpExtractor {
    public static let keywords: [String] = [
        "otp", "one-time", "one time", "verification", "verify", "code", "passcode",
        "password", "pin", "2fa", "two-factor", "auth", "sign in", "sign-in", "login", "log in"
    ]

    /// Maximum character distance between a candidate and its nearest keyword.
    public static let keywordWindow = 60

    private static let patterns = [
        #"(?<!\d)\d{4,8}(?!\d)"#,
        #"(?<!\d)\d{2,4}[ -]\d{2,4}(?!\d)"#
    ]

    private struct Candidate {
        var range: Range<String.Index>
        var normalized: String
    }

    /// Returns the best OTP candidate, normalized to digits only, or `nil`.
    public static func extract(from text: String) -> String? {
        let candidates = findCandidates(in: text)
        guard !candidates.isEmpty else { return nil }
        let keywordRanges = keywordOccurrences(in: text)
        guard !keywordRanges.isEmpty else { return nil }

        var best: (candidate: Candidate, distance: Int)?
        for candidate in candidates {
            guard let distance = nearestKeywordDistance(
                to: candidate.range,
                keywords: keywordRanges,
                in: text
            ), distance <= keywordWindow else {
                continue
            }
            if let current = best {
                if distance < current.distance
                    || (distance == current.distance
                        && candidate.range.lowerBound < current.candidate.range.lowerBound)
                {
                    best = (candidate, distance)
                }
            } else {
                best = (candidate, distance)
            }
        }
        return best?.candidate.normalized
    }

    /// All digit candidates that survive the `$`/`#` prefix rejection, in text order.
    public static func candidates(in text: String) -> [String] {
        findCandidates(in: text).map(\.normalized)
    }

    // MARK: Candidates

    private static func findCandidates(in text: String) -> [Candidate] {
        var seen = Set<Range<String.Index>>()
        var candidates: [Candidate] = []
        let fullRange = NSRange(text.startIndex..<text.endIndex, in: text)

        for pattern in patterns {
            guard let regex = try? NSRegularExpression(pattern: pattern) else { continue }
            for match in regex.matches(in: text, range: fullRange) {
                guard let range = Range(match.range, in: text) else { continue }
                guard !seen.contains(range) else { continue }
                seen.insert(range)

                if let previous = range.lowerBound == text.startIndex
                    ? nil
                    : text[text.index(before: range.lowerBound)]
                {
                    if previous == "$" || previous == "#" { continue }
                }

                let normalized = text[range].filter { $0 >= "0" && $0 <= "9" }
                guard (4...8).contains(normalized.count) else { continue }
                candidates.append(Candidate(range: range, normalized: String(normalized)))
            }
        }
        return candidates.sorted { $0.range.lowerBound < $1.range.lowerBound }
    }

    // MARK: Keywords

    private static func keywordOccurrences(in text: String) -> [Range<String.Index>] {
        let nsText = text as NSString
        var ranges: [Range<String.Index>] = []
        for keyword in keywords {
            var search = NSRange(location: 0, length: nsText.length)
            while search.length > 0 {
                let found = nsText.range(
                    of: keyword,
                    options: [.caseInsensitive, .literal],
                    range: search
                )
                if found.location == NSNotFound { break }
                if let range = Range(found, in: text) {
                    ranges.append(range)
                }
                let next = found.location + max(1, found.length)
                if next >= nsText.length { break }
                search = NSRange(location: next, length: nsText.length - next)
            }
        }
        return ranges
    }

    private static func nearestKeywordDistance(
        to candidate: Range<String.Index>,
        keywords: [Range<String.Index>],
        in text: String
    ) -> Int? {
        var best: Int?
        for keyword in keywords {
            let distance: Int
            if keyword.upperBound <= candidate.lowerBound {
                distance = text.distance(from: keyword.upperBound, to: candidate.lowerBound)
            } else if candidate.upperBound <= keyword.lowerBound {
                distance = text.distance(from: candidate.upperBound, to: keyword.lowerBound)
            } else {
                distance = 0
            }
            if best == nil || distance < best! {
                best = distance
            }
        }
        return best
    }
}
