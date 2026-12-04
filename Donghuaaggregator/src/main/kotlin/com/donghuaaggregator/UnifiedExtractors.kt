package com.donghuaaggregator

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.DoodLaExtractor
import com.lagradost.cloudstream3.extractors.Filesim
import com.lagradost.cloudstream3.extractors.StreamSB
import com.lagradost.cloudstream3.extractors.StreamWishExtractor
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val DEFAULT_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"
private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaTypeOrNull()

// ════════════════════════════════════════════════════════════════════════════
//  THIN SUBCLASSES & STANDARD EXTRACTORS
// ════════════════════════════════════════════════════════════════════════════

class FileMoonTo : Filesim() {
    override val name = "FileMoon"
    override val mainUrl = "https://filemoon.to"
}

class FileMoonSx : Filesim() {
    override val name = "FileMoonSx"
    override val mainUrl = "https://filemoon.sx"
}

class Hlswish : StreamWishExtractor() {
    override val name = "HlsWish"
    override val mainUrl = "https://hlswish.com"
}

class Wishfast : StreamWishExtractor() {
    override val name = "StreamWish"
    override val mainUrl = "https://wishfast.top"
}

class Waaw : StreamSB() {
    override var mainUrl = "https://waaw.to"
}

class AllsubDoodStream : DoodLaExtractor() {
    override var name = "Allsub DoodStream"
    override var mainUrl = "https://playmogo.com"
}

class Vtbe : ExtractorApi() {
    override val name = "Vtbe"
    override val mainUrl = "https://vtbe.to"
    override val requiresReferer = true

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink>? {
        try {
            val response = app.get(url, referer = mainUrl).document
            val script = response.selectFirst("script:containsData(function(p,a,c,k,e,d))")?.data() ?: return null
            val unpacked = JsUnpacker(script).unpack() ?: return null
            val link = Regex("""sources:\s*\[\s*\{\s*file:\s*['"](.*?)['"]""")
                .find(unpacked)?.groupValues?.get(1) ?: return null

            return listOf(
                ExtractorLink(name, name, link, referer ?: mainUrl, Qualities.Unknown.value, ExtractorLinkType.M3U8)
            )
        } catch (e: Exception) { return null }
    }
}

// ════════════════════════════════════════════════════════════════════════════
//  ADVANCED EXTRACTORS (Merged & Deduplicated)
// ════════════════════════════════════════════════════════════════════════════

