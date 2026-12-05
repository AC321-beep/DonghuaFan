package com.donghuaaggregator

import java.util.concurrent.atomic.AtomicBoolean
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.DoodLaExtractor
import com.lagradost.cloudstream3.extractors.Filesim
import com.lagradost.cloudstream3.extractors.StreamSB
import com.lagradost.cloudstream3.extractors.StreamWishExtractor
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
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
import kotlin.coroutines.resume

private const val DEFAULT_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"
private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaTypeOrNull()

internal fun originOf(url: String): String? = Regex("""^(https?://[^/?#]+)""", RegexOption.IGNORE_CASE).find(url.trim())?.groupValues?.getOrNull(1)
internal fun hostOf(url: String): String? = Regex("""^https?://([^/?#:]+)""", RegexOption.IGNORE_CASE).find(url.trim())?.groupValues?.getOrNull(1)?.lowercase()

internal fun isErrorPage(html: String): Boolean {
    if (html.isBlank()) return true
    val lower = html.lowercase()
    return lower.contains("cf-browser-verification") || lower.contains("checking your browser") || (html.length < 10_000 && (lower.contains("<title>404") || lower.contains("404 not found") || lower.contains("503 service")))
}

internal fun resolveUrl(uri: String, masterUrl: String, origin: String): String? {
    val trimmed = uri.trim().replace("&amp;", "&")
    if (trimmed.isEmpty() || trimmed.startsWith("javascript:", true) || trimmed.startsWith("data:", true)) return null
    return when {
        trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> trimmed
        trimmed.startsWith("//") -> "https:$trimmed"
        trimmed.startsWith("/")  -> "$origin$trimmed"
        else -> "${masterUrl.substringBefore('?').substringBefore('#').substringBeforeLast('/')}/$trimmed"
    }
}

private fun chromeHeaders(dest: String = "document", mode: String = "navigate", site: String = "same-origin", referer: String? = null, origin: String? = null, accept: String = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"): Map<String, String> = buildMap {
    put("User-Agent", DEFAULT_UA); put("Accept", accept); put("Accept-Language", "en-US,en;q=0.9"); put("Sec-Fetch-Dest", dest); put("Sec-Fetch-Mode", mode); put("Sec-Fetch-Site", site)
    referer?.let { put("Referer", it) }; origin?.let { put("Origin", it) }
}

private fun mediaHeadersMinimal(referer: String): Map<String, String> = mapOf("User-Agent" to DEFAULT_UA, "Accept" to "*/*", "Referer" to referer, "Sec-Fetch-Dest" to "video", "Sec-Fetch-Mode" to "no-cors", "Sec-Fetch-Site" to "cross-site")

private fun hexToBytes(hex: String): ByteArray? {
    if (hex.isEmpty() || hex.length % 2 != 0) return null
    return ByteArray(hex.length / 2) { i -> ((Character.digit(hex[i * 2], 16) shl 4) or Character.digit(hex[i * 2 + 1], 16)).toByte() }
}
private fun b64UrlDecode(input: String): ByteArray? = try { Base64.decode(input.trim().replace('-', '+').replace('_', '/').replace(Regex("\\s+"), "").padEnd((input.length + 3) / 4 * 4, '='), Base64.DEFAULT) } catch (_: Exception) { null }
private fun tryAesGcm(ctAndTag: ByteArray, key: ByteArray, nonce: ByteArray): ByteArray? = try { Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), javax.crypto.spec.GCMParameterSpec(128, nonce)) }.doFinal(ctAndTag) } catch (_: Exception) { null }

class FileMoonTo : Filesim() { override val name = "FileMoon"; override val mainUrl = "https://filemoon.to" }
class FileMoonSx : Filesim() { override val name = "FileMoonSx"; override val mainUrl = "https://filemoon.sx" }
class Hlswish : StreamWishExtractor() { override val name = "HlsWish"; override val mainUrl = "https://hlswish.com" }
class Wishfast : StreamWishExtractor() { override val name = "StreamWish"; override val mainUrl = "https://wishfast.top" }
class Waaw : StreamSB() { override var mainUrl = "https://waaw.to" }
class AllsubDoodStream : DoodLaExtractor() { override var name = "Allsub DoodStream"; override var mainUrl = "https://playmogo.com" }

