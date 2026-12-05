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

class DonghuaWorldSource : DonghuaSource() {
    override var name = "DonghuaWorld"
    override var mainUrl = "https://donghuaworld.com"
    override val requiresCloudflare = false

    override suspend fun getLatest(page: Int): List<SearchResponse> {
        val url = if (page == 1) mainUrl else "$mainUrl/page/$page/"
        val doc = app.get(url).document
        return doc.select("article.bs").filter { el -> el.parents().none { it.id() == "sidebar" } }.mapNotNull { it.toSearchResult() }
    }

    override suspend fun getPopular(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?order=popular" else "$mainUrl/anime/page/$page/?order=popular"
        val doc = app.get(url).document
        return doc.select("article.bs").filter { el -> el.parents().none { it.id() == "sidebar" } }.mapNotNull { it.toSearchResult() }
    }

    override suspend fun getTrending(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?order=trending" else "$mainUrl/anime/page/$page/?order=trending"
        val doc = app.get(url).document
        return doc.select("article.bs").filter { el -> el.parents().none { it.id() == "sidebar" } }.mapNotNull { it.toSearchResult() }
    }

    override suspend fun getMovies(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?type=movie&order=update" else "$mainUrl/anime/page/$page/?type=movie&order=update"
        val doc = app.get(url).document
        return doc.select("article.bs").filter { el -> el.parents().none { it.id() == "sidebar" } }.mapNotNull { it.toSearchResult() }
    }

    override suspend fun getCompleted(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=completed&order=update" else "$mainUrl/anime/page/$page/?status=completed&order=update"
        val doc = app.get(url).document
        return doc.select("article.bs").filter { el -> el.parents().none { it.id() == "sidebar" } }.mapNotNull { it.toSearchResult() }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = app.get("$mainUrl/?s=${query.replace(" ", "+")}").document
        return doc.select("article.bs").filter { el -> el.parents().none { it.id() == "sidebar" } }.mapNotNull { it.toSearchResult() }
    }

    override suspend fun getEpisodes(seriesUrl: String): List<Episode> {
        val doc = app.get(seriesUrl).document
        val epElements = doc.select(".episodelist li, .eplister li").ifEmpty {
            val epPage = doc.selectFirst(".episodelist li > a")?.attr("href") ?: ""
            if (epPage.isNotBlank()) app.get(epPage).document.select(".episodelist li") else emptyList()
        }

        return epElements.mapNotNull { info ->
            val href = info.selectFirst("a")?.attr("href") ?: return@mapNotNull null
            val epText = info.selectFirst(".epl-title, a span")?.text() ?: info.selectFirst("a")?.text() ?: ""
            val epNum = Regex("""\d+""").find(epText)?.value?.toIntOrNull()
            newEpisode(href) { this.name = epText; this.episode = epNum }
        }.reversed()
    }

    override suspend fun loadLinks(episodeData: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val doc = app.get(episodeData).document
        var found = false

        coroutineScope {
            doc.select("div.server-item a").map { item ->
                async {
                    val base64 = item.attr("data-hash")
                    if (base64.isNotBlank()) {
                        val decoded = try { String(Base64.decode(base64, Base64.DEFAULT)) } catch (e: Exception) { "" }
                        val iframeSrc = Jsoup.parse(decoded).selectFirst("iframe")?.attr("src")
                        if (!iframeSrc.isNullOrBlank()) {
                            if (iframeSrc.contains("rumble")) Rumble().getUrl(iframeSrc, mainUrl, subtitleCallback, callback)
                            else loadExtractor(iframeSrc, mainUrl, subtitleCallback, callback)
                            found = true
                        }
                    }
                }
            }.awaitAll()

            doc.select("iframe[src]").map { iframe ->
                async {
                    val src = iframe.attr("abs:src")
                    if (src.isNotBlank() && !src.contains("youtube")) {
                        if (src.contains("rumble")) Rumble().getUrl(src, mainUrl, subtitleCallback, callback)
                        else loadExtractor(src, mainUrl, subtitleCallback, callback)
                        found = true
                    }
                }
            }.awaitAll()
        }
        return found
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = this.selectFirst("a") ?: return null
        val title = link.attr("title").ifEmpty { link.text() }.ifEmpty { this.selectFirst(".tt")?.text() } ?: return null
        val img = this.selectFirst("img")
        val poster = img?.attr("data-src")?.ifBlank { img.attr("src") }
        return newAnimeSearchResponse(title, link.attr("href"), TvType.Anime) { this.posterUrl = poster }
    }
}
