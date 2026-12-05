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

class DonghuastreamSource : DonghuaSource() {
    override var name = "DonghuaStream"
    override var mainUrl = "https://donghuastream.org"
    override val requiresCloudflare = false

    override suspend fun getLatest(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=&type=&order=update" else "$mainUrl/anime/?status=&type=&order=update&page=$page"
        return app.get(url).document.select("div.listupd > article").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getPopular(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=&type=&order=popular" else "$mainUrl/anime/?status=&type=&order=popular&page=$page"
        return app.get(url).document.select("div.listupd > article").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getTrending(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=&type=&order=trending" else "$mainUrl/anime/?status=&type=&order=trending&page=$page"
        return app.get(url).document.select("div.listupd > article").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getMovies(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=&type=movie&order=update" else "$mainUrl/anime/?status=&type=movie&order=update&page=$page"
        return app.get(url).document.select("div.listupd > article").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getCompleted(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=completed&type=&order=update" else "$mainUrl/anime/?status=completed&type=&order=update&page=$page"
        return app.get(url).document.select("div.listupd > article").mapNotNull { it.toSearchResult() }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = app.get("$mainUrl/pagg/1/?s=$encoded").document
        return doc.select("div.listupd > article").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getEpisodes(seriesUrl: String): List<Episode> {
        val doc = app.get(seriesUrl).document
        val epElements = doc.select("div.episodelist ul li, div.eplister ul li")
        
        return epElements.mapNotNull { info ->
            val href = info.selectFirst("a")?.attr("href") ?: return@mapNotNull null
            val epText = info.selectFirst(".epl-title")?.text() ?: info.text()
            val epNum = Regex("""\d+""").find(epText)?.value?.toIntOrNull()
            newEpisode(href) { this.name = epText; this.episode = epNum }
        }.reversed()
    }

    override suspend fun loadLinks(episodeData: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val doc = app.get(episodeData).document
        var found = false

        coroutineScope {
            doc.select("option[data-index]").map { option ->
                async {
                    val base64 = option.attr("value")
                    if (base64.isNotBlank()) {
                        val src = try { Jsoup.parse(String(Base64.decode(base64, Base64.DEFAULT))).selectFirst("iframe")?.attr("src") } catch (e: Exception) { null }
                        if (!src.isNullOrBlank()) {
                            val fixedUrl = if (src.startsWith("//")) "https:$src" else src
                            if (fixedUrl.contains("ok.ru")) OkRuCustom().getUrl(fixedUrl, mainUrl, subtitleCallback, callback)
                            else if (fixedUrl.contains("rumble")) Rumble().getUrl(fixedUrl, mainUrl, subtitleCallback, callback)
                            else loadExtractor(fixedUrl, mainUrl, subtitleCallback, callback)
                            found = true
                        }
                    }
                }
            }.awaitAll()

            doc.select(".player-area iframe").map { iframe ->
                async {
                    val src = iframe.attr("src")
                    if (src.isNotBlank() && !src.contains("youtube")) {
                        val fixedUrl = if (src.startsWith("//")) "https:$src" else src
                        loadExtractor(fixedUrl, mainUrl, subtitleCallback, callback)
                        found = true
                    }
                }
            }.awaitAll()
        }
        return found
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val aTag = this.selectFirst("div.bsx > a, a[href]") ?: return null
        val title = aTag.attr("title").ifEmpty { this.selectFirst(".tt")?.text() } ?: return null
        val img = this.selectFirst("img")
        val poster = img?.attr("data-src")?.ifBlank { img.attr("src") }
        return newAnimeSearchResponse(title, aTag.attr("href"), TvType.Anime) { this.posterUrl = poster }
    }
}