class Vtbe : ExtractorApi() {
    override val name = "Vtbe"
    override val mainUrl = "https://vtbe.to"
    override val requiresReferer = true

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink>? {
        try {
            val response = app.get(url, referer = mainUrl).document
            val script = response.selectFirst("script:containsData(function(p,a,c,k,e,d))")?.data() ?: return null
            val unpacked = JsUnpacker(script).unpack() ?: return null
            val link = Regex("""sources:\s*\[\s*\{\s*file:\s*['"](.*?)['"]""").find(unpacked)?.groupValues?.get(1) ?: return null
            return listOf(newExtractorLink(name, name, link, ExtractorLinkType.M3U8) { this.referer = referer ?: mainUrl; this.quality = Qualities.Unknown.value })
        } catch (e: Exception) { return null }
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
            callback(newExtractorLink(name, "$name (Auto)", m3u8Match, ExtractorLinkType.M3U8) { this.referer = referer ?: mainUrl; this.headers = mapOf("User-Agent" to DEFAULT_UA, "Origin" to mainUrl) })
        }
    }
}

class DailymotionCustomDong : ExtractorApi() {
    override val name = "Dailymotion"
    override val mainUrl = "https://www.dailymotion.com"
    override val requiresReferer = false

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val videoId = Regex("""[?&]video=([a-zA-Z0-9_-]+)""").find(url)?.groupValues?.get(1) ?: Regex("""/video/([a-zA-Z0-9_-]+)""").find(url)?.groupValues?.get(1) ?: Regex("""dai\.ly/([a-zA-Z0-9_-]+)""").find(url)?.groupValues?.get(1) ?: Regex("""(?:embed/)?(?:video|html|player)/([a-zA-Z0-9_-]+)""").find(url)?.groupValues?.get(1)
        if (videoId.isNullOrBlank()) return
        try {
            val reqHeaders = mapOf("Referer" to "https://geo.dailymotion.com/player/x110cm.html?video=$videoId", "Origin" to "https://geo.dailymotion.com", "User-Agent" to DEFAULT_UA)
            val metadataUrl = "https://www.dailymotion.com/player/metadata/video/$videoId?app=com.dailymotion.neon&locale=en_US&is_native_app=0"
            val response = app.get(metadataUrl, headers = reqHeaders, cookies = mapOf("ff" to "off", "family_filter" to "off")).parsedSafe<DailymotionResponseDong>()
            response?.subtitles?.data?.forEach { (key, subData) ->
                val label = subData.label?.takeIf { it.isNotBlank() } ?: key
                subData.urls?.forEach { subUrl -> if (subUrl.isNotBlank()) subtitleCallback(SubtitleFile(label, subUrl)) }
            }
            val autoUrl = response?.qualities?.auto?.firstOrNull()?.url
            if (!autoUrl.isNullOrBlank()) callback(newExtractorLink(name, "$name Auto", autoUrl, ExtractorLinkType.M3U8) { this.referer = "https://geo.dailymotion.com/"; this.headers = reqHeaders })
        } catch (e: Exception) {}
    }
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class DailymotionResponseDong(val qualities: DailymotionQualitiesDong? = null, val subtitles: DailymotionSubtitlesDong? = null)
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class DailymotionSubtitlesDong(val data: Map<String, DailymotionSubtitleData>? = null)
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class DailymotionSubtitleData(val label: String? = null, val urls: List<String>? = null)
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class DailymotionQualitiesDong(val auto: List<DailymotionStreamDong>? = null)
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class DailymotionStreamDong(val type: String? = null, val url: String? = null)
}

