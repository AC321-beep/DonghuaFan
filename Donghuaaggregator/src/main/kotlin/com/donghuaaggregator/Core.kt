package com.donghuaaggregator

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

// ────────────────────────────── Logger ──────────────────────────────
// In Core.kt

object DhLog {
    @Volatile var verbose: Boolean = false
    private const val TAG = "DonghuaAggregator"
    
    fun init(ctx: Context) {
        try {
            verbose = ctx.getSharedPreferences("donghua_settings", Context.MODE_PRIVATE).getBoolean("verbose", false)
            // Force a log on startup to prove the logger is alive
            Log.i(TAG, "Logger initialized. Verbose mode: $verbose")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize logger", e)
        }
    }

    fun setVerbose(ctx: Context, on: Boolean) {
        verbose = on
        ctx.getSharedPreferences("donghua_settings", Context.MODE_PRIVATE).edit().putBoolean("verbose", on).apply()
        Log.i(TAG, "Verbose logging set to: $on")
    }

    // 'd' is for debug (only shows if verbose is ON)
    fun d(tag: String, msg: () -> String) { 
        if (verbose) Log.d("$TAG/$tag", msg()) 
    }

    // 'i' is for info (always shows)
    fun i(tag: String, msg: String) { 
        Log.i("$TAG/$tag", msg) 
    }

    // 'e' is for error (always shows, even if verbose is OFF)
    fun e(tag: String, msg: String, t: Throwable? = null) { 
        if (t != null) Log.e("$TAG/$tag", msg, t) else Log.e("$TAG/$tag", msg) 
    }
}

// ────────────────────────────── URL Helpers ──────────────────────────────
fun fixUrl(url: String, base: String): String {
    if (url.startsWith("http")) return url
    if (url.startsWith("//")) return "https:$url"
    return base.trimEnd('/') + "/" + url.trimStart('/')
}
fun fixUrlNull(url: String?, base: String): String? = url?.let { fixUrl(it, base) }

// ────────────────────────────── Episode Builder (Replaces deprecated constructor) ──────────────────────────────
class EpisodeBuilder {
    var name: String? = null
    var season: Int? = null
    var episode: Int? = null
    var posterUrl: String? = null
    var score: Score? = null
    var description: String? = null
    var date: Long? = null
    var runTime: Int? = null
}

@Suppress("DEPRECATION", "DEPRECATION_ERROR")
fun newEpisode(data: String, initializer: EpisodeBuilder.() -> Unit = {}): Episode {
    val builder = EpisodeBuilder().apply(initializer)
    return Episode(
        data = data,
        name = builder.name,
        season = builder.season,
        episode = builder.episode,
        posterUrl = builder.posterUrl,
        score = builder.score,
        description = builder.description,
        date = builder.date,
        runTime = builder.runTime
    )
}

// ────────────────────────────── Prefs ──────────────────────────────
object DhPrefs {
    private const val FILE = "donghua_store"
    private const val POS_TTL = 30L * 24 * 60 * 60 * 1000
    private const val NEG_TTL = 6L * 60 * 60 * 1000
    @Volatile private var p: SharedPreferences? = null
    fun init(ctx: Context) { if (p == null) p = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE) }
    fun getMapping(id: Int): DhSource? {
        val raw = p?.getString("map:$id", null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            if (System.currentTimeMillis() - o.getLong("ts") > POS_TTL) { p?.edit()?.remove("map:$id")?.apply(); return null }
            DhSource(o.getString("sid"), o.getString("url"), o.optString("t"), o.optDouble("s", 1.0).toFloat())
        }.getOrNull()
    }
    fun putMapping(id: Int, s: DhSource) {
        val o = JSONObject().put("sid", s.siteId).put("url", s.url).put("t", s.title).put("s", s.score.toDouble()).put("ts", System.currentTimeMillis())
        p?.edit()?.putString("map:$id", o.toString())?.apply()
    }
    fun clearMapping(id: Int) { p?.edit()?.remove("map:$id")?.apply() }
    fun clearAllMappings() { val ed = p?.edit() ?: return; p?.all?.keys?.filter { it.startsWith("map:") || it.startsWith("miss:") }?.forEach { ed.remove(it) }; ed.apply() }
    fun isMissing(id: Int): Boolean { val ts = p?.getLong("miss:$id", 0L) ?: return false; if (System.currentTimeMillis() - ts > NEG_TTL) { clearMissing(id); return false }; return true }
    fun markMissing(id: Int) { p?.edit()?.putLong("miss:$id", System.currentTimeMillis())?.apply() }
    fun clearMissing(id: Int) { p?.edit()?.remove("miss:$id")?.apply() }
    fun saveCookie(host: String, c: String) { p?.edit()?.putString("ck:$host", c)?.apply() }
    fun cookie(host: String): String = p?.getString("ck:$host", "").orEmpty()
    fun saveUa(ua: String) { p?.edit()?.putString("ua", ua)?.apply() }
    fun ua(): String = p?.getString("ua", "").orEmpty()
}

