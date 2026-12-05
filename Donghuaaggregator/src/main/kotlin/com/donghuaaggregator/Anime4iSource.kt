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

class Anime4iSource : DonghuaSource() {
    override var name = "Anime4i"
    override var mainUrl = "https://anime4i.com"
    override val requiresCloudflare = false

    override suspend fun getLatest(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=&type=&order=update" else "$mainUrl/anime/page/$page/?status=&type=&order=update"
        return app.get(url).document.select("article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getPopular(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=&type=&order=popular" else "$mainUrl/anime/page/$page/?status=&type=&order=popular"
        return app.get(url).document.select("article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getTrending(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=&type=&order=trending" else "$mainUrl/anime/page/$page/?status=&type=&order=trending"
        return app.get(url).document.select("article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getMovies(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=&type=movie&order=update" else "$mainUrl/anime/page/$page/?status=&type=movie&order=update"
        return app.get(url).document.select("article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getCompleted(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=completed&type=&order=update" else "$mainUrl/anime/page/$page/?status=completed&type=&order=update"
        return app.get(url).document.select("article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = app.get("$mainUrl/?s=$encoded").document
        return doc.select("article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getEpisodes(seriesUrl: String): List<Episode> {
        val doc = app.get(seriesUrl).document
        val epElements = doc.select(".episodelist li, .eplister li, .episode-numbers a.episode-number")
        
        return epElements.mapNotNull { info ->
            val href = info.attr("href").ifBlank { info.selectFirst("a")?.attr("href") } ?: return@mapNotNull null
            val epNumStr = info.attr("data-num").ifBlank { info.selectFirst(".epl-num")?.text() }
            val epNum = Regex("""\d+""").find(epNumStr ?: "")?.value?.toIntOrNull()
            newEpisode(href) { this.name = info.attr("title").ifBlank { "Episode $epNum" }; this.episode = epNum }
        }.reversed()
    }

    override suspend fun loadLinks(episodeData: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val doc = app.get(episodeData).document
        var found = false

        coroutineScope {
            doc.select("select.mirror option, .mobius option").map { option ->
                async {
                    val raw = option.attr("value").ifBlank { option.attr("data-em") }.trim()
                    if (raw.isNotBlank()) {
                        val decoded = try { String(Base64.decode(raw, Base64.DEFAULT)) } catch (e: Exception) { raw }
                        val src = if (decoded.contains("<iframe", true)) Jsoup.parse(decoded).selectFirst("iframe")?.attr("src") else decoded
                        if (!src.isNullOrBlank()) {
                            if (src.contains("dailymotion")) DailymotionCustomDong().getUrl(src, mainUrl, subtitleCallback, callback)
                            else if (src.contains("ok.ru")) OkRuCustom().getUrl(src, mainUrl, subtitleCallback, callback)
                            else loadExtractor(src, mainUrl, subtitleCallback, callback)
                            found = true
                        }
                    }
                }
            }.awaitAll()

            doc.select("iframe").map { iframe ->
                async {
                    val src = iframe.attr("src")
                    if (src.isNotBlank() && !src.contains("youtube")) {
                        loadExtractor(src, mainUrl, subtitleCallback, callback)
                        found = true
                    }
                }
            }.awaitAll()
        }
        return found
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = selectFirst("a") ?: return null
        val title = link.attr("title").ifEmpty { this.selectFirst(".tt")?.text() } ?: return null
        val img = selectFirst("img")
        return newAnimeSearchResponse(title, link.attr("href"), TvType.Anime) { this.posterUrl = img?.attr("data-src")?.ifBlank { img.attr("src") } }
    }
}