open class Rumble : ExtractorApi() {
    override var name = "Rumble"
    override var mainUrl = "https://rumble.com"
    override val requiresReferer = false

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val cleanPath = url.substringBefore('?').substringBefore('#')
        if (cleanPath.endsWith(".mp4", ignoreCase = true) || cleanPath.endsWith(".m3u8", ignoreCase = true)) {
            val linkType = if (cleanPath.endsWith(".m3u8", ignoreCase = true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            callback(newExtractorLink(name, name, url, linkType) { this.referer = referer ?: url })
            return
        }
        val html = withTimeoutOrNull(12_000L) { try { app.get(url, referer = referer ?: mainUrl).text } catch (e: Exception) { null } } ?: return
        val afterMp4 = html.substringAfter("{\"mp4", "")
        val scriptData = if (afterMp4.isEmpty()) html else afterMp4.substringBefore("\"evt\":{")
        val scrapedUrls = LinkedHashSet<String>()
        var emitted = false
        Regex("""https?:(?:\\/|/)(?:\\/|/)[^"'\s<>‘’“”]+\.(?:mp4|m3u8)[^"'\s<>‘’“”]*""").findAll(scriptData).forEach { match ->
            val cleanUrl = match.value.replace("\\/", "/")
            if (!cleanUrl.contains("rumble.com", true) && !cleanUrl.contains("rmbl.ws", true)) return@forEach
            if (listOf("/assets/", "loop", "preview", "tracker", "thumb", ".faa.mp4", ".tar").any { cleanUrl.contains(it, true) }) return@forEach
            if (scrapedUrls.add(cleanUrl)) { emitted = true; emitOne(cleanUrl, match, scriptData, url, name, callback) }
        }
        if (!emitted) {
            Regex("""https?:(?:\\/|/)(?:\\/|/)[^"'\s<>‘’“”]+\.(?:mp4|m3u8)[^"'\s<>‘’“”]*""").findAll(scriptData).forEach { match ->
                val cleanUrl = match.value.replace("\\/", "/")
                if (listOf("/assets/", "tracker", "thumb", ".faa.mp4", ".tar").any { cleanUrl.contains(it, true) }) return@forEach
                if (scrapedUrls.add(cleanUrl)) emitOne(cleanUrl, match, scriptData, url, "$name Trailer", callback)
            }
        }
    }

    private suspend fun emitOne(cleanUrl: String, match: MatchResult, scriptData: String, referer: String, labelBase: String, callback: (ExtractorLink) -> Unit) {
        if (cleanUrl.contains(".m3u8", true)) {
            callback(newExtractorLink(name, "$labelBase (Auto)", cleanUrl, ExtractorLinkType.M3U8) { this.referer = referer; this.quality = Qualities.Unknown.value })
            val variants = try { withTimeoutOrNull(5000L) { M3u8Helper.generateM3u8(labelBase, cleanUrl, referer) } } catch (e: Exception) { null }
            variants?.forEach(callback)
        } else if (cleanUrl.contains(".mp4", true)) {
            val precedingText = scriptData.substring(Math.max(0, match.range.first - 150), match.range.first)
           val hMatch = Regex("""(?:\\"h\\"|"h")\s*:\s*(\d{3,4})""").findAll(precedingText).lastOrNull()
val braceMatch = Regex("""(?:\\"|")(\d{3,4})(?:\\"|")\s*:\s*\{""").findAll(precedingText).lastOrNull()
val qMatch = hMatch ?: braceMatch
            val displayLabel = if (qMatch != null) "$labelBase ${qMatch.groupValues[1]}p" else labelBase
            callback(newExtractorLink(name, displayLabel, cleanUrl, INFER_TYPE) { this.referer = referer; this.quality = Qualities.Unknown.value })
        }
    }
}

class OkRuCustom : ExtractorApi() {
    override val name = "OkRu"
    override val mainUrl = "https://ok.ru"
    override val requiresReferer = false

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        try {
            val id = Regex("""/video(?:embed)?/(\d+)""").find(url)?.groupValues?.get(1) ?: Regex("""[?&]mid=(\d+)""").find(url)?.groupValues?.get(1) ?: url.substringAfterLast("/").substringBefore("?")
            if (id.isBlank() || !id.all { it.isDigit() }) return
            val json = app.post("https://ok.ru/dk?cmd=videoPlayerMetadata&mid=$id").parsedSafe<OkRuResponse>() ?: return
            val qMap = mapOf("mobile" to Qualities.P144.value, "lowest" to Qualities.P240.value, "low" to Qualities.P360.value, "sd" to Qualities.P480.value, "hd" to Qualities.P720.value, "full" to Qualities.P1080.value, "quad" to Qualities.P1440.value, "ultra" to Qualities.P2160.value)

            json.videos?.forEach { video ->
                val qName = video.name?.lowercase() ?: ""
                val vidUrl = video.url ?: ""
                if (vidUrl.isBlank() || vidUrl.contains("usr_login")) return@forEach
                val qualityValue = qMap[qName] ?: Qualities.Unknown.value
                val displayLabel = if (qualityValue != Qualities.Unknown.value) "MP4 ${qualityValue}p" else "MP4 $qName"
                callback(newExtractorLink(name, "$name $displayLabel", vidUrl.replace("\\u0026", "&").replace("\\/", "/"), INFER_TYPE) { this.referer = "https://ok.ru/"; this.quality = qualityValue })
            }

            val hlsUrl = json.hlsManifestUrl.orEmpty()
            if (hlsUrl.isNotBlank() && !hlsUrl.contains("usr_login")) {
                M3u8Helper.generateM3u8("$name HLS", hlsUrl.replace("\\u0026", "&").replace("\\/", "/"), url).forEach(callback)
            } else {
                val dashUrl = json.dashManifestUrl.orEmpty()
                if (dashUrl.isNotBlank() && !dashUrl.contains("usr_login")) {
                    callback(newExtractorLink(name, "$name DASH", dashUrl.replace("\\u0026", "&").replace("\\/", "/"), ExtractorLinkType.DASH) { this.referer = "https://ok.ru/" })
                }
            }
        } catch (e: Exception) {}
    }
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkRuResponse(val videos: List<OkRuVideo>? = null, val hlsManifestUrl: String? = null, val dashManifestUrl: String? = null)
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkRuVideo(val name: String? = null, val url: String? = null)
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
        val decText = try { app.post("https://enc-dec.app/api/dec-abyss", headers = mapOf("User-Agent" to DEFAULT_UA, "Content-Type" to "application/json"), requestBody = decBody).text } catch (e: Exception) { return }

