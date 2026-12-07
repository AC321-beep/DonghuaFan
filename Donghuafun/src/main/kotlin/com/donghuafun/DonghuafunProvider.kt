package com.donghuafun

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class VodApiResponse(
    @JsonProperty("code") val code: Int? = null,
    @JsonProperty("pagecount") val pageCount: Int? = null,
    @JsonProperty("list") val list: List<VodItem>? = null
)

data class VodItem(
    @JsonProperty("vod_id") val vodId: Int? = null,
    @JsonProperty("vod_name") val vodName: String? = null,
    @JsonProperty("vod_en") val vodEn: String? = null,
    @JsonProperty("vod_sub") val vodSub: String? = null,
    @JsonProperty("vod_class") val vodClass: String? = null,
    @JsonProperty("vod_pic") val vodPic: String? = null,
    @JsonProperty("vod_pic_thumb") val vodPicThumb: String? = null,
    @JsonProperty("vod_remarks") val vodRemarks: String? = null,
    @JsonProperty("vod_version") val vodVersion: String? = null,
    @JsonProperty("vod_state") val vodState: String? = null,
    @JsonProperty("vod_time") val vodTime: String? = null,
    @JsonProperty("vod_hits") val vodHits: Int? = null,
    @JsonProperty("vod_content") val vodContent: String? = null,
    @JsonProperty("vod_blurb") val vodBlurb: String? = null,
    @JsonProperty("vod_year") val vodYear: String? = null,
    @JsonProperty("vod_play_from") val vodPlayFrom: String? = null,
    @JsonProperty("vod_play_url") val vodPlayUrl: String? = null
)

/**
 * DonghuaFun provider.
 *
 * Strategy: MacCMS JSON API first (/api.php/provide/vod/), HTML scraping as fallback.
 *  - mainPage / search / load  -> API, falling back to the original HTML scrapers
 *  - loadLinks                 -> resolves API play values directly; if a source yields
 *                                 nothing, falls back to parsing the play page (player_aaaa)
 */
