package com.donghuaaggregator

import java.util.Locale

data class ParsedEpisode(
    val number: Int?,
    val season: Int?,
    val displayName: String?,
    val isMovie: Boolean,
)

/** Shared patterns + noise stripping. Previously duplicated across two files. */
private object Rx {
    val SEASON = Regex("""(?i)\b(?:season\s*\d{1,2}|s\d{1,2}|part\s*\d+|\d+(?:st|nd|rd|th)\s+season)\b""")
    val SEASON_NUM = Regex("""(?i)(?:Season|S)\s*(\d{1,2})\b""")
    val QUALITY = Regex("""(?i)\b(?:4k|2160p|1080p|720p|480p|hd|sd|bluray|web-?dl)\b""")
    val SUBS = Regex("""(?i)\b(?:english\s+sub(?:title)?s?|multiple\s+subtitles|good\s+sub|subtitles?|subbed|multi\s+subs?)\b""")
    val BRACKET = Regex("""[\[\(（【][^\]\)）】]*[\]\)）】]""")

    val EXPLICIT_EP = Regex("""(?i)(?:Episode|Eps?|Part|SP|Special)\s*\.?\s*(\d+(?:\s*[-~]\s*\d+)?)""")
    val EP_MARKER = Regex("""(?i)\b(?:Episode|Eps?|Part|Season|S)\s*\.?\s*\d+\b""")
    val LEADING_NUM = Regex("""^\s*(\d+)""")
    val BRACKET_NUM = Regex("""[\[\(](\d+)[\]\)]""")
    val RANGE = Regex("""\b(\d{1,4}\s*[-~]\s*\d{1,4})\b""")
    val DIGITS = Regex("""\d+""")
    val YEARISH = Regex("""^(?:19|20)\d{2}$""")
    val FULL_MOVIE = Regex("""(?i)\b(?:full\s+movie|eps?\s+full|movie\s+full)\b""")

    val TITLE_NOISE = Regex("""(?i)\b(?:donghua|anime|ona|sub|dub(?:bed)?|complete|completed|ongoing|tv|series|movie|the)\b""")
    val NON_WORD = Regex("""[^a-z0-9\u4e00-\u9fff]+""")
    val SPACES = Regex("""\s+""")

    val TRIM_CHARS = charArrayOf(' ', '-', ':', '|', '_', '.', '/', '\\', ',')

    /** Common junk removal used by BOTH title matching and episode naming. */
    fun stripNoise(s: String): String =
        SUBS.replace(QUALITY.replace(BRACKET.replace(s, " "), " "), " ")
}

object TitleMatcher {

    const val ACCEPT_THRESHOLD = 0.72f

    fun normalize(raw: String): String {
        var s = Rx.stripNoise(raw.lowercase(Locale.ROOT))
        s = Rx.SEASON.replace(s, " ")
        s = Rx.TITLE_NOISE.replace(s, " ")
        s = Rx.NON_WORD.replace(s, " ")
        return Rx.SPACES.replace(s, " ").trim()
    }

    private fun tokens(n: String) = n.split(' ').filter { it.isNotBlank() }.toSet()

    private fun baseScore(a: String, b: String): Float {
        if (a.isEmpty() || b.isEmpty()) return 0f
        if (a == b) return 1f
        if (a.contains(b) || b.contains(a)) {
            val ratio = minOf(a.length, b.length).toFloat() / maxOf(a.length, b.length)
            return 0.80f + 0.15f * ratio
        }
        val ta = tokens(a); val tb = tokens(b)
        if (ta.isEmpty() || tb.isEmpty()) return 0f
        val inter = ta.intersect(tb).size.toFloat()
        val jaccard = inter / ta.union(tb).size
        val recall = inter / minOf(ta.size, tb.size)
        return 0.55f * jaccard + 0.45f * recall
    }

    /** Best score across romaji / english / native / synonyms. */
    fun score(titles: List<String>, candidate: String, year: Int?, candYear: Int?): Float {
        val cand = normalize(candidate)
        if (cand.isEmpty()) return 0f
        var best = 0f
        for (t in titles) {
            val n = normalize(t)
            if (n.isNotEmpty()) best = maxOf(best, baseScore(n, cand))
        }
        if (year != null && candYear != null) {
            val d = kotlin.math.abs(year - candYear)
            if (d == 0) best = minOf(1f, best + 0.05f) else if (d > 1) best -= 0.25f
        }
        return best.coerceIn(0f, 1f)
    }
}

object EpisodeParser {

    /**
     * @param numHint dedicated number cell (`.epl-num`) — highest trust
     * @param allowSeasonPrefixFix Lucifer-only. Repairs "S2"+"25"->225.
     *        Never applied when the site explicitly wrote "Episode NNN",
     *        because continuous-numbered donghua legitimately exceed 100.
     */
    fun parse(
        rawText: String,
        numHint: String? = null,
        seriesTitle: String? = null,
        allowSeasonPrefixFix: Boolean = false,
    ): ParsedEpisode {
        val text = rawText.trim()
        val season = Rx.SEASON_NUM.find(text)?.groupValues?.get(1)?.toIntOrNull()
        val explicit = Rx.EXPLICIT_EP.find(text)?.groupValues?.get(1)?.trim()
        val isMovie = Rx.FULL_MOVIE.containsMatchIn(text) && explicit == null

        var number: Int? = null
        var fromExplicit = false

        when {
            isMovie -> number = 0
            explicit != null -> {
                number = Rx.DIGITS.find(explicit)?.value?.toIntOrNull(); fromExplicit = true
            }
            !numHint.isNullOrBlank() ->
                number = Rx.LEADING_NUM.find(numHint)?.groupValues?.get(1)?.toIntOrNull()
            else -> {
                number = Rx.BRACKET_NUM.find(text)?.groupValues?.get(1)?.toIntOrNull()
                if (number == null) {
                    number = Rx.RANGE.find(text)?.groupValues?.get(1)
                        ?.let { Rx.DIGITS.find(it)?.value?.toIntOrNull() }
                }
                if (number == null) {
                    number = Rx.DIGITS.findAll(Rx.QUALITY.replace(text, " "))
                        .map { it.value }.filterNot { Rx.YEARISH.matches(it) }
                        .lastOrNull()?.toIntOrNull()
                }
            }
        }

        if (allowSeasonPrefixFix && !fromExplicit && number != null &&
            number > 100 && season != null
        ) {
            val s = number.toString(); val pre = season.toString()
            if (s.startsWith(pre) && s.length > pre.length) {
                s.removePrefix(pre).toIntOrNull()?.takeIf { it in 1..999 }?.let { number = it }
            }
        }

        return ParsedEpisode(number, season, cleanName(text, seriesTitle, number), isMovie)
    }

    private fun cleanName(raw: String, seriesTitle: String?, number: Int?): String? {
        var s = Rx.stripNoise(raw)
        if (!seriesTitle.isNullOrBlank()) s = s.replace(seriesTitle, "", ignoreCase = true)
        s = Rx.FULL_MOVIE.replace(Rx.EP_MARKER.replace(s, " "), " ").trim(*Rx.TRIM_CHARS)
        if (number != null) {
            var prev: String
            do {
                prev = s
                s = s.replace(Regex("""^0*$number\b\s*[-.:]*\s*"""), "").trim(*Rx.TRIM_CHARS)
            } while (s != prev)
        }
        return s.takeIf { it.isNotBlank() }
    }
}
