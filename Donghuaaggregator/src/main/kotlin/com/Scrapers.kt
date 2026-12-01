package com.donghua.scrapers

import android.util.Base64
import com.donghua.*
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class SiteSpec(
    val id: String,
    val displayName: String,
    val base: String,
    val priority: Int,
    val cf: Boolean,
    val prefixFix: Boolean = false,
    val searchUrl: (String, Int) -> String,
)

object ScraperSpecs {
    val DONGHUAFUN = SiteSpec("donghuafun", "DonghuaFun", "https://donghuafun.com", 50, false,
        searchUrl = { _, _ -> "" })

    fun all(): List<SiteSpec> = listOf(
        SiteSpec("donghuastream", "DonghuaStream", "https://donghuastream.org", 10, false,
            searchUrl = { q, p -> "https://donghuastream.org/pagg/$p/?s=$q" }),
        SiteSpec("animexin", "AnimeXin", "https://animexin.dev", 20, true,
            searchUrl = { q, p -> if (p <= 1) "https://animexin.dev/?s=$q" else "https://animexin.dev/page/$p/?s=$q" }),
        SiteSpec("animekhor", "AnimeKhor", "https://animekhor.org", 30, true,
            searchUrl = { q, p -> "https://animekhor.org/?s=$q&page=$p" }),
        SiteSpec("luciferdonghua", "Lucifer Donghua", "https://luciferdonghua.in", 40, false, prefixFix = true,
            searchUrl = { q, p -> if (p <= 1) "https://luciferdonghua.in/?s=$q" else "https://luciferdonghua.in/page/$p/?s=$q" }),
        SiteSpec("anime4i", "Anime4i", "https://anime4i.com", 60, false,
            searchUrl = { q, p -> if (p <= 1) "https://anime4i.com/?s=$q" else "https://anime4i.com/page/$p/?s=$q" }),
    )
}

// ────────────────────── shared parsing helpers ──────────────────────

internal fun Element.img(): String? =
    attr("data-lazy-src").takeIf { it.isNotBlank() && !it.startsWith("data:") }
        ?: attr("data-src").takeIf { it.isNotBlank() && !it.startsWith("data:") }
        ?: attr("src").takeIf { it.isNotBlank() && !it.startsWith("data:") }
        ?: selectFirst("img")?.let { i ->
            i.attr("data-lazy-src").takeIf { it.isNotBlank() && !it.startsWith("data:") }
                ?: i.attr("data-src").takeIf { it.isNotBlank() && !it.startsWith("data:") }
                ?: i.attr("src").takeIf { it.isNotBlank() && !it.startsWith("data:") }
        }

internal fun decodeB64(raw: String): String {
    val t = raw.trim()
    if (t.startsWith("http", true) || t.startsWith("//") || t.startsWith("<")) return t
    return runCatching {
        val n = t.replace(Regex("\\s+"), "").replace('-', '+').replace('_', '/')
        val padded = when (n.length % 4) { 2 -> "$n=="; 3 -> "$n="; else -> n }
        String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8).trim()
    }.getOrDefault(t)
}

internal fun Element.iframeSrc(): String? = listOf(
    attr("data-lazy-src"), attr("data-src"), attr("src")
).firstOrNull {
    it.isNotBlank() && !it.equals("about:blank", true) &&
        !it.startsWith("data:", true) && !it.startsWith("javascript:", true)
}?.trim()

// ────────────────────── extractor router ──────────────────────

object Router {
    private val RE_DM_TOKEN = Regex("""[?&]video=([a-zA-Z0-9_-]+)""")
    private val RE_OK_ID = Regex("""/video(?:embed)?/(\d+)""")