// ────────────────────────────── Titles ──────────────────────────────
object TitleMatcher {
    const val THRESHOLD = 0.72f
    private val SEASON = Regex("""(?i)\b(?:season\s*\d+|s\d{1,2}|part\s*\d+|\d+(?:st|nd|rd|th)\s+season)\b""")
    private val QUALITY = Regex("""(?i)\b(?:4k|2160p|1080p|720p|480p|hd|sd|bluray|web-?dl)\b""")
    private val NOISE = Regex("""(?i)\b(?:donghua|anime|ona|english\s+sub(?:title)?s?|multi\s+subs?|subbed|sub|dub(?:bed)?|complete|completed|ongoing|tv|series|movie|the)\b""")
    private val BRACKET = Regex("""[\[\(（【][^\]\)）】]*[\]\)）】]""")
    private val NONWORD = Regex("""[^a-z0-9\u4e00-\u9fff]+""")
    private val SPACES = Regex("""\s+""")
    fun norm(raw: String): String {
        var s = raw.lowercase(Locale.ROOT)
        s = BRACKET.replace(s, " "); s = SEASON.replace(s, " "); s = QUALITY.replace(s, " "); s = NOISE.replace(s, " ")
        s = NONWORD.replace(s, " "); return SPACES.replace(s, " ").trim()
    }
    private fun base(a: String, b: String): Float {
        if (a.isEmpty() || b.isEmpty()) return 0f; if (a == b) return 1f
        if (a.contains(b) || b.contains(a)) { val r = minOf(a.length, b.length).toFloat() / maxOf(a.length, b.length); return 0.80f + 0.15f * r }
        val ta = a.split(' ').filter { it.isNotBlank() }.toSet(); val tb = b.split(' ').filter { it.isNotBlank() }.toSet()
        if (ta.isEmpty() || tb.isEmpty()) return 0f; val inter = ta.intersect(tb).size.toFloat()
        return 0.55f * (inter / ta.union(tb).size) + 0.45f * (inter / minOf(ta.size, tb.size))
    }
    fun score(titles: List<String>, candidate: String, year: Int?, candYear: Int?): Float {
        val c = norm(candidate); if (c.isEmpty()) return 0f; var best = 0f
        titles.forEach { t -> norm(t).takeIf { it.isNotEmpty() }?.let { best = maxOf(best, base(it, c)) } }
        if (year != null && candYear != null) { val d = kotlin.math.abs(year - candYear); if (d == 0) best = minOf(1f, best + 0.05f) else if (d > 1) best -= 0.25f }
        return best.coerceIn(0f, 1f)
    }
}

// ────────────────────────────── Episodes ──────────────────────────────
data class ParsedEp(val number: Int?, val season: Int?, val name: String?, val isMovie: Boolean)
object EpisodeParser {
    private val SEASON = Regex("""(?i)(?:Season|S)\s*(\d{1,2})\b""")
    private val EXPLICIT = Regex("""(?i)(?:Episode|Eps?|Part|SP|Special)\s*\.?\s*(\d+(?:\s*[-~]\s*\d+)?)""")
    private val LEAD = Regex("""^\s*(\d+)""")
    private val BRACKET = Regex("""[\[\(](\d+)[\]\)]""")
    private val RANGE = Regex("""\b(\d{1,4}\s*[-~]\s*\d{1,4})\b""")
    private val DIGITS = Regex("""\d+""")
    private val YEARISH = Regex("""^(?:19|20)\d{2}$""")
    private val MOVIE = Regex("""(?i)\b(?:full\s+movie|eps?\s+full)\b""")
    private val QUALITY = Regex("""(?i)\b(?:4k|2160p|1080p|720p|480p|hd|sd)\b""")
    private val SUBS = Regex("""(?i)\b(?:english\s+sub(?:title)?s?|multiple\s+subtitles|good\s+sub|subtitles?|subbed)\b""")
    private val MARKER = Regex("""(?i)\b(?:Episode|Eps?|Part|Season|S)\s*\.?\s*\d+\b""")
    private val TRIM = charArrayOf(' ', '-', ':', '|', '_', '.', '/', '\\', ',')
    fun parse(raw: String, numHint: String?, seriesTitle: String?, allowPrefixFix: Boolean): ParsedEp {
        val text = raw.trim(); val season = SEASON.find(text)?.groupValues?.get(1)?.toIntOrNull()
        val explicit = EXPLICIT.find(text)?.groupValues?.get(1)?.trim()
        val isMovie = MOVIE.containsMatchIn(text) && explicit == null
        var n: Int? = null; var fromMarker = false
        when {
            isMovie -> n = 0
            explicit != null -> { n = DIGITS.find(explicit)?.value?.toIntOrNull(); fromMarker = true }
            !numHint.isNullOrBlank() -> n = LEAD.find(numHint)?.groupValues?.get(1)?.toIntOrNull()
            else -> {
                n = BRACKET.find(text)?.groupValues?.get(1)?.toIntOrNull()
                if (n == null) n = RANGE.find(text)?.groupValues?.get(1)?.let { DIGITS.find(it)?.value?.toIntOrNull() }
                if (n == null) n = DIGITS.findAll(QUALITY.replace(text, " ")).map { it.value }.filterNot { YEARISH.matches(it) }.lastOrNull()?.toIntOrNull()
            }
        }
        if (allowPrefixFix && !fromMarker && n != null && n > 100 && season != null) {
            val s = n.toString(); val ss = season.toString()
            if (s.startsWith(ss) && s.length > ss.length) { s.removePrefix(ss).toIntOrNull()?.takeIf { it in 1..999 }?.let { n = it } }
        }
        var name = text; if (!seriesTitle.isNullOrBlank()) name = name.replace(seriesTitle, "", true)
        name = MARKER.replace(name, " "); name = QUALITY.replace(name, " "); name = SUBS.replace(name, " "); name = MOVIE.replace(name, " "); name = name.trim(*TRIM)
        if (n != null) { var prev: String; do { prev = name; name = name.replace(Regex("""^0*$n\b\s*[-.:]*\s*"""), "").trim(*TRIM) } while (name != prev) }
        return ParsedEp(n, season, name.takeIf { it.isNotBlank() }, isMovie)
    }
}

