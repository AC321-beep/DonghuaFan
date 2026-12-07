package com.donghuafun

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLDecoder
import com.donghuafun.DonghuafunPlugin.Companion.dLog
import com.donghuafun.DonghuafunPlugin.Companion.eLog
import com.donghuafun.DonghuafunPlugin.Companion.wLog

class DonghuaFunExtractor : ExtractorApi() {
    override val name = "DonghuaFun Player"
    override val mainUrl = "https://play.donghuafun.com"
    override val requiresReferer = false

    companion object {
        private const val TAG = "DonghuaFunExt"
        
        private val GANJING_HEADERS = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
            "Origin" to "https://www.ganjingworld.com",
            "Referer" to "https://www.ganjingworld.com/"
        )
        private val WEB_SPOOF_HEADERS = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
            "Origin" to "https://play.donghuafun.com",
            "Referer" to "https://play.donghuafun.com/"
        )
        private val DIRECT_HEADERS = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
            "Accept" to "*/*"
        )

        // Using standard return constructors rather than implicit generics to satisfy the action runner compiler
        private fun getExtractorContext(url: String): Pair, String> {
            return when {
                url.contains("ganjingworld.com", ignoreCase = true) -> Pair(GANJING_HEADERS, "https://www.ganjingworld.com/")
                url.contains("donghuafun.com", ignoreCase = true) -> Pair(WEB_SPOOF_HEADERS, "https://play.donghuafun.com/")
                else -> Pair(DIRECT_HEADERS, "")
            }
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        dLog(TAG, "DonghuaFunExtractor: Init interception for -> $url")
        val rawUrl = if (url.contains("?url=")) url.substringAfter("?url=") else url
        val m3u8Url = try {
            if (rawUrl.startsWith("http")) rawUrl else URLDecoder.decode(rawUrl, "UTF-8")
        } catch (e: Exception) {
            eLog(TAG, "DonghuaFunExtractor: Failed to decode URL query, reverting to raw", e)
            rawUrl
        }

        val contextPair = getExtractorContext(m3u8Url)
        val headers = contextPair.first
        val chosenReferer = contextPair.second
        val extractorName = this.name
        
        dLog(TAG, "DonghuaFunExtractor: Pushing Master M3U8 -> $m3u8Url")

        callback.invoke(
            newExtractorLink(
                extractorName,
                "DonghuaFun (Auto)",
                m3u8Url,
                ExtractorLinkType.M3U8
            ) {
                this.quality = Qualities.Unknown.value
                this.referer = chosenReferer
                this.headers = headers
            }
        )
    }
}

class GanjingWorld : ExtractorApi() {
    override var name = "GanjingWorld"
    override var mainUrl = "https://www.ganjingworld.com"
    override val requiresReferer = false

    companion object {
        private const val TAG = "DonghuaFunExt"
        private const val FETCH_TIMEOUT_MS = 12_000L

        private val RE_M3U8 = Regex("""(https?:\\?/\\?/[^"'\s<>]+?\.m3u8[^"'\s<>]*)""")
        private val RE_MP4 = Regex("""(https?:\\?/\\?/[^"'\s<>]+?\.mp4[^"'\s<>]*)""")

        private val GANJING_HEADERS = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
            "Origin" to "https://www.ganjingworld.com",
            "Referer" to "https://www.ganjingworld.com/"
        )
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        dLog(TAG, "GanjingWorld Extractor: Fetching native HTML for payload -> $url")
        val html = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            try {
                app.get(url, referer = referer ?: mainUrl).text
            } catch (e: Exception) {
                eLog(TAG, "GanjingWorld Extractor: Failed to fetch iframe HTML", e)
                null
            }
        } ?: return

        val m3u8Match = RE_M3U8.find(html)?.value?.replace("\\/", "/")

        if (m3u8Match != null) {
            dLog(TAG, "GanjingWorld Extractor: Submitting M3U8 string match -> $m3u8Match")
            callback.invoke(
                newExtractorLink(name, "$name (Auto)", m3u8Match, ExtractorLinkType.M3U8) {
                    this.referer = referer ?: mainUrl
                    this.headers = GANJING_HEADERS
                    this.quality = Qualities.Unknown.value
                }
            )
        } else {
            val videoMatch = RE_MP4.find(html)?.value?.replace("\\/", "/")
            if (videoMatch != null) {
                dLog(TAG, "GanjingWorld Extractor: Submitting MP4 fallback match -> $videoMatch")
                callback.invoke(
                    newExtractorLink(name, name, videoMatch, ExtractorLinkType.VIDEO) {
                        this.referer = referer ?: mainUrl
                        this.quality = Qualities.Unknown.value
                    }
                )
            } else {
                wLog(TAG, "GanjingWorld Extractor: No video match string found in HTML body")
            }
        }
    }
}

