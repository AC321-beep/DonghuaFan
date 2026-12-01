package com.donghuaaggregator

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

data class ScraperHit(val url: String, val title: String, val year: Int? = null)

data class ResolvedSource(
    val scraperId: String, val url: String, val matchedTitle: String, val score: Float,
)

interface DonghuaScraper {
    val id: String
    val displayName: String
    val priority: Int get() = 100
    val needsCloudflare: Boolean get() = false
    val allowSeasonPrefixFix: Boolean get() = false

    suspend fun findShow(titles: List<String>, year: Int?): List<ScraperHit>
    suspend fun fetchEpisodes(showUrl: String): List<Episode>
    suspend fun fetchLinks(
        data: String,
        sub: (SubtitleFile) -> Unit,
        cb: (ExtractorLink) -> Unit,
    ): Boolean
}

/**
 * Handles every LoadResponse shape. Casting to AnimeLoadResponse alone
 * returns zero episodes for DonghuaStream (TvSeries), DonghuaFun
 * (DubStatus.None) and all movies.
 */
fun LoadResponse?.extractEpisodes(): List<Episode> = when (this) {
    is AnimeLoadResponse -> episodes.values.flatten().distinctBy { it.data }
    is TvSeriesLoadResponse -> episodes.distinctBy { it.data }
    is MovieLoadResponse -> listOf(newEpisode(dataUrl) { name = "Movie"; episode = 1 })
    else -> emptyList()
}

object ScraperRegistry {
    private const val TIMEOUT = 12_000L
    private const val PARALLEL = 4
    private const val MAX_FAILS = 3
    private const val COOLDOWN = 5 * 60_000L

    private val scrapers = mutableListOf<DonghuaScraper>()
    private val fails = ConcurrentHashMap<String, Int>()
    private val blocked = ConcurrentHashMap<String, Long>()

    fun register(s: DonghuaScraper) {
        if (scrapers.none { it.id == s.id }) scrapers.add(s)
    }

    fun all() = scrapers.sortedBy { it.priority }
    fun byId(id: String) = scrapers.firstOrNull { it.id == id }

    private fun broken(id: String): Boolean {
        val until = blocked[id] ?: return false
        if (System.currentTimeMillis() > until) { blocked.remove(id); fails.remove(id); return false }
        return true
    }

    private fun fail(id: String) {
        val n = (fails[id] ?: 0) + 1
        fails[id] = n
        if (n >= MAX_FAILS) blocked[id] = System.currentTimeMillis() + COOLDOWN
    }

    private fun ok(id: String) { fails.remove(id); blocked.remove(id) }

    /**
     * Parallel search + score. A timeout here does NOT kill an in-flight CF
     * solve — that runs on its own SupervisorJob scope.
     * "Site works but has no match" is not a failure.
     */
    suspend fun resolve(titles: List<String>, year: Int?): ResolvedSource? {
        val live = all().filterNot { broken(it.id) }
        if (live.isEmpty() || titles.isEmpty()) return null
        val gate = Semaphore(PARALLEL)

        val scored = coroutineScope {
            live.map { s ->
                async {
                    gate.withPermit {
                        try {
                            val hits = withTimeoutOrNull(TIMEOUT) { s.findShow(titles, year) }
                            if (hits == null) { fail(s.id); return@withPermit emptyList() }
                            ok(s.id)
                            hits.mapNotNull { h ->
                                val sc = TitleMatcher.score(titles, h.title, year, h.year)
                                if (sc >= TitleMatcher.ACCEPT_THRESHOLD)
                                    ResolvedSource(s.id, h.url, h.title, sc) else null
                            }
                        } catch (e: CancellationException) { throw e
                        } catch (e: Exception) { fail(s.id); emptyList() }
                    }
                }
            }.awaitAll().flatten()
        }

        return scored.maxWithOrNull(
            compareBy<ResolvedSource> { it.score }
                .thenByDescending { byId(it.scraperId)?.priority ?: 100 }
        )
    }

    suspend fun episodes(src: ResolvedSource, anilistId: Int): List<Episode> {
        val s = byId(src.scraperId) ?: return emptyList()
        return try {
            s.fetchEpisodes(src.url).also {
                if (it.isEmpty()) Store.clearMapping(anilistId)  // stale slug -> re-resolve next tap
            }
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { fail(s.id); emptyList() }
    }
}
