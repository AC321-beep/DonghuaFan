package com.animekill

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.Jsoup

class AnimeKillGeoDailymotionExtractor : ExtractorApi() {
    override var name = "Dailymotion"
    override var mainUrl = "https://geo.dailymotion.com"
    override val requiresReferer = true

    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

        private fun extractPlayerConfigJson(html: String): String? {
            val marker = "window.__PLAYER_CONFIG__"
            val idx = html.indexOf(marker)
            if (idx == -1) return null
            val braceStart = html.indexOf('{', idx + marker.length)
            if (braceStart == -1) return null

            var depth = 0
            var inString = false
            var escaped = false

            for (i in braceStart until html.length) {
                val ch = html[i]
                if (escaped) { escaped = false; continue }
                if (ch == '\\') { escaped = true; continue }
                if (ch == '"') { inString = !inString; continue }
                if (!inString) {
                    if (ch == '{') depth++
                    else if (ch == '}') {
                        depth--
                        if (depth == 0) return html.substring(braceStart, i + 1)
                    }
                }
            }
            return null
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val effectiveReferer = referer?.takeIf { it.isNotBlank() } ?: "https://animekill.com/"
        val reqHeaders = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9",
            "Referer" to effectiveReferer
        )

        AnimeKillLogger.d("[Extractor:GeoDM] Fetching: $url (referer=$effectiveReferer)")
        val response = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            runCatching { app.get(url, headers = reqHeaders) }.getOrNull()
        } ?: return

        val configJson = extractPlayerConfigJson(response.text)
        if (configJson == null) {
            AnimeKillLogger.w("[Extractor:GeoDM] No __PLAYER_CONFIG__ found on $url")
            return
        }

        val root = runCatching { JSONObject(configJson) }.getOrNull() ?: return
        val critical = root.optJSONObject("criticalMetadata")
        val streamObj = critical?.optJSONObject("stream")
        val streamUrl = streamObj?.optString("url", "")
            ?.replace("\\/", "/")
            ?.trim()
            .orEmpty()

        if (streamUrl.isEmpty() || !streamUrl.startsWith("http")) {
            AnimeKillLogger.w("[Extractor:GeoDM] criticalMetadata.stream.url missing/empty for $url")
            return
        }

        val v1st = root.optJSONObject("dmInternalData")?.optString("v1st", "").orEmpty()
        val setCookies = response.headers.toMultimap()["Set-Cookie"].orEmpty()
            .map { it.substringBefore(";").trim() }
            .filter { it.isNotEmpty() }

        val cookieHeader = buildList {
            if (v1st.isNotEmpty() && setCookies.none { it.startsWith("v1st=") }) {
                add("v1st=$v1st")
            }
            addAll(setCookies)
        }.distinct().joinToString("; ")

        val streamHeaders = buildMap {
            put("User-Agent", USER_AGENT)
            put("Referer", "https://geo.dailymotion.com/")
            put("Origin", "https://geo.dailymotion.com")
            if (cookieHeader.isNotEmpty()) put("Cookie", cookieHeader)
        }

        val isHls = streamUrl.contains(".m3u8", ignoreCase = true)
        AnimeKillLogger.d("[Extractor:GeoDM] Found stream (${if (isHls) "M3U8" else "VIDEO"}): $streamUrl")

        callback(
            newExtractorLink(
                name,
                if (isHls) "$name (Auto)" else name,
                streamUrl,
                if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = "https://geo.dailymotion.com/"
                this.headers = streamHeaders
                this.quality = Qualities.Unknown.value
            }
        )
    }
}

class AnimeKillOkRuExtractor : ExtractorApi() {
    override var name = "Ok.ru"
    override var mainUrl = "https://ok.ru"
    override val requiresReferer = false

    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

