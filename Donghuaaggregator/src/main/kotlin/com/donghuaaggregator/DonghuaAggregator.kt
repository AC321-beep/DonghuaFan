package com.donghuaaggregator

import android.content.Context
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.donghuaaggregator.sources.*
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

data class UnifiedDonghuaData(
    @JsonProperty("title") val title: String, 
    @JsonProperty("poster") val poster: String?, 
    @JsonProperty("sources") val sources: Map<String, String>
)

data class UnifiedEpisodeData(
    @JsonProperty("epNum") val epNum: Int, 
    @JsonProperty("sources") val sources: Map<String, String>
)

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

    override val mainPage = mainPageOf("latest" to "Latest Releases", "popular" to "Popular Today")

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val sourcesToScrape = getActiveSources()
        if (sourcesToScrape.isEmpty()) throw ErrorLoadingException("All sources are disabled.")

        val resultsMap = ConcurrentHashMap<String, MutableMap<String, String>>()
        val firstCards = ConcurrentHashMap<String, SearchResponse>()

        coroutineScope {
            sourcesToScrape.map { source ->
                async {
                    withTimeoutOrNull(if (source.requiresCloudflare) 15_000L else 8_000L) {
                        val items = if (request.data == "latest") source.getLatest(page) else source.getPopular(page)
                        items.forEach { card ->
                            val clean = normalizeTitle(card.name)
                            firstCards.putIfAbsent(clean, card)
                            resultsMap.getOrPut(clean) { ConcurrentHashMap() }[source.name] = card.url
                        }
                    }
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
                async {
                    withTimeoutOrNull(if (source.requiresCloudflare) 15_000L else 10_000L) {
                        source.search(query).forEach { card ->
                            val clean = normalizeTitle(card.name)
                            firstCards.putIfAbsent(clean, card)
                            resultsMap.getOrPut(clean) { ConcurrentHashMap() }[source.name] = card.url
                        }
                    }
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
        val data = AppUtils.parseJson<UnifiedDonghuaData>(url)
        val activeSources = getActiveSources()
        val episodeMap = ConcurrentHashMap<Int, MutableMap<String, String>>()
        val epMetadata = ConcurrentHashMap<Int, Episode>()

        coroutineScope {
            data.sources.mapNotNull { (sourceName, seriesUrl) ->
                val source = activeSources.find { it.name == sourceName } ?: return@mapNotNull null
                async {
                    withTimeoutOrNull(if (source.requiresCloudflare) 15_000L else 8_000L) {
                        source.getEpisodes(seriesUrl).forEach { ep ->
                            val epNum = ep.episode ?: return@forEach
                            epMetadata.putIfAbsent(epNum, ep)
                            episodeMap.getOrPut(epNum) { ConcurrentHashMap() }[source.name] = ep.data
                        }
                    }
                }
            }.awaitAll()
        }

        val unifiedEpisodes = epMetadata.keys.sortedDescending().mapNotNull { epNum ->
            val epSources = episodeMap[epNum] ?: return@mapNotNull null
            epMetadata[epNum]!!.apply { this.data = jsonMapper.writeValueAsString(UnifiedEpisodeData(epNum, epSources)) }
        }

        return newAnimeLoadResponse(data.title, url, TvType.Anime) {
            this.posterUrl = data.poster
            addEpisodes(DubStatus.Subbed, unifiedEpisodes)
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val epData = AppUtils.parseJson<UnifiedEpisodeData>(data)
        val activeSources = getActiveSources()
        var foundAny = false

        coroutineScope {
            val jobs = mutableListOf<Deferred<Any?>>()
            
            for ((sourceName, episodeUrl) in epData.sources) {
                val source = activeSources.find { it.name == sourceName } ?: continue
                
                jobs.add(async {
                    val innerScope = this
                    withTimeoutOrNull(if (source.requiresCloudflare) 25_000L else 15_000L) {
                        
                        val taggedCallback: (ExtractorLink) -> Unit = { link ->
                            // FIX: Launch a child coroutine to safely execute the suspend function
                            innerScope.launch {
                                callback(
                                    newExtractorLink(
                                        "[$sourceName] ${link.name}", 
                                        link.source, 
                                        link.url, 
                                        link.type ?: INFER_TYPE
                                    ) {
                                        this.referer = link.referer
                                        this.quality = link.quality
                                        if (link.headers != null) this.headers = link.headers!!
                                        this.extractorData = link.extractorData
                                    }
                                )
                            }
                        }
                        
                        if (source.loadLinks(episodeUrl, subtitleCallback, taggedCallback)) foundAny = true
                    }
                })
            }
            jobs.awaitAll()
        }
        return foundAny
    }

    private fun normalizeTitle(title: String) = title.lowercase().replace(Regex("(?i)season\\s*\\d+"), "").replace(Regex("(?i)part\\s*\\d+"), "").replace(Regex("(?i)episode\\s*\\d+"), "").replace(Regex("[^a-z0-9]"), "").trim()
}
