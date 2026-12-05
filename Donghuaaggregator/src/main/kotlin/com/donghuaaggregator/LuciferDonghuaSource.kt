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
import java.net.URLDecoder

class LuciferDonghuaSource : DonghuaSource() {
    override var name = "Lucifer Donghua"
    override var mainUrl = "https://luciferdonghua.in"
    override val requiresCloudflare = false

    override suspend fun getLatest(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?order=update" else "$mainUrl/anime/page/$page/?order=update"
        return app.get(url).document.select("article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getPopular(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?order=popular" else "$mainUrl/anime/page/$page/?order=popular"
        return app.get(url).document.select("article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getTrending(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?order=trending" else "$mainUrl/anime/page/$page/?order=trending"
        return app.get(url).document.select("article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getMovies(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?type=movie&order=update" else "$mainUrl/anime/page/$page/?type=movie&order=update"
        return app.get(url).document.select("article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getCompleted(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=completed&order=update" else "$mainUrl/anime/page/$page/?status=completed&order=update"
        return app.get(url).document.select("article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = app.get(if (query.isNotBlank()) "$mainUrl/?s=$query" else "$mainUrl/").document
        return doc.select("article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getEpisodes(seriesUrl: String): List<Episode> {
        val doc = app.get(seriesUrl).document
        val epElements = doc.select(".episodelist ul li, .eplister ul li")
        
        return epElements.mapNotNull { ep ->
            val href = ep.selectFirst("a")?.attr("href") ?: return@mapNotNull null
            val epNumStr = ep.selectFirst(".epl-num")?.text() ?: ""
            val epNum = Regex("""^(\d+)""").find(epNumStr)?.groupValues?.get(1)?.toIntOrNull()
            
            newEpisode(href) {
                this.name = ep.selectFirst(".playinfo h3")?.text() ?: ep.selectFirst(".epl-title")?.text() ?: "Episode $epNum"
                this.episode = epNum
            }
        }.reversed()
    }

    override suspend fun loadLinks(episodeData: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val html = app.get(episodeData).text
        val doc = Jsoup.parse(html)
        var found = false

        coroutineScope {
            doc.select("iframe").map { iframe ->
                async {
                    val src = iframe.attr("data-src").ifBlank { iframe.attr("src") }
                    if (src.isNotBlank() && !src.contains("youtube")) {
                        if (src.contains("dailymotion")) DailymotionCustomDong().getUrl(src, mainUrl, subtitleCallback, callback)
                        else if (src.contains("ok.ru")) OkRuCustom().getUrl(src, mainUrl, subtitleCallback, callback)
                        else loadExtractor(src, mainUrl, subtitleCallback, callback)
                        found = true
                    }
                }
            }.awaitAll()
            
            val playerJson = Regex("""var\s+player_aaaa\s*=\s*(\{.*?\})\s*;""", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)
            if (playerJson != null) {
                var rawUrl = Regex(""""url"\s*:\s*"([^"]+)"""").find(playerJson)?.groupValues?.get(1)?.replace("\\/", "/") ?: ""
                val encrypt = Regex(""""encrypt"\s*:\s*(\d+)""").find(playerJson)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                if (encrypt == 1) rawUrl = URLDecoder.decode(rawUrl, "UTF-8")
                else if (encrypt == 2) rawUrl = URLDecoder.decode(String(Base64.decode(rawUrl, Base64.DEFAULT)), "UTF-8")
                
                if (rawUrl.isNotBlank()) {
                    loadExtractor(rawUrl, mainUrl, subtitleCallback, callback)
                    found = true
                }
            }
        }
        return found
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val title = this.selectFirst(".tt h2, .tt")?.text()?.trim() ?: return null
        val href = this.selectFirst("a")?.attr("href") ?: return null
        val img = this.selectFirst("img")
        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = img?.attr("data-src")?.ifBlank { img.attr("src") }
        }
    }
}
