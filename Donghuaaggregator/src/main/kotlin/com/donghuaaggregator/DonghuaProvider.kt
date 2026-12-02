package com.donghuaaggregator

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

// ────────────────────── AniList Models ──────────────────────
data class AlMedia(
    val id: Int,
    val romaji: String?,
    val english: String?,
    val native: String?,
    val synonyms: List<String>,
    val cover: String?,
    val description: String?,
    val genres: List<String>,
    val score: Int?,
    val episodes: Int?,
    val year: Int?,
    val format: String?,
) {
    fun display(): String = english?.takeIf { it.isNotBlank() } ?: romaji.orEmpty()
    fun allTitles(): List<String> =
        (listOfNotNull(english, romaji, native) + synonyms).filter { it.isNotBlank() }.distinct()
}

object AniList {
    private const val ENDPOINT = "https://graphql.anilist.co"
    private const val FIELDS = """
        id
        title { romaji english native }
        synonyms
        coverImage { extraLarge large }
        description(asHtml: false)
        genres
        averageScore
        episodes
        seasonYear
        format
    """

    private suspend fun post(query: String, vars: Map<String, Any>): JSONObject? {
        DhLog.d("AniList") { "POSTing to $ENDPOINT with vars: $vars" }
        
        return withTimeoutOrNull(15_000L) {
            try {
                val response = app.post(
                    ENDPOINT,
                    headers = mapOf(
                        "Content-Type" to "application/json",
                        "Accept" to "application/json",
                        "User-Agent" to DhCf.ua()
                    ),
                    json = mapOf("query" to query, "variables" to vars)
                )
                
                val text = response.text
                DhLog.d("AniList") { "Response Code: ${response.code} | Body: ${text.take(300)}" }
                
                if (response.code in listOf(403, 503) || 
                    text.contains("just a moment", ignoreCase = true) ||
                    text.contains("checking your browser", ignoreCase = true) ||
                    text.contains("cf-browser-verification", ignoreCase = true)) {
                    
                    DhLog.e("AniList", "Cloudflare challenge detected for AniList API")
                    
                    if (DhCf.solve(ENDPOINT)) {
                        DhLog.d("AniList") { "CF solve successful, retrying request" }
                        val retryResponse = app.post(
                            ENDPOINT,
                            headers = mapOf(
                                "Content-Type" to "application/json",
                                "Accept" to "application/json",
                                "User-Agent" to DhCf.ua()
                            ),
                            json = mapOf("query" to query, "variables" to vars)
                        )
                        return@withTimeoutOrNull JSONObject(retryResponse.text)
                    } else {
                        DhLog.e("AniList", "CF solve failed, returning null")
                        return@withTimeoutOrNull null
                    }
                }
                
                JSONObject(text)
            } catch (e: Exception) {
                DhLog.e("AniList", "API Request failed for vars: $vars", e)
                null
            }
        }
    }

    private fun parse(m: JSONObject): AlMedia {
        val t = m.optJSONObject("title")
        val syn = mutableListOf<String>()
        m.optJSONArray("synonyms")?.let { for (i in 0 until it.length()) syn.add(it.optString(i)) }
        val genres = mutableListOf<String>()
        m.optJSONArray("genres")?.let { for (i in 0 until it.length()) genres.add(it.optString(i)) }
        val cover = m.optJSONObject("coverImage")
        return AlMedia(
            id = m.optInt("id"),
            romaji = t?.optString("romaji")?.takeIf { it.isNotBlank() && it != "null" },
            english = t?.optString("english")?.takeIf { it.isNotBlank() && it != "null" },
            native = t?.optString("native")?.takeIf { it.isNotBlank() && it != "null" },
            synonyms = syn,
            cover = cover?.optString("extraLarge")?.takeIf { it.isNotBlank() } ?: cover?.optString("large"),
            description = m.optString("description").takeIf { it.isNotBlank() && it != "null" }
                ?.replace(Regex("<[^>]+>"), "")?.trim(),
            genres = genres,
            score = m.optInt("averageScore").takeIf { it > 0 },
            episodes = m.optInt("episodes").takeIf { it > 0 },
            year = m.optInt("seasonYear").takeIf { it > 0 },
            format = m.optString("format").takeIf { it.isNotBlank() && it != "null" },
        )
    }

