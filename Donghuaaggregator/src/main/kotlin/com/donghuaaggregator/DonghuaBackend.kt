package com.donghuaaggregator

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.extractors.DoodLaExtractor
import com.lagradost.cloudstream3.extractors.Filesim
import com.lagradost.cloudstream3.extractors.StreamSB
import com.lagradost.cloudstream3.extractors.StreamWishExtractor
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.BufferedInputStream
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"

// ────────────────────────── Extractors ──────────────────────────

class FileMoonSx : Filesim() { override val name = "FileMoonSx"; override val mainUrl = "https://filemoon.sx" }
class Waaw : StreamSB() { override var mainUrl = "https://waaw.to" }
class Wishfast : StreamWishExtractor() { override val name = "StreamWish"; override val mainUrl = "https://wishfast.top" }
class AllsubDoodStream : DoodLaExtractor() { override var name = "DoodStream"; override var mainUrl = "https://playmogo.com" }

class OkRu : ExtractorApi() {
    override val name = "OkRu"; override val mainUrl = "https://ok.ru"; override val requiresReferer = false
    companion object {
        private val RE_VIDEO_ID = Regex("""/video(?:embed)?/(\d+)""")
        private val RE_MID = Regex("""[?&]mid=(\d+)""")
        private val QUALITY_MAP = mapOf("mobile" to Qualities.P144.value, "lowest" to Qualities.P240.value, "low" to Qualities.P360.value, "sd" to Qualities.P480.value, "hd" to Qualities.P720.value, "full" to Qualities.P1080.value, "quad" to Qualities.P1440.value, "ultra" to Qualities.P2160.value)
    }
    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        try {
            val id = RE_VIDEO_ID.find(url)?.groupValues?.get(1) ?: RE_MID.find(url)?.groupValues?.get(1) ?: url.substringAfterLast("/").substringBefore("?")
            if (id.isBlank() || !id.all { it.isDigit() }) return
            val jsonStr = withTimeoutOrNull(12_000L) { runCatching { app.post("https://ok.ru/dk?cmd=videoPlayerMetadata&mid=$id").text }.getOrNull() } ?: return
            if (!jsonStr.startsWith("{")) return
            val json = JSONObject(jsonStr)
            json.optJSONArray("videos")?.let { videos ->
                for (i in 0 until videos.length()) {
                    val v = videos.optJSONObject(i) ?: continue; val qName = v.optString("name").lowercase(); val vidUrl = v.optString("url")
                    if (vidUrl.isBlank() || vidUrl.contains("usr_login")) continue
                    val q = QUALITY_MAP[qName] ?: Qualities.Unknown.value
                    callback(newExtractorLink("$name MP4", "$name MP4", vidUrl.replace("\\u0026", "&").replace("\\/", "/"), INFER_TYPE) { this.referer = "https://ok.ru/"; this.quality = q })
                }
            }
            val clean = { s: String -> s.replace("\\u0026", "&").replace("\\/", "/") }
            val hls = json.optString("hlsManifestUrl")
            if (hls.isNotBlank() && !hls.contains("usr_login")) M3u8Helper.generateM3u8("$name HLS", clean(hls), url).forEach(callback)
            else { val dash = json.optString("dashManifestUrl"); if (dash.isNotBlank() && !dash.contains("usr_login")) callback(newExtractorLink("$name DASH", "$name DASH", clean(dash), ExtractorLinkType.DASH) { this.referer = "https://ok.ru/" }) }
        } catch (e: Exception) { DhLog.e("OkRu", "Extraction failed for $url", e) }
    }
}