    fun normalize(raw: String, base: String): String {
        var u = raw.trim().replace("\\/", "/")
        when {
            u.startsWith("//") -> u = "https:$u"
            u.startsWith("/") -> u = base.trimEnd('/') + u
            !u.startsWith("http") -> u = "https://$u"
        }
        if (u.contains("dailymotion", true) && !u.contains("ok.ru", true)) {
            RE_DM_TOKEN.find(u)?.groupValues?.get(1)?.let { return "https://www.dailymotion.com/video/$it" }
            Regex("""/video/([a-zA-Z0-9_-]+)""").find(u)?.groupValues?.get(1)?.let { return "https://www.dailymotion.com/video/$it" }
        }
        if (u.contains("ok.ru", true) || u.contains("odnoklassniki", true)) {
            RE_OK_ID.find(u)?.groupValues?.get(1)?.let { return "https://ok.ru/videoembed/$it" }
        }
        if (u.contains("playhydrax.com", true)) u = u.replace("playhydrax.com", "abyssplayer.com")
        if (Regex("""yurn\.online|vidhide[a-z0-9]*\.[a-z]+""", RegexOption.IGNORE_CASE).containsMatchIn(u)) {
            u = u.replace(Regex("""(yurn\.online|vidhide[a-zA-Z0-9]*\.[a-z]+)"""), "vidhidepro.com")
        }
        return u
    }

    suspend fun invoke(raw: String, referer: String, base: String, sub: (SubtitleFile) -> Unit, cb: (ExtractorLink) -> Unit) {
        val u = normalize(raw, base)
        try {
            val handled = when {
                "rumble.com" in u || "rmbl.ws" in u -> { Rumble().getUrl(u, referer, sub, cb); true }
                "odysee.com" in u -> { Odysee().getUrl(u, referer, sub, cb); true }
                "mega.nz" in u || "mega.co.nz" in u -> { MegaNz().getUrl(u, referer, sub, cb); true }
                "ok.ru" in u || "odnoklassniki" in u -> { OkRu().getUrl(u, referer)?.forEach(cb); true }
                "d.tube" in u -> { Dtube().getUrl(u, referer)?.forEach(cb); true }
                "dailymotion.com" in u -> { DailymotionCustom().getUrl(u, referer, sub, cb); true }
                u.substringBefore('?').endsWith(".mp4", true) -> {
                    cb(newExtractorLink("Direct", "Direct MP4", u, ExtractorLinkType.VIDEO) {
                        this.referer = referer; this.quality = Qualities.Unknown.value
                    }); true
                }
                else -> false
            }
            if (!handled) loadExtractor(u, referer, sub, cb)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { DhLog.d("Router") { "failed $u: ${e.message}" } }
    }
}

// ────────────────────── generic WordPress scraper ──────────────────────

class GenericWpScraper(private val spec: SiteSpec) : DhScraper {
    override val id = spec.id
    override val displayName = spec.displayName
    override val priority = spec.priority

    private val cards = "div.listupd article.bs, div.listupd article, div.bsx, article.bs, .postbody article"
    private val epRows = ".eplister li, .episodelist li, ul.eplister li, .bxcl ul li, #episode_list li, .episode-numbers a"
    private val servers = "select.mirror option, .mobius option, option[data-index], " +
        ".server-list li a[data-embed], .server-list li a[data-em], .server option, .player option"

    override suspend fun findShow(titles: List<String>, year: Int?): List<DhHit> {
        val out = LinkedHashMap<String, DhHit>()
        for (t in titles.take(3)) {
            val q = URLEncoder.encode(t, "UTF-8")
            val doc = DhHttp.doc(spec.searchUrl(q, 1), spec.base, spec.cf) ?: continue
            doc.select(cards).forEach { el ->
                val a = el.selectFirst("a[href]") ?: return@forEach
                val href = fixUrlNull(a.attr("href")) ?: return@forEach
                val title = el.selectFirst(".eggtitle")?.text()?.trim()
                    ?: el.selectFirst(".tt h2, .tt")?.text()?.trim()
                    ?: a.attr("title").trim().takeIf { it.isNotBlank() }
                    ?: return@forEach
                out.putIfAbsent(href, DhHit(href, title))
            }
            if (out.isNotEmpty()) break
        }
        return out.values.toList()
    }