    suspend fun page(sort: String, format: String?, status: String?, pageNum: Int): Pair<List<AlMedia>, Boolean> {
        val q = """
            query(${'$'}page:Int, ${'$'}sort:[MediaSort], ${'$'}format:MediaFormat, ${'$'}status:MediaStatus, ${'$'}country:CountryCode) {
              Page(page:${'$'}page, perPage:24) {
                pageInfo { hasNextPage }
                media(countryOfOrigin:${'$'}country, type:ANIME, sort:${'$'}sort, format:${'$'}format, status:${'$'}status, isAdult:false) { $FIELDS }
              }
            }
        """.trimIndent()
        
        // Prevent explicit nulls from being serialized into the JSON variables payload
        val vars = mutableMapOf<String, Any>(
            "page" to pageNum,
            "sort" to listOf(sort),
            "country" to "CN"
        )
        format?.let { vars["format"] = it }
        status?.let { vars["status"] = it }

        val root = post(q, vars) ?: return emptyList<AlMedia>() to false
        val pg = root.optJSONObject("data")?.optJSONObject("Page") ?: return emptyList<AlMedia>() to false
        val arr = pg.optJSONArray("media") ?: return emptyList<AlMedia>() to false
        val list = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parse) }
        return list to (pg.optJSONObject("pageInfo")?.optBoolean("hasNextPage") ?: false)
    }

    suspend fun search(query: String, pageNum: Int): Pair<List<AlMedia>, Boolean> {
        val q = """
            query(${'$'}page:Int, ${'$'}s:String, ${'$'}country:CountryCode) {
              Page(page:${'$'}page, perPage:24) {
                pageInfo { hasNextPage }
                media(search:${'$'}s, countryOfOrigin:${'$'}country, type:ANIME, isAdult:false, sort:[SEARCH_MATCH]) { $FIELDS }
              }
            }
        """.trimIndent()
        
        val vars = mapOf(
            "page" to pageNum,
            "s" to query,
            "country" to "CN"
        )
        
        val root = post(q, vars) ?: return emptyList<AlMedia>() to false
        val pg = root.optJSONObject("data")?.optJSONObject("Page") ?: return emptyList<AlMedia>() to false
        val arr = pg.optJSONArray("media") ?: return emptyList<AlMedia>() to false
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parse) } to
            (pg.optJSONObject("pageInfo")?.optBoolean("hasNextPage") ?: false)
    }

    suspend fun media(id: Int): AlMedia? {
        val q = """query(${'$'}id:Int){ Media(id:${'$'}id,type:ANIME){ $FIELDS } }"""
        val root = post(q, mapOf("id" to id)) ?: return null
        return root.optJSONObject("data")?.optJSONObject("Media")?.let(::parse)
    }
}

// ────────────────────── MainAPI ──────────────────────
class DonghuaProvider : MainAPI() {
    override var mainUrl = "https://anilist.co"
    override var name = "DonghuaAggregator"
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
            addSub(this@toSearch.episodes ?: 0)
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val c = cats[request.name] ?: cats.getValue("Trending")
        val (items, next) = AniList.page(c.sort, c.format, c.status, page)
        Log.i("DonghuaAggregator/Provider", "getMainPage '${request.name}' p$page -> ${items.size} items")
        return newHomePageResponse(
            HomePageList(request.name, items.map { it.toSearch() }, false),
            hasNext = next
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (items, next) = AniList.search(query, page)
        return newSearchResponseList(items.map { it.toSearch() }, next)
    }

    override suspend fun load(url: String): LoadResponse {
    // Extracts the digits following "al:" from anywhere in the URL string
    val id = url.substringAfter("al:").toIntOrNull() ?: throw ErrorLoadingException("Bad id: $url")
    // ...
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
            newEpisode("dh::$siteId::${e.data}") {
                name = e.name
                episode = e.episode
                season = e.season
                posterUrl = e.posterUrl
                description = e.description
            }
        } else emptyList()

        DhLog.i("Provider", "${m.display()} -> ${siteId ?: "no source"} (${tagged.size} eps)")

        return newAnimeLoadResponse(m.display(), url, if (m.format == "MOVIE") TvType.AnimeMovie else TvType.Anime) {
            posterUrl = m.cover
            plot = m.description
            tags = m.genres
            year = m.year
            @Suppress("DEPRECATION", "DEPRECATION_ERROR")
            rating = m.score
            addEpisodes(DubStatus.Subbed, tagged)
        }
    }

   override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        DhLog.e("Provider", ">>> loadLinks TRIGGERED | Raw data string: '$data'")
        
        if (!data.startsWith("dh::")) {
            DhLog.e("Provider", ">>> loadLinks FAILED | Data does not start with 'dh::'")
            return false
        }
        
        val rest = data.removePrefix("dh::")
        val siteId = rest.substringBefore("::")
        val payload = rest.substringAfter("::", "")
        
        DhLog.e("Provider", ">>> loadLinks PARSED | siteId: '$siteId' | payload: '$payload'")
        
        if (payload.isBlank()) {
            DhLog.e("Provider", ">>> loadLinks FAILED | Payload is blank")
            return false
        }
        
        val scraper = DhRegistry.byId(siteId) 
        if (scraper == null) {
            DhLog.e("Provider", ">>> loadLinks FAILED | No scraper found for siteId: '$siteId'")
            return false
        }
        
        DhLog.e("Provider", ">>> loadLinks DISPATCHING | Handing payload to scraper: ${scraper.displayName}")
        val result = scraper.fetchLinks(payload, subtitleCallback, callback)
        DhLog.e("Provider", ">>> loadLinks RESULT | Scraper returned: $result")
        
        return result
    }
}