open class Rumble : ExtractorApi() {
    override var name = "Rumble"
    override var mainUrl = "https://rumble.com"
    override val requiresReferer = false

    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L
        private const val SPLIT_TIMEOUT_MS = 5_000L
        private val RE_VIDEO_URL = Regex("""https?:(?:\\/|/)(?:\\/|/)[^"'\s<>‘’“”]+\.(?:mp4|m3u8)[^"'\s<>‘’“”]*""")
        private val RE_QUALITY_H = Regex("""(?:\\"h\\"|"h")\s*:\s*(\d{3,4})""")
        private val RE_QUALITY_BRACE = Regex("""(?:\\"|")(\d{3,4})(?:\\"|")\s*:\s*\{""")
        private val JUNK_KEYWORDS = listOf("/assets/", "loop", "preview", "tracker", "thumb", ".faa.mp4", ".tar")
        private val HARD_JUNK = listOf("/assets/", "tracker", "thumb", ".faa.mp4", ".tar")
    }

    protected open suspend fun onM3u8Resolved(m3u8Url: String, referer: String, subtitleCallback: (SubtitleFile) -> Unit) {}

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val cleanPath = url.substringBefore('?').substringBefore('#')
        if (cleanPath.endsWith(".mp4", ignoreCase = true) || cleanPath.endsWith(".m3u8", ignoreCase = true)) {
            val linkType = if (cleanPath.endsWith(".m3u8", ignoreCase = true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            callback(newExtractorLink(name, name, url, linkType) { this.referer = referer ?: url })
            if (linkType == ExtractorLinkType.M3U8) onM3u8Resolved(url, referer ?: url, subtitleCallback)
            return
        }

        val html = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            try { app.get(url, referer = referer ?: mainUrl).text } catch (e: Exception) { null }
        } ?: return

        val afterMp4 = html.substringAfter("{\"mp4", "")
        val scriptData = if (afterMp4.isEmpty()) html else afterMp4.substringBefore("\"evt\":{")
        val scrapedUrls = LinkedHashSet<String>()
        var emitted = false

        RE_VIDEO_URL.findAll(scriptData).forEach { match ->
            val cleanUrl = match.value.replace("\\/", "/")
            if (!cleanUrl.contains("rumble.com", true) && !cleanUrl.contains("rmbl.ws", true)) return@forEach
            if (JUNK_KEYWORDS.any { cleanUrl.contains(it, true) }) return@forEach
            if (scrapedUrls.add(cleanUrl)) { emitted = true; emitOne(cleanUrl, match, scriptData, url, name, subtitleCallback, callback) }
        }

        if (!emitted) {
            RE_VIDEO_URL.findAll(scriptData).forEach { match ->
                val cleanUrl = match.value.replace("\\/", "/")
                if (HARD_JUNK.any { cleanUrl.contains(it, true) }) return@forEach
                if (scrapedUrls.add(cleanUrl)) emitOne(cleanUrl, match, scriptData, url, "$name Trailer", subtitleCallback, callback)
            }
        }
    }

    private suspend fun emitOne(cleanUrl: String, match: MatchResult, scriptData: String, referer: String, labelBase: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        if (cleanUrl.contains(".m3u8", true)) {
            callback(newExtractorLink(name, "$labelBase (Auto)", cleanUrl, ExtractorLinkType.M3U8) { this.referer = referer; this.quality = Qualities.Unknown.value })
            runCatching { onM3u8Resolved(cleanUrl, referer, subtitleCallback) }
            val variants = try { withTimeoutOrNull(SPLIT_TIMEOUT_MS) { M3u8Helper.generateM3u8(labelBase, cleanUrl, referer) } } catch (e: Exception) { null }
            variants?.forEach(callback)
        } else if (cleanUrl.contains(".mp4", true)) {
            val precedingText = scriptData.substring(Math.max(0, match.range.first - 150), match.range.first)
            val qMatch = RE_QUALITY_H.findAll(precedingText).lastOrNull() ?: RE_QUALITY_BRACE.findAll(precedingText).lastOrNull()
            val displayLabel = if (qMatch != null) "$labelBase ${qMatch.groupValues[1]}p" else labelBase
            callback(newExtractorLink(name, displayLabel, cleanUrl, INFER_TYPE) { this.referer = referer; this.quality = Qualities.Unknown.value })
        }
    }
}

class OkRuCustom : ExtractorApi() {
    override val name = "OkRu"
    override val mainUrl = "https://ok.ru"
    override val requiresReferer = false

