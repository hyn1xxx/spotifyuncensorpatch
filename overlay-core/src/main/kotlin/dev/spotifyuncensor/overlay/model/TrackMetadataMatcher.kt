package dev.spotifyuncensor.overlay.model

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/**
 * Pure-Kotlin normalized `(title, artists, durationMs)` matcher used as a fallback when
 * Spotify Web API mapping is unavailable or a Spotify track is relinked without ISRC metadata.
 */
object TrackMetadataMatcher {

    internal const val MAX_DURATION_DIFF_MS: Long = 30_000L

    private enum class TitleMatchKind {
        NONE,
        WILDCARD,
        EXACT,
    }

    private data class CandidateMatch(
        val mapping: TrackMapping,
        val matchKind: TitleMatchKind,
        val artistOverlap: Int,
        val isSpotifyMapped: Boolean,
        val durationDiffMs: Long,
    ) : Comparable<CandidateMatch> {
        override fun compareTo(other: CandidateMatch): Int {
            // Higher TitleMatchKind ordinal wins (EXACT > WILDCARD).
            if (matchKind != other.matchKind) {
                return other.matchKind.ordinal.compareTo(matchKind.ordinal)
            }
            if (artistOverlap != other.artistOverlap) {
                return other.artistOverlap.compareTo(artistOverlap)
            }
            if (isSpotifyMapped != other.isSpotifyMapped) {
                return if (isSpotifyMapped) -1 else 1
            }
            if (durationDiffMs != other.durationDiffMs) {
                return durationDiffMs.compareTo(other.durationDiffMs)
            }
            return mapping.id.compareTo(other.mapping.id)
        }
    }

    private val parenFeatureOrEditionRegex = Regex(
        """\(\s*(?:feat\.?|ft\.?|featuring|with|при\s+уч\.?|prod\.?(?:\s+by)?|explicit|clean|censored|uncensored|remaster(?:ed)?(?:\s+\d{4})?)(?![\p{L}\p{N}])[^)]*\)""",
    )
    private val bracketFeatureOrEditionRegex = Regex(
        """\[\s*(?:feat\.?|ft\.?|featuring|with|при\s+уч\.?|prod\.?(?:\s+by)?|explicit|clean|censored|uncensored|remaster(?:ed)?(?:\s+\d{4})?)(?![\p{L}\p{N}])[^]]*]""",
    )
    private val trailingDashEditionRegex = Regex(
        """\s+-\s+(?:explicit|clean|censored|uncensored|remaster(?:ed)?(?:\s+\d{4})?)$""",
    )
    private val trailingUnparenthesizedCreditRegex = Regex(
        """\s+(?:feat\.?|ft\.?|featuring|при\s+уч\.?|prod\.?(?:\s+by)?)(?![\p{L}\p{N}]).*$""",
    )
    private val artistSplitRegex = Regex(
        """\s*(?:[,;/&×+]|\s+(?:feat\.?|ft\.?|featuring|with|при\s+уч\.?|x)\s+)\s*""",
    )
    private val nonTitleTokenCharRegex = Regex("""[^\p{L}\p{N}*]+""")
    private val nonArtistCharRegex = Regex("""[^\p{L}\p{N}]+""")
    private val multiSpaceRegex = Regex("""\s+""")

    private val variantPatterns: List<Pair<String, Regex>> = listOf(
        "remix" to Regex("""(?<![\p{L}\p{N}])(?:remix|rmx|ремикс|bootleg|flip|rework|vip)(?![\p{L}\p{N}])"""),
        "live" to Regex("""(?<![\p{L}\p{N}])(?:live|лайв|концерт|concert)(?![\p{L}\p{N}])"""),
        "acoustic" to Regex("""(?<![\p{L}\p{N}])(?:acoustic|акустика|акустическая|unplugged)(?![\p{L}\p{N}])"""),
        "slowed" to Regex("""(?<![\p{L}\p{N}])(?:slowed(?:\s*\+\s*reverb)?|slow|chopped|screwed)(?![\p{L}\p{N}])"""),
        "sped_up" to Regex("""(?<![\p{L}\p{N}])(?:sped\s*up|speed\s*up|nightcore)(?![\p{L}\p{N}])"""),
        "instrumental" to Regex("""(?<![\p{L}\p{N}])(?:instrumental|инструментал|minus|минус|karaoke|караоке)(?![\p{L}\p{N}])"""),
        "demo" to Regex("""(?<![\p{L}\p{N}])(?:demo|демо)(?![\p{L}\p{N}])"""),
        "acapella" to Regex("""(?<![\p{L}\p{N}])(?:acapella|a\s*cappella|акапелла)(?![\p{L}\p{N}])"""),
    )

