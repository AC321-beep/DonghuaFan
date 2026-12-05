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

class NarulDonghuaSource : DonghuaSource() {
    override var name = "NarulDonghua"
    override var mainUrl = "https://naruldonghua.com"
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
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        return app.get("$mainUrl/?s=$encoded").document.select("article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getEpisodes(seriesUrl: String): List<Episode> {
        val doc = app.get(seriesUrl).document
        val epNodes = doc.select(".episodelist li, .eplister li, .bixbox .listupd article.bs")
        
        return epNodes.mapNotNull { node ->
            val a = node.selectFirst("a[href]") ?: return@mapNotNull null
            val href = a.attr("href")
            val title = node.selectFirst(".playinfo h3, .epl-title")?.text() ?: a.text()
            val epNum = Regex("""(?:Eps?|Episode|episode-)\s*(\d+)""", RegexOption.IGNORE_CASE).find(title.plus(href))?.groupValues?.get(1)?.toIntOrNull()
            
            newEpisode(href) {
                this.name = title
                this.episode = epNum
            }
        }.reversed()
    }

    override suspend fun loadLinks(episodeData: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val doc = app.get(episodeData).document
        var found = false

        suspend fun resolve(raw: String) {
            val url = if (raw.startsWith("//")) "https:$raw" else raw
            when {
                url.contains("dailymotion.com") || url.contains("dai.ly") -> {
                    DailymotionCustomDong().getUrl(url, mainUrl, subtitleCallback, callback); found = true
                }
                url.contains("p2pstream.vip") -> { P2pstream().getUrl(url, mainUrl, subtitleCallback, callback); found = true }
                url.contains("abyssplayer.com") -> { AbyssPlayer().getUrl(url, mainUrl, subtitleCallback, callback); found = true }
                url.contains("bysekoze") -> { Bysekoze().getUrl(url, mainUrl, subtitleCallback, callback); found = true }
                url.contains("rumble.com") -> { Rumble().getUrl(url, mainUrl, subtitleCallback, callback); found = true }
                else -> { loadExtractor(url, mainUrl, subtitleCallback, callback); found = true }
            }
        }

        coroutineScope {
            doc.select("iframe").map { iframe ->
                async {
                    val src = iframe.attr("data-src").ifBlank { iframe.attr("src") }
                    if (src.isNotBlank() && !src.contains("youtube")) resolve(src)
                }
            }.awaitAll()

            doc.select("select.mirror option[value], .mobius option[value]").map { option ->
                async {
                    val raw = option.attr("value").ifBlank { option.attr("data-em") }.trim()
                    if (raw.isNotBlank()) {
                        val decoded = try { String(Base64.decode(raw, Base64.DEFAULT)).trim() } catch (e: Exception) { raw }
                        val src = if (decoded.contains("<iframe", true)) Jsoup.parse(decoded).selectFirst("iframe")?.attr("src") else decoded
                        if (!src.isNullOrBlank()) resolve(src)
                    }
                }
            }.awaitAll()
        }
        return found
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = selectFirst("a[href]") ?: return null
        val title = selectFirst(".tt")?.ownText() ?: link.attr("title")
        val img = selectFirst("img")
        return newAnimeSearchResponse(title, link.attr("href"), TvType.Anime) {
            this.posterUrl = img?.attr("data-src")?.ifBlank { img.attr("src") }
        }
    }
}
