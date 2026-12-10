package com.reel

import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

class ReelFrenProvider : MainAPI() {
    override var name = "ReelFren"
    override var mainUrl = ReelFrenConfig.REEL_SITE
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries, TvType.Movie)

    private data class SearchCache(
        val query: String,
        val results: List<SearchResponse>,
        val timestampMs: Long
    )

    companion object {
        private const val CACHE_EXPIRY_MS = 10 * 60 * 1000L
        private const val SEARCH_TIMEOUT_MS = 7_000L

        @Volatile private var searchCache: SearchCache? = null
        @Volatile private var bgSearchJob: Job? = null

        private val bgSearchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val homeSemaphore = Semaphore(4)
        private val searchSemaphore = Semaphore(4)
    }

    override val mainPage
        get() = mainPageOf(
            "all_dramas" to "All Dramas",
            *ReelFrenStore.enabledProviders().map { it.value to it.key }.toTypedArray()
        )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val slug = request.data
        val isPageOne = page <= 1

        val items = homeSemaphore.withPermit {
            if (isPageOne) delay((60L..180L).random())
            ReelFrenClient.home(slug, page)
        }

        if (items.isEmpty()) {
            return newHomePageResponse(request.name, emptyList(), hasNext = false)
        }

        return mapToHomePageResponse(request.name, slug, items, hasNext = true)
    }

    private fun mapToHomePageResponse(
        name: String,
        fallbackSlug: String,
        items: List<HomeItem>,
        hasNext: Boolean
    ): HomePageResponse {
        val mapped = items.mapNotNull { item ->
            if (item.id.isEmpty() || item.title.isEmpty()) return@mapNotNull null

            val actualSlug = if (item.provider.isNotEmpty()) item.provider else fallbackSlug
            val pageUrl = "${ReelFrenConfig.REEL_SITE}/drama/$actualSlug/${item.id}"

            newMovieSearchResponse(item.title, pageUrl, TvType.AsianDrama) {
                val rawCover = item.cover.trim()
                if (rawCover.isNotEmpty()) {
                    val finalCover = if (rawCover.startsWith("http", ignoreCase = true)) rawCover else ReelFrenClient.absUrl(rawCover)
                    this.posterUrl = finalCover
                    this.posterHeaders = ReelFrenClient.posterHeaders(finalCover)
                }
            }
        }
        return newHomePageResponse(name, mapped, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return emptyList()

        val now = System.currentTimeMillis()
        val cached = searchCache
        if (cached != null && cached.query == cleanQuery && cached.results.isNotEmpty() && (now - cached.timestampMs) < CACHE_EXPIRY_MS) {
            ReelFrenLog.d("Provider.search", "Returning ${cached.results.size} cached results for '$cleanQuery'")
            return cached.results
        }

        val activeProviders = ReelFrenStore.enabledProviders().values.toList().filter { it != "all_dramas" }
        if (activeProviders.isEmpty()) return emptyList()

        bgSearchJob?.cancel()
        searchCache = SearchCache(cleanQuery, emptyList(), now)

        val collectorLock = Any()
        val collected = mutableListOf<SearchResponse>()
        val completedCount = AtomicInteger(0)
        val totalProviders = activeProviders.size
        val allDone = CompletableDeferred<Unit>()
        val startedAtMs = System.currentTimeMillis()

        ReelFrenLog.d(
            "Provider.search",
            "Starting concurrent search for '$cleanQuery' across $totalProviders providers (concurrency=4, timeout=${SEARCH_TIMEOUT_MS}ms)"
        )

        bgSearchJob = bgSearchScope.launch {
            try {
                coroutineScope {
                    activeProviders.forEach { slug ->
                        launch {
                            val mapped = searchSemaphore.withPermit {
                                val items = try {
                                    ReelFrenClient.search(slug, cleanQuery)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (e: Exception) {
                                    ReelFrenLog.t("Provider.search", e)
                                    emptyList()
                                }
                                items.mapNotNull { item ->
                                    if (item.id.isEmpty() || item.title.isEmpty()) return@mapNotNull null
                                    val actualSlug = item.provider.ifEmpty { slug }
                                    newMovieSearchResponse(item.title, ReelFrenUrl.page(actualSlug, item.id), TvType.AsianDrama) {
                                        this.posterUrl = ReelFrenClient.absUrl(item.cover).takeIf { it.isNotBlank() }
                                        this.posterHeaders = ReelFrenClient.posterHeaders(this.posterUrl)
                                    }
                                }
                            }

                            val doneNow = completedCount.incrementAndGet()
                            if (mapped.isNotEmpty()) {
                                val snapshot = synchronized(collectorLock) {
                                    collected.addAll(mapped)
                                    collected.distinctBy { it.url }
                                }
                                if (searchCache?.query == cleanQuery) {
                                    searchCache = SearchCache(cleanQuery, snapshot, System.currentTimeMillis())
                                }
                            }
                            ReelFrenLog.d("Provider.search", "Completed $doneNow/$totalProviders slug=$slug hits=${mapped.size}")
                        }
                    }
                }
            } finally {
                val finalSnapshot = synchronized(collectorLock) { collected.distinctBy { it.url } }
                if (searchCache?.query == cleanQuery && finalSnapshot.isNotEmpty()) {
                    searchCache = SearchCache(cleanQuery, finalSnapshot, System.currentTimeMillis())
                }
                ReelFrenLog.d(
                    "Provider.search",
                    "All search jobs finished for '$cleanQuery' in ${System.currentTimeMillis() - startedAtMs}ms (completed=${completedCount.get()}/$totalProviders, totalUnique=${finalSnapshot.size})"
                )
                allDone.complete(Unit)
            }
        }

        val finishedInTime = withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
            allDone.await()
            true
        } != null

        val immediateResults = synchronized(collectorLock) { collected.distinctBy { it.url } }
        if (searchCache?.query == cleanQuery && immediateResults.isNotEmpty()) {
            searchCache = SearchCache(cleanQuery, immediateResults, System.currentTimeMillis())
        }

        ReelFrenLog.d(
            "Provider.search",
            "Returning ${immediateResults.size} results for '$cleanQuery' (finishedAll=$finishedInTime, completed=${completedCount.get()}/$totalProviders, elapsed=${System.currentTimeMillis() - startedAtMs}ms)"
        )
        return immediateResults
    }

    override suspend fun load(url: String): LoadResponse? {
        val (slug, id, _) = ReelFrenUrl.parse(url)
        if (id.isEmpty() || slug.isEmpty()) throw ErrorLoadingException("Invalid URL or missing ID")

        val d: DetailInfo = ReelFrenClient.detail(slug, id) ?: throw ErrorLoadingException("Failed to load detail")
        val coverUrl = ReelFrenClient.absUrl(d.cover).takeIf { it.isNotBlank() }

        return if (d.videos.size > 1 || d.episodes > 1) {
            newTvSeriesLoadResponse(d.title, url, TvType.AsianDrama, d.videos.map { v ->
                newEpisode(ReelFrenUrl.episode(slug, id, v.episode)) {
                    this.name = "Episode ${v.episode}"
                    this.episode = v.episode
                    this.posterUrl = coverUrl
                }
            }) {
                this.posterUrl = coverUrl
                this.posterHeaders = ReelFrenClient.posterHeaders(coverUrl)
                this.plot = d.intro
            }
        } else {
            newMovieLoadResponse(d.title, url, TvType.Movie, ReelFrenUrl.episode(slug, id, d.videos.firstOrNull()?.episode ?: 1)) {
                this.posterUrl = coverUrl
                this.posterHeaders = ReelFrenClient.posterHeaders(coverUrl)
                this.plot = d.intro
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (com.lagradost.cloudstream3.utils.ExtractorLink) -> Unit
    ): Boolean = coroutineScope {
        val (slug, id, ep) = ReelFrenUrl.parse(data)
        if (id.isEmpty() || slug.isEmpty()) return@coroutineScope false

        val jobs = listOf(1, 2, 3).mapIndexed { index, serverId ->
            async {
                if (index > 0) delay(index * 150L)

                val p = runCatching { ReelFrenClient.playback(slug, id, ep, serverId) }.getOrNull() ?: return@async false
                var found = false

                p.qualities.forEach { q ->
                    val qUrl = ReelFrenClient.absUrl(q.url)
                    if (qUrl.isNotBlank() && qUrl.startsWith("http")) {
                        val headers = ReelFrenClient.videoHeaders(qUrl)
                        callback(
                            com.lagradost.cloudstream3.utils.ExtractorLink(
                                source = name,
                                name = "Server $serverId",
                                url = qUrl,
                                referer = headers["Referer"] ?: "",
                                quality = ReelFrenQuality.of(q.label),
                                type = ReelFrenQuality.linkType(qUrl, q.format),
                                headers = headers
                            )
                        )
                        found = true
                    }
                }

                if (found) {
                    runCatching { ReelFrenSubtitles.emit(p.subtitles, p.qualities, subtitleCallback) }
                }
                found
            }
        }
        jobs.awaitAll().any { it }
    }
}