    internal fun buildArtistIndex(tracks: List<TrackMapping>): Map<String, List<TrackMapping>> {
        if (tracks.isEmpty()) return emptyMap()
        val index = HashMap<String, MutableList<TrackMapping>>(tracks.size * 2)
        for (track in tracks) {
            if (track.title.isNullOrBlank() || track.artists.isEmpty()) continue
            val tokens = expandArtistTokens(track.artists)
            for (token in tokens) {
                index.getOrPut(token) { ArrayList(2) }.add(track)
            }
        }
        return index
    }

    internal fun findBestMatch(
        byNormalizedArtist: Map<String, List<TrackMapping>>,
        title: String?,
        artists: List<String>,
        durationMs: Long = 0L,
    ): TrackMapping? {
        if (title.isNullOrBlank() || artists.isEmpty() || byNormalizedArtist.isEmpty()) {
            return null
        }

        val queryArtistTokens = expandArtistTokens(artists)
        if (queryArtistTokens.isEmpty()) return null

        val candidates = LinkedHashSet<TrackMapping>()
        for (token in queryArtistTokens) {
            byNormalizedArtist[token]?.let { candidates.addAll(it) }
        }
        if (candidates.isEmpty()) return null

        val queryTitleNorm = normalizeTitle(title)
        if (queryTitleNorm.isEmpty()) return null
        val queryVariantTags = extractVariantTags(title)

        var best: CandidateMatch? = null
        for (candidate in candidates) {
            val candRawTitle = candidate.title ?: continue
            if (extractVariantTags(candRawTitle) != queryVariantTags) continue

            val candTitleNorm = normalizeTitle(candRawTitle)
            val matchKind = matchTitles(queryTitleNorm, candTitleNorm)
            if (matchKind == TitleMatchKind.NONE) continue

            val durationDiff = if (durationMs > 0L && candidate.durationMs > 0L) {
                val diff = abs(durationMs - candidate.durationMs)
                if (diff > MAX_DURATION_DIFF_MS) continue
                diff
            } else {
                Long.MAX_VALUE / 2
            }

            val candArtistTokens = expandArtistTokens(candidate.artists)
            var overlap = 0
            for (token in queryArtistTokens) {
                if (token in candArtistTokens) overlap++
            }
            if (overlap == 0) continue

            val scored = CandidateMatch(
                mapping = candidate,
                matchKind = matchKind,
                artistOverlap = overlap,
                isSpotifyMapped = !candidate.id.startsWith("ym:"),
                durationDiffMs = durationDiff,
            )
            if (best == null || scored < best) {
                best = scored
            }
        }

        return best?.mapping
    }

    internal fun normalizeBaseText(raw: String): String {
        val nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        return nfkc
            .lowercase(Locale.ROOT)
            .replace('ё', 'е')
            .replace("\\*", "*")
            .replace("'", "")
            .replace("\u2019", "")
            .replace("\u2018", "")
            .replace("`", "")
    }

    internal fun extractVariantTags(rawTitle: String): Set<String> {
        val base = normalizeBaseText(rawTitle)
        val tags = LinkedHashSet<String>(2)
        for ((tag, pattern) in variantPatterns) {
            if (pattern.containsMatchIn(base)) {
                tags.add(tag)
            }
        }
        return tags
    }