class DonghuaFunProvider : MainAPI() {
    override var mainUrl = "https://donghuafun.com"
    override var name = "Donghuafun (4K)"
    override var lang = "zh"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime)

    companion object {
        private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        private const val NETWORK_TIMEOUT_MS = 12_000L
        private const val API_TIMEOUT_MS = 15_000L
        private const val EXTRACTOR_TIMEOUT_MS = 15_000L
        private const val MAX_CONCURRENT_SOURCES = 4

        // ---- API ----
        private const val API_PATH = "/api.php/provide/vod/"
        private const val DONGHUA_TYPE_ID = 20
        private const val MAX_API_PAGES = 30
        private const val CATALOGUE_TTL_MS = 10 * 60_000L
        private const val MAIN_PAGE_SIZE = 40

        // Episode data produced by the API path starts with this marker so loadLinks
        // can tell it apart from legacy "tab||playPageUrl" data.
        private const val API_DATA_PREFIX = "API|"
        private const val SERVER_SEP = "\$\$\$"

        private val catalogueMutex = Mutex()

        @Volatile
        private var catalogueCache: Pair<List<VodItem>, Long>? = null

        // ---- HTML main-page cache (fallback path only) ----
        private const val MAIN_PAGE_CACHE_TTL_MS = 5 * 60_000L

        private val RE_ID = Regex("""/id/(\d+)\.html""")
        private val RE_EP_NUM = Regex("""(\d+)""")
        private val RE_CONTROL_CHARS = Regex("[\\u0000-\\u001F]")

        private val RE_DM_IFRAME = Regex("""<iframe[^>]+src=['"]([^'"]*dailymotion[^'"]*)['"]""", RegexOption.IGNORE_CASE)
        private val RE_DM_TOKEN = Regex("""[?&]video=([^&"']+)""")
        private val RE_PLAYER_JSON = Regex("""var\s+player_aaaa\s*=\s*(\{.*?\})\s*(?:;|</script>)""", RegexOption.DOT_MATCHES_ALL)

        private val RE_URL = Regex(""""url"\s*:\s*"([^"]+)"""")
        private val RE_FROM = Regex(""""from"\s*:\s*"([^"]+)"""")
        private val RE_ENCRYPT = Regex(""""encrypt"\s*:\s*(\d+)""")
        private val RE_SUB_RAW = Regex(""""(?:subt|vtt|zimu|subtitle|sub)"\s*:\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
        private val RE_SUB_CONFIG = Regex("""subtitle:\s*\{\s*url:\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE)

        private val RE_TRACK_SRC = Regex("""<track[^>]+src=['"]([^'"]+)['"][^>]*>""", RegexOption.IGNORE_CASE)
        private val RE_ATTR_LABEL = Regex("""label\s*=\s*['"]([^'"]*)['"]""", RegexOption.IGNORE_CASE)
        private val RE_ATTR_SRCLANG = Regex("""srclang\s*=\s*['"]([^'"]*)['"]""", RegexOption.IGNORE_CASE)
        private val RE_ATTR_LANG = Regex("""lang\s*=\s*['"]([^'"]*)['"]""", RegexOption.IGNORE_CASE)

        private val RE_LANG_INDO = Regex("""\b(indonesia|indo|bahasa|id)\b""")
        private val RE_LANG_ENG = Regex("""\b(english|eng|rum)\b""")

        private val RE_RES_CLEAN = Regex("""\b\d{3,4}p\b""", RegexOption.IGNORE_CASE)
        private val RE_4K_CLEAN = Regex("""\b4k\b""", RegexOption.IGNORE_CASE)
        private val RE_SQUARE_CLEAN = Regex("""\[.*?]""")
        private val RE_ROUND_CLEAN = Regex("""\(.*?\)""")

        // Category keywords (used by both the API and the HTML paths)
        private val TRAILER_KEYWORDS = listOf(
            "trailer", "coming soon", "not yet aired",
            "upcoming", "releasing soon", "0 episode"
        )
        private val MOVIE_KEYWORDS = listOf(
            "movie", "film", "剧场版", "电影", "劇場版", "映画"
        )

        private val mainPageCache =
            ConcurrentHashMap<String, Pair<List<CachedCard>, Long>>()
    }

    private data class CachedCard(val response: SearchResponse, val containerText: String)

    private fun detailUrlToId(url: String): String =
        RE_ID.find(url)?.groupValues?.get(1) ?: ""

    private fun detailUrlOf(id: Int): String = "$mainUrl/index.php/vod/detail/id/$id.html"

    override val mainPage = mainPageOf(
        "$mainUrl/index.php/vod/show/id/20/by/time.html" to "Recently Updated",
        "$mainUrl/index.php/vod/show/id/20/by/hits.html" to "Most Popular",
        "$mainUrl/index.php/vod/show/id/20/by/time.html" to "Coming Soon",
        "$mainUrl/index.php/vod/show/id/20/by/time.html" to "Movies"
    )

    // =====================================================================
    //  API LAYER
    // =====================================================================

    private fun sanitizeJson(raw: String): String =
        raw.trimStart('\uFEFF', ' ').replace(RE_CONTROL_CHARS, " ")

    /**
     * Calls the MacCMS provide API. Returns null on any failure (network, non-JSON,
     * code != 1) so callers can fall back to HTML scraping.
     */
    private suspend fun apiFetch(query: String): VodApiResponse? {
        val requestUrl = "$mainUrl$API_PATH?$query"
        DonghuafunLogger.d("[API] Requesting: $requestUrl")

        val text = withTimeoutOrNull(API_TIMEOUT_MS) {
            try {
                app.get(
                    requestUrl,
                    headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Accept" to "application/json, text/plain, */*",
                        "Referer" to "$mainUrl/"
                    )
                ).text
            } catch (e: Exception) {
                DonghuafunLogger.e("[API] Network error for '$query': ${e.message}", e)
                null
            }
        }

        if (text == null) {
            DonghuafunLogger.w("[API] Timeout or null body for '$query'")
            return null
        }

        val parsed = tryParseJson<VodApiResponse>(sanitizeJson(text))
        if (parsed == null) {
            val preview = text.replace("\n", " ").take(180)
            DonghuafunLogger.w("[API] Non-JSON or parse failure for '$query'. Body preview: $preview")
            return null
        }

        val valid = parsed.takeIf { it.code == 1 && it.list != null }
        if (valid == null) {
            DonghuafunLogger.w("[API] Invalid payload for '$query': code=${parsed.code}, listNull=${parsed.list == null}")
        } else {
            DonghuafunLogger.d("[API] Success for '$query': items=${valid.list?.size ?: 0}, pageCount=${valid.pageCount}")
        }
        return valid
    }

    /**
     * Full catalogue (~200 titles), fetched once and cached. All home rows are derived from it
     * locally, so switching rows costs nothing. Returns an empty list if the API is unavailable.
     */
    private suspend fun getCatalogue(): List<VodItem> {
        catalogueCache?.let { (items, ts) ->
            if (System.currentTimeMillis() - ts < CATALOGUE_TTL_MS) {
                DonghuafunLogger.d("[Catalogue] Cache HIT (${items.size} items)")
                return items
            }
        }
        return catalogueMutex.withLock {
            catalogueCache?.let { (items, ts) ->
                if (System.currentTimeMillis() - ts < CATALOGUE_TTL_MS) {
                    DonghuafunLogger.d("[Catalogue] Cache HIT after lock (${items.size} items)")
                    return@withLock items
                }
            }

            DonghuafunLogger.d("[Catalogue] Cache MISS -> fetching API page 1")
            val first = apiFetch("ac=detail&t=$DONGHUA_TYPE_ID&pg=1")
            if (first == null) {
                DonghuafunLogger.w("[Catalogue] Page 1 API failed -> returning empty list")
                return@withLock emptyList()
            }

            val all = first.list.orEmpty().toMutableList()
            val pages = minOf(first.pageCount ?: 1, MAX_API_PAGES)

            if (pages > 1) {
                DonghuafunLogger.d("[Catalogue] Fetching remaining API pages 2..$pages")
                coroutineScope {
                    (2..pages).map { p ->
                        async { apiFetch("ac=detail&t=$DONGHUA_TYPE_ID&pg=$p")?.list.orEmpty() }
                    }.awaitAll().forEach { all.addAll(it) }
                }
            }

            val result = all.filter { it.vodId != null }.distinctBy { it.vodId }
            if (result.isNotEmpty()) {
                catalogueCache = result to System.currentTimeMillis()
                DonghuafunLogger.d("[Catalogue] Cached ${result.size} distinct items")
            } else {
                DonghuafunLogger.w("[Catalogue] API returned 0 valid items")
            }
            result
        }
    }

    private fun posterOf(item: VodItem): String? =
        listOf(item.vodPic, item.vodPicThumb)
            .firstOrNull { !it.isNullOrBlank() }
            ?.let { fixUrl(it.trim()) }

    private suspend fun toSearchResponse(item: VodItem): SearchResponse? {
        val id = item.vodId ?: return null
        val title = item.vodName?.trim().takeUnless { it.isNullOrEmpty() } ?: return null
        val poster = posterOf(item)
        return newAnimeSearchResponse(title, detailUrlOf(id), TvType.Anime) {
            this.posterUrl = poster
        }
    }

    private fun isUpcoming(item: VodItem): Boolean {
        val text = "${item.vodName.orEmpty()} ${item.vodRemarks.orEmpty()} ${item.vodVersion.orEmpty()} ${item.vodState.orEmpty()}"
        return TRAILER_KEYWORDS.any { text.contains(it, ignoreCase = true) }
    }

    private fun isMovie(item: VodItem): Boolean {
        val text = "${item.vodRemarks.orEmpty()} ${item.vodState.orEmpty()} ${item.vodVersion.orEmpty()} ${item.vodName.orEmpty()}"
        return MOVIE_KEYWORDS.any { text.contains(it, ignoreCase = true) }
    }

    private fun categoryItems(all: List<VodItem>, categoryName: String): List<VodItem> = when (categoryName) {
        "Recently Updated" -> all.filterNot { isUpcoming(it) }.sortedByDescending { it.vodTime.orEmpty() }
        "Most Popular" -> all.sortedByDescending { it.vodHits ?: 0 }
        "Coming Soon" -> all.filter { isUpcoming(it) }
        "Movies" -> all.filter { isMovie(it) && !isUpcoming(it) }.sortedByDescending { it.vodTime.orEmpty() }
        else -> all
    }

    private fun normalize(s: String?): String =
        s.orEmpty().lowercase().filter { it.isLetterOrDigit() }

    private fun matchesQuery(item: VodItem, query: String): Boolean {
        val nq = normalize(query)
        if (nq.isEmpty()) return false
        return normalize(item.vodName).contains(nq) ||
                normalize(item.vodEn).contains(nq) ||
                normalize(item.vodSub).contains(nq)
    }

    private fun cleanText(html: String?): String =
        html?.let { Jsoup.parse(it).text() }.orEmpty().replace('\u3000', ' ').trim()

    /** Same tags the HTML detail page yields from its /class/ links (vod_class). */
    private fun extractGenres(item: VodItem): List<String> =
        item.vodClass.orEmpty()
            .split(',', '，')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    /** Maps an API server code to a readable tab name so buildFinalName can detect the language. */
    private fun serverTabName(from: String): String {
        val lc = from.lowercase()
        return when {
            lc.startsWith("indo") -> "Indo $from"
            lc.startsWith("eng") -> "English $from"
            else -> from
        }
    }

    /**
     * Builds episodes from vod_play_from / vod_play_url.
     * Servers are separated by $$$, episodes by #, each episode is "EPxx$value".
     * Episodes are merged across servers by their number (NOT by position, because
     * servers cover different ranges). VIP servers are skipped.
     * Episode data = API|from||value||playPageUrl,,from||value||playPageUrl,,...
     */
    private suspend fun buildApiEpisodes(item: VodItem, showId: String): List<Episode> {
        val froms = item.vodPlayFrom.orEmpty().split(SERVER_SEP)
        val urls = item.vodPlayUrl.orEmpty().split(SERVER_SEP)
        DonghuafunLogger.d("[Load:API] showId=$showId -> servers=${froms.filter { it.isNotBlank() }}")

        val numbers = sortedMapOf<Int, MutableList<String>>()
        val labels = HashMap<Int, String>()

        for ((sIdx, from) in froms.withIndex()) {
            val code = from.trim()
            if (code.isEmpty() || code.contains("vip", ignoreCase = true)) continue
            val serverEpisodes = urls.getOrNull(sIdx).orEmpty()
            if (serverEpisodes.isBlank()) continue

            for ((nIdx, raw) in serverEpisodes.split("#").withIndex()) {
                if (raw.isBlank()) continue
                val dollar = raw.indexOf('$')
                val label = if (dollar >= 0) raw.substring(0, dollar).trim() else ""
                val value = (if (dollar >= 0) raw.substring(dollar + 1) else raw).trim()
                if (value.isEmpty()) continue

                val number = RE_EP_NUM.find(label)?.groupValues?.get(1)?.toIntOrNull()
                    ?.takeIf { it > 0 } ?: (nIdx + 1)
                val playUrl = "$mainUrl/index.php/vod/play/id/$showId/sid/${sIdx + 1}/nid/${nIdx + 1}.html"

                numbers.getOrPut(number) { mutableListOf() }.add("$code||$value||$playUrl")
                if (label.isNotEmpty()) labels.putIfAbsent(number, label)
            }
        }

        return numbers.map { (number, entries) ->
            newEpisode(API_DATA_PREFIX + entries.joinToString(",,")) {
                this.name = labels[number] ?: "Episode $number"
                this.episode = number
            }
        }
    }

    private suspend fun loadFromApi(item: VodItem, url: String, showId: String): LoadResponse? {
        val title = item.vodName?.trim().takeUnless { it.isNullOrEmpty() } ?: return null
        val episodes = buildApiEpisodes(item, showId)
        // No playable episodes from the API: let the original HTML load() handle it.
        if (episodes.isEmpty()) {
            DonghuafunLogger.w("[Load:API] showId=$showId ('$title') -> 0 playable episodes in API payload")
            return null
        }

        val description = cleanText(item.vodContent).ifEmpty { cleanText(item.vodBlurb) }
        val genres = extractGenres(item)
        val poster = posterOf(item)
        val yearValue = item.vodYear?.toIntOrNull()

        DonghuafunLogger.d("[Load:API] showId=$showId ('$title') -> Built ${episodes.size} episodes via API")

        // Same fields as the HTML load(): title, poster, plot, tags, year, episodes.
        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
            this.plot = description.ifEmpty { null }
            if (genres.isNotEmpty()) this.tags = genres
            yearValue?.let { this.year = it }
            addEpisodes(DubStatus.None, episodes)
        }
    }

    // =====================================================================
    //  MAIN PAGE
    // =====================================================================

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val catalogue = getCatalogue()
        if (catalogue.isNotEmpty()) {
            val items = categoryItems(catalogue, request.name)
            // HTML behaviour: "Most Popular" pages 40 at a time; the three filtered rows
            // load everything they match on page 1 (the HTML path scanned 5 pages at once).
            val pageSize = if (request.name == "Most Popular") MAIN_PAGE_SIZE else Int.MAX_VALUE
            val from = (page - 1).toLong() * pageSize
            val slice = if (from >= items.size) emptyList()
            else items.drop(from.toInt()).take(pageSize).mapNotNull { toSearchResponse(it) }
            val hasNext = request.name == "Most Popular" && from + pageSize < items.size
            DonghuafunLogger.d("[MainPage] '${request.name}' page=$page -> API path (${slice.size}/${items.size} items, hasNext=$hasNext)")
            return newHomePageResponse(request.name, slice, hasNext)
        }
        // API unavailable -> original HTML scraper
        DonghuafunLogger.w("[MainPage] '${request.name}' page=$page -> API unavailable, falling back to HTML path")
        return getMainPageHtml(page, request)
    }

    private suspend fun getMainPageHtml(page: Int, request: MainPageRequest): HomePageResponse {
        val isComingSoon = request.name == "Coming Soon"
        val isRecentlyUpdated = request.name == "Recently Updated"
        val isMovie = request.name == "Movies"

        val maxPagesToSearch = if (isComingSoon || isRecentlyUpdated || isMovie) 5 else 1
        val startPage = (page - 1) * maxPagesToSearch + 1
        val endPage = startPage + maxPagesToSearch - 1

        if (page == 1) {
            val cached = mainPageCache[request.data]
            if (cached != null && System.currentTimeMillis() - cached.second < MAIN_PAGE_CACHE_TTL_MS) {
                val filtered = filterByCategory(cached.first, request.name)
                DonghuafunLogger.d("[MainPage:HTML] '${request.name}' page=1 -> HTML Cache HIT (${filtered.size} items)")
                return newHomePageResponse(request.name, filtered, cached.first.isNotEmpty())
            }
        }

        DonghuafunLogger.d("[MainPage:HTML] '${request.name}' page=$page -> Scraping HTML pages $startPage..$endPage")
        val items = mutableListOf<CachedCard>()
        val hasNextPage = AtomicBoolean(false)

        coroutineScope {
            (startPage..endPage).map { p ->
                async {
                    val pageUrl = if (p == 1) request.data else request.data.replace(".html", "/page/$p.html")
                    val doc = withTimeoutOrNull(NETWORK_TIMEOUT_MS) {
                        try { app.get(pageUrl).document } catch (e: Exception) {
                            DonghuafunLogger.e("[MainPage:HTML] Fetch failed: $pageUrl", e)
                            null
                        }
                    }
                    if (doc != null) {
                        val elements = doc.select("a[href*='/vod/detail/id/']")
                        if (elements.isNotEmpty()) {
                            hasNextPage.set(true)
                            parseShowCardsRaw(doc)
                        } else emptyList()
                    } else emptyList()
                }
            }.awaitAll().forEach { items.addAll(it) }
        }

        val distinct = items.distinctBy { it.response.url }

        if (page == 1) {
            val now = System.currentTimeMillis()
            mainPageCache.entries.removeIf { now - it.value.second >= MAIN_PAGE_CACHE_TTL_MS }
            mainPageCache[request.data] = distinct to now
        }

        val filtered = filterByCategory(distinct, request.name)
        DonghuafunLogger.d("[MainPage:HTML] '${request.name}' page=$page -> Scraped ${filtered.size} items (hasNext=${hasNextPage.get()})")
        return newHomePageResponse(request.name, filtered, hasNextPage.get())
    }

    // =====================================================================
    //  SEARCH
    // =====================================================================

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()

        DonghuafunLogger.d("[Search] Query='$q' -> Step 1: Trying API search")
        // 1) API search
        val encoded = URLEncoder.encode(q, "UTF-8")
        val apiHits = apiFetch("ac=detail&t=$DONGHUA_TYPE_ID&wd=$encoded")?.list.orEmpty()
        if (apiHits.isNotEmpty()) {
            val mapped = apiHits.mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
            DonghuafunLogger.d("[Search] Query='$q' -> Step 1 (API search) succeeded with ${mapped.size} results")
            return mapped
        }

        // 2) Local filter over the cached catalogue (also matches Chinese / romanised names)
        DonghuafunLogger.d("[Search] Query='$q' -> Step 1 returned 0 results, trying Step 2: Catalogue filter")
        val catalogue = getCatalogue()
        if (catalogue.isNotEmpty()) {
            val localHits = catalogue.filter { matchesQuery(it, q) }
                .mapNotNull { toSearchResponse(it) }
                .distinctBy { it.url }
            DonghuafunLogger.d("[Search] Query='$q' -> Step 2 (Catalogue filter) returned ${localHits.size} results")
            return localHits
        }

        // 3) API fully unavailable -> original HTML crawl
        DonghuafunLogger.w("[Search] Query='$q' -> API unavailable, falling back to Step 3: HTML crawl")
        return searchHtml(q)
    }

    private suspend fun searchHtml(query: String): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val categoriesToScan = listOf("time", "hits")

        val pageResults = coroutineScope {
            categoriesToScan.map { category ->
                async {
                    val categoryResults = mutableListOf<SearchResponse>()
                    for (page in 1..10) {
                        val pageUrl = if (page == 1) {
                            "$mainUrl/index.php/vod/show/id/20/by/$category.html"
                        } else {
                            "$mainUrl/index.php/vod/show/id/20/by/$category/page/$page.html"
                        }

                        val doc = withTimeoutOrNull(NETWORK_TIMEOUT_MS) {
                            try { app.get(pageUrl).document } catch (e: Exception) { null }
                        } ?: break

                        val parsedCards = parseShowCards(doc)
                        if (parsedCards.isEmpty()) break

                        categoryResults.addAll(parsedCards.filter { it.name.contains(query, ignoreCase = true) })
                        val hasNext = doc.select("a.page-next:not(.disabled), a:contains(Next), a:contains(下一页)").isNotEmpty()
                        if (!hasNext) break
                    }
                    categoryResults
                }
            }.awaitAll()
        }

        results.addAll(pageResults.flatten())
        val distinct = results.distinctBy { it.url }
        DonghuafunLogger.d("[Search:HTML] Query='$query' -> Found ${distinct.size} results")
        return distinct
    }

    // =====================================================================
    //  LOAD
    // =====================================================================

    override suspend fun load(url: String): LoadResponse {
        val showId = detailUrlToId(url)
        DonghuafunLogger.d("[Load] URL=$url (showId='$showId')")

        if (showId.isNotEmpty()) {
            val item = apiFetch("ac=detail&ids=$showId")?.list?.firstOrNull()
            if (item != null) {
                val response = loadFromApi(item, url, showId)
                if (response != null) {
                    DonghuafunLogger.d("[Load] showId=$showId -> Completed via API path")
                    return response
                }
            }
        }
        // API unavailable or item missing -> original HTML scraper
        DonghuafunLogger.w("[Load] showId='$showId' -> Falling back to HTML scraper")
        return loadHtml(url)
    }

    private suspend fun loadHtml(url: String): LoadResponse {
        DonghuafunLogger.d("[Load:HTML] Fetching detail page: $url")
        val doc = withTimeoutOrNull(NETWORK_TIMEOUT_MS) { app.get(url).document }
            ?: throw ErrorLoadingException("Failed to load: $url")
        val showId = detailUrlToId(url)

        val title = doc.selectFirst("h1, .video-title, .detail-title")?.text()?.trim() ?: doc.title().substringBefore(" Donghua").trim()
        val poster = doc.selectFirst("meta[property='og:image']")?.attr("content") ?: doc.selectFirst(".detail-pic img, .video-cover img, .card-top img")?.attr("data-src") ?: doc.selectFirst("img.lazy")?.attr("data-src")
        val description = doc.selectFirst(".video-desc, .detail-desc, .card-text")?.text()?.trim() ?: doc.selectFirst("meta[name='description']")?.attr("content")
        val tags = doc.select("a[href*='/class/']").mapNotNull { it.text().trim().takeIf(String::isNotEmpty) }
        val year = doc.selectFirst("a[href*='/year/']")?.text()?.toIntOrNull()

        val episodes = mutableListOf<Episode>()
        val tabs = doc.select(".anthology-tab a.swiper-slide, .anthology-tab a")
        val listContainers = doc.select(".anthology-list-box")
        val episodeMap = mutableMapOf<Int, Episode>()

        for ((index, tab) in tabs.withIndex()) {
            if (index >= listContainers.size) continue
            val tabName = tab.text().trim()
            if (tabName.contains("vip", ignoreCase = true)) continue

            val container = listContainers[index]
            for (a in container.select("a[href*='/vod/play/id/$showId/']")) {
                val epUrl = fixUrl(a.attr("href"))
                val epName = a.selectFirst("span")?.text()?.trim() ?: a.text().trim()
                val epNumber = RE_EP_NUM.find(epName)?.groupValues?.get(1)?.toIntOrNull() ?: -1
                val finalNumber = if (epNumber > 0) epNumber else episodeMap.size + 1
                val epData = "$tabName||$epUrl"

                if (!episodeMap.containsKey(finalNumber)) {
                    episodeMap[finalNumber] = newEpisode(epData) {
                        name = epName.ifEmpty { "Episode $finalNumber" }
                        episode = finalNumber
                    }
                } else {
                    val existingEp = episodeMap[finalNumber]!!
                    if (!existingEp.data.contains(epUrl)) existingEp.data += ",,$epData"
                }
            }
        }

        episodes.addAll(episodeMap.toSortedMap().values)
        if (episodes.isEmpty() && showId.isNotEmpty()) {
            DonghuafunLogger.w("[Load:HTML] 0 episodes parsed for showId=$showId -> generating 50 backup EP links")
            for (n in 1..50) {
                val epUrl = "$mainUrl/index.php/vod/play/id/$showId/sid/1/nid/$n.html"
                episodes.add(newEpisode("Backup||$epUrl") { name = "EP$n" })
            }
        } else {
            DonghuafunLogger.d("[Load:HTML] '$title' -> Parsed ${episodes.size} episodes from ${tabs.size} tab(s)")
        }

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            posterUrl = poster?.let { fixUrl(it) }
            plot = description
            tags?.let { this.tags = it }
            year?.let { this.year = it }
            addEpisodes(DubStatus.None, episodes)
        }
    }

    // =====================================================================
    //  LINKS
    // =====================================================================

    private fun buildFinalName(link: ExtractorLink, tabName: String, fromName: String): String {
        var baseName = if (link.source == this.name) link.name else link.source

        baseName = baseName
            .replace("GeoDailymotion", "Dailymotion", ignoreCase = true)
            .replace("DonghuaFun Player", "DonghuaFun", ignoreCase = true)
            .replace(RE_RES_CLEAN, "")
            .replace(RE_4K_CLEAN, "")
            .replace(RE_SQUARE_CLEAN, "")
            .replace(RE_ROUND_CLEAN, "")
            .trim()

        if (baseName.isEmpty()) baseName = "Server"

        val concatNames = "$tabName $fromName ${link.name}".lowercase()
        val language = when {
            RE_LANG_INDO.containsMatchIn(concatNames) -> "Indo"
            RE_LANG_ENG.containsMatchIn(concatNames) -> "Eng"
            else -> ""
        }

        return buildString {
            append(baseName)
            if (language.isNotEmpty() && !baseName.contains(language, ignoreCase = true)) {
                append(" [$language]")
            }
        }.trim()
    }

    /**
     * Thread-safe link/subtitle sink with de-duplication.
     * Extractors may call back from multiple coroutines at once.
     */
    @Suppress("DEPRECATION", "DEPRECATION_ERROR")
    private inner class LinkCollector(
        val scope: CoroutineScope,
        private val subtitleCallback: (SubtitleFile) -> Unit,
        private val callback: (ExtractorLink) -> Unit
    ) {
        val linkFound = AtomicBoolean(false)
        private val seenCombos = ConcurrentHashMap.newKeySet<String>()
        private val seenSubtitleUrls = ConcurrentHashMap.newKeySet<String>()
        private val callbackLock = Any()
        private val subtitleLock = Any()

        fun emitSubtitle(sub: SubtitleFile) {
            if (!seenSubtitleUrls.add(sub.url)) return
            DonghuafunLogger.d("[Collector] Subtitle emitted: lang='${sub.lang}', url='${sub.url}'")
            synchronized(subtitleLock) { subtitleCallback.invoke(sub) }
        }

        fun emit(link: ExtractorLink, tabName: String, fromName: String) {
            val finalName = buildFinalName(link, tabName, fromName)
            val uniqueKey = "$finalName-${link.quality}"
            if (!seenCombos.add(uniqueKey)) {
                DonghuafunLogger.d("[Collector] Duplicate link skipped: $uniqueKey")
                return
            }

            linkFound.set(true)
            DonghuafunLogger.d("[Collector] Link emitted: name='$finalName', quality=${link.quality}, type=${link.type}, url='${link.url}'")

            // newExtractorLink is suspend, so it runs in a child of the enclosing coroutineScope.
            scope.launch {
                val renamedLink = newExtractorLink(
                    link.source,
                    finalName,
                    link.url,
                    link.type ?: ExtractorLinkType.VIDEO
                ) {
                    this.referer = link.referer
                    this.quality = link.quality
                    if (link.headers != null) this.headers = link.headers!!
                    this.extractorData = link.extractorData
                }

                synchronized(callbackLock) {
                    callback.invoke(renamedLink)
                }
            }
        }
    }

    @Suppress("DEPRECATION", "DEPRECATION_ERROR")
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val isApiData = data.startsWith(API_DATA_PREFIX)
        val rawSources = (if (isApiData) data.removePrefix(API_DATA_PREFIX) else data)
            .split(",,")
            .filter { it.isNotBlank() }

        val sources = if (isApiData) rawSources.distinct()
        else rawSources.distinctBy { it.split("||").getOrNull(1) ?: it }

        DonghuafunLogger.d("[LoadLinks] Start -> mode=${if (isApiData) "API" else "HTML"}, sources=${sources.size}")

        val serverCounter = AtomicInteger(1)
        val semaphore = Semaphore(MAX_CONCURRENT_SOURCES)

        return coroutineScope {
            val collector = LinkCollector(this, subtitleCallback, callback)

            sources.map { source ->
                async {
                    semaphore.withPermit {
                        val parts = source.split("||")
                        if (isApiData) {
                            resolveApiSource(parts, collector, serverCounter)
                        } else {
                            val tabName = parts.getOrNull(0) ?: ""
                            val playUrl = parts.getOrNull(1) ?: return@withPermit
                            DonghuafunLogger.d("[LoadLinks:HTML] Direct HTML source: tab='$tabName', playUrl='$playUrl'")
                            resolveViaPlayPage(tabName, playUrl, collector, serverCounter)
                        }
                    }
                }
            }.awaitAll()

            val result = collector.linkFound.get()
            DonghuafunLogger.d("[LoadLinks] Finished -> linkFound=$result")
            result
        }
    }

    /**
     * API path for one source: resolve the value from vod_play_url directly.
     * If nothing comes out, fall back to the play page (identical to the old behaviour).
     */
    private suspend fun resolveApiSource(
        parts: List<String>,
        collector: LinkCollector,
        serverCounter: AtomicInteger
    ) {
        val from = parts.getOrNull(0).orEmpty()
        val value = parts.getOrNull(1).orEmpty().trim().replace("\\/", "/")
        val playUrl = parts.getOrNull(2).orEmpty()
        if (value.isEmpty()) return

        DonghuafunLogger.d("[LoadLinks:API] Resolving source: from='$from', value='$value', playUrl='$playUrl'")
        val tabName = serverTabName(from)

        // GanjingWorld IDs are not playable without a direct m3u8 (same rule as before).
        val isGanjing = from.contains("ganjing", ignoreCase = true) ||
                value.contains("ganjingworld.com", ignoreCase = true)
        if (isGanjing && !value.contains(".m3u8", ignoreCase = true)) {
            DonghuafunLogger.d("[LoadLinks:API] Skipped GanjingWorld non-m3u8 entry: from='$from', value='$value'")
            return
        }

        val got = AtomicBoolean(false)
        val linkCallback: (ExtractorLink) -> Unit = { link ->
            got.set(true)
            collector.emit(link, tabName, from)
        }
        val subCallback: (SubtitleFile) -> Unit = { collector.emitSubtitle(it) }

        try {
            resolveApiValue(from, value, playUrl, subCallback, linkCallback)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DonghuafunLogger.e("[LoadLinks:API] Exception in resolveApiValue for '$from': ${e.message}", e)
            // fall through to the HTML fallback
        }

        if (!got.get() && playUrl.isNotBlank()) {
            DonghuafunLogger.w("[LoadLinks:API] Source '$from' yielded 0 links -> falling back to HTML play page: $playUrl")
            resolveViaPlayPage(tabName, playUrl, collector, serverCounter)
        }
    }

    private suspend fun resolveApiValue(
        from: String,
        value: String,
        playUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val fromLc = from.lowercase()
        val referer = playUrl.ifBlank { mainUrl }

        when {
            fromLc.contains("dailymotion") || value.contains("dailymotion.com", ignoreCase = true) -> {
                val tokenMatch = RE_DM_TOKEN.find(value)
                val normalized = when {
                    tokenMatch != null -> "https://www.dailymotion.com/video/${tokenMatch.groupValues[1]}"
                    value.startsWith("http") -> value
                    else -> "https://www.dailymotion.com/video/$value"
                }
                DonghuafunLogger.d("[LoadLinks:API] -> Dailymotion extractor: $normalized")
                withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                    loadExtractor(normalized, mainUrl, subtitleCallback, callback)
                }
            }

            fromLc.contains("rumble") || value.contains("rumble.com", ignoreCase = true) -> {
                val rumbleUrl = if (value.startsWith("http")) value else "https://rumble.com/embed/$value"
                DonghuafunLogger.d("[LoadLinks:API] -> Rumble extractor: $rumbleUrl")
                withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                    Rumble().getUrl(rumbleUrl, referer, subtitleCallback, callback)
                }
            }

            value.contains(".m3u8", ignoreCase = true) -> {
                val extractorUrl = if (value.startsWith("http")) "https://play.donghuafun.com/m3u8/?url=$value" else value
                DonghuafunLogger.d("[LoadLinks:API] -> M3U8 extractor: $extractorUrl")
                withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                    loadExtractor(extractorUrl, "https://donghuafun.com/", subtitleCallback, callback)
                }
            }

            value.startsWith("http") -> {
                DonghuafunLogger.d("[LoadLinks:API] -> Generic loadExtractor: $value")
                withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                    loadExtractor(value, referer, subtitleCallback, callback)
                }
            }

            else -> {
                DonghuafunLogger.d("[LoadLinks:API] -> Bare ID '$value' (from='$from') unhandled directly, triggering play-page fallback")
            }
        }
    }

    /**
     * Original HTML path: fetch the play page, read player_aaaa, decode and route by server type.
     * Used for legacy episode data and as the fallback when the API value does not resolve.
     */
    @Suppress("DEPRECATION", "DEPRECATION_ERROR")
    private suspend fun resolveViaPlayPage(
        tabName: String,
        detailPageUrl: String,
        collector: LinkCollector,
        serverCounter: AtomicInteger
    ) {
        DonghuafunLogger.d("[LoadLinks:HTML] Fetching play page (tab='$tabName'): $detailPageUrl")
        val headers = mapOf("User-Agent" to USER_AGENT, "Referer" to detailPageUrl, "Origin" to mainUrl)
        val response = withTimeoutOrNull(NETWORK_TIMEOUT_MS) {
            try { app.get(detailPageUrl, headers = headers) } catch (e: Exception) {
                DonghuafunLogger.e("[LoadLinks:HTML] Failed to fetch $detailPageUrl: ${e.message}", e)
                null
            }
        } ?: return

        val html = response.text
        val subCallback: (SubtitleFile) -> Unit = { collector.emitSubtitle(it) }

        val dailymotionToken = RE_DM_IFRAME.findAll(html)
            .mapNotNull { m -> RE_DM_TOKEN.find(m.groupValues[1])?.groupValues?.get(1) }
            .firstOrNull()

        val playerJson = RE_PLAYER_JSON.find(html)?.groupValues?.get(1)
        if (playerJson == null) {
            DonghuafunLogger.w("[LoadLinks:HTML] player_aaaa not found on $detailPageUrl (htmlLen=${html.length})")
            return
        }

        var rawUrl = RE_URL.find(playerJson)?.groupValues?.get(1)?.replace("\\/", "/") ?: ""
        val from = RE_FROM.find(playerJson)?.groupValues?.get(1) ?: ""
        val encrypt = RE_ENCRYPT.find(playerJson)?.groupValues?.get(1)?.toIntOrNull() ?: 0

        if (encrypt == 1) {
            rawUrl = URLDecoder.decode(rawUrl, "UTF-8")
        } else if (encrypt == 2) {
            rawUrl = URLDecoder.decode(String(Base64.decode(rawUrl, Base64.DEFAULT)), "UTF-8")
        }

        DonghuafunLogger.d("[LoadLinks:HTML] player_aaaa: from='$from', encrypt=$encrypt, rawUrl='$rawUrl', dmToken=$dailymotionToken")

        val subUrlRaw = RE_SUB_RAW.find(playerJson)?.groupValues?.get(1)?.replace("\\/", "/") ?: ""
        if (subUrlRaw.isNotEmpty()) {
            var decodedSub = subUrlRaw
            try {
                if (encrypt == 1 && !decodedSub.startsWith("http")) {
                    decodedSub = URLDecoder.decode(decodedSub, "UTF-8")
                } else if (encrypt == 2 && !decodedSub.startsWith("http") && !decodedSub.startsWith("/")) {
                    decodedSub = URLDecoder.decode(String(Base64.decode(decodedSub, Base64.DEFAULT)), "UTF-8")
                }
            } catch (e: Exception) {
                decodedSub = subUrlRaw
            }
            if (decodedSub.isNotBlank()) collector.emitSubtitle(SubtitleFile("English", fixUrl(decodedSub)))
        }

        RE_TRACK_SRC.findAll(html).forEach { track ->
            val trackTag = track.value
            val trackSrc = track.groupValues[1]
            if (trackSrc.isNotBlank()) {
                val label = RE_ATTR_LABEL.find(trackTag)?.groupValues?.get(1).orEmpty()
                    .ifEmpty { RE_ATTR_SRCLANG.find(trackTag)?.groupValues?.get(1).orEmpty() }
                    .ifEmpty { RE_ATTR_LANG.find(trackTag)?.groupValues?.get(1).orEmpty() }
                    .ifEmpty { "English" }
                collector.emitSubtitle(SubtitleFile(label, fixUrl(trackSrc)))
            }
        }

        val playerConfigSub = RE_SUB_CONFIG.find(html)?.groupValues?.get(1)?.replace("\\/", "/")
        if (!playerConfigSub.isNullOrBlank()) collector.emitSubtitle(SubtitleFile("English", fixUrl(playerConfigSub)))

        if (rawUrl.contains("url=")) rawUrl = URLDecoder.decode(rawUrl.substringAfter("url="), "UTF-8")
        val isM3u8 = rawUrl.contains(".m3u8", ignoreCase = true)

        if ((rawUrl.contains("ganjingworld.com", ignoreCase = true) || from.contains("ganjing", ignoreCase = true)) && !isM3u8) {
            DonghuafunLogger.d("[LoadLinks:HTML] Skipped GanjingWorld non-m3u8 entry: from='$from', rawUrl='$rawUrl'")
            return
        }

        val collectionCallback: (ExtractorLink) -> Unit = { link -> collector.emit(link, tabName, from) }

        when {
            dailymotionToken != null -> {
                DonghuafunLogger.d("[LoadLinks:HTML] -> Dailymotion iframe token: $dailymotionToken")
                withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                    loadExtractor("https://www.dailymotion.com/video/$dailymotionToken", mainUrl, subCallback, collectionCallback)
                }
            }
            from.equals("dailymotion", ignoreCase = true) -> {
                val videoIdMatch = RE_DM_TOKEN.find(rawUrl)
                val normalizedUrl = if (videoIdMatch != null) "https://www.dailymotion.com/video/${videoIdMatch.groupValues[1]}"
                else if (rawUrl.startsWith("http")) rawUrl else "https://www.dailymotion.com/video/$rawUrl"

                DonghuafunLogger.d("[LoadLinks:HTML] -> Dailymotion from='$from': $normalizedUrl")
                withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                    loadExtractor(normalizedUrl, mainUrl, subCallback, collectionCallback)
                }
            }
            rawUrl.contains("rumble.com", ignoreCase = true) || from.contains("rumble", ignoreCase = true) -> {
                val finalRumbleUrl = if (rawUrl.startsWith("http")) rawUrl else "https://rumble.com/embed/$rawUrl"
                DonghuafunLogger.d("[LoadLinks:HTML] -> Rumble extractor: $finalRumbleUrl")
                withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                    Rumble().getUrl(finalRumbleUrl, detailPageUrl, subCallback, collectionCallback)
                }
            }
            isM3u8 -> {
                val extractorUrl = if (rawUrl.startsWith("http")) "https://play.donghuafun.com/m3u8/?url=$rawUrl" else rawUrl
                DonghuafunLogger.d("[LoadLinks:HTML] -> M3U8 extractor: $extractorUrl")
                withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                    loadExtractor(extractorUrl, "https://donghuafun.com/", subCallback, collectionCallback)
                }
            }
            rawUrl.isNotEmpty() -> {
                DonghuafunLogger.d("[LoadLinks:HTML] -> Generic loadExtractor: $rawUrl")
                val loaded = withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                    loadExtractor(rawUrl, detailPageUrl, subCallback, collectionCallback)
                }
                if (loaded != true) {
                    val hostName = from.ifEmpty { "Server ${serverCounter.getAndIncrement()}" }
                        .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }

                    DonghuafunLogger.d("[LoadLinks:HTML] -> Direct VIDEO fallback link: host='$hostName', url='$rawUrl'")
                    collector.scope.launch {
                        val fallbackLink = newExtractorLink(name, hostName, rawUrl, ExtractorLinkType.VIDEO) {
                            this.headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "https://donghuafun.com/", "Origin" to "https://donghuafun.com")
                            this.referer = "https://donghuafun.com/"
                            this.quality = Qualities.Unknown.value
                        }
                        collector.emit(fallbackLink, tabName, from)
                    }
                }
            }
        }
    }

    // =====================================================================
    //  HTML PARSING HELPERS (fallback path)
    // =====================================================================

    private fun parseShowCardsRaw(doc: Document): List<CachedCard> {
        return doc.select("a[href*='/vod/detail/id/']")
            .distinctBy { it.attr("href") }
            .mapNotNull { a ->
                val parent1 = a.parent()
                val parent2 = a.parent()?.parent()
                val parent3 = a.parent()?.parent()?.parent()
                val container = when {
                    parent3 != null && parent3.select("a[href*='/vod/detail/id/']").distinctBy { it.attr("href") }.size == 1 -> parent3
                    parent2 != null && parent2.select("a[href*='/vod/detail/id/']").distinctBy { it.attr("href") }.size == 1 -> parent2
                    parent1 != null && parent1.select("a[href*='/vod/detail/id/']").distinctBy { it.attr("href") }.size == 1 -> parent1
                    else -> a
                }

                val href = fixUrl(a.attr("href"))
                val title = a.attr("title").ifEmpty { a.selectFirst("img")?.attr("alt") ?: a.text() }.trim()
                if (title.isEmpty()) return@mapNotNull null
                val poster = a.selectFirst("img")?.let { it.attr("data-src").ifEmpty { it.attr("src") } }?.takeUnless { it.startsWith("data:") }?.let { fixUrl(it) }
                val response = newAnimeSearchResponse(title, href, TvType.Anime) { this.posterUrl = poster }
                CachedCard(response, container.text())
            }
    }

    private fun filterByCategory(cached: List<CachedCard>, categoryName: String): List<SearchResponse> {
        return cached.filter { card ->
            val text = card.containerText
            val containsTrailer = TRAILER_KEYWORDS.any { text.contains(it, ignoreCase = true) }
            when (categoryName) {
                "Coming Soon" -> containsTrailer
                "Recently Updated" -> !containsTrailer
                "Movies" -> MOVIE_KEYWORDS.any { text.contains(it, ignoreCase = true) } && !containsTrailer
                else -> true
            }
        }.map { it.response }
    }

    private fun parseShowCards(
        doc: Document,
        isComingSoon: Boolean = false,
        isRecentlyUpdated: Boolean = false,
        isMovie: Boolean = false
    ): List<SearchResponse> {
        return doc.select("a[href*='/vod/detail/id/']")
            .distinctBy { it.attr("href") }
            .filter { a ->
                val parent1 = a.parent()
                val parent2 = a.parent()?.parent()
                val parent3 = a.parent()?.parent()?.parent()
                val container = when {
                    parent3 != null && parent3.select("a[href*='/vod/detail/id/']").distinctBy { it.attr("href") }.size == 1 -> parent3
                    parent2 != null && parent2.select("a[href*='/vod/detail/id/']").distinctBy { it.attr("href") }.size == 1 -> parent2
                    parent1 != null && parent1.select("a[href*='/vod/detail/id/']").distinctBy { it.attr("href") }.size == 1 -> parent1
                    else -> a
                }
                val cardText = container.text()
                val containsTrailerKeyword = TRAILER_KEYWORDS.any { keyword -> cardText.contains(keyword, ignoreCase = true) }
                val containsMovieKeyword = MOVIE_KEYWORDS.any { keyword -> cardText.contains(keyword, ignoreCase = true) }

                when {
                    isComingSoon -> containsTrailerKeyword
                    isRecentlyUpdated -> !containsTrailerKeyword
                    isMovie -> containsMovieKeyword && !containsTrailerKeyword
                    else -> true
                }
            }
            .mapNotNull { a ->
                val href = fixUrl(a.attr("href"))
                val title = a.attr("title").ifEmpty { a.selectFirst("img")?.attr("alt") ?: a.text() }.trim()
                if (title.isEmpty()) return@mapNotNull null
                val poster = a.selectFirst("img")?.let { it.attr("data-src").ifEmpty { it.attr("src") } }?.takeUnless { it.startsWith("data:") }?.let { fixUrl(it) }
                newAnimeSearchResponse(title, href, TvType.Anime) { this.posterUrl = poster }
            }
    }
}