        private val OKRU_HEADERS = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "https://ok.ru/",
            "Origin" to "https://ok.ru"
        )

        private fun mapOkRuQuality(name: String): Int = when (name.lowercase()) {
            "mobile" -> Qualities.P144.value
            "lowest" -> Qualities.P240.value
            "low" -> Qualities.P360.value
            "sd" -> Qualities.P480.value
            "hd" -> Qualities.P720.value
            "full" -> Qualities.P1080.value
            "quad" -> Qualities.P1440.value
            "ultra" -> Qualities.P2160.value
            else -> Qualities.Unknown.value
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val embedUrl = if (url.contains("/video/")) {
            url.replace("/video/", "/videoembed/")
        } else {
            url
        }
        AnimeKillLogger.d("[Extractor:OkRu] Fetching: $embedUrl")

        val html = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            runCatching {
                app.get(embedUrl, headers = OKRU_HEADERS).text
            }.getOrNull()
        } ?: return

        val doc = Jsoup.parse(html)
        val dataOptions = doc.selectFirst("div[data-options]")?.attr("data-options").orEmpty()
        if (dataOptions.isBlank()) {
            AnimeKillLogger.w("[Extractor:OkRu] No data-options found on $embedUrl")
            return
        }

        val root = runCatching { JSONObject(dataOptions) }.getOrNull() ?: return
        val flashvars = root.optJSONObject("flashvars")
            ?: runCatching { JSONObject(root.optString("flashvars")) }.getOrNull()
            ?: return

        val metadataStr = flashvars.optString("metadata", "")
        if (metadataStr.isBlank()) return
        val metadata = runCatching { JSONObject(metadataStr) }.getOrNull() ?: return

        val hlsUrl = metadata.optString("hlsManifestUrl", "")
            .ifBlank { metadata.optString("hlsMasterPlaylistUrl", "") }
            .replace("\\/", "/")
        if (hlsUrl.startsWith("http")) {
            AnimeKillLogger.d("[Extractor:OkRu] Found HLS manifest")
            callback(
                newExtractorLink(name, "$name (Auto)", hlsUrl, ExtractorLinkType.M3U8) {
                    this.referer = "https://ok.ru/"
                    this.headers = OKRU_HEADERS
                    this.quality = Qualities.Unknown.value
                }
            )
        }

        val videos = metadata.optJSONArray("videos") ?: return
        for (i in 0 until videos.length()) {
            val v = videos.optJSONObject(i) ?: continue
            val videoUrl = v.optString("url", "").replace("\\/", "/")
            if (!videoUrl.startsWith("http")) continue
            val qName = v.optString("name", "")
            val qInt = mapOkRuQuality(qName)
            val label = if (qInt != Qualities.Unknown.value) "$name ${qInt}p" else name

            callback(
                newExtractorLink(name, label, videoUrl, ExtractorLinkType.VIDEO) {
                    this.referer = "https://ok.ru/"
                    this.headers = OKRU_HEADERS
                    this.quality = qInt
                }
            )
        }
    }
}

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
        private val RE_CONTENT_URL = Regex(""""contentUrl"\s*:\s*"(https?:\\?/\\?/[^"]+)"""")
        private val RE_ODYCDN_STREAM = Regex("""(https?:\\?/\\?/player\.odycdn\.com/[^"'\s<>]+)""")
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

        val candidates = linkedSetOf<String>()
        RE_M3U8.findAll(html).forEach { candidates += it.groupValues[1].replace("\\/", "/") }
        RE_CONTENT_URL.findAll(html).forEach { candidates += it.groupValues[1].replace("\\/", "/") }
        RE_ODYCDN_STREAM.findAll(html).forEach { candidates += it.groupValues[1].replace("\\/", "/") }
        RE_MP4.findAll(html).forEach { candidates += it.groupValues[1].replace("\\/", "/") }

        for (streamUrl in candidates) {
            if (streamUrl.contains(".jpg", ignoreCase = true) || streamUrl.contains(".webp", ignoreCase = true)) continue
            val isHls = streamUrl.contains(".m3u8", ignoreCase = true)
            AnimeKillLogger.d("[Extractor:Odysee] Emitting (${if (isHls) "M3U8" else "VIDEO"}): $streamUrl")
            callback(
                newExtractorLink(
                    name,
                    name,
                    streamUrl,
                    if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = url
                    this.quality = Qualities.Unknown.value
                }
            )
            return
        }
    }
}