    companion object {
        private val RE_VIDEO_ID = Regex("""/video(?:embed)?/(\d+)""")
        private val RE_MID_PARAM = Regex("""[?&]mid=(\d+)""")
        private val QUALITY_MAP = mapOf(
            "mobile" to Qualities.P144.value, "lowest" to Qualities.P240.value,
            "low" to Qualities.P360.value, "sd" to Qualities.P480.value,
            "hd" to Qualities.P720.value, "full" to Qualities.P1080.value,
            "quad" to Qualities.P1440.value, "ultra" to Qualities.P2160.value,
        )
    }

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        try {
            val id = RE_VIDEO_ID.find(url)?.groupValues?.get(1)
                ?: RE_MID_PARAM.find(url)?.groupValues?.get(1)
                ?: url.substringAfterLast("/").substringBefore("?")
            if (id.isBlank() || !id.all { it.isDigit() }) return

            val json = app.post("https://ok.ru/dk?cmd=videoPlayerMetadata&mid=$id").parsedSafe<OkRuResponse>() ?: return

            json.videos?.forEach { video ->
                val qName = video.name?.lowercase() ?: ""
                val vidUrl = video.url ?: ""
                if (vidUrl.isBlank() || vidUrl.contains("usr_login")) return@forEach

                val qualityValue = QUALITY_MAP[qName] ?: Qualities.Unknown.value
                val displayLabel = if (qualityValue != Qualities.Unknown.value) "MP4 ${qualityValue}p" else "MP4 $qName"

                callback(newExtractorLink(name, "$name $displayLabel", vidUrl.replace("\\u0026", "&").replace("\\/", "/"), INFER_TYPE) {
                    this.referer = "https://ok.ru/"
                    this.quality = qualityValue
                })
            }

            val hlsUrl = json.hlsManifestUrl.orEmpty()
            if (hlsUrl.isNotBlank() && !hlsUrl.contains("usr_login")) {
                M3u8Helper.generateM3u8("$name HLS", hlsUrl.replace("\\u0026", "&").replace("\\/", "/"), url).forEach(callback)
            } else {
                val dashUrl = json.dashManifestUrl.orEmpty()
                if (dashUrl.isNotBlank() && !dashUrl.contains("usr_login")) {
                    callback(newExtractorLink(name, "$name DASH", dashUrl.replace("\\u0026", "&").replace("\\/", "/"), ExtractorLinkType.DASH) {
                        this.referer = "https://ok.ru/"
                    })
                }
            }
        } catch (e: Exception) {}
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkRuResponse(val videos: List<OkRuVideo>? = null, val hlsManifestUrl: String? = null, val dashManifestUrl: String? = null)
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkRuVideo(val name: String? = null, val url: String? = null)
}

class P2pstream : ExtractorApi() {
    override val name = "Plex"
    override val mainUrl = "https://p2pstream.vip"
    override val requiresReferer = true

    companion object {
        private val RE_HEX = Regex("^[0-9a-fA-F]{64,}$")
        private val RE_BASE64 = Regex("^[A-Za-z0-9+/=_-]{100,}$")
        private val KNOWN_ENDPOINTS = listOf(
            "/api/v1/download?id={id}", "/api/v1/video?id={id}", "/api/v1/folder?id={id}",
            "/api/v1/player?t={id}&w=1920&h=1080&r={ref}", "/api/v1/info?id={id}"
        )
    }

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val origin = url.substringBefore("://") + "://" + url.substringAfter("://").substringBefore("/")
        val id = url.substringAfter("#", "").substringBefore("&").ifBlank { url.substringBefore("?").substringAfterLast('/') }
        if (id.isBlank()) return

        val headers = mapOf("User-Agent" to DEFAULT_UA, "Referer" to "$origin/", "Origin" to origin, "Accept" to "application/json, text/plain, */*")
        
        for (tmpl in KNOWN_ENDPOINTS) {
            val endpoint = origin + tmpl.replace("{id}", id).replace("{ref}", referer ?: origin)
            val resp = try { app.get(endpoint, headers = headers) } catch (e: Exception) { continue }
            if (resp.code !in 200..299) continue

            val body = resp.text
            if (body.contains(".m3u8") || body.contains(".mp4")) {
                if (body.contains(".m3u8")) M3u8Helper.generateM3u8(name, body.substringAfter("\"").substringBefore("\""), origin, headers = headers).forEach(callback)
                else callback(newExtractorLink(name, name, body.substringAfter("\"").substringBefore("\""), INFER_TYPE) { this.referer = origin; this.headers = headers })
                return
            }
            
            // Handle AES decryption fallback via enc-dec.app if it's hex/base64 encrypted payload
            if (RE_HEX.matches(body.trim('"')) || RE_BASE64.matches(body.trim('"'))) {
                for (decoder in listOf("dec-rapid", "dec-mega")) {
                    try {
                        val decReq = JSONObject().apply { put("text", body.trim('"')) }.toString().toRequestBody(JSON_MEDIA_TYPE)
                        val decResp = app.post("https://enc-dec.app/api/$decoder", headers = mapOf("User-Agent" to DEFAULT_UA, "Content-Type" to "application/json"), requestBody = decReq)
                        if (decResp.code == 200) {
                            val result = JSONObject(decResp.text).optString("result")
                            if (result.contains(".m3u8")) {
                                M3u8Helper.generateM3u8(name, result.substringAfter("\"").substringBefore("\""), origin, headers = headers).forEach(callback)
                                return
                            }
                        }
                    } catch (e: Exception) {}
                }
            }
        }
    }
}

