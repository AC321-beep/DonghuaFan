package com.donghuaaggregator

import android.content.Context
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.donghuaaggregator.sources.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

data class UnifiedDonghuaData(
    @JsonProperty("title") val title: String = "", 
    @JsonProperty("poster") val poster: String? = null, 
    @JsonProperty("sources") val sources: Map<String, String> = emptyMap()
)

data class UnifiedEpisodeData(
    @JsonProperty("epKey") val epKey: String = "", 
    @JsonProperty("sources") val sources: Map<String, String> = emptyMap()
)

object DhLogger {
    var isVerbose = false 
    fun d(tag: String, msg: String) {
        if (isVerbose) {
            android.util.Log.d("DhAggregator", "[$tag] $msg")
        }
    }
}

class DonghuaAggregator : MainAPI() {
    override var mainUrl = "https://donghua-aggregator.local"
    override var name = "Donghua Aggregator"
    override val hasMainPage = true
    override var lang = "zh"
    override val supportedTypes = setOf(TvType.Anime, TvType.Movie)

    private val allSources: List<DonghuaSource> = listOf(
        Anime4iSource(), AnimekhorSource(), AnimexinSource(),
        DonghuaFunSource(), DonghuastreamSource(), DonghuaWorldSource(),
        DongsubSource(), LmanimeSource(), LuciferDonghuaSource(), NarulDonghuaSource()
    )

    private val jsonMapper = ObjectMapper()

    init {
        app.baseClient = app.baseClient.newBuilder().addInterceptor(UnifiedCloudflareInterceptor()).build()
    }

    private fun getActiveSources(): List<DonghuaSource> {
        val prefs = CommonActivity.activity?.getSharedPreferences("donghua_sources_prefs", Context.MODE_PRIVATE) ?: return allSources
        val defaults = setOf("AnimeXin", "AnimeKhor", "Anime4i", "DonghuaStream", "Donghuafun (4K)")
        return allSources.filter { prefs.getBoolean("enable_source_${it.name}", defaults.contains(it.name)) }
    }