class Dailymotion : ExtractorApi() {
    override val name = "Dailymotion"; override val mainUrl = "https://www.dailymotion.com"; override val requiresReferer = false
    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val id = url.substringAfterLast("/").substringBefore("?").takeIf { it.isNotBlank() } ?: return
        if (id == "geo" || id == "player") return
        try {
            val meta = withTimeoutOrNull(12_000L) { runCatching { app.get("$mainUrl/player/metadata/video/$id", headers = mapOf("Referer" to "$mainUrl/")).text }.getOrNull() }
            val autoUrl = meta?.let { runCatching { JSONObject(it).optJSONObject("qualities")?.optJSONArray("auto")?.optJSONObject(0)?.optString("url")?.takeIf { u -> u.isNotBlank() } }.getOrNull() }
            if (!autoUrl.isNullOrBlank()) {
                val clean = autoUrl.replace("\\/", "/")
                callback(newExtractorLink(name, "$name (Auto)", clean, ExtractorLinkType.M3U8) { this.referer = mainUrl })
                withTimeoutOrNull(5_000L) { runCatching { M3u8Helper.generateM3u8(name, clean, mainUrl) }.getOrNull() }?.forEach(callback)
                return
            }
            val html = withTimeoutOrNull(12_000L) { runCatching { app.get("$mainUrl/embed/video/$id").text }.getOrNull() } ?: return
            val m3u8 = Regex(""""url":"([^"]+\.m3u8[^"]*)"""").find(html)?.groupValues?.get(1)?.replace("\\/", "/") ?: Regex(""""stream_url"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)?.replace("\\/", "/")
            if (!m3u8.isNullOrBlank()) M3u8Helper.generateM3u8(name, m3u8, mainUrl).forEach(callback)
        } catch (e: Exception) { DhLog.e("Dailymotion", "Extraction failed for $url", e) }
    }
}

class Rumble : ExtractorApi() {
    override var name = "Rumble"; override var mainUrl = "https://rumble.com"; override val requiresReferer = false
    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L; private const val SPLIT_TIMEOUT_MS = 5_000L; private const val SUB_FETCH_TIMEOUT_MS = 6_000L
        private val RE_VIDEO_URL = Regex("""(?:https?:)?(?:\\/|/)(?:\\/|/)[^"'\s<>]+\.(?:mp4|m3u8)[^"'\s<>]*""")
        private val RE_QUALITY_H = Regex("""(?:\\"h\"|"h")\s*:\s*(\d{3,4})""")
        private val RE_QUALITY_BRACE = Regex("""(?:\\"|")(\d{3,4})(?:\\"|")\s*:\s*\{""")
        private val RE_JSON_CONFIG = Regex("""Rumble\(\s*['"]play['"]\s*,\s*\{(.*?)\}\s*\)""", RegexOption.DOT_MATCHES_ALL)
        private val RE_VIDEO_ID_FALLBACK = Regex("""['"]video['"]\s*:\s*(?:\{[^}]*?['"]id['"]\s*:\s*['"]([a-zA-Z0-9_-]+)['"]|['"]([a-zA-Z0-9_-]+)['"])""")
        private val RE_EMBED_PATH_ID = Regex("""/embed/([a-zA-Z0-9_-]+)""")
        private val JUNK_KEYWORDS = listOf("/assets/", "loop", "preview", "tracker", "thumb", "timeline", ".faa.mp4", ".tar")
        private val HARD_JUNK = listOf("/assets/", "tracker", "thumb", "timeline", ".faa.mp4", ".tar")
        private fun normalizeStreamUrl(raw: String): String { val u = raw.replace("\\/", "/"); return if (u.startsWith("//")) "https:$u" else u }
        private fun isRumbleHost(url: String): Boolean {
            val host = url.substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':').lowercase()
            if (host.startsWith("a.ads.") || host.startsWith("ads.")) return false
            return host == "rumble.com" || host.endsWith(".rumble.com") || host == "rumble.cloud" || host.endsWith(".rumble.cloud") || host == "1a-1791.com" || host.endsWith(".1a-1791.com") || host == "rmbl.ws" || host.endsWith(".rmbl.ws")
        }
    }
    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val cleanPath = url.substringBefore('?').substringBefore('#')
        if (cleanPath.endsWith(".mp4", true) || cleanPath.endsWith(".m3u8", true)) {
            val type = if (cleanPath.endsWith(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            callback(newExtractorLink(name, name, url, type) { this.referer = referer ?: url })
            if (type == ExtractorLinkType.M3U8) parseSoftSubs(url, referer ?: url, subtitleCallback)
            return
        }
        val html = withTimeoutOrNull(FETCH_TIMEOUT_MS) { try { app.get(url, referer = referer ?: mainUrl).text } catch (e: Exception) { null } } ?: return
        val inlineSlice = when { html.contains("p.f[") -> html.substringAfter("p.f[").substringBefore("\"evt\":{"); html.contains("{\"mp4") -> html.substringAfter("{\"mp4").substringBefore("\"evt\":{"); else -> "" }
        if (inlineSlice.isNotEmpty() && extract(inlineSlice, url, "InlineHTML", subtitleCallback, callback)) return
        val rawConfig = RE_JSON_CONFIG.find(html)?.groupValues?.get(1)
        val decodedHtml = runCatching { URLDecoder.decode(html, "UTF-8") }.getOrDefault(html)
        val videoId = if (rawConfig != null) {
            runCatching { JSONObject("{$rawConfig}").optJSONObject("video")?.optString("id")?.takeIf { it.isNotBlank() } }.getOrNull()
                ?: RE_VIDEO_ID_FALLBACK.find(rawConfig)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }?.takeIf { it.isNotBlank() }
        } else null ?: RE_EMBED_PATH_ID.find(url)?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: RE_EMBED_PATH_ID.find(decodedHtml)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
        if (!videoId.isNullOrBlank()) {
            for (api in listOf("https://rumble.com/embedJS/u4/?ifr=0&dref=&request=video&ver=2&v=$videoId", "https://rumble.com/embedJS/u3/?request=video&v=$videoId")) {
                val resp = withTimeoutOrNull(FETCH_TIMEOUT_MS) { runCatching { app.get(api, referer = url).text }.getOrNull() } ?: continue
                if (extract(resp, url, api.substringAfter("embedJS/").substringBefore('/'), subtitleCallback, callback)) return
            }
        }
        extract(html, url, "FullHTML", subtitleCallback, callback)
    }
    private suspend fun extract(data: String, url: String, stage: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val seen = LinkedHashSet<String>(); var emitted = false
        RE_VIDEO_URL.findAll(data).forEach { m ->
            val u = normalizeStreamUrl(m.value); if (!isRumbleHost(u)) return@forEach; if (JUNK_KEYWORDS.any { u.contains(it, true) }) return@forEach
            if (seen.add(u)) { emitted = true; emit(u, m, data, url, name, subtitleCallback, callback) }
        }
        if (!emitted) {
            RE_VIDEO_URL.findAll(data).forEach { m ->
                val u = normalizeStreamUrl(m.value); if (HARD_JUNK.any { u.contains(it, true) }) return@forEach
                if (seen.add(u)) { emitted = true; emit(u, m, data, url, "$name Trailer", subtitleCallback, callback) }
            }
        }
        return emitted
    }
    private suspend fun emit(u: String, m: MatchResult, data: String, referer: String, label: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        if (u.contains(".m3u8", true)) {
            callback(newExtractorLink(name, "$label (Auto)", u, ExtractorLinkType.M3U8) { this.referer = referer; this.quality = Qualities.Unknown.value })
            parseSoftSubs(u, referer, subtitleCallback)
            withTimeoutOrNull(SPLIT_TIMEOUT_MS) { runCatching { M3u8Helper.generateM3u8(label, u, referer) }.getOrNull() }?.forEach(callback)
        } else if (u.contains(".mp4", true)) {
            val preceding = data.substring(maxOf(0, m.range.first - 150), m.range.first)
            val q = RE_QUALITY_H.findAll(preceding).lastOrNull() ?: RE_QUALITY_BRACE.findAll(preceding).lastOrNull()
            callback(newExtractorLink(name, if (q != null) "$label ${q.groupValues[1]}p" else label, u, INFER_TYPE) { this.referer = referer; this.quality = Qualities.Unknown.value })
        }
    }
    private suspend fun parseSoftSubs(m3u8Url: String, referer: String, subtitleCallback: (SubtitleFile) -> Unit) {
        val master = withTimeoutOrNull(SUB_FETCH_TIMEOUT_MS) { runCatching { app.get(m3u8Url, referer = referer).text }.getOrNull() } ?: return
        val base = m3u8Url.substringBeforeLast('/')
        for (line in master.lines()) {
            if (!line.startsWith("#EXT-X-MEDIA:", true)) continue; if (!line.contains("TYPE=SUBTITLES", true)) continue
            val attrs = parseHlsAttrs(line.substringAfter(':', "")); val uri = attrs["URI"] ?: continue; val label = attrs["NAME"] ?: attrs["LANGUAGE"] ?: "Subtitle"
            subtitleCallback(SubtitleFile(label, if (uri.startsWith("http")) uri else "$base/$uri"))
        }
    }
    private fun parseHlsAttrs(input: String): Map<String, String> {
        val out = mutableMapOf<String, String>(); var i = 0
        while (i < input.length) {
            val eq = input.indexOf('=', i); if (eq < 0) break
            val key = input.substring(i, eq).trim().trimStart(','); val vStart = eq + 1; val value: String
            if (vStart < input.length && input[vStart] == '"') {
                val close = input.indexOf('"', vStart + 1); if (close < 0) break; value = input.substring(vStart + 1, close); i = close + 1; if (i < input.length && input[i] == ',') i++
            } else {
                val comma = input.indexOf(',', vStart); val end = if (comma < 0) input.length else comma; value = input.substring(vStart, end); i = if (comma < 0) input.length else comma + 1
            }
            if (key.isNotBlank()) out[key] = value
        }
        return out
    }
}

class Odysee : ExtractorApi() {
    override var name = "Odysee"; override var mainUrl = "https://odysee.com"; override val requiresReferer = false
    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L; private const val SPLIT_TIMEOUT_MS = 4_000L; private const val LBRY_PROXY_API = "https://api.na-backend.odysee.com/api/v1/proxy?m=get"
        private val RE_CONTENT_URL = Regex(""""contentUrl"\s*:\s*"([^"]+)"""")
        private val RE_STREAM_URL = Regex("""https?:(?:\\/|/)(?:\\/|/)[^"'\s<>]+\.(?:m3u8|mp4)[^"'\s<>]*""", RegexOption.IGNORE_CASE)
        private val RE_ODYCDN = Regex("""https?:(?:\\/|/)(?:\\/|/)player\.odycdn\.com/[^"'\s<>]+""", RegexOption.IGNORE_CASE)
        private fun extractSigParams(url: String): Map<String, String> {
            val q = url.substringAfter('?', "").substringBefore('#'); if (q.isBlank()) return emptyMap()
            return q.split('&').mapNotNull { val k = it.substringBefore('='); val v = it.substringAfter('=', ""); if (k in setOf("r", "signature", "signature_ts") && v.isNotBlank()) k to v else null }.toMap()
        }
        private fun withSigParams(url: String, sigs: Map<String, String>): String {
            if (sigs.isEmpty()) return url; val have = url.substringAfter('?', "").split('&').map { it.substringBefore('=') }.toSet(); val missing = sigs.filterKeys { it !in have }; if (missing.isEmpty()) return url
            return url + (if (url.contains('?')) "&" else "?") + missing.entries.joinToString("&") { "${it.key}=${it.value}" }
        }
        private fun buildLbryUri(url: String): String? {
            val clean = url.substringBefore('?').substringBefore('#')
            val rawPath = when { "/$/embed/" in clean -> clean.substringAfter("/$/embed/"); "odysee.com/" in clean -> clean.substringAfter("odysee.com/"); else -> return null }
            val decoded = runCatching { URLDecoder.decode(rawPath, "UTF-8") }.getOrDefault(rawPath).trim('/')
            if (decoded.isBlank()) return null; val p = decoded.replace(':', '#'); return if (p.startsWith("lbry://")) p else "lbry://$p"
        }
        private suspend fun <T> retryBackoff(n: Int = 3, initialMs: Long = 1500, factor: Double = 2.0, block: suspend (Int) -> T): T {
            var d = initialMs; var last: Exception? = null
            repeat(n) { i -> try { return block(i) } catch (e: Exception) { last = e; if (i < n - 1) { delay(d); d = (d * factor).toLong() } } }
            throw last!!
        }
    }
    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val pageReferer = referer ?: "$mainUrl/"; val sigs = extractSigParams(url); var streamUrl: String? = null
        buildLbryUri(url)?.let { uri ->
            val resp = withTimeoutOrNull(FETCH_TIMEOUT_MS) { runCatching { app.post(LBRY_PROXY_API, headers = mapOf("Content-Type" to "application/json", "User-Agent" to BROWSER_UA), json = mapOf("jsonrpc" to "2.0", "method" to "get", "params" to mapOf("uri" to uri))).text }.getOrNull() }
            if (!resp.isNullOrBlank() && resp.startsWith("{")) streamUrl = runCatching { JSONObject(resp).optJSONObject("result")?.optString("streaming_url")?.takeIf { it.isNotBlank() } }.getOrNull()
        }
        if (streamUrl.isNullOrBlank()) {
            val html = withTimeoutOrNull(FETCH_TIMEOUT_MS) { runCatching { retryBackoff(3, 2000) { app.get(url, referer = pageReferer, headers = mapOf("User-Agent" to BROWSER_UA)).text } }.getOrNull() }
            if (!html.isNullOrBlank()) streamUrl = RE_CONTENT_URL.find(html)?.groupValues?.get(1)?.replace("\\/", "/") ?: RE_STREAM_URL.find(html)?.value?.replace("\\/", "/") ?: RE_ODYCDN.find(html)?.groupValues?.get(0)?.replace("\\/", "/")
        }
        val raw = streamUrl?.takeIf { it.isNotBlank() } ?: return; val resolved = withSigParams(raw, sigs)
        val hdrs = mapOf("User-Agent" to BROWSER_UA, "Origin" to "https://odysee.com", "Referer" to url, "Accept" to "*/*")
        val isHls = resolved.contains(".m3u8", true) || resolved.contains("/hls/", true)
        if (isHls) {
            callback(newExtractorLink(name, "$name (Auto)", resolved, ExtractorLinkType.M3U8) { this.referer = url; this.quality = Qualities.Unknown.value; this.headers = hdrs })
            withTimeoutOrNull(SPLIT_TIMEOUT_MS) { runCatching { M3u8Helper.generateM3u8(name, resolved, url, headers = hdrs) }.getOrNull() }?.forEach(callback)
        } else {
            callback(newExtractorLink(name, name, resolved, INFER_TYPE) { this.referer = url; this.quality = Qualities.Unknown.value; this.headers = hdrs })
        }
    }
}

