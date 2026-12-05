package com.donghuaaggregator.sources

import com.donghuaaggregator.*
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jsoup.nodes.Element
import java.net.URLEncoder

class LmanimeSource : DonghuaSource() {
    override var name = "LMANIME"
    override var mainUrl = "https://lmanime.com"
    override val requiresCloudflare = false

    override suspend fun getLatest(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/" else "$mainUrl/page/$page/"
        val doc = app.get(url).document
        val container = doc.selectFirst("div.bixbox:has(.latesthome)") ?: doc
        return container.select("article.bs").mapNotNull { it.toSearchResult() }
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
        val links = doc.select("div.bxcl ul li a, .eplister ul li a, #episodelist ul li a").ifEmpty {
            doc.select(".postbody a[href*='-episode-']")
        }
        
        return links.mapNotNull { a ->
            val href = a.attr("href")
            val epTitle = a.selectFirst(".epl-title, .playinfo h3")?.text() ?: a.text()
            val epNum = Regex("""(?:\bepisode|\beps?\.?)\s*[-:]?\s*(\d+)""", RegexOption.IGNORE_CASE).find(epTitle)?.groupValues?.get(1)?.toIntOrNull()
            
            newEpisode(href) {
                this.name = epTitle
                this.episode = epNum
            }
        }.reversed()
    }

    override suspend fun loadLinks(episodeData: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val doc = app.get(episodeData).document
        var found = false

        coroutineScope {
            doc.select("iframe").map { iframe ->
                async {
                    val src = iframe.attr("src").ifBlank { iframe.attr("data-src") }
                    if (src.isNotBlank() && !src.contains("youtube", true)) {
                        val fixedSrc = if (src.startsWith("//")) "https:$src" else src
                        if (fixedSrc.contains("dailymotion.com")) {
                            DailymotionCustomDong().getUrl(fixedSrc, mainUrl, subtitleCallback, callback)
                            found = true
                        } else {
                            loadExtractor(fixedSrc, mainUrl, subtitleCallback, callback)
                            found = true
                        }
                    }
                }
            }.awaitAll()
        }
        return found
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val anchor = selectFirst("a[itemprop=url]") ?: return null
        val title = selectFirst("div.tt")?.ownText()?.trim() ?: anchor.attr("title")
        val img = selectFirst("img")
        val poster = img?.attr("data-src")?.ifBlank { img.attr("src") }
        return newAnimeSearchResponse(title, anchor.attr("href"), TvType.Anime) {
            this.posterUrl = poster
        }
    }
}