    internal fun normalizeTitle(rawTitle: String): String {
        var text = normalizeBaseText(rawTitle).trim()
        if (text.isEmpty()) return ""

        text = text.replace(parenFeatureOrEditionRegex, " ")
        text = text.replace(bracketFeatureOrEditionRegex, " ")
        text = text.replace(trailingDashEditionRegex, "")
        text = text.replace(trailingUnparenthesizedCreditRegex, "")
        text = text.replace(nonTitleTokenCharRegex, " ")
        text = text.replace(multiSpaceRegex, " ").trim()
        return text
    }

    internal fun expandArtistTokens(artists: List<String>): Set<String> {
        val tokens = LinkedHashSet<String>(artists.size * 2)
        for (rawArtist in artists) {
            val base = normalizeBaseText(rawArtist).trim()
            if (base.isEmpty()) continue

            val full = base.replace(nonArtistCharRegex, " ").replace(multiSpaceRegex, " ").trim()
            if (full.isNotEmpty()) {
                tokens.add(full)
            }

            val parts = artistSplitRegex.split(base)
            for (part in parts) {
                val cleaned = part.replace(nonArtistCharRegex, " ").replace(multiSpaceRegex, " ").trim()
                if (cleaned.length >= 2) {
                    tokens.add(cleaned)
                }
            }
        }
        return tokens
    }

    private fun matchTitles(queryNorm: String, candNorm: String): TitleMatchKind {
        if (queryNorm.isEmpty() || candNorm.isEmpty()) return TitleMatchKind.NONE
        if (queryNorm == candNorm) return TitleMatchKind.EXACT

        val queryNonWildcard = queryNorm.count { it != '*' && it != ' ' }
        val candNonWildcard = candNorm.count { it != '*' && it != ' ' }
        if (queryNonWildcard < 2 || candNonWildcard < 2) {
            return TitleMatchKind.NONE
        }

        if (!queryNorm.contains('*') && !candNorm.contains('*')) {
            val qCompact = queryNorm.replace(" ", "")
            val cCompact = candNorm.replace(" ", "")
            return if (qCompact.length >= 4 && qCompact == cCompact) {
                TitleMatchKind.EXACT
            } else {
                TitleMatchKind.NONE
            }
        }

        val queryWords = queryNorm.split(' ')
        val candWords = candNorm.split(' ')
        if (queryWords.size != candWords.size) return TitleMatchKind.NONE

        for (i in queryWords.indices) {
            val qw = queryWords[i]
            val cw = candWords[i]
            if (qw == cw) continue
            if (!wildcardWordMatches(qw, cw) && !wildcardWordMatches(cw, qw)) {
                return TitleMatchKind.NONE
            }
        }
        return TitleMatchKind.WILDCARD
    }

    private fun wildcardWordMatches(rawPattern: String, text: String): Boolean {
        if (!rawPattern.contains('*')) return rawPattern == text
        if (text.isEmpty()) return false

        val collapsed = buildString(rawPattern.length) {
            var prevStar = false
            for (ch in rawPattern) {
                if (ch == '*') {
                    if (!prevStar) {
                        append('*')
                        prevStar = true
                    }
                } else {
                    append(ch)
                    prevStar = false
                }
            }
        }

        val pLen = collapsed.length
        val tLen = text.length
        var prev = BooleanArray(tLen + 1)
        var curr = BooleanArray(tLen + 1)
        prev[0] = true

        for (i in 1..pLen) {
            val pch = collapsed[i - 1]
            curr.fill(false)
            if (pch == '*') {
                // '*' represents censored characters, so it must match at least one character.
                var seenPrevMatch = false
                for (j in 1..tLen) {
                    if (prev[j - 1]) {
                        seenPrevMatch = true
                    }
                    curr[j] = seenPrevMatch
                }
            } else {
                for (j in 1..tLen) {
                    if (prev[j - 1] && (pch == text[j - 1] || text[j - 1] == '*')) {
                        curr[j] = true
                    }
                }
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }

        return prev[tLen]
    }
}