class MegaNz : ExtractorApi() {
    override var name = "Mega"; override var mainUrl = "https://mega.nz"; override val requiresReferer = false
    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L; private const val PROXY_IDLE_TIMEOUT_MS = 20 * 60 * 1000; private const val PROXY_REUSE_MS = 15 * 60 * 1000L; private const val BUFFER_SIZE = 65_536
        private val proxyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val proxyCache = ConcurrentHashMap<String, Pair<Long, String>>()
        private val RE_EMBED_OR_FILE = Regex("""mega\.(?:co\.)?nz/(?:embed|file)/([a-zA-Z0-9_-]+)#([a-zA-Z0-9_-]+)""")
        private val RE_LEGACY_HASH = Regex("""mega\.(?:co\.)?nz/#!([a-zA-Z0-9_-]+)!([a-zA-Z0-9_-]+)""")
        private fun decodeMegaKey(encodedKey: String): Pair<ByteArray, ByteArray>? = runCatching {
            val padded = when (encodedKey.length % 4) { 2 -> "$encodedKey=="; 3 -> "$encodedKey="; else -> encodedKey }
            val raw = Base64.decode(padded, Base64.URL_SAFE or Base64.NO_WRAP); if (raw.size < 32) return null
            val aesKey = ByteArray(16); for (i in 0 until 16) aesKey[i] = (raw[i].toInt() xor raw[i + 16].toInt()).toByte()
            val nonce = ByteArray(8); System.arraycopy(raw, 16, nonce, 0, 8); Pair(aesKey, nonce)
        }.getOrNull()
        private fun startLocalDecryptProxy(upstreamUrl: String, fileSize: Long, aesKey: ByteArray, nonce: ByteArray, fileId: String): String {
            val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).apply { soTimeout = PROXY_IDLE_TIMEOUT_MS }; val port = server.localPort
            proxyScope.launch {
                try {
                    while (!server.isClosed) {
                        val client = try { server.accept() } catch (e: SocketTimeoutException) { break } catch (e: Exception) { break }
                        proxyScope.launch { handleClient(client, upstreamUrl, fileSize, aesKey, nonce) }
                    }
                } finally { runCatching { server.close() } }
            }
            return "http://127.0.0.1:$port/mega_$fileId.mp4"
        }
        private fun handleClient(client: Socket, upstreamUrl: String, fileSize: Long, aesKey: ByteArray, nonce: ByteArray) {
            client.use { socket ->
                var upstream: HttpURLConnection? = null
                try {
                    socket.soTimeout = 30_000; val input = BufferedInputStream(socket.getInputStream(), 8192); val out = socket.getOutputStream(); val lines = mutableListOf<String>(); val buf = StringBuilder()
                    while (true) { val b = input.read(); if (b == -1) break; if (b == '\n'.code) { val line = buf.toString().trimEnd('\r'); buf.clear(); if (line.isEmpty()) break; lines.add(line) } else buf.append(b.toChar()) }
                    if (lines.isEmpty()) return; val method = lines[0].substringBefore(' ').uppercase(); val rangeHeader = lines.firstOrNull { it.startsWith("Range:", true) }?.substringAfter(':')?.trim()
                    var start = 0L; var end = fileSize - 1L; var hasRange = false
                    if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=", true)) {
                        val spec = rangeHeader.substringAfter('=').substringBefore(',').trim(); start = spec.substringBefore('-').toLongOrNull() ?: 0L; val endStr = spec.substringAfter('-', "")
                        if (endStr.isNotBlank()) end = minOf(endStr.toLongOrNull() ?: (fileSize - 1), fileSize - 1); hasRange = true
                    }
                    if (start < 0L || start > end || start >= fileSize) { out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$fileSize\r\nConnection: close\r\n\r\n".toByteArray()); out.flush(); return }
                    val contentLength = end - start + 1L; val blockIndex = start / 16L; val alignedStart = blockIndex * 16L; val skipBytes = (start - alignedStart).toInt()
                    val iv = ByteArray(16); System.arraycopy(nonce, 0, iv, 0, 8); var ctr = blockIndex
                    for (i in 15 downTo 8) { iv[i] = (ctr and 0xFFL).toByte(); ctr = ctr ushr 8 }
                    val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(iv)) }
                    upstream = (URL(upstreamUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 12_000; readTimeout = 30_000; setRequestProperty("Range", "bytes=$alignedStart-$end"); setRequestProperty("User-Agent", BROWSER_UA); setRequestProperty("Referer", "https://mega.nz/"); setRequestProperty("Accept", "*/*"); setRequestProperty("Accept-Encoding", "identity")
                    }
                    if (upstream.responseCode !in 200..299) { out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); out.flush(); return }
                    val headers = buildString {
                        if (hasRange) append("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/$fileSize\r\n") else append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: $contentLength\r\nConnection: close\r\n\r\n")
                    }
                    out.write(headers.toByteArray()); out.flush(); if (method == "HEAD") return
                    CipherInputStream(BufferedInputStream(upstream.inputStream, BUFFER_SIZE), cipher).use { cin ->
                        var toSkip = skipBytes
                        while (toSkip > 0) { val skipped = cin.skip(toSkip.toLong()).toInt(); if (skipped <= 0) { if (cin.read() == -1) return; toSkip-- } else toSkip -= skipped }
                        val buffer = ByteArray(BUFFER_SIZE); var remaining = contentLength
                        while (remaining > 0L) { val toRead = minOf(buffer.size.toLong(), remaining).toInt(); val read = cin.read(buffer, 0, toRead); if (read == -1) break; out.write(buffer, 0, read); remaining -= read }
                        out.flush()
                    }
                } catch (e: Exception) { /* client disconnected / seeked */ } finally { runCatching { upstream?.disconnect() } }
            }
        }
    }
    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val match = RE_EMBED_OR_FILE.find(url) ?: RE_LEGACY_HASH.find(url) ?: return; val fileId = match.groupValues[1]
        proxyCache[fileId]?.let { (ts, proxyUrl) -> if (System.currentTimeMillis() - ts < PROXY_REUSE_MS) { callback(newExtractorLink(name, name, proxyUrl, ExtractorLinkType.VIDEO) { this.referer = mainUrl; this.quality = Qualities.Unknown.value }); return }; proxyCache.remove(fileId) }
        val (aesKey, nonce) = decodeMegaKey(match.groupValues[2]) ?: return
        val apiResponse = withTimeoutOrNull(FETCH_TIMEOUT_MS) { runCatching { app.post("https://g.api.mega.co.nz/cs?id=0", headers = mapOf("Content-Type" to "application/json"), json = listOf(mapOf("a" to "g", "g" to 1, "p" to fileId, "ssl" to 1))).text }.getOrNull() } ?: return
        if (!apiResponse.startsWith("[")) return; val obj = runCatching { JSONArray(apiResponse).optJSONObject(0) }.getOrNull() ?: return
        val fileSize = obj.optLong("s", -1L); val downloadUrl = obj.optString("g"); if (fileSize <= 0L || downloadUrl.isBlank()) return
        val proxyUrl = startLocalDecryptProxy(downloadUrl, fileSize, aesKey, nonce, fileId); proxyCache[fileId] = System.currentTimeMillis() to proxyUrl
        callback(newExtractorLink(name, name, proxyUrl, ExtractorLinkType.VIDEO) { this.referer = mainUrl; this.quality = Qualities.Unknown.value })
    }
}

