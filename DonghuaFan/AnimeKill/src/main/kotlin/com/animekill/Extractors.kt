package com.animekill

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.withTimeoutOrNull

class AnimeKillRumbleExtractor : ExtractorApi() {
    override var name = "Rumble"
    override var mainUrl = "https://rumble.com"
    override val requiresReferer = false

    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L
        private const val SPLIT_TIMEOUT_MS = 2_500L

        private val RE_VIDEO_URL = Regex(
            """https?:(?:\\/|/)(?:\\/|/)[^"'\s<>‘’“”]+\.(?:mp4|m3u8)[^"'\s<>‘’“”]*"""
        )
        private val RE_QUALITY_H = Regex("""(?:\\"h\\"|"h")\s*:\s*(\d{3,4})""")
        private val RE_QUALITY_BRACE = Regex("""(?:\\"|")(\d{3,4})(?:\\"|")\s*:\s*\{""")
        private val JUNK_KEYWORDS = listOf("/assets/", "loop", "preview", "tracker", "thumb")
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        AnimeKillLogger.d("[Extractor:Rumble] Fetching: $url")
        if (url.endsWith(".mp4", ignoreCase = true) || url.endsWith(".m3u8", ignoreCase = true)) {
            val linkType = if (url.endsWith(".m3u8", ignoreCase = true))
                ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            callback(newExtractorLink(name, name, url, linkType) {
                this.referer = referer ?: mainUrl
            })
            return
        }

        val html = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            runCatching { app.get(url, referer = referer ?: mainUrl).text }.getOrNull()
        } ?: return

        val afterMp4 = html.substringAfter("{\"mp4", "")
        val scriptData = if (afterMp4.isEmpty()) html else afterMp4.substringBefore("\"evt\":{")
        val scrapedUrls = LinkedHashSet<String>()

        RE_VIDEO_URL.findAll(scriptData).forEach { match ->
            val cleanUrl = match.value.replace("\\/", "/")
            if (!cleanUrl.contains("rumble.com", ignoreCase = true)) return@forEach
            if (JUNK_KEYWORDS.any { cleanUrl.contains(it, ignoreCase = true) }) return@forEach

            if (scrapedUrls.add(cleanUrl)) {
                if (cleanUrl.contains(".m3u8", ignoreCase = true)) {
                    callback.invoke(
                        newExtractorLink(name, "$name (Auto)", cleanUrl, ExtractorLinkType.M3U8) {
                            this.referer = url
                            this.quality = Qualities.Unknown.value
                        }
                    )
                    val variants = runCatching {
                        withTimeoutOrNull(SPLIT_TIMEOUT_MS) {
                            M3u8Helper.generateM3u8(name, cleanUrl, url)
                        }
                    }.getOrNull()
                    variants?.forEach(callback)
                } else if (cleanUrl.contains(".mp4", ignoreCase = true)) {
                    val startIndex = maxOf(0, match.range.first - 250)
                    val precedingText = scriptData.substring(startIndex, match.range.first)
                    val qMatch = RE_QUALITY_H.findAll(precedingText).lastOrNull()
                        ?: RE_QUALITY_BRACE.findAll(precedingText).lastOrNull()
                    val qualityInt = qMatch?.groupValues?.get(1)?.toIntOrNull() ?: Qualities.Unknown.value
                    val displayLabel = if (qualityInt != Qualities.Unknown.value) "$name ${qualityInt}p" else name

                    callback(
                        newExtractorLink(name, displayLabel, cleanUrl, ExtractorLinkType.VIDEO) {
                            this.referer = url
                            this.quality = qualityInt
                        }
                    )
                }
            }
        }
    }
}

class AnimeKillOdyseeExtractor : ExtractorApi() {
    override var name = "Odysee"
    override var mainUrl = "https://odysee.com"
    override val requiresReferer = false

    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L
        private val RE_M3U8 = Regex("""(https?:\\?/\\?/[^"'\s<>]+?\.m3u8[^"'\s<>]*)""")
        private val RE_MP4 = Regex("""(https?:\\?/\\?/[^"'\s<>]+?\.mp4[^"'\s<>]*)""")
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        AnimeKillLogger.d("[Extractor:Odysee] Fetching: $url")
        val html = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            runCatching { app.get(url, referer = referer ?: mainUrl).text }.getOrNull()
        } ?: return

        val m3u8 = RE_M3U8.find(html)?.groupValues?.get(1)?.replace("\\/", "/")
        if (!m3u8.isNullOrBlank()) {
            callback(
                newExtractorLink(name, name, m3u8, ExtractorLinkType.M3U8) {
                    this.referer = url
                    this.quality = Qualities.Unknown.value
                }
            )
            return
        }

        val mp4 = RE_MP4.find(html)?.groupValues?.get(1)?.replace("\\/", "/")
        if (!mp4.isNullOrBlank()) {
            callback(
                newExtractorLink(name, name, mp4, ExtractorLinkType.VIDEO) {
                    this.referer = url
                    this.quality = Qualities.Unknown.value
                }
            )
        }
    }
}
