package com.donghuaaggregator

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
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

// ────────────────────── HYBRID ENGINE 1: AniList ──────────────────────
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
                
                if (response.code in listOf(403, 503) || 
                    text.contains("just a moment", ignoreCase = true) ||
                    text.contains("checking your browser", ignoreCase = true) ||
                    text.contains("cf-browser-verification", ignoreCase = true)) {
                    
                    DhLog.e("AniList", "Cloudflare challenge detected for AniList API")
                    if (DhCf.solve(ENDPOINT)) {
                        val retryResponse = app.post(
                            ENDPOINT,
                            headers = mapOf("Content-Type" to "application/json", "Accept" to "application/json", "User-Agent" to DhCf.ua()),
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
            description = m.optString("description").takeIf { it.isNotBlank() && it != "null" }?.replace(Regex("<[^>]+>"), "")?.trim(),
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
        
        val vars = mutableMapOf<String, Any>("page" to pageNum, "sort" to listOf(sort), "country" to "CN")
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
        
        val root = post(q, mapOf("page" to pageNum, "s" to query, "country" to "CN")) ?: return emptyList<AlMedia>() to false
        val pg = root.optJSONObject("data")?.optJSONObject("Page") ?: return emptyList<AlMedia>() to false
        val arr = pg.optJSONArray("media") ?: return emptyList<AlMedia>() to false
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parse) } to (pg.optJSONObject("pageInfo")?.optBoolean("hasNextPage") ?: false)
    }

    suspend fun media(id: Int): AlMedia? {
        val q = """query(${'$'}id:Int){ Media(id:${'$'}id,type:ANIME){ $FIELDS } }"""
        val root = post(q, mapOf("id" to id)) ?: return null
        return root.optJSONObject("data")?.optJSONObject("Media")?.let(::parse)
    }
}

// ────────────────────── HYBRID ENGINE 2: Simkl Fallback ──────────────────────
data class SimklHit(val media: AlMedia, val anilistId: Int?)

object SimklFallback {
    // ⚠️ REQUIRED: Paste your free Simkl Client ID here. Get one instantly at: https://simkl.com/settings/developer/
    private const val CLIENT_ID = "" 
    private const val BASE_URL = "https://api.simkl.com"