class Dtube : ExtractorApi() {
    override val name = "DTube"; override val mainUrl = "https://play.d.tube"; override val requiresReferer = false
    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        try {
            var videoId = Regex("""([a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12})""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)
            val shortId = Regex("""[?&]v=([a-zA-Z0-9_-]+)""").find(url)?.groupValues?.get(1) ?: if (videoId == null) url.substringAfterLast("/").takeIf { it.isNotBlank() } else null
            var lookupId = shortId ?: videoId
            if (lookupId != null) {
                val api = runCatching { app.get("https://api.d.tube/videos/$lookupId").text }.getOrNull()
                if (!api.isNullOrBlank() && api.startsWith("{")) {
                    val json = JSONObject(api); videoId = json.optString("_id").takeIf { it.isNotBlank() } ?: json.optString("id").takeIf { it.isNotBlank() } ?: json.optString("uuid").takeIf { it.isNotBlank() } ?: videoId
                    val direct = json.optString("hlsUrl").takeIf { it.isNotBlank() } ?: json.optString("manifestUrl").takeIf { it.isNotBlank() } ?: json.optString("gatewayUrl").takeIf { it.isNotBlank() }
                    if (!direct.isNullOrBlank()) { M3u8Helper.generateM3u8(name, direct, url).forEach(callback); return }
                }
            }
            if (videoId != null) {
                for (node in listOf("nas1", "nas2", "nas3", "nas4", "video", "ipfs")) {
                    val m3u8 = "https://$node.d.tube/videos/$videoId/master.m3u8"
                    if (runCatching { app.get(m3u8).isSuccessful }.getOrDefault(false)) { M3u8Helper.generateM3u8(name, m3u8, url).forEach(callback); return }
                }
            }
        } catch (e: Exception) { DhLog.e("DTube", "Extraction failed for $url", e) }
    }
}

class Vtbe : ExtractorApi() {
    override val name = "Vtbe"; override val mainUrl = "https://vtbe.to"; override val requiresReferer = true
    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        try {
            val doc = withTimeoutOrNull(12_000L) { runCatching { app.get(url, referer = mainUrl).document }.getOrNull() } ?: return
            val script = doc.selectFirst("script:containsData(function(p,a,c,k,e,d))")?.data() ?: return
            val unpacked = JsUnpacker(script).unpack() ?: return
            val link = Regex("""sources:\s*\[\s*\{\s*file:\s*['"](.*?)['"]""").find(unpacked)?.groupValues?.get(1) ?: return
            callback(newExtractorLink(name, name, link, ExtractorLinkType.M3U8) { this.referer = referer ?: mainUrl; this.quality = Qualities.Unknown.value })
        } catch (e: Exception) { DhLog.e("Vtbe", "Extraction failed for $url", e) }
    }
}

class GenericStreamScan : ExtractorApi() {
    override val name = "EmbedScan"; override val mainUrl = "https://embed.invalid"; override val requiresReferer = true
    companion object {
        private val RE_QUOTED_STREAM = Regex("""["'](https?[^"'\s<>\\]+\.(?:m3u8|mp4)[^"'\s<>\\]*)["']""")
        private val RE_PLAYER_KEY = Regex("""(?:file|src|source|stream|url)\s*[:=]\s*["']([^"']{12,})["']""")
        private val JUNK = listOf(".jpg", ".jpeg", ".png", ".webp", "poster", "thumb", "sprite", ".vtt", "logo")
    }
    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val html = withTimeoutOrNull(12_000L) { runCatching { app.get(url, referer = referer ?: url).text }.getOrNull() } ?: return
        val candidates = LinkedHashSet<String>()
        RE_QUOTED_STREAM.findAll(html).forEach { candidates.add(it.groupValues[1].replace("\\/", "/")) }
        RE_PLAYER_KEY.findAll(html).forEach { m -> val v = m.groupValues[1].replace("\\/", "/"); if (v.startsWith("http") && (v.contains(".m3u8") || v.contains(".mp4"))) candidates.add(v) }
        var emitted = false
        for (c in candidates) {
            if (JUNK.any { c.contains(it, true) }) continue; emitted = true
            if (c.contains(".m3u8", true)) {
                callback(newExtractorLink(name, "$name HLS", c, ExtractorLinkType.M3U8) { this.referer = referer ?: url; this.quality = Qualities.Unknown.value })
                withTimeoutOrNull(5_000L) { runCatching { M3u8Helper.generateM3u8(name, c, referer ?: url) }.getOrNull() }?.forEach(callback)
            } else {
                callback(newExtractorLink(name, name, c, INFER_TYPE) { this.referer = referer ?: url; this.quality = Qualities.Unknown.value })
            }
        }
        if (!emitted) DhLog.e("EmbedScan", ">>> no streams found on $url")
    }
}

// BUG FIX: Added headers to stop ExoPlayer Error 2004 / HTTP 403 on Dailymotion streams
class DailymotionCustom : ExtractorApi() {
    override val name = "Dailymotion"; override val mainUrl = "https://www.dailymotion.com"; override val requiresReferer = false
    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val id = url.substringAfterLast("/").substringBefore("?").takeIf { it.isNotBlank() } ?: return
        runCatching {
            val headers = mapOf("Referer" to "$mainUrl/", "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
            val body = app.get("$mainUrl/player/metadata/video/$id", headers = headers).text
            val m3u8 = Regex(""""type"\s*:\s*"application\\?/x-mpegURL"[^}]+"url"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1)?.replace("\\/", "/") 
                ?: Regex(""""url"\s*:\s*"([^"]+\.m3u8[^"]*)"""").find(body)?.groupValues?.get(1)?.replace("\\/", "/")
            if (!m3u8.isNullOrBlank()) {
                DhLog.e("Dailymotion", ">>> Found m3u8: $m3u8")
                M3u8Helper.generateM3u8(name, m3u8, "$mainUrl/", headers = headers).forEach(callback)
            } else {
                DhLog.e("Dailymotion", ">>> Failed to find m3u8 in metadata for id: $id")
            }
        }
    }
}

val ALL_EXTRACTORS: List<ExtractorApi> = listOf(Rumble(), Odysee(), MegaNz(), OkRu(), Dailymotion(), Dtube(), Vtbe(), FileMoonSx(), Waaw(), Wishfast(), AllsubDoodStream(), GenericStreamScan(), DailymotionCustom())

// ────────────────────────── Scrapers & Helpers ──────────────────────────

data class SiteSpec(
    val id: String, val displayName: String, val base: String, val priority: Int, val cf: Boolean,
    val prefixFix: Boolean = false, val searchUrl: (String, Int) -> String,
)

object ScraperSpecs {
    val DONGHUAFUN = SiteSpec("donghuafun", "DonghuaFun", "https://donghuafun.com", 50, false, searchUrl = { _, _ -> "" })
    fun all(): List<SiteSpec> = listOf(
        SiteSpec("donghuastream", "DonghuaStream", "https://donghuastream.org", 10, false, searchUrl = { q, p -> "https://donghuastream.org/pagg/$p/?s=$q" }),
        SiteSpec("animexin", "AnimeXin", "https://animexin.dev", 20, true, searchUrl = { q, p -> if (p <= 1) "https://animexin.dev/?s=$q" else "https://animexin.dev/page/$p/?s=$q" }),
        SiteSpec("animekhor", "AnimeKhor", "https://animekhor.org", 30, true, searchUrl = { q, p -> "https://animekhor.org/?s=$q&page=$p" }),
        SiteSpec("luciferdonghua", "Lucifer Donghua", "https://luciferdonghua.in", 40, false, prefixFix = true, searchUrl = { q, p -> if (p <= 1) "https://luciferdonghua.in/?s=$q" else "https://luciferdonghua.in/page/$p/?s=$q" }),
        SiteSpec("anime4i", "Anime4i", "https://anime4i.com", 60, false, searchUrl = { q, p -> if (p <= 1) "https://anime4i.com/?s=$q" else "https://anime4i.com/page/$p/?s=$q" }),
    )
}

internal fun Element.img(): String? =
    attr("data-lazy-src").takeIf { it.isNotBlank() && !it.startsWith("data:") }
        ?: attr("data-src").takeIf { it.isNotBlank() && !it.startsWith("data:") }
        ?: attr("src").takeIf { it.isNotBlank() && !it.startsWith("data:") }
        ?: selectFirst("img")?.let { i -> i.attr("data-lazy-src").takeIf { it.isNotBlank() && !it.startsWith("data:") } ?: i.attr("data-src").takeIf { it.isNotBlank() && !it.startsWith("data:") } ?: i.attr("src").takeIf { it.isNotBlank() && !it.startsWith("data:") } }

internal fun decodeB64(raw: String): String {
    val t = raw.trim()
    if (t.startsWith("http", true) || t.startsWith("//") || t.startsWith("<")) return t
    return runCatching {
        val n = t.replace(Regex("\\s+"), "").replace('-', '+').replace('_', '/')
        val padded = when (n.length % 4) { 2 -> "$n=="; 3 -> "$n="; else -> n }
        String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8).trim()
    }.getOrDefault(t)
}

internal fun Element.iframeSrc(): String? = listOf(attr("data-lazy-src"), attr("data-src"), attr("src")).firstOrNull {
    it.isNotBlank() && !it.equals("about:blank", true) && !it.startsWith("data:", true) && !it.startsWith("javascript:", true)
}?.trim()

// ────────────────────────── Router (URL normalization + extractor dispatch) ──────────────────────────

object Router {
    private val RE_DM_TOKEN = Regex("""[?&]video=([a-zA-Z0-9_-]+)""")
    private val RE_OK_ID = Regex("""/video(?:embed)?/(\d+)""")

    fun normalize(raw: String, base: String): String {
        var u = raw.trim().replace("\\/", "/")
        when {
            u.startsWith("//") -> u = "https:$u"
            u.startsWith("/") -> u = base.trimEnd('/') + u
            !u.startsWith("http") -> u = "https://$u"
        }
        if (u.contains("dailymotion", true) && !u.contains("ok.ru", true)) {
            RE_DM_TOKEN.find(u)?.groupValues?.get(1)?.let { return "https://www.dailymotion.com/video/$it" }
            Regex("""/video/([a-zA-Z0-9_-]+)""").find(u)?.groupValues?.get(1)?.let { return "https://www.dailymotion.com/video/$it" }
        }
        if (u.contains("ok.ru", true) || u.contains("odnoklassniki", true)) {
            RE_OK_ID.find(u)?.groupValues?.get(1)?.let { return "https://ok.ru/videoembed/$it" }
        }
        if (u.contains("playhydrax.com", true)) u = u.replace("playhydrax.com", "abyssplayer.com")
        if (Regex("""yurn\.online|vidhide[a-z0-9]*\.[a-z]+""", RegexOption.IGNORE_CASE).containsMatchIn(u)) {
            u = u.replace(Regex("""(yurn\.online|vidhide[a-zA-Z0-9]*\.[a-z]+)"""), "vidhidepro.com")
        }
        return u
    }

    suspend fun invoke(raw: String, referer: String, base: String, sub: (SubtitleFile) -> Unit, cb: (ExtractorLink) -> Unit) {
        val u = normalize(raw, base)
        DhLog.e("Router", ">>> Router INVOKED | Normalized URL: '$u' | Base: '$base'")
        
        try {
            // BUG FIX: Restored manual mapping for your custom extractors. 
            // Cloudstream ignores them if they don't have matching mainUrls.
            val handled = when {
                "rumble" in u || "rmbl" in u -> { Rumble().getUrl(u, referer, sub, cb); true }
                "odysee" in u -> { Odysee().getUrl(u, referer, sub, cb); true }
                "mega" in u -> { MegaNz().getUrl(u, referer, sub, cb); true }
                "ok.ru" in u || "odnoklassniki" in u -> { OkRu().getUrl(u, referer, sub, cb); true }
                "d.tube" in u -> { Dtube().getUrl(u, referer, sub, cb); true }
                "dailymotion" in u || "dai.ly" in u -> { DailymotionCustom().getUrl(u, referer, sub, cb); true }
                u.substringBefore('?').endsWith(".mp4", true) -> {
                    DhLog.e("Router", ">>> Direct MP4 found: $u")
                    cb(newExtractorLink("Direct", "Direct MP4", u, ExtractorLinkType.VIDEO) {
                        this.referer = referer; this.quality = Qualities.Unknown.value
                    })
                    true
                }
                else -> false
            }
            
            if (!handled) {
                DhLog.e("Router", ">>> No custom extractor matched. Passing to native loadExtractor() for: $u")
                
                // Track if Cloudstream's native extractors actually find anything
                var linkFound = false
                val trackingCb = { link: ExtractorLink ->
                    linkFound = true
                    DhLog.e("Router", ">>> Link extracted successfully: ${link.url}")
                    cb(link)
                }
                
                loadExtractor(u, referer, sub, trackingCb)
                
                // If Cloudstream fails, unleash the GenericStreamScan fallback
                if (!linkFound) {
                    DhLog.e("Router", ">>> Native loadExtractor failed. Firing GenericStreamScan fallback on: $u")
                    GenericStreamScan().getUrl(u, referer, sub, trackingCb)
                }
            } else {
                DhLog.e("Router", ">>> Handled natively by custom extractor block for: $u")
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { DhLog.e("Router", ">>> Router CRASHED processing: $u", e) }
    }
}

// ────────────────────────── Generic WordPress Scraper ──────────────────────────

class GenericWpScraper(private val spec: SiteSpec) : DhScraper {
    override val id = spec.id
    override val displayName = spec.displayName
    override val priority = spec.priority
    private val cards = "div.listupd article.bs, div.listupd article, div.bsx, article.bs, .postbody article"
    private val epRows = ".eplister li, .episodelist li, ul.eplister li, .bxcl ul li, #episode_list li, .episode-numbers a"
    private val servers = "select.mirror option, .mobius option, option[data-index], .server-list li a[data-embed], .server-list li a[data-em], .server option, .player option"

    override suspend fun findShow(titles: List<String>, year: Int?): List<DhHit> {
        val out = LinkedHashMap<String, DhHit>()
        for (t in titles.take(3)) {
            val q = URLEncoder.encode(t, "UTF-8")
            val doc = DhHttp.doc(spec.searchUrl(q, 1), spec.base, spec.cf) ?: continue
            doc.select(cards).forEach { el ->
                val a = el.selectFirst("a[href]") ?: return@forEach
                val href = fixUrlNull(a.attr("href"), spec.base) ?: return@forEach
                val title = el.selectFirst(".eggtitle")?.text()?.trim() ?: el.selectFirst(".tt h2, .tt")?.text()?.trim() ?: a.attr("title").trim().takeIf { it.isNotBlank() } ?: return@forEach
                out.putIfAbsent(href, DhHit(href, title))
            }
            if (out.isNotEmpty()) break
        }
        return out.values.toList()
    }

    override suspend fun fetchEpisodes(showUrl: String): List<Episode> {
        var doc = DhHttp.doc(showUrl, spec.base, spec.cf) ?: return emptyList()
        val seriesLink = doc.selectFirst(".ts-breadcrumb a[href*='/anime/'], .allc a[href*='/anime/']")?.attr("href")
        if (!seriesLink.isNullOrBlank() && fixUrl(seriesLink, spec.base) != showUrl && doc.select(epRows).isEmpty()) {
            DhHttp.doc(fixUrl(seriesLink, spec.base), spec.base, spec.cf)?.let { doc = it }
        }
        val seriesTitle = doc.selectFirst("h1.entry-title")?.text()?.trim()
        val poster = fixUrlNull(doc.selectFirst(".thumb img, .thumbook img")?.img() ?: doc.selectFirst("meta[property=og:image]")?.attr("content"), spec.base)

        val rows = doc.select(epRows)
        if (rows.isEmpty()) {
            return listOf(newEpisode(showUrl) { name = seriesTitle ?: "Movie"; episode = 1; posterUrl = poster })
        }

        val eps = rows.mapNotNull { row ->
            val a = row.selectFirst("a[href]") ?: row.takeIf { it.tagName() == "a" && it.hasAttr("href") } ?: return@mapNotNull null
            val href = fixUrlNull(a.attr("href"), spec.base) ?: return@mapNotNull null
            val numHint = row.selectFirst(".epl-num, .epnum")?.text()?.trim()
            val text = listOfNotNull(row.selectFirst(".epl-title, .playinfo h3")?.text(), row.selectFirst(".playinfo span")?.text(), a.attr("title").takeIf { it.isNotBlank() }, row.text()).joinToString(" ")
            val p = EpisodeParser.parse(text, numHint, seriesTitle, spec.prefixFix)
            val date = row.selectFirst(".epl-date, .date, .time")?.text()?.trim()
            
            newEpisode(href) {
                name = p.name ?: p.number?.let { "Episode $it" } ?: "Episode"
                episode = p.number
                season = p.season
                posterUrl = fixUrlNull(row.selectFirst("img")?.img(), spec.base) ?: poster
                description = date
            }
        }.distinctBy { it.data }

        val desc = (eps.firstOrNull()?.episode ?: 0) > (eps.lastOrNull()?.episode ?: 0)
        return if (desc) eps.reversed() else eps
    }

    override suspend fun fetchLinks(data: String, sub: (SubtitleFile) -> Unit, cb: (ExtractorLink) -> Unit): Boolean {
        DhLog.e("Scraper", ">>> fetchLinks STARTED for data: $data")
        val doc = DhHttp.doc(data, spec.base, spec.cf) 
        if (doc == null) {
            DhLog.e("Scraper", ">>> fetchLinks FAILED | DhHttp.doc returned null for: $data")
            return false
        }
        
        val found = AtomicBoolean(false)
        val seenUrls = ConcurrentHashMap.newKeySet<String>()
        val seenStreams = ConcurrentHashMap.newKeySet<String>()
        val sem = Semaphore(4)
        val tracked: (ExtractorLink) -> Unit = { 
            if (seenStreams.add(it.url)) { 
                found.set(true)
                DhLog.e("Scraper", ">>> fetchLinks SUCCESS | Emitted link: ${it.name} | URL: ${it.url}")
                cb(it) 
            } 
        }
        val candidates = LinkedHashMap<String, String>()

        doc.select(servers).forEach { s ->
            val raw = s.attr("value").ifBlank { s.attr("data-em") }.ifBlank { s.attr("data-embed") }.trim()
            if (raw.isBlank()) return@forEach
            val dec = decodeB64(raw)
            val src = when {
                dec.contains("<iframe", true) -> Jsoup.parse(dec).selectFirst("iframe")?.iframeSrc()
                dec.startsWith("http", true) || dec.startsWith("//") -> dec
                else -> null
            }
            if (!src.isNullOrBlank()) candidates.putIfAbsent(src, s.text().trim().ifBlank { "Server" })
        }

        doc.selectFirst(".agn-player-shell")?.attr("data-default-embed")?.takeIf { it.isNotBlank() }?.let { b64 ->
            runCatching {
                Jsoup.parse(String(Base64.decode(b64, Base64.DEFAULT))).selectFirst("iframe")?.iframeSrc()
            }.getOrNull()?.let { candidates.putIfAbsent(it, "Default") }
        }

        doc.select("#pembed iframe, #embed_holder iframe, .player-area iframe, .playcon iframe, .playerx iframe, .video-content iframe, iframe")
            .forEach { f ->
                val s = f.iframeSrc() ?: return@forEach
                if (listOf("youtube", "disqus", "facebook", "google").none { s.contains(it, true) })
                    candidates.putIfAbsent(s, "Embed")
            }

        MacCms.playerUrl(doc.html())?.let { candidates.putIfAbsent(it, "Player") }
        
        // BUG FIX: LuciferDonghua hides iframes inside Base64 and Hex decoded JavaScript.
        if (candidates.isEmpty()) {
            DhLog.e("Scraper", ">>> No candidates from standard DOM. Scanning raw HTML for hidden Base64/Hex iframes...")
            val html = doc.html()
            
            Regex("""(?:atob|base64decode)\s*\(\s*['"]([^'"]+)['"]\s*\)""").findAll(html).forEach { match ->
                runCatching {
                    val decoded = decodeB64(match.groupValues[1])
                    if (decoded.contains("iframe")) Jsoup.parse(decoded).select("iframe").forEach { f ->
                        f.iframeSrc()?.let { candidates.putIfAbsent(it, "Decoded B64") }
                    }
                }
            }
            
            Regex("""unescape\s*\(\s*['"]((?:%[0-9a-fA-F]{2})+)['"]\s*\)""").findAll(html).forEach { match ->
                runCatching {
                    val decoded = java.net.URLDecoder.decode(match.groupValues[1], "UTF-8")
                    if (decoded.contains("iframe")) Jsoup.parse(decoded).select("iframe").forEach { f ->
                        f.iframeSrc()?.let { candidates.putIfAbsent(it, "Decoded Hex") }
                    }
                }
            }
        }

        if (candidates.isEmpty()) {
            DhLog.e("Scraper", ">>> fetchLinks FAILED | No candidates extracted from DOM")
            return false
        } else {
            DhLog.e("Scraper", ">>> fetchLinks CANDIDATES FOUND | Count: ${candidates.size} | Candidates: ${candidates.keys}")
        }

        coroutineScope {
            candidates.map { (url, label) ->
                async<Unit> {
                    sem.withPermit {
                        val norm = Router.normalize(url, spec.base)
                        val key = norm.substringBefore('?') + (Regex("""[?&](?:v|id|vid|video)=[^&]+""").find(norm)?.value ?: "")
                        if (!seenUrls.add(key)) return@withPermit
                        
                        DhLog.e("Scraper", ">>> fetchLinks ROUTING | Candidate: $label | URL: $norm")
                        withTimeoutOrNull(20_000L) { Router.invoke(norm, data, spec.base, sub, tracked) }
                        Unit
                    }
                }
            }.awaitAll()
        }
        
        DhLog.e("Scraper", ">>> fetchLinks FINISHED | Final result found link: ${found.get()}")
        return found.get()
    }
}

// ────────────────────────── MacCMS Helpers ──────────────────────────

object MacCms {
    private val RE_PLAYER = Regex("""var\s+player_aaaa\s*=\s*(\{.*?\})\s*;""", RegexOption.DOT_MATCHES_ALL)
    private val RE_URL = Regex(""""url"\s*:\s*"([^"]+)"""")
    private val RE_ENC = Regex(""""encrypt"\s*:\s*(\d+)""")
    private val RE_SUB = Regex(""""(?:subt|vtt|zimu|subtitle|sub)"\s*:\s*"([^"]+)"""", RegexOption.IGNORE_CASE)

    fun playerUrl(html: String): String? {
        val json = RE_PLAYER.find(html)?.groupValues?.get(1) ?: return null
        var u = RE_URL.find(json)?.groupValues?.get(1)?.replace("\\/", "/") ?: return null
        when (RE_ENC.find(json)?.groupValues?.get(1)?.toIntOrNull() ?: 0) {
            1 -> u = runCatching { URLDecoder.decode(u, "UTF-8") }.getOrDefault(u)
            2 -> u = runCatching { URLDecoder.decode(String(Base64.decode(u, Base64.DEFAULT)), "UTF-8") }.getOrDefault(u)
        }
        if (u.contains("url=")) u = runCatching { URLDecoder.decode(u.substringAfter("url="), "UTF-8") }.getOrDefault(u)
        return u.takeIf { it.isNotBlank() }
    }

    fun subtitle(html: String): String? {
        val json = RE_PLAYER.find(html)?.groupValues?.get(1) ?: return null
        val raw = RE_SUB.find(json)?.groupValues?.get(1)?.replace("\\/", "/") ?: return null
        return raw.takeIf { it.isNotBlank() }
    }
}

// ────────────────────────── MacCMS Scraper (DonghuaFun) ──────────────────────────

class MacCmsScraper(private val spec: SiteSpec) : DhScraper {
    override val id = spec.id
    override val displayName = spec.displayName
    override val priority = spec.priority
    private val RE_ID = Regex("""/id/(\d+)\.html""")

    override suspend fun findShow(titles: List<String>, year: Int?): List<DhHit> {
        val out = LinkedHashMap<String, DhHit>()
        for (cat in listOf("time", "hits")) {
            for (page in 1..3) {
                val url = if (page == 1) "${spec.base}/index.php/vod/show/id/20/by/$cat.html"
                else "${spec.base}/index.php/vod/show/id/20/by/$cat/page/$page.html"
                val doc = DhHttp.doc(url, spec.base, false) ?: break
                val links = doc.select("a[href*='/vod/detail/id/']")
                if (links.isEmpty()) break
                links.forEach { a ->
                    val href = fixUrl(a.attr("href"), spec.base)
                    val title = a.attr("title").ifBlank { a.selectFirst("img")?.attr("alt") ?: a.text() }.trim()
                    if (title.isNotBlank()) out.putIfAbsent(href, DhHit(href, title))
                }
            }
            if (out.isNotEmpty()) break
        }
        val norms = titles.map { TitleMatcher.norm(it) }
        return out.values.filter { h ->
            val n = TitleMatcher.norm(h.title)
            norms.any { it.isNotEmpty() && (n.contains(it) || it.contains(n)) }
        }
    }

    override suspend fun fetchEpisodes(showUrl: String): List<Episode> {
        val doc = DhHttp.doc(showUrl, spec.base, false) ?: return emptyList()
        val tabs = doc.select(".anthology-tab a")
        val boxes = doc.select(".anthology-list-box")
        
        if (tabs.isEmpty() || boxes.isEmpty()) {
            return doc.select(".play-list a, .anthology-list a").mapIndexed { index, a ->
                newEpisode(fixUrl(a.attr("href"), spec.base)) {
                    name = a.text().trim().ifBlank { "Episode ${index + 1}" }
                    episode = index + 1
                }
            }.distinctBy { it.data }
        }

        val episodeMap = sortedMapOf<Int, String>()

        boxes.forEachIndexed { i, box ->
            val tabName = tabs.getOrNull(i)?.text()?.trim() ?: "Server ${i + 1}"
            if (tabName.contains("vip", true)) return@forEachIndexed

            box.select("a[href*='/vod/play/id/']").forEach { a ->
                val url = fixUrl(a.attr("href"), spec.base)
                val label = a.selectFirst("span")?.text()?.trim() ?: a.text().trim()
                val n = Regex("""\d+""").find(label)?.value?.toIntOrNull() ?: (episodeMap.size + 1)
                
                val serverData = "$tabName||$url"
                val existingData = episodeMap[n]
                
                episodeMap[n] = if (existingData == null) {
                    serverData
                } else {
                    "$existingData,,$serverData"
                }
            }
        }

        return episodeMap.map { (epNum, combinedData) ->
            newEpisode(combinedData) {
                name = "Episode $epNum"
                episode = epNum
            }
        }
    }

    override suspend fun fetchLinks(data: String, sub: (SubtitleFile) -> Unit, cb: (ExtractorLink) -> Unit): Boolean {
        DhLog.e("Scraper", ">>> fetchLinks STARTED for data: $data")
        val found = AtomicBoolean(false)
        val seen = ConcurrentHashMap.newKeySet<String>()
        val sem = Semaphore(4)
        val tracked: (ExtractorLink) -> Unit = { 
            if (seen.add(it.url)) { 
                found.set(true)
                DhLog.e("Scraper", ">>> fetchLinks SUCCESS | Emitted link: ${it.name} | URL: ${it.url}")
                cb(it) 
            } 
        }

        val sources = if (data.contains(",,") && data.contains("||")) {
            data.split(",,")
        } else {
            listOf(data)
        }

        coroutineScope {
            sources.map { src ->
                async<Unit> {
                    sem.withPermit {
                        val parts = src.split("||", limit = 2)
                        val serverName = parts.getOrNull(0)?.trim() ?: "Default"
                        val pageUrl = parts.getOrNull(1)?.trim() ?: src.trim()
                        
                        val html = DhHttp.text(pageUrl, spec.base, false) ?: return@withPermit
                        MacCms.subtitle(html)?.let { s -> runCatching { sub(SubtitleFile("English", fixUrl(s, spec.base))) } }
                        val u = MacCms.playerUrl(html) ?: return@withPermit
                        
                        DhLog.e("Scraper", ">>> fetchLinks ROUTING | Candidate: $serverName | URL: $u")
                        withTimeoutOrNull(20_000L) { Router.invoke(u, pageUrl, spec.base, sub, tracked) }
                        Unit
                    }
                }
            }.awaitAll()
        }
        
        DhLog.e("Scraper", ">>> fetchLinks FINISHED | Final result found link: ${found.get()}")
        return found.get()
    }
}
