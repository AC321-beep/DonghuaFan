package com.donghuaaggregator.sources

import android.util.Base64
import com.donghuaaggregator.*
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder

class AnimekhorSource : DonghuaSource() {
    override var name = "AnimeKhor"
    override var mainUrl = "https://animekhor.org"
    override val requiresCloudflare = true

    override suspend fun getLatest(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=ongoing&type=&order=update" else "$mainUrl/anime/?status=ongoing&type=&order=update&page=$page"
        return app.get(url).document.select("div.listupd > article, div.bsx").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getPopular(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=&type=&order=popular" else "$mainUrl/anime/?status=&type=&order=popular&page=$page"
        return app.get(url).document.select("div.listupd > article, div.bsx").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getTrending(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=ongoing&type=&order=trending" else "$mainUrl/anime/?status=ongoing&type=&order=trending&page=$page"
        return app.get(url).document.select("div.listupd > article, div.bsx").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getMovies(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=&type=movie&order=update" else "$mainUrl/anime/?status=&type=movie&order=update&page=$page"
        return app.get(url).document.select("div.listupd > article, div.bsx").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getCompleted(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=completed&type=&order=update" else "$mainUrl/anime/?status=completed&type=&order=update&page=$page"
        return app.get(url).document.select("div.listupd > article, div.bsx").mapNotNull { it.toSearchResult() }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = app.get("$mainUrl/?s=$encoded&page=1").document
        return doc.select("div.listupd > article, div.bsx").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getEpisodes(seriesUrl: String): List<Episode> {
        val doc = app.get(seriesUrl).document
        val epElements = doc.select(".episodelist li, .eplister li").ifEmpty {
            val epPage = doc.selectFirst(".nvsc a[href*='/anime/'], .episodelist a")?.attr("href") ?: ""
            if (epPage.isNotBlank() && epPage != seriesUrl) app.get(epPage).document.select(".episodelist li, .eplister li") else emptyList()
        }

        return epElements.mapNotNull { info ->
            val href = info.selectFirst("a")?.attr("href") ?: return@mapNotNull null
            val epText = info.selectFirst(".epl-title")?.text() ?: info.selectFirst("a span")?.text() ?: ""
            val parsedEp = if (epText.contains("-")) epText.substringAfter("-").substringBeforeLast("-").trim() else epText.trim()
            newEpisode(href) { this.name = parsedEp.takeIf { it.isNotEmpty() } ?: epText }
        }.reversed()
    }

    override suspend fun loadLinks(episodeData: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val doc = app.get(episodeData).document
        var found = false

        suspend fun invokeExtractor(iframeUrl: String) {
            var url = iframeUrl.trim()
            if (url.startsWith("//")) url = "https:$url"
            else if (!url.startsWith("http")) url = "https://$url"

            if (url.contains("ok.ru")) {
                val okId = Regex("""/video(?:embed)?/(\d+)""").find(url)?.groupValues?.get(1) ?: url.substringAfterLast("/")
                OkRuCustom().getUrl("https://ok.ru/videoembed/$okId", mainUrl, subtitleCallback, callback)
                found = true
            } else if (url.contains("p2pstream")) {
                P2pstream().getUrl(url, mainUrl, subtitleCallback, callback); found = true
            } else if (url.contains("abyssplayer") || url.contains("playhydrax")) {
                AbyssPlayer().getUrl(url, mainUrl, subtitleCallback, callback); found = true
            } else if (url.contains("rumble.com")) {
                Rumble().getUrl(url, mainUrl, subtitleCallback, callback); found = true
            } else {
                loadExtractor(url, mainUrl, subtitleCallback, callback); found = true
            }
        }

        coroutineScope {
            doc.select(".mobius option, select.mirror option, .server-list li a[data-embed]").map { server ->
                async {
                    val rawData = server.attr("value").ifBlank { server.attr("data-embed") }.trim()
                    if (rawData.isNotBlank()) {
                        val decoded = try { String(Base64.decode(rawData, Base64.DEFAULT)).trim() } catch (e: Exception) { rawData }
                        val src = if (decoded.contains("<iframe", true)) Jsoup.parse(decoded).selectFirst("iframe")?.attr("src") else decoded
                        if (!src.isNullOrBlank()) invokeExtractor(src)
                    }
                }
            }.awaitAll()

            doc.select("iframe").map { iframe ->
                async {
                    val src = iframe.attr("src").ifBlank { iframe.attr("data-src") }
                    if (src.isNotBlank() && !src.contains("youtube", true)) invokeExtractor(src)
                }
            }.awaitAll()
        }
        return found
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val aTag = this.selectFirst("a") ?: return null
        val title = aTag.attr("title").ifEmpty { this.selectFirst(".tt")?.text() ?: "" }
        return newAnimeSearchResponse(title, aTag.attr("href"), TvType.Anime) {
            this.posterUrl = this@toSearchResult.selectFirst("img")?.let { img -> img.attr("data-src").ifEmpty { img.attr("src") } }
        }
    }
}
