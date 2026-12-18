package dev.airbridge.core

import java.util.regex.Pattern

/** Reference OTP extractor (PROTOCOL §8.2), tuned to the golden vectors. */
object OtpExtractor {
    val KEYWORDS: List<String> = listOf(
        "otp", "one-time", "one time", "verification", "verify", "code", "passcode",
        "password", "pin", "2fa", "two-factor", "auth", "sign in", "sign-in", "login", "log in"
    )

    /** Maximum character distance between a candidate and its nearest keyword. */
    const val KEYWORD_WINDOW = 60

    private val CANDIDATE_PATTERNS = listOf(
        Regex("(?<!\\d)\\d{4,8}(?!\\d)"),
        Regex("(?<!\\d)\\d{2,4}[ -]\\d{2,4}(?!\\d)")
    )

    private data class Candidate(val range: IntRange, val normalized: String)

    /** Returns the best OTP candidate, normalized to digits only, or `null`. */
    fun extract(text: String): String? {
        val candidates = findCandidates(text)
        if (candidates.isEmpty()) return null
        val keywords = keywordOccurrences(text)
        if (keywords.isEmpty()) return null

        var best: Candidate? = null
        var bestDistance = Int.MAX_VALUE
        for (candidate in candidates) {
            val distance = nearestKeywordDistance(candidate.range, keywords) ?: continue
            if (distance > KEYWORD_WINDOW) continue
            if (distance < bestDistance ||
                (distance == bestDistance && candidate.range.first < best!!.range.first)
            ) {
                best = candidate
                bestDistance = distance
            }
        }
        return best?.normalized
    }

    /** All digit candidates that survive the `$`/`#` prefix rejection, in text order. */
    fun candidates(text: String): List<String> = findCandidates(text).map { it.normalized }

    // MARK: Candidates

    private fun findCandidates(text: String): List<Candidate> {
        val seen = HashSet<IntRange>()
        val candidates = ArrayList<Candidate>()
        for (pattern in CANDIDATE_PATTERNS) {
            for (match in pattern.findAll(text)) {
                val range = match.range
                if (!seen.add(range)) continue

                if (range.first > 0) {
                    val previous = text[range.first - 1]
                    if (previous == '$' || previous == '#') continue
                }

                val normalized = match.value.filter { it in '0'..'9' }
                if (normalized.length !in 4..8) continue
                candidates.add(Candidate(range, normalized))
            }
        }
        return candidates.sortedBy { it.range.first }
    }

    // MARK: Keywords

    private fun keywordOccurrences(text: String): List<IntRange> {
        val ranges = ArrayList<IntRange>()
        for (keyword in KEYWORDS) {
            val pattern = Pattern.compile(
                Pattern.quote(keyword),
                Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
            )
            val matcher = pattern.matcher(text)
            while (matcher.find()) {
                ranges.add(matcher.start() until matcher.end())
            }
        }
        return ranges
    }

    private fun nearestKeywordDistance(candidate: IntRange, keywords: List<IntRange>): Int? {
        var best: Int? = null
        for (keyword in keywords) {
            val distance = when {
                keyword.last < candidate.first -> candidate.first - keyword.last - 1
                candidate.last < keyword.first -> keyword.first - candidate.last - 1
                else -> 0
            }
            if (best == null || distance < best) best = distance
        }
        return best
    }
}
