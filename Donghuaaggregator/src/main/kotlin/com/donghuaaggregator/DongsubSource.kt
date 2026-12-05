package com.donghuaaggregator.sources

import com.donghuaaggregator.*
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URLEncoder

class DongsubSource : DonghuaSource() {
    override var name = "Dongsub"
    override var mainUrl = "https://www.dongsub.net"
    override val requiresCloudflare = false

    override suspend fun getLatest(page: Int): List<SearchResponse> {
        val doc = app.get(if (page == 1) "$mainUrl/search/label/Episode?max-results=20" else "$mainUrl/search/label/Episode?max-results=20&page=$page").document
        return doc.select("article.post-outer-container").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getPopular(page: Int): List<SearchResponse> {
        val doc = app.get(if (page == 1) "$mainUrl/search/label/Series?max-results=20" else "$mainUrl/search/label/Series?max-results=20&page=$page").document
        return doc.select("article.post-outer-container").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getTrending(page: Int): List<SearchResponse> {
        val doc = app.get(if (page == 1) "$mainUrl/search/label/Series?max-results=20" else "$mainUrl/search/label/Series?max-results=20&page=$page").document
        return doc.select("article.post-outer-container").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getMovies(page: Int): List<SearchResponse> {
        val doc = app.get(if (page == 1) "$mainUrl/search/label/Movie?max-results=20" else "$mainUrl/search/label/Movie?max-results=20&page=$page").document
        return doc.select("article.post-outer-container").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getCompleted(page: Int): List<SearchResponse> {
        val doc = app.get(if (page == 1) "$mainUrl/search/label/Completed?max-results=20" else "$mainUrl/search/label/Completed?max-results=20&page=$page").document
        return doc.select("article.post-outer-container").mapNotNull { it.toSearchResult() }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = app.get("$mainUrl/search?q=$encoded&max-results=20").document
        return doc.select("article.post-outer-container").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getEpisodes(seriesUrl: String): List<Episode> {
        val doc = app.get(seriesUrl).document
        val label = doc.selectFirst("a[href*=/search/label/][data]")?.text()?.trim() ?: return emptyList()
        val feedUrl = "$mainUrl/feeds/posts/default/-/${label.replace(" ", "%20")}?alt=json&max-results=500&orderby=published"
        
        val episodes = mutableListOf<Episode>()
        try {
            val root = JSONObject(app.get(feedUrl).text)
            val entries = root.optJSONObject("feed")?.optJSONArray("entry") ?: return emptyList()
            for (i in 0 until entries.length()) {
                val entry = entries.getJSONObject(i)
                val title = entry.optJSONObject("title")?.optString("\$t") ?: continue
                val epNum = Regex("""(?i)(?:Episode|Ep)\s*(\d+)""").find(title)?.groupValues?.get(1)?.toIntOrNull()
                val href = entry.optJSONArray("link")?.let { links ->
                    (0 until links.length()).map { links.getJSONObject(it) }.firstOrNull { it.optString("rel") == "alternate" }?.optString("href")
                } ?: continue
                episodes.add(newEpisode(href) { this.name = title; this.episode = epNum })
            }
        } catch (_: Exception) {}
        
        return episodes.sortedBy { it.episode ?: 0 }
    }

    override suspend fun loadLinks(episodeData: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val doc = app.get(episodeData).document
        var found = false

        coroutineScope {
            doc.select("select#selectServ option[value], .mobius option[value]").map { opt ->
                async {
                    val raw = opt.attr("value").trim()
                    if (raw.isNotBlank()) {
                        val dmId = Regex("""[?&]video=([a-zA-Z0-9_-]+)""").find(raw)?.groupValues?.getOrNull(1)
                        val url = if (dmId != null) "https://www.dailymotion.com/video/$dmId" else raw
                        
                        if (url.contains("dailymotion.com")) {
                            DailymotionCustomDong().getUrl(url, mainUrl, subtitleCallback, callback)
                            found = true
                        } else {
                            loadExtractor(url, mainUrl, subtitleCallback, callback)
                            found = true
                        }
                    }
                }
            }.awaitAll()
        }
        return found
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val a = this.selectFirst("a.home-title, h3.post-title a") ?: return null
        val title = a.text().trim()
        val img = this.selectFirst("img.gambar, img.lazyload, img")
        val poster = img?.attr("data-src")?.ifBlank { img.attr("src") }
        
        return newAnimeSearchResponse(title, a.attr("href"), TvType.Anime) {
            this.posterUrl = poster
        }
    }
}