class Rumble : ExtractorApi() {
    override var name = "Rumble"
    override var mainUrl = "https://rumble.com"
    override val requiresReferer = false

    companion object {
        private const val TAG = "DonghuaFunExt"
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
        if (url.endsWith(".mp4", ignoreCase = true) || url.endsWith(".m3u8", ignoreCase = true)) {
            dLog(TAG, "Rumble Extractor: Detected bypass parameter, routing as direct file")
            val linkType = if (url.endsWith(".m3u8", ignoreCase = true))
                ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO

            callback(newExtractorLink(name, name, url, linkType) {
                this.referer = referer ?: mainUrl
            })
            return
        }

        dLog(TAG, "Rumble Extractor: Initializing extraction frame request -> $url")
        val html = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            try {
                app.get(url, referer = referer ?: mainUrl).text
            } catch (e: Exception) {
                eLog(TAG, "Rumble Extractor: Error while fetching webpage body", e)
                null
            }
        } ?: return

        val afterMp4 = html.substringAfter("{\"mp4", "")
        val scriptData = if (afterMp4.isEmpty()) {
            html
        } else {
            afterMp4.substringBefore("\"evt\":{")
        }

        val scrapedUrls = LinkedHashSet<String>()

        RE_VIDEO_URL.findAll(scriptData).forEach { match ->
            val cleanUrl = match.value.replace("\\/", "/")

            if (!cleanUrl.contains("rumble.com", ignoreCase = true)) return@forEach
            if (JUNK_KEYWORDS.any { cleanUrl.contains(it, ignoreCase = true) }) return@forEach

            if (scrapedUrls.add(cleanUrl)) {
                if (cleanUrl.contains(".m3u8", ignoreCase = true)) {
                    dLog(TAG, "Rumble Extractor: STAGE 1 Emitting master M3U8 string immediately")
                    callback.invoke(
                        newExtractorLink(name, "$name (Auto)", cleanUrl, ExtractorLinkType.M3U8) {
                            this.referer = url
                            this.quality = Qualities.Unknown.value
                        }
                    )

                    val variants = try {
                        withTimeoutOrNull(SPLIT_TIMEOUT_MS) {
                            M3u8Helper.generateM3u8(name, cleanUrl, url)
                        }
                    } catch (e: Exception) {
                        eLog(TAG, "Rumble Extractor: Secondary variant split timeout", e)
                        null
                    }

                    variants?.forEach { 
                        dLog(TAG, "Rumble Extractor: Emitting STAGE 2 M3U8 breakdown quality track -> ${it.quality}")
                        callback.invoke(it) 
                    }

                } else if (cleanUrl.contains(".mp4", ignoreCase = true)) {
                    val startIndex = maxOf(0, match.range.first - 250)
                    val precedingText = scriptData.substring(startIndex, match.range.first)

                    val qMatch = RE_QUALITY_H.findAll(precedingText).lastOrNull()
                        ?: RE_QUALITY_BRACE.findAll(precedingText).lastOrNull()

                    val qualityInt = qMatch?.groupValues?.get(1)?.toIntOrNull()
                        ?: Qualities.Unknown.value
                    val displayLabel = if (qualityInt != Qualities.Unknown.value)
                        "$name ${qualityInt}p" else name
                    
                    dLog(TAG, "Rumble Extractor: Discovered MP4 alternative string -> $displayLabel")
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