class AbyssPlayer : ExtractorApi() {
    override val name = "Abyss"
    override val mainUrl = "https://abyssplayer.com"
    override val requiresReferer = true

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val origin = url.substringBefore("://") + "://" + url.substringAfter("://").substringBefore("/")
        val pageHeaders = mapOf("User-Agent" to DEFAULT_UA, "Origin" to origin, "Referer" to "$origin/")
        
        val doc = try { app.get(url, headers = pageHeaders).document } catch (e: Exception) { return }
        val scriptData = doc.select("script").joinToString("\n") { it.data() }
        val encrypted = Regex("""(?:(?:const|let|var)\s+|window\.)?datas\s*=\s*["']([^"']+)["']""").find(scriptData)?.groupValues?.getOrNull(1) ?: return

        val decBody = JSONObject().apply { put("text", encrypted) }.toString().toRequestBody(JSON_MEDIA_TYPE)
        val decText = try {
            app.post("https://enc-dec.app/api/dec-abyss", headers = mapOf("User-Agent" to DEFAULT_UA, "Content-Type" to "application/json"), requestBody = decBody).text
        } catch (e: Exception) { return }

        val rootText = decText.trimStart()
        val resultJson = if (rootText.startsWith("{")) {
            try { JSONObject(rootText).optJSONObject("result") ?: JSONObject(JSONObject(rootText).getString("result")) } catch (e: Exception) { null }
        } else null

        if (resultJson != null && resultJson.has("sources")) {
            val sourcesArr = resultJson.optJSONArray("sources") ?: return
            for (i in 0 until sourcesArr.length()) {
                val srcObj = sourcesArr.optJSONObject(i)
                val srcUrl = srcObj?.optString("url") ?: sourcesArr.optString(i)
                if (srcUrl.isBlank() || !srcUrl.startsWith("http")) continue
                
                if (srcUrl.contains(".m3u8", true)) {
                    M3u8Helper.generateM3u8(name, srcUrl, "$origin/", headers = pageHeaders).forEach(callback)
                } else {
                    callback(newExtractorLink(name, name, srcUrl, INFER_TYPE) { this.referer = url; this.headers = pageHeaders })
                }
            }
        }
    }
}

class GanjingWorld : ExtractorApi() {
    override var name = "GanjingWorld"
    override var mainUrl = "https://www.ganjingworld.com"
    override val requiresReferer = false

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val html = try { app.get(url, referer = referer ?: mainUrl).text } catch (e: Exception) { return }
        val m3u8Match = Regex("""(https?:\\?/\\?/[^"'\s<>]+?\.m3u8[^"'\s<>]*)""").find(html)?.value?.replace("\\/", "/")

        if (m3u8Match != null) {
            callback(newExtractorLink(name, "$name (Auto)", m3u8Match, ExtractorLinkType.M3U8) {
                this.referer = referer ?: mainUrl
                this.headers = mapOf("User-Agent" to DEFAULT_UA, "Origin" to "https://www.ganjingworld.com")
            })
        }
    }
}