fun LoadResponse?.anyEpisodes(): List<Episode> = when (this) {
    is AnimeLoadResponse -> episodes.values.flatten().distinctBy { it.data }
    is TvSeriesLoadResponse -> episodes.distinctBy { it.data }
    is MovieLoadResponse -> listOf(newEpisode(dataUrl) { name = "Movie"; episode = 1 })
    else -> emptyList()
}

// ────────────────────────────── Registry ──────────────────────────────
data class DhHit(val url: String, val title: String, val year: Int? = null)
data class DhSource(val siteId: String, val url: String, val title: String, val score: Float)
interface DhScraper {
    val id: String; val displayName: String; val priority: Int
    suspend fun findShow(titles: List<String>, year: Int?): List<DhHit>
    suspend fun fetchEpisodes(showUrl: String): List<Episode>
    suspend fun fetchLinks(data: String, sub: (SubtitleFile) -> Unit, cb: (ExtractorLink) -> Unit): Boolean
}
object DhRegistry {
    private const val TIMEOUT = 12_000L; private const val PARALLEL = 4; private const val STRIKES = 3; private const val COOLDOWN = 5 * 60_000L
    private val sites = mutableListOf<DhScraper>(); private val fails = ConcurrentHashMap<String, Int>(); private val blocked = ConcurrentHashMap<String, Long>()
    fun register(s: DhScraper) { if (sites.none { it.id == s.id }) sites.add(s) }
    fun all(): List<DhScraper> = sites.sortedBy { it.priority }
    fun byId(id: String): DhScraper? = sites.firstOrNull { it.id == id }
    private fun broken(id: String): Boolean { val u = blocked[id] ?: return false; if (System.currentTimeMillis() > u) { blocked.remove(id); fails.remove(id); return false }; return true }
    private fun fail(id: String) { val n = (fails[id] ?: 0) + 1; fails[id] = n; if (n >= STRIKES) blocked[id] = System.currentTimeMillis() + COOLDOWN }
    private fun ok(id: String) { fails.remove(id); blocked.remove(id) }
    suspend fun resolve(titles: List<String>, year: Int?): DhSource? {
        val live = all().filterNot { broken(it.id) }; if (live.isEmpty() || titles.isEmpty()) return null
        val sem = Semaphore(PARALLEL)
        val scored = coroutineScope {
            live.map { s -> async { sem.withPermit { try { val hits = withTimeoutOrNull(TIMEOUT) { s.findShow(titles, year) }; if (hits == null) { fail(s.id); return@withPermit emptyList() }; ok(s.id); hits.mapNotNull { h -> val sc = TitleMatcher.score(titles, h.title, year, h.year); if (sc >= TitleMatcher.THRESHOLD) DhSource(s.id, h.url, h.title, sc) else null } } catch (e: CancellationException) { throw e } catch (e: Exception) { fail(s.id); emptyList() } } } }.awaitAll().flatten()
        }
        DhLog.d("Registry") { "resolve '${titles.firstOrNull()}' -> ${scored.size} candidate(s)" }
        return scored.maxWithOrNull(compareBy<DhSource> { it.score }.thenByDescending { byId(it.siteId)?.priority ?: 100 })
    }
    suspend fun episodes(src: DhSource, anilistId: Int): List<Episode> {
        val s = byId(src.siteId) ?: return emptyList()
        return try { val eps = s.fetchEpisodes(src.url); if (eps.isEmpty()) DhPrefs.clearMapping(anilistId); eps } catch (e: CancellationException) { throw e } catch (e: Exception) { fail(s.id); emptyList() }
    }
}
