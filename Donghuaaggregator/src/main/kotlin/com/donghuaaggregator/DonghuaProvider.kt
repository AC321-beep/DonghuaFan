package com.donghuaaggregator

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

// ... (Keep your AniList object exactly as it was) ...

class DonghuaProvider : MainAPI() {
    override var mainUrl = "https://anilist.co"
    override var name = "Donghua"
    override var lang = "zh"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private data class Cat(val sort: String, val format: String?, val status: String?)
    private val cats = mapOf(
        "Trending" to Cat("TRENDING_DESC", null, null),
        "Popular" to Cat("POPULARITY_DESC", null, null),
        "Movies" to Cat("POPULARITY_DESC", "MOVIE", null),
        "Latest" to Cat("START_DATE_DESC", null, "RELEASING"),
        "Completed" to Cat("POPULARITY_DESC", null, "FINISHED"),
    )
    override val mainPage = mainPageOf(*cats.keys.map { it to it }.toTypedArray())

    private fun AlMedia.toSearch(): AnimeSearchResponse =
        newAnimeSearchResponse(display(), "al:$id", TvType.Anime) {
            posterUrl = cover
            year = this@toSearch.year
            if (format == "MOVIE") type = TvType.AnimeMovie
            // ✅ FIXED: Use subEpisodes instead of episodes (which expects MutableMap)
            subEpisodes = this@toSearch.episodes 
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val c = cats[request.name] ?: cats.getValue("Trending")
        val (items, next) = AniList.page(c.sort, c.format, c.status, page)
        return newHomePageResponse(HomePageList(request.name, items.map { it.toSearch() }, false), hasNext = next)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (items, next) = AniList.search(query, page)
        return newSearchResponseList(items.map { it.toSearch() }, next)
    }

    override suspend fun load(url: String): LoadResponse {
        val id = url.removePrefix("al:").toIntOrNull() ?: throw ErrorLoadingException("Bad id: $url")
        val m = AniList.media(id) ?: throw ErrorLoadingException("AniList lookup failed")

        var src = DhPrefs.getMapping(id)
        var eps = if (src != null) DhRegistry.episodes(src, id) else emptyList()

        if (eps.isEmpty() && !DhPrefs.isMissing(id)) {
            val resolved = DhRegistry.resolve(m.allTitles(), m.year)
            if (resolved != null) {
                DhPrefs.putMapping(id, resolved)
                DhPrefs.clearMissing(id)
                src = resolved
                eps = DhRegistry.episodes(resolved, id)
            } else {
                DhPrefs.markMissing(id)
            }
        }

        val siteId = src?.siteId
        val tagged = if (siteId != null) eps.map { e ->
            // ✅ FIXED: Uses top-level newEpisode to avoid deprecated constructor
            newEpisode("dh::$siteId::${e.data}") {
                name = e.name
                episode = e.episode
                season = e.season
                posterUrl = e.posterUrl
                description = e.description
            }
        } else emptyList()

        // ✅ FIXED: Pass String directly, not a lambda
        DhLog.i("Provider", "${m.display()} -> ${siteId ?: "no source"} (${tagged.size} eps)")

        return newAnimeLoadResponse(m.display(), url, if (m.format == "MOVIE") TvType.AnimeMovie else TvType.Anime) {
            posterUrl = m.cover
            plot = m.description
            tags = m.genres
            year = m.year
            // ✅ FIXED: Use 'score' with Score object instead of deprecated 'rating'
            score = m.score?.let { com.lagradost.cloudstream3.Score(it.toFloat()) }
            addEpisodes(DubStatus.Subbed, tagged)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (!data.startsWith("dh::")) return false
        val rest = data.removePrefix("dh::")
        val siteId = rest.substringBefore("::")
        val payload = rest.substringAfter("::", "")
        if (payload.isBlank()) return false
        val scraper = DhRegistry.byId(siteId) ?: return false
        return scraper.fetchLinks(payload, subtitleCallback, callback)
    }
}
