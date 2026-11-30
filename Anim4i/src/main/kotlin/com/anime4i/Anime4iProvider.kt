package com.anime4i

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class Anime4iProvider : MainAPI() {
    override var mainUrl = "https://anime4i.com"
    override var name = "Anime4i"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.Movie, TvType.AsianDrama)

    private companion object {
        const val PAGE_FETCH_TIMEOUT_MS = 20_000L  // Increased from 15s
        const val MAX_RETRIES = 2
    }

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl
    )

    // Fixed: More specific selector - only match article.bs (not div.bsx which is a child)
    private val cardSelector = "article.bs"
    
    // Section-specific selectors for homepage parsing
    private val latestSectionSelector = "div.listupd.normal div.excstf article.bs"
    private val popularSectionSelector = "div.listupd.popularslider div.popconslide article.bs"

    override val mainPage = mainPageOf(
        "anime/?status=&type=&order=update" to "Latest Releases",
        "anime/?status=&type=&order=popular" to "Popular Today"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = "$mainUrl/${request.data}&page=$page"

        val document = fetchWithRetry(url) ?: return newHomePageResponse(request.name, emptyList())

        val items = document.select(cardSelector)
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }

        return newHomePageResponse(request.name, items)
    }

    // New: Retry logic for reliability
    private suspend fun fetchWithRetry(url: String, retries: Int = MAX_RETRIES): org.jsoup.nodes.Document? {
        for (attempt in 0..retries) {
            try {
                val doc = withTimeoutOrNull(PAGE_FETCH_TIMEOUT_MS) {
                    app.get(url, headers = defaultHeaders).document
                }
                if (doc != null) return doc
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (attempt == retries) return null
                // Wait before retry
                kotlinx.coroutines.delay(1000L * (attempt + 1))
            }
        }
        return null
    }

    private fun Element.toSearchResult(): AnimeSearchResponse? {
        val a = this.selectFirst("a") ?: return null
        val title = a.attr("title").ifEmpty { 
            this.selectFirst(".tt h2, .tt")?.text() ?: "" 
        }.trim()
        if (title.isBlank()) return null

        val href = fixUrlNull(a.attr("href")) ?: return null
        val posterUrl = fixUrlNull(
            this.selectFirst("img")?.let { img ->
                img.attr("data-src").ifEmpty { 
                    img.attr("src").ifEmpty { 
                        img.attr("data-lazy-src") 
                    } 
                }
            }
        )

        val epString = this.selectFirst(".epx")?.text()?.replace(Regex("[^0-9]"), "")
        val epNum = epString?.toIntOrNull()

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
            addSub(epNum)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val results = coroutineScope {
            (1..2).map { page ->
                async {
                    try {
                        val url = if (page == 1) "$mainUrl/?s=$encoded" else "$mainUrl/page/$page/?s=$encoded"
                        val document = fetchWithRetry(url) ?: return@async emptyList()
                        document.select(cardSelector).mapNotNull { it.toSearchResult() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }
        return results.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        var document = fetchWithRetry(url) ?: throw Exception("Failed to load page")

        // If user clicks a direct episode link, resolve the parent anime series page
        if (url.contains("-episode-")) {
            val seriesHref = document.selectFirst(
                ".allep a, .ts-breadcrumb li:nth-child(2) a, a.series, .naveps .nve a[href*='/anime/']"
            )?.attr("href")

            if (!seriesHref.isNullOrBlank() && seriesHref != url) {
                try {
                    document = fetchWithRetry(seriesHref) ?: document
                } catch (_: Exception) {}
            }
        }

        val title = document.selectFirst("h1.entry-title, .infox h1")?.text()?.trim() ?: ""
        val poster = fixUrlNull(
            document.selectFirst("meta[property=og:image]")?.attr("content")
                ?: document.selectFirst(".thumb img, .infox .thumb img")?.attr("src")
        )
        val description = document.selectFirst(".entry-content, .infox .desc, .mindes")?.text()?.trim()

        var epListElements = document.select(".episodelist li, .eplister li")
        if (epListElements.isEmpty()) {
            val epPage = document.selectFirst(".episodelist li > a, .eplister li > a")?.attr("href") ?: ""
            if (epPage.isNotBlank() && epPage != url) {
                try {
                    val doc = fetchWithRetry(epPage)
                    if (doc != null) {
                        epListElements = doc.select(".episodelist li, .eplister li")
                    }
                } catch (_: Exception) {}
            }
        }

        data class OrderedEpisode(val ep: Episode, val number: Double?, val date: Long?, val index: Int)

        val entries = epListElements.mapIndexedNotNull { index, info ->
            val href = info.selectFirst("a")?.attr("href") ?: return@mapIndexedNotNull null
            val episodeText = info.selectFirst(".epl-num")?.text()
                ?: info.selectFirst(".epl-title")?.text()
                ?: info.selectFirst("a span")?.text()
                ?: "Episode"
            val dateText = info.selectFirst(".epl-date, .date, .time")?.text()?.trim()

            val name = episodeText.trim()
            val number = parseEpisodeNumber(fixUrl(href), name)

            OrderedEpisode(
                ep = newEpisode(href) {
                    this.name = name
                    this.posterUrl = poster
                    this.episode = number?.toInt()
                    if (!dateText.isNullOrBlank()) this.description = dateText
                },
                number = number,
                date = parseReleaseDate(dateText),
                index = index
            )
        }.distinctBy { it.ep.data }

        val episodes = entries.sortedWith { a, b ->
            when {
                a.number != null && b.number != null -> a.number.compareTo(b.number)
                    .takeIf { it != 0 } ?: compareValuesBy(a, b) { it.date ?: Long.MAX_VALUE }
                a.date != null && b.date != null -> a.date.compareTo(b.date)
                a.number != null -> -1
                b.number != null -> 1
                a.date != null -> -1
                b.date != null -> 1
                else -> a.index.compareTo(b.index)
            }
        }.map { it.ep }

        val finalEpisodes = episodes.ifEmpty {
            listOf(
                newEpisode(url) {
                    this.name = title
                    this.posterUrl = poster
                }
            )
        }

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
            this.plot = description
            addEpisodes(DubStatus.Subbed, finalEpisodes)
        }
    }

    // Episode ordering helpers
    private val hrefEpNumRegex = Regex("""-episode[-\s]*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val nameEpNumRegex = Regex("""(?i)(?:episode|ep)[\s.:#_-]*(\d+(?:\.\d+)?)|(\d+(?:\.\d+)?)""")

    private val dateFormats = listOf(
        "MMMM d, yyyy", "MMM d, yyyy", "d MMMM yyyy", "d MMM yyyy", "yyyy-MM-dd"
    )

    private fun parseEpisodeNumber(href: String, name: String): Double? {
        hrefEpNumRegex.find(href)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { return it }
        nameEpNumRegex.find(name)?.groupValues?.let { g ->
            return (g[1].ifBlank { g[2] }).toDoubleOrNull()
        }
        return null
    }

    private fun parseReleaseDate(text: String?): Long? {
        if (text.isNullOrBlank()) return null
        val cleaned = text.trim().replace(Regex("\\s+"), " ")
        for (pattern in dateFormats) {
            try {
                val sdf = SimpleDateFormat(pattern, Locale.ENGLISH).apply { isLenient = true }
                return sdf.parse(cleaned)?.time
            } catch (_: Exception) {}
        }
        return null
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = fetchWithRetry(data) ?: return false

        val extractedIframeUrls = ConcurrentHashMap.newKeySet<String>()
        val yieldedStreamUrls = ConcurrentHashMap.newKeySet<String>()
        val yieldedSubtitleUrls = ConcurrentHashMap.newKeySet<String>()

        val trackingCallback: (ExtractorLink) -> Unit = { link ->
            if (yieldedStreamUrls.add(link.url)) {
                callback(link)
            }
        }

        val trackingSubtitleCallback: (SubtitleFile) -> Unit = { sub ->
            if (yieldedSubtitleUrls.add(sub.url)) {
                subtitleCallback(sub)
            }
        }

        suspend fun invokeExtractor(iframeUrl: String, label: String) {
            var finalUrl = iframeUrl.trim()

            if (finalUrl.startsWith("//")) {
                finalUrl = "https:$finalUrl"
            } else if (finalUrl.startsWith("/")) {
                finalUrl = "$mainUrl$finalUrl"
            } else if (!finalUrl.startsWith("http")) {
                finalUrl = "https://$finalUrl"
            }

            if (finalUrl.contains("ok.ru") || finalUrl.contains("odnoklassniki.ru")) {
                val okId = Regex("""/video(?:embed)?/(\d+)""").find(finalUrl)?.groupValues?.get(1)
                    ?: finalUrl.substringAfterLast("/")
                finalUrl = "https://ok.ru/videoembed/$okId"
            }

            val dedupUrl = finalUrl.substringBefore("?")
            if (!extractedIframeUrls.add(dedupUrl)) return

            try {
                if ("ok.ru" in finalUrl || "odnoklassniki.ru" in finalUrl) {
                    OkRuCustom().getUrl(finalUrl, mainUrl, trackingSubtitleCallback, trackingCallback)
                } else {
                    loadExtractor(finalUrl, referer = mainUrl, trackingSubtitleCallback, trackingCallback)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {}
        }

        val rawHtml = document.html()
        val globalUrlRegex = Regex("""https?://(?:www\.)?(?:ok\.ru|odnoklassniki\.ru|dailymotion\.com|dai\.ly)[^"'\s<>]+""")
        val rawMatches = globalUrlRegex.findAll(rawHtml)
            .map { it.value.replace("\\/", "/") }
            .toList()

        val serverElements = document.select(
            "select.mirror option, .mobius option, .server-list li a[data-embed], .server-list li a[data-em], select[name='server'] option"
        )

        val directIframeSrcs = document
            .select("#pembed iframe, #embed_holder iframe, .playerx iframe, .video-content iframe, .player-embed iframe, iframe")
            .mapNotNull { iframe ->
                val src = iframe.attr("src")
                if (src.isNotBlank() && !src.contains("youtube", true) && !src.contains("disqus", true)) src else null
            }

        coroutineScope {
            rawMatches.map { cleanUrl ->
                async { invokeExtractor(cleanUrl, "Raw Source") }
            }.awaitAll()

            serverElements.map { server ->
                async {
                    val rawData = server.attr("value")
                        .ifBlank { server.attr("data-em").ifBlank { server.attr("data-embed") } }
                        .trim()
                    if (rawData.isBlank()) return@async

                    val iframeSrc = when {
                        rawData.startsWith("http") || rawData.startsWith("//") -> rawData
                        rawData.startsWith("<iframe", ignoreCase = true) ->
                            Jsoup.parse(rawData).selectFirst("iframe")?.attr("src") ?: ""
                        else -> try {
                            val decoded = String(Base64.decode(rawData, Base64.DEFAULT))
                            if (decoded.contains("<iframe", ignoreCase = true)) {
                                Jsoup.parse(decoded).selectFirst("iframe")?.attr("src") ?: decoded
                            } else decoded
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            ""
                        }
                    }

                    if (iframeSrc.isNotBlank()) {
                        invokeExtractor(iframeSrc, server.text().trim())
                    }
                }
            }.awaitAll()

            directIframeSrcs.map { src ->
                async { invokeExtractor(src, "Direct Server") }
            }.awaitAll()
        }

        return true
    }
}

// ---------------------------------------------------------
// CUSTOM EXTRACTORS
// ---------------------------------------------------------

class OkRuCustom : ExtractorApi() {
    override val name = "OkRu"
    override val mainUrl = "https://ok.ru"
    override val requiresReferer = false

    companion object {
        private val RE_VIDEO_ID = Regex("""/video(?:embed)?/(\d+)""")
        private val RE_MID_PARAM = Regex("""[?&]mid=(\d+)""")

        private val QUALITY_MAP = mapOf(
            "mobile" to Qualities.P144.value,
            "lowest" to Qualities.P240.value,
            "low"    to Qualities.P360.value,
            "sd"     to Qualities.P480.value,
            "hd"     to Qualities.P720.value,
            "full"   to Qualities.P1080.value,
            "quad"   to Qualities.P1440.value,
            "ultra"  to Qualities.P2160.value,
        )
    }

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        try {
            val id = RE_VIDEO_ID.find(url)?.groupValues?.get(1)
                ?: RE_MID_PARAM.find(url)?.groupValues?.get(1)
                ?: url.substringAfterLast("/").substringBefore("?")
            if (id.isBlank() || !id.all { it.isDigit() }) return

            val apiUrl = "https://ok.ru/dk?cmd=videoPlayerMetadata&mid=$id"
            val json = app.post(apiUrl).parsedSafe<OkRuResponse>() ?: return

            json.videos?.forEach { video ->
                val qName = video.name?.lowercase().orEmpty()
                val vidUrl = video.url.orEmpty()
                if (vidUrl.isBlank() || vidUrl.contains("usr_login")) return@forEach

                val qualityValue = QUALITY_MAP[qName] ?: Qualities.Unknown.value
                val displayLabel = if (qualityValue != Qualities.Unknown.value) "MP4 ${qualityValue}p" else "MP4 $qName"

                callback(
                    newExtractorLink(
                        name = "${this.name} MP4",
                        source = "${this.name} $displayLabel",
                        url = vidUrl.replace("\\u0026", "&").replace("\\/", "/"),
                        type = INFER_TYPE
                    ) {
                        this.referer = "https://ok.ru/"
                        this.quality = qualityValue
                    }
                )
            }

            val hlsUrl = json.hlsManifestUrl.orEmpty()
            if (hlsUrl.isNotBlank() && !hlsUrl.contains("usr_login")) {
                M3u8Helper.generateM3u8(
                    "$name HLS",
                    hlsUrl.replace("\\u0026", "&").replace("\\/", "/"),
                    url
                ).forEach(callback)
            } else {
                val dashUrl = json.dashManifestUrl.orEmpty()
                if (dashUrl.isNotBlank() && !dashUrl.contains("usr_login")) {
                    callback(
                        newExtractorLink(
                            name = "$name DASH",
                            source = "$name DASH",
                            url = dashUrl.replace("\\u0026", "&").replace("\\/", "/"),
                            type = ExtractorLinkType.DASH
                        ) { this.referer = "https://ok.ru/" }
                    )
                }
            }
        } catch (_: Exception) {}
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkRuResponse(
        val videos: List<OkRuVideo>? = null,
        val hlsManifestUrl: String? = null,
        val dashManifestUrl: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkRuVideo(
        val name: String? = null,
        val url: String? = null,
    )
}
