package com.donghuaaggregator.sources

import android.util.Base64
import com.donghuaaggregator.*
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jsoup.nodes.Element
import java.net.URLDecoder

class DonghuaFunSource : DonghuaSource() {
    override var name = "Donghuafun (4K)"
    override var mainUrl = "https://donghuafun.com"
    override val requiresCloudflare = false

    override suspend fun getLatest(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/index.php/vod/show/id/20/by/time.html" else "$mainUrl/index.php/vod/show/id/20/by/time/page/$page.html"
        return app.get(url).document.select("a[href*='/vod/detail/id/']").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getPopular(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/index.php/vod/show/id/20/by/hits.html" else "$mainUrl/index.php/vod/show/id/20/by/hits/page/$page.html"
        return app.get(url).document.select("a[href*='/vod/detail/id/']").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getTrending(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/index.php/vod/show/id/20/by/score.html" else "$mainUrl/index.php/vod/show/id/20/by/score/page/$page.html"
        return app.get(url).document.select("a[href*='/vod/detail/id/']").mapNotNull { it.toSearchResult() }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = app.get("$mainUrl/index.php/vod/search/wd/$query.html").document
        return doc.select("a[href*='/vod/detail/id/']").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getEpisodes(seriesUrl: String): List<Episode> {
        val doc = app.get(seriesUrl).document
        val showId = Regex("""/id/(\d+)\.html""").find(seriesUrl)?.groupValues?.get(1) ?: return emptyList()
        val episodes = mutableListOf<Episode>()

        doc.select(".anthology-list-box a[href*='/vod/play/id/$showId/']").forEach { a ->
            val epName = a.selectFirst("span")?.text() ?: a.text()
            val epNum = Regex("""(\d+)""").find(epName)?.groupValues?.get(1)?.toIntOrNull()
            episodes.add(newEpisode(fixUrl(a.attr("href"))) { this.name = epName; this.episode = epNum })
        }
        return episodes.distinctBy { it.data }.sortedBy { it.episode ?: 0 }
    }

    override suspend fun loadLinks(episodeData: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val html = app.get(episodeData).text
        val playerJson = Regex("""var\s+player_aaaa\s*=\s*(\{.*?\})\s*;""").find(html)?.groupValues?.get(1) ?: return false
        
        var rawUrl = Regex(""""url"\s*:\s*"([^"]+)"""").find(playerJson)?.groupValues?.get(1)?.replace("\\/", "/") ?: return false
        val encrypt = Regex(""""encrypt"\s*:\s*(\d+)""").find(playerJson)?.groupValues?.get(1)?.toIntOrNull() ?: 0

        if (encrypt == 1) rawUrl = URLDecoder.decode(rawUrl, "UTF-8")
        else if (encrypt == 2) rawUrl = URLDecoder.decode(String(Base64.decode(rawUrl, Base64.DEFAULT)), "UTF-8")

        if (rawUrl.contains("url=")) rawUrl = URLDecoder.decode(rawUrl.substringAfter("url="), "UTF-8")

        when {
            rawUrl.contains("dailymotion") || html.contains("dailymotion") -> {
                val token = Regex("""[?&]video=([^&"']+)""").find(rawUrl)?.groupValues?.get(1) ?: rawUrl.substringAfterLast("/")
                DailymotionCustomDong().getUrl("https://www.dailymotion.com/video/$token", mainUrl, subtitleCallback, callback)
            }
            rawUrl.contains("rumble.com") -> Rumble().getUrl(rawUrl, mainUrl, subtitleCallback, callback)
            rawUrl.contains("ganjingworld") -> GanjingWorld().getUrl(rawUrl, mainUrl, subtitleCallback, callback)
            else -> loadExtractor(rawUrl, mainUrl, subtitleCallback, callback)
        }
        return true
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val title = this.attr("title").ifEmpty { this.selectFirst("img")?.attr("alt") } ?: return null
        val img = this.selectFirst("img")
        return newAnimeSearchResponse(title, fixUrl(this.attr("href")), TvType.Anime) {
            this.posterUrl = img?.attr("data-src")?.ifBlank { img.attr("src") }
        }
    }
}