    override val mainPage = mainPageOf(
        "trending" to "Trending",
        "latest" to "Latest Releases",
        "popular" to "Popular Today",
        "movies" to "Movies",
        "completed" to "Completed"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val sourcesToScrape = getActiveSources()
        if (sourcesToScrape.isEmpty()) throw ErrorLoadingException("All sources are disabled.")

        val resultsMap = ConcurrentHashMap<String, MutableMap<String, String>>()
        val firstCards = ConcurrentHashMap<String, SearchResponse>()

        coroutineScope {
            sourcesToScrape.map { source ->
                async(Dispatchers.IO) { 
                    val start = System.currentTimeMillis()
                    withTimeoutOrNull(if (source.requiresCloudflare) 15_000L else 8_000L) {
                        val items = when(request.data) {
                            "trending" -> source.getTrending(page)
                            "latest" -> source.getLatest(page)
                            "popular" -> source.getPopular(page)
                            "movies" -> source.getMovies(page)
                            "completed" -> source.getCompleted(page)
                            else -> source.getLatest(page)
                        }
                        items.forEach { card ->
                            val clean = normalizeTitle(card.name)
                            firstCards.putIfAbsent(clean, card)
                            resultsMap.getOrPut(clean) { ConcurrentHashMap() }[source.name] = card.url
                        }
                        DhLogger.d(source.name, "Fetched ${request.data} in ${System.currentTimeMillis() - start}ms")
                    } ?: DhLogger.d(source.name, "TIMEOUT: Failed to fetch ${request.data}")
                }
            }.awaitAll()
        }

        val merged = firstCards.mapNotNull { (clean, card) ->
            val srcMap = resultsMap[clean] ?: return@mapNotNull null
            val data = jsonMapper.writeValueAsString(UnifiedDonghuaData(clean, card.posterUrl, srcMap))
            newAnimeSearchResponse(card.name, data, TvType.Anime) { this.posterUrl = card.posterUrl }
        }
        return newHomePageResponse(request.name, merged)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val resultsMap = ConcurrentHashMap<String, MutableMap<String, String>>()
        val firstCards = ConcurrentHashMap<String, SearchResponse>()

        coroutineScope {
            getActiveSources().map { source ->
                async(Dispatchers.IO) { 
                    val start = System.currentTimeMillis()
                    withTimeoutOrNull(if (source.requiresCloudflare) 15_000L else 10_000L) {
                        source.search(query).forEach { card ->
                            val clean = normalizeTitle(card.name)
                            firstCards.putIfAbsent(clean, card)
                            resultsMap.getOrPut(clean) { ConcurrentHashMap() }[source.name] = card.url
                        }
                        DhLogger.d(source.name, "Search completed in ${System.currentTimeMillis() - start}ms")
                    } ?: DhLogger.d(source.name, "TIMEOUT: Search failed.")
                }
            }.awaitAll()
        }

        return firstCards.mapNotNull { (clean, card) ->
            val srcMap = resultsMap[clean] ?: return@mapNotNull null
            val data = jsonMapper.writeValueAsString(UnifiedDonghuaData(clean, card.posterUrl, srcMap))
            newAnimeSearchResponse(card.name, data, TvType.Anime) { this.posterUrl = card.posterUrl }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val data = jsonMapper.readValue(url, UnifiedDonghuaData::class.java)
        val activeSources = getActiveSources()
        val episodeMap = ConcurrentHashMap<String, MutableMap<String, String>>()
        val epMetadata = ConcurrentHashMap<String, Episode>()

        coroutineScope {
            data.sources.mapNotNull { (sourceName, seriesUrl) ->
                val source = activeSources.find { it.name == sourceName } ?: return@mapNotNull null
                async(Dispatchers.IO) { 
                    val start = System.currentTimeMillis()
                    withTimeoutOrNull(if (source.requiresCloudflare) 15_000L else 8_000L) {
                        source.getEpisodes(seriesUrl).forEach { ep ->
                            val epKey = getEpKey(ep)
                            epMetadata.putIfAbsent(epKey, ep)
                            episodeMap.getOrPut(epKey) { ConcurrentHashMap() }[source.name] = ep.data
                        }
                        DhLogger.d(source.name, "Loaded episodes in ${System.currentTimeMillis() - start}ms")
                    } ?: DhLogger.d(source.name, "TIMEOUT: Failed to load episodes.")
                }
            }.awaitAll()
        }

        val unifiedEpisodes = epMetadata.values.sortedWith(Comparator { a, b ->
            val dateRegex = Regex("""(\d{4}-\d{2}-\d{2})""")
            val dateA = dateRegex.find(a.name ?: "")?.value
            val dateB = dateRegex.find(b.name ?: "")?.value
            if (dateA != null && dateB != null) return@Comparator dateB.compareTo(dateA)
            
            if (a.episode != null && b.episode != null) return@Comparator b.episode!!.compareTo(a.episode!!)
            
            return@Comparator (b.name ?: "").compareTo(a.name ?: "")
        }).mapNotNull { ep ->
            val key = getEpKey(ep)
            val epSources = episodeMap[key] ?: return@mapNotNull null
            ep.apply { this.data = jsonMapper.writeValueAsString(UnifiedEpisodeData(key, epSources)) }
        }

        return newAnimeLoadResponse(data.title, url, TvType.Anime) {
            this.posterUrl = data.poster
            addEpisodes(DubStatus.Subbed, unifiedEpisodes)
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val epData = jsonMapper.readValue(data, UnifiedEpisodeData::class.java)
        val activeSources = getActiveSources()
        
        val firstLinkFound = CompletableDeferred<Boolean>()

        CoroutineScope(Dispatchers.IO).launch {
            val jobs = epData.sources.mapNotNull { (sourceName, episodeUrl) ->
                val source = activeSources.find { it.name == sourceName } ?: return@mapNotNull null
                
                async {
                    val innerScope = this
                    val start = System.currentTimeMillis()
                    DhLogger.d(sourceName, "Starting extraction for: $episodeUrl")
                    
                    withTimeoutOrNull(if (source.requiresCloudflare) 12_000L else 8_000L) {
                        val taggedCallback: (ExtractorLink) -> Unit = { link ->
                            if (!firstLinkFound.isCompleted) firstLinkFound.complete(true)
                            
                            innerScope.launch {
                                callback(
                                    newExtractorLink(
                                        "[$sourceName] ${link.source}", 
                                        "[$sourceName] ${link.name}", 
                                        link.url, 
                                        link.type ?: INFER_TYPE
                                    ) {
                                        this.referer = link.referer
                                        this.quality = link.quality
                                        if (link.headers != null) this.headers = link.headers!!
                                        this.extractorData = link.extractorData
                                    }
                                )
                                DhLogger.d(sourceName, "Successfully generated stream: ${link.name}")
                            }
                        }
                        
                        source.loadLinks(episodeUrl, subtitleCallback, taggedCallback)
                        DhLogger.d(sourceName, "Finished extracting in ${System.currentTimeMillis() - start}ms")
                    } ?: DhLogger.d(sourceName, "TIMEOUT: Provider took too long.")
                }
            }
            
            jobs.awaitAll()
            
            if (!firstLinkFound.isCompleted) {
                firstLinkFound.complete(false)
            }
        }
        
        return firstLinkFound.await()
    }

    private fun getEpKey(ep: Episode): String {
        val dateMatch = Regex("""(\d{4}-\d{2}-\d{2})""").find(ep.name ?: "")
        if (dateMatch != null) return dateMatch.groupValues[1]
        
        ep.episode?.let { return it.toString() }
        
        val epNumMatch = Regex("""(?i)(?:ep|episode)\s*(\d+)""").find(ep.name ?: "")
        if (epNumMatch != null) return epNumMatch.groupValues[1]
        
        return ep.name?.lowercase()?.trim() ?: "unknown"
    }

    private fun normalizeTitle(title: String) = title.lowercase().replace(Regex("(?i)season\\s*\\d+"), "").replace(Regex("(?i)part\\s*\\d+"), "").replace(Regex("(?i)episode\\s*\\d+"), "").replace(Regex("[^a-z0-9]"), "").trim()
}
