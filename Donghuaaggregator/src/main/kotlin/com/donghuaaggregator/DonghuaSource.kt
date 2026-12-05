package com.donghuaaggregator

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink

abstract class DonghuaSource : MainAPI() {
    abstract val requiresCloudflare: Boolean
    abstract suspend fun getLatest(page: Int): List<SearchResponse>
    abstract suspend fun getPopular(page: Int): List<SearchResponse>
    
    // Defaulting to empty lists allows scrapers to safely ignore categories they don't support
    open suspend fun getTrending(page: Int): List<SearchResponse> = emptyList()
    open suspend fun getMovies(page: Int): List<SearchResponse> = emptyList()
    open suspend fun getCompleted(page: Int): List<SearchResponse> = emptyList()
    
    abstract override suspend fun search(query: String): List<SearchResponse>
    abstract suspend fun getEpisodes(seriesUrl: String): List<Episode>
    abstract suspend fun loadLinks(episodeData: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean
}