    override suspend fun fetchEpisodes(showUrl: String): List<Episode> {
        var doc = DhHttp.doc(showUrl, spec.base, spec.cf) ?: return emptyList()
        val seriesLink = doc.selectFirst(".ts-breadcrumb a[href*='/anime/'], .allc a[href*='/anime/']")?.attr("href")
        if (!seriesLink.isNullOrBlank() && fixUrl(seriesLink) != showUrl && doc.select(epRows).isEmpty()) {
            DhHttp.doc(fixUrl(seriesLink), spec.base, spec.cf)?.let { doc = it }
        }
        val seriesTitle = doc.selectFirst("h1.entry-title")?.text()?.trim()
        val poster = fixUrlNull(doc.selectFirst(".thumb img, .thumbook img")?.img()
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content"))

        val rows = doc.select(epRows)
        if (rows.isEmpty()) {
            return listOf(newEpisode(showUrl) { name = seriesTitle ?: "Movie"; episode = 1; posterUrl = poster })
        }

        val eps = rows.mapNotNull { row ->
            val a = row.selectFirst("a[href]") ?: row.takeIf { it.tagName() == "a" && it.hasAttr("href") } ?: return@mapNotNull null
            val href = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
            val numHint = row.selectFirst(".epl-num, .epnum")?.text()?.trim()
            val text = listOfNotNull(
                row.selectFirst(".epl-title, .playinfo h3")?.text(),
                row.selectFirst(".playinfo span")?.text(),
                a.attr("title").takeIf { it.isNotBlank() },
                row.text()
            ).joinToString(" ")
            val p = EpisodeParser.parse(text, numHint, seriesTitle, spec.prefixFix)
            val date = row.selectFirst(".epl-date, .date, .time")?.text()?.trim()
            newEpisode(href) {
                name = p.name ?: p.number?.let { "Episode $it" } ?: "Episode"
                episode = p.number
                season = p.season
                posterUrl = fixUrlNull(row.selectFirst("img")?.img()) ?: poster
                if (!date.isNullOrBlank()) { description = date; runCatching { addDate(date, "MMMM d, yyyy") } }
            }
        }.distinctBy { it.data }

        val desc = eps.firstOrNull()?.episode ?: 0 > (eps.lastOrNull()?.episode ?: 0)
        return if (desc) eps.reversed() else eps
    }

    override suspend fun fetchLinks(data: String, sub: (SubtitleFile) -> Unit, cb: (ExtractorLink) -> Unit): Boolean {
        val doc = DhHttp.doc(data, spec.base, spec.cf) ?: return false
        val found = AtomicBoolean(false)
        val seenUrls = ConcurrentHashMap.newKeySet<String>()
        val seenStreams = ConcurrentHashMap.newKeySet<String>()
        val sem = Semaphore(4)

        val tracked: (ExtractorLink) -> Unit = { if (seenStreams.add(it.url)) { found.set(true); cb(it) } }
        val candidates = LinkedHashMap<String, String>()   // url -> label

        doc.select(servers).forEach { s ->
            val raw = s.attr("value").ifBlank { s.attr("data-em") }.ifBlank { s.attr("data-embed") }.trim()
            if (raw.isBlank()) return@forEach
            val dec = decodeB64(raw)
            val src = when {
                dec.contains("<iframe", true) -> Jsoup.parse(dec).selectFirst("iframe")?.iframeSrc()
                dec.startsWith("http", true) || dec.startsWith("//") -> dec
                else -> null
            }
            if (!src.isNullOrBlank()) candidates.putIfAbsent(src, s.text().trim().ifBlank { "Server" })
        }

        doc.selectFirst(".agn-player-shell")?.attr("data-default-embed")?.takeIf { it.isNotBlank() }?.let { b64 ->
            runCatching {
                Jsoup.parse(String(Base64.decode(b64, Base64.DEFAULT))).selectFirst("iframe")?.iframeSrc()
            }.getOrNull()?.let { candidates.putIfAbsent(it, "Default") }
        }

        doc.select("#pembed iframe, #embed_holder iframe, .player-area iframe, .playcon iframe, .playerx iframe, .video-content iframe, iframe")
            .forEach { f ->
                val s = f.iframeSrc() ?: return@forEach
                if (listOf("youtube", "disqus", "facebook", "google").none { s.contains(it, true) })
                    candidates.putIfAbsent(s, "Embed")
            }

        MacCms.playerUrl(doc.html())?.let { candidates.putIfAbsent(it, "Player") }

        if (candidates.isEmpty()) return false

        coroutineScope {
            candidates.map { (url, label) ->
                async {
                    sem.withPermit {
                        val norm = Router.normalize(url, spec.base)
                        val key = norm.substringBefore('?') +
                            (Regex("""[?&](?:v|id|vid|video)=[^&]+""").find(norm)?.value ?: "")
                        if (!seenUrls.add(key)) return@withPermit
                        withTimeoutOrNull(20_000L) { Router.invoke(norm, data, spec.base, sub, tracked) }
                    }
                }
            }.awaitAll()
        }
        return found.get()
    }
}

// ────────────────────── MacCMS (DonghuaFun) ──────────────────────

object MacCms {
    private val RE_PLAYER = Regex("""var\s+player_aaaa\s*=\s*(\{.*?\})\s*;""", RegexOption.DOT_MATCHES_ALL)
    private val RE_URL = Regex(""""url"\s*:\s*"([^"]+)"""")
    private val RE_ENC = Regex(""""encrypt"\s*:\s*(\d+)""")
    private val RE_SUB = Regex(""""(?:subt|vtt|zimu|subtitle|sub)"\s*:\s*"([^"]+)"""", RegexOption.IGNORE_CASE)

    fun playerUrl(html: String): String? {
        val json = RE_PLAYER.find(html)?.groupValues?.get(1) ?: return null
        var u = RE_URL.find(json)?.groupValues?.get(1)?.replace("\\/", "/") ?: return null
        when (RE_ENC.find(json)?.groupValues?.get(1)?.toIntOrNull() ?: 0) {
            1 -> u = runCatching { URLDecoder.decode(u, "UTF-8") }.getOrDefault(u)
            2 -> u = runCatching { URLDecoder.decode(String(Base64.decode(u, Base64.DEFAULT)), "UTF-8") }.getOrDefault(u)
        }
        if (u.contains("url=")) u = runCatching { URLDecoder.decode(u.substringAfter("url="), "UTF-8") }.getOrDefault(u)
        return u.takeIf { it.isNotBlank() }
    }

    fun subtitle(html: String): String? {
        val json = RE_PLAYER.find(html)?.groupValues?.get(1) ?: return null
        val raw = RE_SUB.find(json)?.groupValues?.get(1)?.replace("\\/", "/") ?: return null
        return raw.takeIf { it.isNotBlank() }
    }
}

class MacCmsScraper(private val spec: SiteSpec) : DhScraper {
    override val id = spec.id
    override val displayName = spec.displayName
    override val priority = spec.priority

    private val RE_ID = Regex("""/id/(\d+)\.html""")

    override suspend fun findShow(titles: List<String>, year: Int?): List<DhHit> {
        val out = LinkedHashMap<String, DhHit>()
        for (cat in listOf("time", "hits")) {
            for (page in 1..3) {
                val url = if (page == 1) "${spec.base}/index.php/vod/show/id/20/by/$cat.html"
                else "${spec.base}/index.php/vod/show/id/20/by/$cat/page/$page.html"
                val doc = DhHttp.doc(url, spec.base, false) ?: break
                val links = doc.select("a[href*='/vod/detail/id/']")
                if (links.isEmpty()) break
                links.forEach { a ->
                    val href = fixUrl(a.attr("href"))
                    val title = a.attr("title").ifBlank { a.selectFirst("img")?.attr("alt") ?: a.text() }.trim()
                    if (title.isNotBlank()) out.putIfAbsent(href, DhHit(href, title))
                }
            }
            if (out.isNotEmpty()) break
        }
        // Client-side filter: this site has no usable search endpoint.
        val norms = titles.map { TitleMatcher.norm(it) }
        return out.values.filter { h ->
            val n = TitleMatcher.norm(h.title)
            norms.any { it.isNotEmpty() && (n.contains(it) || it.contains(n)) }
        }
    }

    override suspend fun fetchEpisodes(showUrl: String): List<Episode> {
        val doc = DhHttp.doc(showUrl, spec.base, false) ?: return emptyList()
        val showId = RE_ID.find(showUrl)?.groupValues?.get(1).orEmpty()
        val tabs = doc.select(".anthology-tab a")
        val boxes = doc.select(".anthology-list-box")
        val map = sortedMapOf<Int, Episode>()

        boxes.forEachIndexed { i, box ->
            val tab = tabs.getOrNull(i)?.text()?.trim() ?: "Server ${i + 1}"
            if (tab.contains("vip", true)) return@forEachIndexed
            box.select("a[href*='/vod/play/id/']").forEach { a ->
                val url = fixUrl(a.attr("href"))
                val label = a.selectFirst("span")?.text()?.trim() ?: a.text().trim()
                val n = Regex("""\d+""").find(label)?.value?.toIntOrNull() ?: (map.size + 1)
                val token = "$tab||$url"
                val existing = map[n]
                if (existing == null) {
                    map[n] = newEpisode(token) { name = label.ifBlank { "EP $n" }; episode = n }
                } else if (!existing.data.contains(url)) {
                    existing.data += ",,$token"
                }
            }
        }
        if (map.isEmpty() && showId.isNotEmpty()) {
            return listOf(newEpisode("Backup||${spec.base}/index.php/vod/play/id/$showId/sid/1/nid/1.html") {
                name = "Episode 1"; episode = 1
            })
        }
        return map.values.toList()
    }

    override suspend fun fetchLinks(data: String, sub: (SubtitleFile) -> Unit, cb: (ExtractorLink) -> Unit): Boolean {
        val found = AtomicBoolean(false)
        val seen = ConcurrentHashMap.newKeySet<String>()
        val sem = Semaphore(4)
        val tracked: (ExtractorLink) -> Unit = { if (seen.add(it.url)) { found.set(true); cb(it) } }

        val sources = data.split(",,").distinctBy { it.split("||").getOrNull(1) ?: it }
        coroutineScope {
            sources.map { src ->
                async {
                    sem.withPermit {
                        val pageUrl = src.split("||").getOrNull(1) ?: return@withPermit
                        val html = DhHttp.text(pageUrl, spec.base, false) ?: return@withPermit
                        MacCms.subtitle(html)?.let { s -> runCatching { sub(SubtitleFile("English", fixUrl(s))) } }
                        val u = MacCms.playerUrl(html) ?: return@withPermit
                        withTimeoutOrNull(20_000L) { Router.invoke(u, pageUrl, spec.base, sub, tracked) }
                    }
                }
            }.awaitAll()
        }
        return found.get()
    }
}

// ────────────────────── extra extractor ──────────────────────

class DailymotionCustom : ExtractorApi() {
    override val name = "Dailymotion"
    override val mainUrl = "https://www.dailymotion.com"
    override val requiresReferer = false

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val id = url.substringAfterLast("/").substringBefore("?").takeIf { it.isNotBlank() } ?: return
        runCatching {
            val body = app.get("$mainUrl/player/metadata/video/$id",
                headers = mapOf("Referer" to "$mainUrl/")).text
            val m3u8 = Regex(""""type"\s*:\s*"application\\?/x-mpegURL"[^}]+"url"\s*:\s*"([^"]+)"""")
                .find(body)?.groupValues?.get(1)?.replace("\\/", "/")
                ?: Regex(""""url"\s*:\s*"([^"]+\.m3u8[^"]*)"""").find(body)?.groupValues?.get(1)?.replace("\\/", "/")
            if (!m3u8.isNullOrBlank()) {
                M3u8Helper.generateM3u8(name, m3u8, "$mainUrl/").forEach(callback)
            }
        }
    }
}
