package com.donghuaaggregator

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink

// Abstract class extending MainAPI allows access to fixUrl, newEpisode, app.get, etc.
abstract class DonghuaSource : MainAPI() {
    abstract val requiresCloudflare: Boolean
    abstract suspend fun getPopular(page: Int): List<SearchResponse>
    abstract suspend fun getLatest(page: Int): List<SearchResponse>
    abstract suspend fun search(query: String): List<SearchResponse>
    abstract suspend fun getEpisodes(seriesUrl: String): List<Episode>
    abstract suspend fun loadLinks(episodeData: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean
}