        val rootText = decText.trimStart()
        val resultJson = if (rootText.startsWith("{")) { try { JSONObject(rootText).optJSONObject("result") ?: JSONObject(JSONObject(rootText).getString("result")) } catch (e: Exception) { null } } else null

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

class P2pstream : ExtractorApi() {
    override val name = "Plex"
    override val mainUrl = "https://p2pstream.vip"
    override val requiresReferer = true

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val origin = url.substringBefore("://") + "://" + url.substringAfter("://").substringBefore("/")
        val id = url.substringAfter("#", "").substringBefore("&").ifBlank { url.substringBefore("?").substringAfterLast('/') }
        if (id.isBlank()) return
        val headers = mapOf("User-Agent" to DEFAULT_UA, "Referer" to "$origin/", "Origin" to origin, "Accept" to "application/json, text/plain, */*")
        
        for (tmpl in listOf("/api/v1/download?id={id}", "/api/v1/video?id={id}", "/api/v1/folder?id={id}", "/api/v1/player?t={id}&w=1920&h=1080&r={ref}", "/api/v1/info?id={id}")) {
            val endpoint = origin + tmpl.replace("{id}", id).replace("{ref}", referer ?: origin)
            val resp = try { app.get(endpoint, headers = headers) } catch (e: Exception) { continue }
            if (resp.code !in 200..299) continue

            val body = resp.text
            if (body.contains(".m3u8") || body.contains(".mp4")) {
                if (body.contains(".m3u8")) M3u8Helper.generateM3u8(name, body.substringAfter("\"").substringBefore("\""), origin, headers = headers).forEach(callback)
                else callback(newExtractorLink(name, name, body.substringAfter("\"").substringBefore("\""), INFER_TYPE) { this.referer = origin; this.headers = headers })
                return
            }
            if (Regex("^[0-9a-fA-F]{64,}$").matches(body.trim('"')) || Regex("^[A-Za-z0-9+/=_-]{100,}$").matches(body.trim('"'))) {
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

class Bysekoze : ExtractorApi() {
    override val name = "Byse"
    override val mainUrl = "https://bysekoze.com"
    override val requiresReferer = true
    
    private data class BysePlayback(@JsonProperty("sources") val sources: List<ByseSource>? = null, @JsonProperty("tracks") val tracks: List<ByseSubtitle>? = null, @JsonProperty("subtitles") val subtitles: List<ByseSubtitle>? = null)
    private data class ByseSource(@JsonProperty("file") val file: String? = null, @JsonProperty("label") val label: String? = null)
    private data class ByseSubtitle(@JsonProperty("file") val file: String? = null, @JsonProperty("label") val label: String? = null)

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val origin = originOf(url) ?: return
        val hash = Regex("""/(?:d|embed|e|v|video|download|a2lyf|cx5h|w6u1)/([a-zA-Z0-9]{8,32})""").find(url.substringBefore("?"))?.groupValues?.get(1) ?: url.substringBefore("?").substringBefore("#").trimEnd('/').substringAfterLast('/')

        val shellUrl = "$origin/e/$hash"
        var shellHtml = ""
        try { val resp = app.get(shellUrl, headers = chromeHeaders(referer = referer ?: "$origin/")); if (resp.code == 200 && !isErrorPage(resp.text)) shellHtml = resp.text } catch (_: Exception) {}
        if (!shellHtml.contains("\"algorithm\"") && !shellHtml.contains("\"payload\"")) {
            UnifiedCFSolver(shellUrl).solve()
            shellHtml = try { app.get(shellUrl, headers = chromeHeaders(referer = referer ?: "$origin/")).text } catch (_: Exception) { "" }
        }

        if (shellHtml.isNotBlank() && !isErrorPage(shellHtml)) {
            val algorithm = Regex(""""algorithm"\s*:\s*"([^"]+)"""").find(shellHtml)?.groupValues?.get(1)
            val iv = Regex(""""iv"\s*:\s*"([^"]+)"""").find(shellHtml)?.groupValues?.get(1)
            val payload = Regex(""""payload"\s*:\s*"([^"]+)"""").find(shellHtml)?.groupValues?.get(1)
            val keyParts = Regex(""""key_parts"\s*:\s*\[(.*?)\]""").find(shellHtml)?.groupValues?.get(1)

            if (algorithm != null && iv != null && payload != null && keyParts != null) {
                val kp = keyParts.split(",").map { it.replace("\"", "").trim() }.filter { it.isNotBlank() }
                val pbJson = """{"playback":{"algorithm":"$algorithm","iv":"$iv","payload":"$payload","key_parts":[${kp.joinToString(",") { "\"$it\"" }}]}}"""
                val pbObj = runCatching { JSONObject(pbJson).optJSONObject("playback") }.getOrNull()
                
                if (pbObj != null) {
                    val ivB64 = b64UrlDecode(pbObj.optString("iv"))
                    val ctB64 = b64UrlDecode(pbObj.optString("payload"))
                    if (ivB64 != null && ctB64 != null) {
                        val keyOut = java.io.ByteArrayOutputStream()
                        for (i in 0 until pbObj.optJSONArray("key_parts")!!.length()) { b64UrlDecode(pbObj.optJSONArray("key_parts")!!.optString(i))?.let { keyOut.write(it) } }
                        val rawKeyBytes = keyOut.toByteArray()
                        val finalAesKey = MessageDigest.getInstance("SHA-256").digest(rawKeyBytes)
                        
                        val decryptedBytes = tryAesGcm(ctB64, finalAesKey, ivB64)
                        if (decryptedBytes != null) {
                            val decryptedStr = String(decryptedBytes, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\t')
                            val playback = tryParseJson<BysePlayback>(decryptedStr)
                            
                            if (playback != null) {
                                playback.sources?.forEach { src ->
                                    val raw = src.file ?: return@forEach
                                    val streamUrl = resolveUrl(raw, shellUrl, origin) ?: raw
                                    if (streamUrl.contains(".m3u8", true)) M3u8Helper.generateM3u8(name, streamUrl, "$origin/", headers = mediaHeadersMinimal("$origin/")).forEach(callback)
                                    else callback(newExtractorLink(name, name, streamUrl, INFER_TYPE) { this.referer = "$origin/"; this.headers = mediaHeadersMinimal("$origin/") })
                                }
                                return
                            }
                        }
                    }
                }
            }
        }
        
        val activity = CommonActivity.activity ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        val fallbackUrl = "$origin/e/$hash"
        val headers = mapOf("Referer" to "$origin/", "User-Agent" to DEFAULT_UA)
        var resultUrl: String? = null
        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen).apply { setCancelable(false); setCanceledOnTouchOutside(false) }
        val done = AtomicBoolean(false)
        val handler = Handler(Looper.getMainLooper())
        var webView: WebView? = null

        val layout = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#1A1A1A")) }
        val headerLayout = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(32, 28, 32, 28) }
        val header = TextView(activity).apply { text = "Decrypting Byse stream… please wait"; setTextColor(Color.WHITE); textSize = 15f; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) }
        headerLayout.addView(header)
        val closeBtn = TextView(activity).apply { text = "✖"; setTextColor(Color.WHITE); textSize = 18f; setPadding(20, 0, 0, 0); setOnClickListener { done.set(true); dialog.dismiss() } }
        headerLayout.addView(closeBtn); layout.addView(headerLayout)
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 8) }
        layout.addView(progressBar)

        suspendCancellableCoroutine<Unit> { cont ->
            val wv = WebView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                settings.apply { javaScriptEnabled = true; domStorageEnabled = true; useWideViewPort = true; loadWithOverviewMode = true; mediaPlaybackRequiresUserGesture = false; userAgentString = DEFAULT_UA }
                webChromeClient = object : WebChromeClient() { override fun onProgressChanged(v: WebView?, p: Int) { progressBar.progress = p; progressBar.visibility = if (p == 100) android.view.View.GONE else android.view.View.VISIBLE } }
                webViewClient = object : WebViewClient() {
                    @SuppressLint("WebViewClientOnReceivedSslError")
                    override fun onReceivedSslError(v: WebView?, h: SslErrorHandler?, e: SslError?) { h?.proceed() }
                    override fun shouldInterceptRequest(v: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val u = request?.url?.toString() ?: return null
                        if (u.contains(".m3u8") || u.contains(".m3u")) {
                            resultUrl = u
                            done.set(true)
                            activity.runOnUiThread { dialog.dismiss() }
                        }
                        return super.shouldInterceptRequest(v, request)
                    }
                }
            }
            webView = wv; layout.addView(wv); dialog.setContentView(layout)
            dialog.setOnDismissListener { runCatching { webView?.let { w -> layout.removeView(w); w.stopLoading(); w.destroy() } }; if (cont.isActive) cont.resume(Unit) }
            dialog.show()
            wv.loadUrl(fallbackUrl, headers)
            handler.postDelayed(object : Runnable { override fun run() { if (done.get()) return; webView?.evaluateJavascript("""(function(){var b=document.querySelectorAll('.play-button, [class*="play"]');if(b.length>0)b.forEach(x=>x.click());})();""") {}; handler.postDelayed(this, 1000L) } }, 3500L)
            handler.postDelayed({ if (!done.get()) { done.set(true); dialog.dismiss() } }, 20_000L)
        }

        if (resultUrl != null) {
            callback(newExtractorLink(name, name, resultUrl!!, ExtractorLinkType.M3U8) { this.referer = fallbackUrl; this.headers = headers })
        }
    }
}