    suspend fun search(query: String): List<SimklHit> {
        if (CLIENT_ID.isBlank()) {
            DhLog.e("Simkl", "Simkl Client ID is missing! Skipping concurrent search.")
            return emptyList()
        }
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        val url = "$BASE_URL/search/anime?q=$encoded&client_id=$CLIENT_ID"
        val resp = runCatching { app.get(url).text }.getOrNull() ?: return emptyList()
        val arr = runCatching { JSONArray(resp) }.getOrNull() ?: return emptyList()

        return (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i) ?: return@mapNotNull null
            val title = obj.optString("title").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val ids = obj.optJSONObject("ids")
            val simklId = ids?.optInt("simkl")?.takeIf { it > 0 } ?: return@mapNotNull null
            val anilistId = ids.optInt("anilist").takeIf { it > 0 }
            val poster = obj.optString("poster").takeIf { it.isNotBlank() }?.let { "https://simkl.in/posters/${it}_m.webp" }

            SimklHit(
                media = AlMedia(
                    id = simklId, romaji = title, english = title, native = null, synonyms = emptyList(),
                    cover = poster, description = null, genres = emptyList(), score = null, episodes = null,
                    year = obj.optInt("year").takeIf { it > 0 }, format = null
                ),
                anilistId = anilistId
            )
        }
    }

    suspend fun media(id: Int): AlMedia? {
        if (CLIENT_ID.isBlank()) return null
        val url = "$BASE_URL/anime/$id?client_id=$CLIENT_ID&extended=full"
        val resp = runCatching { app.get(url).text }.getOrNull() ?: return null
        val obj = runCatching { JSONObject(resp) }.getOrNull() ?: return null
        
        val title = obj.optString("title")
        val poster = obj.optString("poster").takeIf { it.isNotBlank() }?.let { "https://simkl.in/posters/${it}_m.webp" }
        val type = obj.optString("anime_type")
        
        return AlMedia(
            id = id, romaji = title, english = title, native = null, synonyms = emptyList(),
            cover = poster, description = obj.optString("overview"), genres = emptyList(), score = null,
            episodes = obj.optInt("total_episodes").takeIf { it > 0 }, year = obj.optInt("year").takeIf { it > 0 },
            format = if (type.equals("movie", true)) "MOVIE" else "TV"
        )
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

    private fun AlMedia.toSearch(prefix: String = "al"): AnimeSearchResponse =
        newAnimeSearchResponse(display(), "$prefix:$id", TvType.Anime) {
            posterUrl = cover
            year = this@toSearch.year
            if (format == "MOVIE") type = TvType.AnimeMovie
            addSub(this@toSearch.episodes ?: 0)
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val c = cats[request.name] ?: cats.getValue("Trending")
        val (items, next) = AniList.page(c.sort, c.format, c.status, page)
        DhLog.e("Provider", ">>> getMainPage '${request.name}' p$page -> ${items.size} items")
        return newHomePageResponse(HomePageList(request.name, items.map { it.toSearch("al") }, false), hasNext = next)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList = coroutineScope {
        // DYNAMIC CONCURRENT HYBRID: Fires both requests simultaneously
        val alDeferred = async { AniList.search(query, page) }
        val simklDeferred = async {
            if (page == 1) SimklFallback.search(query) else emptyList()
        }

        val (alItems, next) = alDeferred.await()
        val simklHits = simklDeferred.await()

        val existingAlIds = alItems.map { it.id }.toSet()
        val existingTitles = alItems
            .flatMap { it.allTitles() }
            .map { TitleMatcher.norm(it) }
            .filter { it.isNotEmpty() }
            .toSet()

        // Deduplicate Simkl results if AniList already found them
        val uniqueSimkl = simklHits.filter { hit ->
            val dupId = hit.anilistId != null && hit.anilistId in existingAlIds
            val dupTitle = TitleMatcher.norm(hit.media.display()) in existingTitles
            !dupId && !dupTitle
        }

        DhLog.e("Provider", ">>> Concurrent search '$query' p$page -> AniList:${alItems.size}, Simkl unique:${uniqueSimkl.size}")

        val combined = alItems.map { it.toSearch("al") } + uniqueSimkl.map { it.media.toSearch("simkl") }
        newSearchResponseList(combined, next)
    }

   override suspend fun load(url: String): LoadResponse {
        // BUG FIX: Uses substringAfterLast to bypass the colon in "https://"
        val prefix = if (url.contains("simkl", true)) "simkl" else "al"
        val idStr = url.substringAfterLast(":")
        val id = idStr.toIntOrNull() ?: throw ErrorLoadingException("Bad id: $url (Extracted: $idStr)")
        
        val m = when (prefix) {
            "simkl" -> SimklFallback.media(id) ?: throw ErrorLoadingException("Simkl lookup failed")
            else -> AniList.media(id) ?: throw ErrorLoadingException("AniList lookup failed")
        }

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
            newEpisode("dh::$id::$siteId::${e.data}") {
                name = e.name
                episode = e.episode
                season = e.season
                posterUrl = e.posterUrl
                description = e.description
            }
        } else emptyList()

        DhLog.e("Provider", ">>> ${m.display()} -> ${siteId ?: "no source"} (${tagged.size} eps)")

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
        DhLog.e("Provider", ">>> loadLinks TRIGGERED | data: '$data'")
        
        // FIX: Extract everything after "dh::" to bypass Cloudstream's prepended mainUrl
        val cleanedData = if (data.contains("dh::")) data.substringAfter("dh::") else {
            DhLog.e("Provider", ">>> loadLinks FAILED | Payload missing 'dh::' signature")
            return false
        }
        
        val mediaId = cleanedData.substringBefore("::").toIntOrNull() ?: return false
        
        val afterId = cleanedData.substringAfter("::")
        val siteId = afterId.substringBefore("::")
        val payload = afterId.substringAfter("::", "")
        
        val scraper = DhRegistry.byId(siteId) 
        if (scraper == null) {
            DhLog.e("Provider", ">>> loadLinks FAILED | No scraper found for siteId: '$siteId'")
            return false
        }
        
        val success = scraper.fetchLinks(payload, subtitleCallback, callback)
        
        if (!success) {
            DhLog.e("Provider", ">>> AUTO-HEALING TRIGGERED | Scraper '$siteId' failed. Deleting mapping for Media ID $mediaId.")
            DhPrefs.clearMapping(mediaId)
        }
        
        return success
    }
        
        val success = scraper.fetchLinks(payload, subtitleCallback, callback)
        
        // AUTO-HEALING: If scraper returns 0 video links, delete the mapping to force a new site search next time
        if (!success) {
            DhLog.e("Provider", ">>> AUTO-HEALING TRIGGERED | Scraper '$siteId' failed. Deleting mapping for Media ID $mediaId.")
            DhPrefs.clearMapping(mediaId)
        }
        
        return success
    }
}
