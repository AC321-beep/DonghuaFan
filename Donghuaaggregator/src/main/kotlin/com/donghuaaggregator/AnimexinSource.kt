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
import java.util.concurrent.ConcurrentHashMap

class AnimexinSource : DonghuaSource() {
    override var name = "AnimeXin"
    override var mainUrl = "https://animexin.dev"
    override val requiresCloudflare = true

    override suspend fun getLatest(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=&type=&order=update" else "$mainUrl/anime/page/$page/?status=&type=&order=update"
        return app.get(url).document.select("div.listupd article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getPopular(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=&type=&order=popular" else "$mainUrl/anime/page/$page/?status=&type=&order=popular"
        return app.get(url).document.select("div.listupd article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getTrending(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=&type=&order=trending" else "$mainUrl/anime/page/$page/?status=&type=&order=trending"
        return app.get(url).document.select("div.listupd article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getMovies(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=&type=movie&order=update" else "$mainUrl/anime/page/$page/?status=&type=movie&order=update"
        return app.get(url).document.select("div.listupd article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getCompleted(page: Int): List<SearchResponse> {
        val url = if (page == 1) "$mainUrl/anime/?status=completed&type=&order=update" else "$mainUrl/anime/page/$page/?status=completed&type=&order=update"
        return app.get(url).document.select("div.listupd article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val document = app.get("$mainUrl/?s=$encoded").document
        return document.select("div.listupd article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun getEpisodes(seriesUrl: String): List<Episode> {
        var doc = app.get(seriesUrl).document
        val seriesBreadcrumb = doc.selectFirst(".ts-breadcrumb li:nth-last-child(2) a")?.attr("href")
        if (!seriesBreadcrumb.isNullOrBlank() && seriesBreadcrumb != seriesUrl && seriesBreadcrumb.contains("/anime/")) {
            doc = app.get(seriesBreadcrumb).document
        }

        return doc.select("div.eplister li, ul.eplister li").mapNotNull { info ->
            val a = info.selectFirst("a") ?: return@mapNotNull null
            val epHref = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
            val epText = info.selectFirst(".epl-num, .epl-title, .epnum, .epsname")?.text()?.trim() ?: ""
            val epNum = Regex("""\d+""").find(epText)?.value?.toIntOrNull()
            newEpisode(epHref) { this.name = if (epNum != null) "Episode $epNum" else epText.ifBlank { a.text().trim() }; this.episode = epNum }
        }.reversed()
    }

    override suspend fun loadLinks(episodeData: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val document = app.get(episodeData).document
        val extractedIframeUrls = ConcurrentHashMap.newKeySet<String>()
        var foundAny = false

        suspend fun invokeExtractor(iframeUrl: String) {
            var finalUrl = iframeUrl.trim()
            if (finalUrl.startsWith("//")) finalUrl = "https:$finalUrl"
            if (!finalUrl.startsWith("http")) finalUrl = "https://$finalUrl"

            val basePart = finalUrl.substringBefore("?")
            val idParam = Regex("""[?&](?:v|id|vid|video)=([^&]+)""").find(finalUrl)?.value.orEmpty()
            val dedupUrl = basePart + idParam
            
            if (!extractedIframeUrls.add(dedupUrl)) return

            try {
                when {
                    "rumble.com" in finalUrl || "rmbl.ws" in finalUrl -> { Rumble().getUrl(finalUrl, mainUrl, subtitleCallback, callback); foundAny = true }
                    "ok.ru" in finalUrl || "odnoklassniki.ru" in finalUrl -> { OkRuCustom().getUrl(finalUrl, mainUrl, subtitleCallback, callback); foundAny = true }
                    else -> { loadExtractor(finalUrl, referer = mainUrl, subtitleCallback, callback); foundAny = true }
                }
            } catch (e: Exception) {}
        }

        coroutineScope {
            val servers = document.select(".mobius option, select.mirror option, .server-list li a[data-embed], .server option")
            servers.map { server ->
                async {
                    val rawData = server.attr("value").ifBlank { server.attr("data-em") }.ifBlank { server.attr("data-embed") }
                    if (rawData.isNotBlank()) {
                        val decoded = try { String(Base64.decode(rawData, Base64.DEFAULT)) } catch (e: Exception) { rawData }
                        val iframeSrc = if (decoded.contains("<iframe", ignoreCase = true)) Jsoup.parse(decoded).selectFirst("iframe")?.attr("src") else if (decoded.startsWith("http", ignoreCase = true) || decoded.startsWith("//")) decoded else null
                        if (!iframeSrc.isNullOrBlank()) invokeExtractor(iframeSrc)
                    }
                }
            }.awaitAll()

            document.select("iframe").map { iframe ->
                async {
                    val src = iframe.attr("src").ifBlank { iframe.attr("data-src") }.ifBlank { iframe.attr("data-lazy-src") }
                    if (src.isNotBlank() && !src.contains("youtube", true) && !src.contains("disqus", true)) invokeExtractor(src)
                }
            }.awaitAll()
        }
        return foundAny
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val aTag = this.selectFirst("a") ?: return null
        val href = fixUrlNull(aTag.attr("href")) ?: return null
        val title = this.selectFirst(".egghead .eggtitle")?.text()?.trim() ?: this.selectFirst(".tt")?.ownText()?.trim() ?: aTag.attr("title").trim()
        val img = this.selectFirst("img")
        val poster = img?.let { it.attr("data-lazy-src").ifBlank { it.attr("data-src") }.ifBlank { it.attr("src") } }
        return newAnimeSearchResponse(title, href, TvType.Anime) { this.posterUrl = fixUrlNull(poster) }
    }
}
