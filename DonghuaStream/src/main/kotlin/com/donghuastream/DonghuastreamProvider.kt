package com.donghuastream

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

open class DonghuastreamProvider : MainAPI() {
    override var mainUrl = "https://donghuastream.org"
    override var name = "DonghuaStream"
    override val hasMainPage = true
    override var lang = "zh"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
        "Referer" to mainUrl,
        "Origin" to mainUrl
    )

    // PRE-COMPILED REGEXES
    private val junkRegex = Regex("(?i)(English Sub|Multiple Subtitles|Subtitles|Good Sub|Download Link|Download Linl|\\(4K\\)|\\[4K\\]|\\(1080p\\)|\\[1080p\\]|4K|1080p|720p|Full Movie|Eps Full|Movie)")
    private val epJunkRegex = Regex("(?i)(Episode|Ep\\.?|Part|SP|Special)\\s*\\d+.*")
    private val nonAlphaNumericRegex = Regex("[^a-zA-Z0-9]")
    private val fullMovieRegex = Regex("""(?i)\bfull\b""")
    private val primaryEpRegex = Regex("""(?i)(?:Episode|Eps?|Ep\.)\s*(\d+(?:\s*[-~]\s*\d+)?)""")
    private val secondaryEpRegex = Regex("""(?i)(?:Part|SP|Special)\s*(\d+(?:\s*[-~]\s*\d+)?)""")
    private val rangeRegex = Regex("""\b(\d+[-~]\d+)\b""")
    private val digitsRegex = Regex("""\d+""")
    private val videoIdRegex = Regex("""[?&]video=([a-zA-Z0-9_-]+)""")
    private val qualityRegex = Regex("""(?i)(4K|1080p|720p|2160p|HD|SD)""")
    private val titleCleanRegex = Regex("(?i)\\s*(Episode|Movie).*")

    // Robust Date Regexes
    private val dateRegex = Regex("""([a-zA-Z]{3,}\s+\d{1,2},\s+\d{4}|\d{1,2}\s+[a-zA-Z]{3,}\s+\d{4}|\d{4}-\d{2}-\d{2})""")
    private val isoDateRegex = Regex("""^\d{4}-\d{2}-\d{2}$""")
    private val relativeDateRegex = Regex("""(?i)\d+\s+(mins?|hours?|days?|weeks?|months?|years?)\s+ago""")

    private data class ParsedCard(
        val response: SearchResponse,
        val postId: String?,
        val isSeriesUrl: Boolean,
        val rawEpisodeTitle: String
    )

    private data class CachedLatestEpisode(
        val url: String,
        val rawTitle: String,
        val posterUrl: String?,
        val postId: String?,
        val seriesTitleKey: String
    )

    // Layer 1 + Option B in-memory latest-episode cache
    private val latestEpByPostId = ConcurrentHashMap<String, CachedLatestEpisode>()
    private val latestEpBySeriesUrl = ConcurrentHashMap<String, CachedLatestEpisode>()
    private val latestEpByTitleKey = ConcurrentHashMap<String, CachedLatestEpisode>()
    private val homeSyncMutex = Mutex()
    @Volatile
    private var lastHomeSyncMs = 0L
    private val homeSyncTtlMs = 5 * 60 * 1000L

    private fun normalizeUrl(rawUrl: String): String {
        val fixed = httpsify(fixUrl(rawUrl)).trim().substringBefore('#')
        return if (fixed.contains('?')) fixed else fixed.trimEnd('/') + "/"
    }

    private fun isSeriesUrl(url: String): Boolean {
        return url.contains("/anime/") && !url.endsWith("/anime/") && !url.contains("?")
    }

    private fun normalizeTitleKey(name: String): String {
        return name.replace(junkRegex, "")
            .replace(epJunkRegex, "")
            .replace(nonAlphaNumericRegex, "")
            .lowercase()
    }

    private fun cacheHomeDocument(homeDoc: Document) {
        val latestContainer = homeDoc.selectFirst("div.bixbox:has(.releases.latesthome)")
            ?: homeDoc.select(".bixbox").find {
                val headerTitle = it.selectFirst("h2, h3, .moxhead, .sec-title")?.text() ?: ""
                headerTitle.contains("Latest", ignoreCase = true) || headerTitle.contains("Recent", ignoreCase = true)
            }
        val hotContainer = homeDoc.selectFirst("div.bixbox:has(.releases.hothome)")

        val articles = buildList {
            latestContainer?.select("article")?.let { addAll(it) }
            hotContainer?.select("article")?.let { addAll(it) }
        }

        val seenPostIds = HashSet<String>()
        val seenTitleKeys = HashSet<String>()

        for (article in articles) {
            val card = article.toParsedCard() ?: continue
            if (card.isSeriesUrl) continue

            val titleKey = normalizeTitleKey(card.response.name)
            val cached = CachedLatestEpisode(
                url = card.response.url,
                rawTitle = card.rawEpisodeTitle,
                posterUrl = card.response.posterUrl,
                postId = card.postId,
                seriesTitleKey = titleKey
            )

            if (card.postId != null && seenPostIds.add(card.postId)) {
                latestEpByPostId[card.postId] = cached
            }
            if (titleKey.isNotBlank() && seenTitleKeys.add(titleKey)) {
                latestEpByTitleKey[titleKey] = cached
            }
        }

        lastHomeSyncMs = System.currentTimeMillis()
    }

    private suspend fun ensureFreshHomeCache() {
        val now = System.currentTimeMillis()
        if (now - lastHomeSyncMs < homeSyncTtlMs && latestEpByPostId.isNotEmpty()) return

        homeSyncMutex.withLock {
            if (System.currentTimeMillis() - lastHomeSyncMs < homeSyncTtlMs && latestEpByPostId.isNotEmpty()) {
                return
            }
            val homeDoc = withTimeoutOrNull(8_000L) {
                try {
                    val headers = defaultHeaders + mapOf("Cache-Control" to "no-cache", "Pragma" to "no-cache")
                    app.get("$mainUrl/", headers = headers, cacheTime = 0).document
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
            if (homeDoc != null) {
                cacheHomeDocument(homeDoc)
            }
        }
    }

    override val mainPage = mainPageOf(
        "anime/?status=&type=&order=update&page=" to "Recently Updated",
        "special_edition" to "Special Edition"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.name == "Special Edition") {
            val combinedResults = coroutineScope {
                val movieDeferred = async {
                    try {
                        app.get("$mainUrl${if (page == 1) "" else "/pagg/$page"}/?s=movie", headers = defaultHeaders, cacheTime = 0).document
                    } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                }
                val specialDeferred = async {
                    try {
                        app.get("$mainUrl${if (page == 1) "" else "/pagg/$page"}/?s=special", headers = defaultHeaders, cacheTime = 0).document
                    } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                }

                val movieResults = movieDeferred.await()?.select("div.listupd article")?.mapNotNull { it.toSearchResult() } ?: emptyList()
                val specialResults = specialDeferred.await()?.select("div.listupd article")?.mapNotNull { it.toSearchResult() } ?: emptyList()

                (movieResults + specialResults).distinctBy { it.url }
            }

            return newHomePageResponse(
                list = HomePageList(request.name, combinedResults, isHorizontalImages = false),
                hasNext = combinedResults.isNotEmpty()
            )
        }

        val home = if (page == 1) {
            coroutineScope {
                val headers = defaultHeaders + mapOf("Cache-Control" to "no-cache", "Pragma" to "no-cache")
                val homeDocDeferred = async {
                    try { app.get("$mainUrl/", headers = headers, cacheTime = 0).document }
                    catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                }
                val dirDocDeferred = async {
                    try { app.get("$mainUrl/${request.data}1", headers = headers, cacheTime = 0).document }
                    catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                }

                val homeDoc = homeDocDeferred.await()
                val dirDoc = dirDocDeferred.await()

                // Layer 1: record standalone latest episodes from homepage before swapping to /anime/ URLs
                if (homeDoc != null) {
                    cacheHomeDocument(homeDoc)
                }

                val latestContainer = homeDoc?.selectFirst("div.bixbox:has(.releases.latesthome)")
                    ?: homeDoc?.select(".bixbox")?.find {
                        val headerTitle = it.selectFirst("h2, h3, .moxhead, .sec-title")?.text() ?: ""
                        headerTitle.contains("Latest", ignoreCase = true) || headerTitle.contains("Recent", ignoreCase = true)
                    }

                val homeCards = latestContainer?.select("article")?.mapNotNull { it.toParsedCard() } ?: emptyList()
                val dirCards = dirDoc?.select("div.listupd article")?.mapNotNull { it.toParsedCard() } ?: emptyList()

                val dirByPostId = dirCards.filter { it.isSeriesUrl && it.postId != null }.associateBy { it.postId!! }
                val dirByTitle = dirCards.filter { it.isSeriesUrl }.associateBy { normalizeTitleKey(it.response.name) }

                // Keep homepage Latest Release order while mapping episode URLs onto canonical /anime/ URLs
                val resolvedHome = homeCards.map { card ->
                    if (card.isSeriesUrl) {
                        card
                    } else {
                        val matchedSeries = card.postId?.let { dirByPostId[it] }
                            ?: dirByTitle[normalizeTitleKey(card.response.name)]

                        if (matchedSeries != null) {
                            latestEpBySeriesUrl[matchedSeries.response.url] = CachedLatestEpisode(
                                url = card.response.url,
                                rawTitle = card.rawEpisodeTitle,
                                posterUrl = card.response.posterUrl,
                                postId = card.postId,
                                seriesTitleKey = normalizeTitleKey(card.response.name)
                            )
                            matchedSeries
                        } else {
                            card
                        }
                    }
                }

                (resolvedHome + dirCards)
                    .distinctBy { it.postId ?: normalizeTitleKey(it.response.name) }
                    .map { it.response }
            }
        } else {
            app.get("$mainUrl/${request.data}$page", headers = defaultHeaders, cacheTime = 0)
                .document.select("div.listupd article")
                .mapNotNull { it.toSearchResult() }
        }

        return newHomePageResponse(
            list = HomePageList(request.name, home, isHorizontalImages = false),
            hasNext = home.isNotEmpty()
        )
    }

    private fun Element.toParsedCard(): ParsedCard? {
        val aTag = this.selectFirst("div.bsx > a, a[href]") ?: return null

        val seriesTitle = this.selectFirst(".tt")?.ownText()?.trim()?.takeIf { it.isNotBlank() }
            ?: aTag.attr("title").trim().takeIf { it.isNotBlank() }
            ?: this.selectFirst(".tt h2, h2, h3, h4")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: aTag.text().trim().takeIf { it.isNotBlank() }
            ?: return null

        val rawEpisodeTitle = aTag.attr("title").trim().takeIf { it.isNotBlank() }
            ?: this.selectFirst(".tt h2, h2, h3, h4")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: seriesTitle

        val rawHref = fixUrlNull(aTag.attr("href")) ?: return null
        val href = normalizeUrl(rawHref)
        val posterUrl = fixUrlNull(this.getImageAttr())
        val postId = aTag.attr("rel").trim().takeIf { it.isNotEmpty() && it.all(Char::isDigit) }

        val response = newMovieSearchResponse(seriesTitle, href, TvType.Anime) {
            this.posterUrl = posterUrl
        }

        return ParsedCard(
            response = response,
            postId = postId,
            isSeriesUrl = isSeriesUrl(href),
            rawEpisodeTitle = rawEpisodeTitle
        )
    }

    private fun Element.toSearchResult(): SearchResponse? = toParsedCard()?.response

    private fun Element.getImageAttr(): String? {
        val img = if (this.tagName() == "img") this else selectFirst("img")
        val candidates = listOfNotNull(
            attr("data-src"),
            attr("data-lazy-src"),
            img?.attr("data-src"),
            img?.attr("data-lazy-src"),
            attr("src"),
            img?.attr("src")
        )
        return candidates
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() && !it.startsWith("data:", ignoreCase = true) }
    }

    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        val encoded = URLEncoder.encode(query, "UTF-8")
        (1..3).map { page ->
            async {
                try {
                    val url = "$mainUrl/pagg/$page/?s=$encoded"
                    app.get(url, headers = defaultHeaders).document
                        .select("div.listupd article")
                        .mapNotNull { it.toSearchResult() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
            }
        }.awaitAll().flatten().distinctBy { it.url }
    }

    private fun getEpisodesElements(document: Document): Elements {
        return document.select("table tbody tr:not(:has(th)), div.episodelist ul li, div.eplister ul li, ul.eplister li, .ep_list li, .episodelist li, .eplister li, #episodelist li, .lsteps li, .list1 li").takeIf { it.isNotEmpty() }
            ?: document.select("div.episodelist a[href], div.eplister a[href], .ep_list a[href], .episodelist a[href], .eplister a[href], #episodelist a[href], .lsteps a[href], .list1 a[href]")
    }

    private fun isEpisodePage(document: Document): Boolean {
        return document.selectFirst(
            "article[itemtype$=Episode], div.megavid, div.video-content, select.mirror, div.naveps, div.single-info, #singlepisode"
        ) != null
    }

    private fun extractSeriesPostId(document: Document): String? {
        return listOfNotNull(
            document.selectFirst(".bookmark[data-id]")?.attr("data-id"),
            document.selectFirst("input#comment_post_ID")?.attr("value"),
            document.selectFirst("article[id^=post-]")?.id()?.removePrefix("post-")
        ).map { it.trim() }
            .firstOrNull { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    private fun extractEpisodePageDate(document: Document): String? {
        val visibleDate = document.selectFirst(".lm .year .updated, .updated, time[itemprop=datePublished]")?.text()?.trim()
        if (!visibleDate.isNullOrBlank()) return visibleDate

        val metaPublished = document.selectFirst("meta[property=article:published_time]")?.attr("content")?.trim()
        if (!metaPublished.isNullOrBlank()) {
            dateRegex.find(metaPublished)?.value?.trim()?.let { return it }
        }

        val yearText = document.selectFirst(".lm .year")?.text().orEmpty()
        return dateRegex.find(yearText)?.value?.trim()
            ?: relativeDateRegex.find(yearText)?.value?.trim()
    }

    private fun extractSeriesUrl(document: Document, currentUrl: String): String? {
        val rootUrl = normalizeUrl(mainUrl)
        val candidates = buildList {
            addAll(document.select(".naveps .nvsc a[href]"))
            addAll(document.select("#singlepisode .headlist a[href]"))
            addAll(document.select(".lm .year a[href*=/anime/]"))
            addAll(document.select("div.ts-breadcrumb a[href]"))
        }

        // 1. Prefer a same-origin /anime/<slug>/ link (avoids stale external links in .entry-content)
        val canonicalAnime = candidates.firstNotNullOfOrNull { el ->
            val h = el.attr("href").trim()
            if (h.isBlank()) return@firstNotNullOfOrNull null
            val norm = normalizeUrl(h)
            if (norm != currentUrl && norm.startsWith(rootUrl) && isSeriesUrl(norm)) norm else null
        }
        if (canonicalAnime != null) return canonicalAnime

        // 2. Fallback: non-root, non-current breadcrumb link on the same domain
        return document.select("div.ts-breadcrumb a[href]").asReversed().firstNotNullOfOrNull { el ->
            val h = el.attr("href").trim()
            if (h.isBlank()) return@firstNotNullOfOrNull null
            val norm = normalizeUrl(h)
            if (norm != currentUrl &&
                norm != rootUrl &&
                norm.startsWith(rootUrl) &&
                !norm.endsWith("/anime/") &&
                !norm.endsWith("/movie/") &&
                !norm.endsWith("/series/")
            ) norm else null
        }
    }

    private fun findCachedLatestEntry(
        seriesPostId: String?,
        canonicalUrl: String,
        title: String
    ): CachedLatestEpisode? {
        return seriesPostId?.let { latestEpByPostId[it] }
            ?: latestEpBySeriesUrl[canonicalUrl]
            ?: normalizeTitleKey(title).takeIf { it.isNotBlank() }?.let { key ->
                latestEpByTitleKey[key]?.takeIf { candidate ->
                    seriesPostId == null || candidate.postId == null || candidate.postId == seriesPostId
                }
            }
    }

    private fun isEpisodeMissing(existing: List<Episode>, candidate: Episode): Boolean {
        val normUrl = normalizeUrl(candidate.data)
        if (existing.any { normalizeUrl(it.data) == normUrl }) return false
        if (candidate.episode != null && existing.any { it.episode == candidate.episode }) return false
        return true
    }

    private suspend fun fetchStandaloneEpisodeExtras(cached: CachedLatestEpisode): List<Episode> {
        val fallbackEp = buildEpisode(
            href = cached.url,
            rawTitle = cached.rawTitle,
            posterUrl = cached.posterUrl ?: "",
            extractedDate = null
        )

        val epDoc = withTimeoutOrNull(8_000L) {
            try {
                app.get(cached.url, headers = defaultHeaders, cacheTime = 0).document
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        } ?: return listOf(fallbackEp)

        val sidebarEpisodes = parseEpisodes(getEpisodesElements(epDoc))
        val epRawTitle = epDoc.selectFirst("h1.entry-title")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: cached.rawTitle
        val epPoster = epDoc.selectFirst(".tb img, .single-info .thumb img")?.getImageAttr()?.let(::fixUrlNull)
            ?: epDoc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?: cached.posterUrl
            ?: ""
        val epDate = extractEpisodePageDate(epDoc)

        val currentEp = buildEpisode(
            href = cached.url,
            rawTitle = epRawTitle,
            posterUrl = epPoster,
            extractedDate = epDate
        )

        return mergeEpisodes(sidebarEpisodes, listOf(currentEp))
    }

    private fun mergeEpisodes(primary: List<Episode>, extras: List<Episode>): List<Episode> {
        if (extras.isEmpty()) return primary

        val merged = primary.toMutableList()
        val seenUrls = primary.mapTo(HashSet()) { normalizeUrl(it.data) }
        val seenNumbers = primary.mapNotNullTo(HashSet()) { it.episode }

        val missing = mutableListOf<Episode>()
        for (ep in extras) {
            val normUrl = normalizeUrl(ep.data)
            if (normUrl in seenUrls) continue
            if (ep.episode != null && ep.episode in seenNumbers) continue
            seenUrls.add(normUrl)
            ep.episode?.let { seenNumbers.add(it) }
            missing.add(ep)
        }

        if (missing.isNotEmpty()) {
            missing.sortBy { it.episode ?: Int.MAX_VALUE }
            merged.addAll(missing)
        }
        return merged
    }

    override suspend fun load(url: String): LoadResponse {
        return loadInternal(normalizeUrl(url), allowRedirect = true, extraEpisodes = emptyList())
    }

    private suspend fun loadInternal(
        url: String,
        allowRedirect: Boolean,
        extraEpisodes: List<Episode>
    ): LoadResponse {
        // Option B: on series loads, lazily refresh the homepage cache in parallel if stale/empty
        val document = coroutineScope {
            val docDeferred = async {
                app.get(url, headers = defaultHeaders, cacheTime = 0).document
            }
            val syncDeferred = if (!allowRedirect || isSeriesUrl(url)) {
                async { ensureFreshHomeCache() }
            } else {
                null
            }

            val doc = docDeferred.await()
            syncDeferred?.await()
            doc
        }

        if (isEpisodePage(document)) {
            // Layer 2: preserve the standalone episode + sidebar list before redirecting to /anime/
            val epRawTitle = document.selectFirst("h1.entry-title")?.text()?.trim() ?: ""
            val epPoster = document.selectFirst(".tb img, .single-info .thumb img")?.getImageAttr()?.let(::fixUrlNull)
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
                ?: ""
            val epDate = extractEpisodePageDate(document)

            val currentEpisode = buildEpisode(
                href = url,
                rawTitle = epRawTitle,
                posterUrl = epPoster,
                extractedDate = epDate
            )
            val sidebarEpisodes = parseEpisodes(getEpisodesElements(document))
            val combinedExtras = mergeEpisodes(sidebarEpisodes, listOf(currentEpisode) + extraEpisodes)

            if (allowRedirect) {
                val seriesUrl = extractSeriesUrl(document, url)
                if (!seriesUrl.isNullOrBlank() && seriesUrl != url) {
                    return loadInternal(seriesUrl, allowRedirect = false, extraEpisodes = combinedExtras)
                }
            }

            // Fallback only if a standalone episode/movie has no /anime/ parent page
            val title = document.selectFirst(".single-info .infox h2[itemprop=partOfSeries]")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: epRawTitle.replace(titleCleanRegex, "").trim()
            val description = document.selectFirst(".single-info .desc")?.text()?.trim()

            if (combinedExtras.size > 1 || sidebarEpisodes.isNotEmpty()) {
                return newTvSeriesLoadResponse(title, url, TvType.Anime, combinedExtras) {
                    this.posterUrl = epPoster
                    this.plot = description
                }
            }

            return newMovieLoadResponse(title, url, TvType.AnimeMovie, url) {
                this.posterUrl = epPoster
                this.plot = description
            }
        }

        val rootUrl = normalizeUrl(mainUrl)
        val canonicalUrl = document.selectFirst("link[rel=canonical]")
            ?.attr("href")
            ?.takeIf { it.isNotBlank() }
            ?.let(::normalizeUrl)
            ?.takeIf { it.startsWith(rootUrl) && isSeriesUrl(it) }
            ?: url

        val title = document.selectFirst("h1.entry-title")?.text()?.trim() ?: ""
        val poster = document.selectFirst("div.ime img, div.thumb img")?.getImageAttr()?.let(::fixUrlNull)
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?: ""
        // Prefer .synp .entry-content (actual synopsis) over .desc (SEO boilerplate earlier in the DOM)
        val description = document.selectFirst("div.synp div.entry-content, div.entry-content")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("div.desc")?.text()?.trim()?.takeIf { it.isNotBlank() }
        val type = document.selectFirst(".spe")?.text() ?: ""
        val isMovieType = type.contains("Movie", ignoreCase = true)

        val seriesPostId = extractSeriesPostId(document)
        val seriesEpisodes = parseEpisodes(getEpisodesElements(document))

        // First merge any Layer 2 redirect extras (which already include dates)
        var episodes = mergeEpisodes(seriesEpisodes, extraEpisodes)

        // If a newer standalone episode from homepage is still missing, fetch its page once for the real date + sidebar
        val cachedLatest = findCachedLatestEntry(seriesPostId, canonicalUrl, title)
        if (cachedLatest != null) {
            val probeEpisode = buildEpisode(
                href = cachedLatest.url,
                rawTitle = cachedLatest.rawTitle,
                posterUrl = cachedLatest.posterUrl ?: "",
                extractedDate = null
            )
            if (isEpisodeMissing(episodes, probeEpisode)) {
                val standaloneExtras = fetchStandaloneEpisodeExtras(cachedLatest)
                episodes = mergeEpisodes(episodes, standaloneExtras)
            }
        }

        return if (!isMovieType || episodes.size > 1) {
            newTvSeriesLoadResponse(title, canonicalUrl, TvType.Anime, episodes) {
                this.posterUrl = poster
                this.plot = description
            }
        } else {
            val href = episodes.firstOrNull()?.data ?: canonicalUrl
            newMovieLoadResponse(title, canonicalUrl, TvType.AnimeMovie, href) {
                this.posterUrl = poster
                this.plot = description
            }
        }
    }

    private fun buildEpisode(
        href: String,
        rawTitle: String,
        posterUrl: String,
        extractedDate: String?
    ): Episode {
        val isFullMovie = rawTitle.contains("Full Movie", ignoreCase = true) ||
            rawTitle.contains("Eps Full", ignoreCase = true) ||
            fullMovieRegex.containsMatchIn(rawTitle)

        val trueEpMatch = primaryEpRegex.find(rawTitle) ?: secondaryEpRegex.find(rawTitle)
        val matchStr = trueEpMatch?.groupValues?.get(1)?.trim()

        var episodeNum: Int? = null
        val epName: String

        if (isFullMovie && matchStr == null) {
            episodeNum = 0
            epName = "Full Movie"
        } else if (matchStr != null) {
            episodeNum = digitsRegex.find(matchStr)?.value?.toIntOrNull()
            epName = "Episode $matchStr"
        } else {
            val rangeMatch = rangeRegex.find(rawTitle)
            if (rangeMatch != null) {
                val rawRange = rangeMatch.groupValues[1]
                episodeNum = digitsRegex.find(rawRange)?.value?.toIntOrNull()
                epName = "Episode $rawRange"
            } else {
                val cleanedTitle = rawTitle.replace(qualityRegex, "")
                val numbers = digitsRegex.findAll(cleanedTitle).map { it.value }.toList()

                episodeNum = numbers.lastOrNull { num ->
                    !(num.length == 4 && num.startsWith("20"))
                }?.toIntOrNull()

                epName = if (episodeNum != null) "Episode $episodeNum" else "Episode"
            }
        }

        return newEpisode(normalizeUrl(href)) {
            this.name = epName
            this.episode = episodeNum
            this.posterUrl = posterUrl

            if (!extractedDate.isNullOrBlank()) {
                val format = if (isoDateRegex.matches(extractedDate)) "yyyy-MM-dd" else "MMMM d, yyyy"
                this.addDate(extractedDate, format = format)
                this.description = extractedDate
            }
        }
    }

    private fun parseEpisodes(epElements: Elements): List<Episode> {
        return epElements.mapNotNull { info ->
            val aTag = info.selectFirst("a[href]") ?: info.takeIf { it.tagName() == "a" && it.hasAttr("href") }
            val href1 = aTag?.attr("href") ?: return@mapNotNull null

            val rawTitle = info.selectFirst(".epl-title, .ep-title, .playinfo h4, .title, h2, h3, h4")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: aTag.attr("title").trim().takeIf { it.isNotBlank() }
                ?: aTag.text().trim().takeIf { it.isNotBlank() }
                ?: info.text().trim()

            val posterr = info.selectFirst("img")?.getImageAttr()?.let { fixUrlNull(it) } ?: ""

            // --- LAYERED DATE EXTRACTION ---
            val cssDate = info.selectFirst(".epl-date, .date, .time, .rightoff, .epdate, .published, .released")?.text()?.trim()
            val fullText = info.text()

            val extractedDate = cssDate.takeIf { !it.isNullOrBlank() }
                ?: dateRegex.find(fullText)?.value?.trim()
                ?: relativeDateRegex.find(fullText)?.value?.trim()

            buildEpisode(
                href = href1,
                rawTitle = rawTitle,
                posterUrl = posterr,
                extractedDate = extractedDate
            )
        }.reversed()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Timeout on the episode page fetch — a hung page no longer blocks the UI
        val doc = withTimeoutOrNull(15_000L) {
            try { app.get(data, headers = defaultHeaders).document } catch (e: Exception) { null }
        } ?: return false

        val options = doc.select("option[data-index]")

        val found = AtomicBoolean(false)
        val callbackLock = Any()
        val subtitleLock = Any()
        val semaphore = Semaphore(4)  // cap parallel extractor calls

        fun emitLink(link: ExtractorLink) {
            found.set(true)
            synchronized(callbackLock) { callback(link) }
        }

        fun emitSubtitle(sub: SubtitleFile) {
            synchronized(subtitleLock) { subtitleCallback(sub) }
        }

        suspend fun invokeExtractor(iframeUrl: String, label: String) {
            var finalUrl = iframeUrl
            var extReferer = iframeUrl

            if (!finalUrl.contains("ok.ru", ignoreCase = true) &&
                finalUrl.contains("dailymotion", ignoreCase = true)
            ) {
                val videoIdMatch = videoIdRegex.find(finalUrl)
                if (videoIdMatch != null) {
                    finalUrl = "https://www.dailymotion.com/video/${videoIdMatch.groupValues[1]}"
                    extReferer = mainUrl
                }
            }

            val wrappedCallback: (ExtractorLink) -> Unit = { emitLink(it) }
            val wrappedSubtitle: (SubtitleFile) -> Unit = { emitSubtitle(it) }

            when {
                "ok.ru" in finalUrl || "odnoklassniki.ru" in finalUrl ->
                    OkRuCustom().getUrl(finalUrl, extReferer, wrappedSubtitle, wrappedCallback)

                "rumble.com" in finalUrl ->
                    Rumble().getUrl(finalUrl, finalUrl, wrappedSubtitle, wrappedCallback)

                "play.streamplay.co.in" in finalUrl ->
                    PlayStreamplay().getUrl(finalUrl, finalUrl, wrappedSubtitle, wrappedCallback)

                finalUrl.endsWith(".mp4") ->
                    wrappedCallback(
                        newExtractorLink(label, label, finalUrl, INFER_TYPE) {
                            this.referer = mainUrl
                            this.quality = getQualityFromName(label)
                        }
                    )

                else ->
                    loadExtractor(finalUrl, referer = extReferer, wrappedSubtitle, wrappedCallback)
            }
        }

        // Decode all mirror options first (CPU-only, fast)
        val decoded = options.mapNotNull { option ->
            val base64 = option.attr("value")
            if (base64.isBlank()) return@mapNotNull null
            val label = option.text().trim()
            val src = try {
                Jsoup.parse(base64Decode(base64)).selectFirst("iframe")?.attr("src")
            } catch (_: Exception) {
                null
            }
            src?.let { httpsify(it) to label }
        }

        // Fallback: no mirrors -> use the default player iframe
        val finalSources = if (decoded.isEmpty()) {
            doc.selectFirst("#pembed iframe, .player-embed iframe, #embed_holder iframe, .video-content iframe, .player-area iframe, .playcon iframe")
                ?.attr("src")
                ?.let(::httpsify)
                ?.let { listOf(it to "Server") }
                ?: emptyList()
        } else decoded

        // Fire all extractors in parallel — links stream to the UI as they resolve
        coroutineScope {
            finalSources.map { (url, label) ->
                async {
                    semaphore.withPermit {
                        try {
                            withTimeoutOrNull(20_000L) {
                                invokeExtractor(url, label)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // swallow — one bad extractor doesn't kill the rest
                        }
                    }
                }
            }.awaitAll()
        }

        return found.get()
    }
}
