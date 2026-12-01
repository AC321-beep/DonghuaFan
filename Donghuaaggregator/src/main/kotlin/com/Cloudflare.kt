package com.donghua

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.*
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONTokener
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class SolveSession(
    val deferred: CompletableDeferred<Boolean> = CompletableDeferred(),
    val allowInteractive: AtomicBoolean = AtomicBoolean(false),
    @Volatile var abortSilent: (() -> Unit)? = null,
)

object DhCf {
    private const val SILENT_TIMEOUT = 30_000L
    private const val DIALOG_TIMEOUT = 90_000L
    private const val FAIL_COOLDOWN = 60_000L
    private const val FALLBACK_UA =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val solving = ConcurrentHashMap<String, SolveSession>()
    private val failedUntil = ConcurrentHashMap<String, Long>()
    private val htmlCache = ConcurrentHashMap<String, Pair<Long, String>>()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // ── SINGLE UA SOURCE. WebViews and OkHttp must send byte-identical strings
    //    or cf_clearance is rejected and the solver loops forever.
    @Volatile private var globalUa: String = ""

    fun init(ctx: Context) {
        if (globalUa.isNotBlank()) return
        DhPrefs.ua().takeIf { it.isNotBlank() }?.let { globalUa = it; return }
        val raw = runCatching { WebSettings.getDefaultUserAgent(ctx) }.getOrNull()
        val cleaned = raw?.replace(Regex("""\(Linux;\s*Android[^)]+\)"""), "(Linux; Android 10; K)")
            ?.replace(Regex("""Version/\d+\.\d+\s*"""), "")?.replace("; wv", "")?.trim()
        globalUa = if (cleaned != null && cleaned.contains("Chrome/")) cleaned else FALLBACK_UA
        DhPrefs.saveUa(globalUa)
    }

    fun ua(): String = globalUa.ifBlank { DhPrefs.ua().ifBlank { FALLBACK_UA } }

    fun host(url: String): String =
        runCatching { URI(url).host }.getOrNull()?.lowercase(Locale.ROOT).orEmpty()

    // ── detection ──

    fun isRealSite(html: String): Boolean {
        if (html.length < 300) return false
        val l = html.lowercase(Locale.ROOT)
        val real = listOf("listupd", "entry-title", "eplister", "episodelist", "bsx", "postbody",
            "anthology", "video-title", "player_aaaa", "embed_holder").any { l.contains(it) }
        return real && !isChallenge(html)
    }

    fun isChallenge(html: String): Boolean {
        if (html.isBlank()) return false
        val t = html.trimStart()
        if (t.startsWith("{") || t.startsWith("[")) return false   // JSON guard
        val l = (if (html.length > 6000) html.substring(0, 6000) else html).lowercase(Locale.ROOT)
        return listOf("just a moment", "checking your browser", "cf-browser-verification",
            "cf-turnstile", "challenges.cloudflare.com", "cf_chl_opt", "_cf_chl_opt",
            "verify you are human", "verifying you are human", "attention required",
            "please wait while we verify", "bot verification", "h-captcha", "g-recaptcha"
        ).any { l.contains(it) }
    }

    private fun humanOnly(html: String): Boolean {
        if (isRealSite(html)) return false
        val l = html.lowercase(Locale.ROOT)
        return l.contains("h-captcha") || l.contains("hcaptcha") || l.contains("g-recaptcha") ||
            l.contains("bot verification") ||
            (l.contains("captcha") && !l.contains("cf_chl_opt") && !l.contains("turnstile"))
    }

    private fun badTitle(t: String?): Boolean {
        val s = t?.lowercase(Locale.ROOT)?.trim().orEmpty()
        return s.isEmpty() || s == "about:blank" || s.startsWith("loading") ||
            listOf("please wait", "just a moment", "checking your browser", "verify you are human",
                "403 forbidden", "access denied", "attention required", "one more step").any { s.contains(it) }
    }

    // ── cookies ──

    private val CLEARANCE = Regex("(?:^|;\\s*)cf_clearance=([^;]+)")
    fun token(header: String?): String =
        header?.let { CLEARANCE.find(it)?.groupValues?.getOrNull(1) }.orEmpty()

    private fun merge(vararg headers: String?): String {
        val m = LinkedHashMap<String, String>()
        headers.filterNotNull().forEach { h ->
            h.split(";").forEach { pair ->
                val t = pair.trim(); val i = t.indexOf('=')
                if (i > 0) m[t.substring(0, i).trim()] = t.substring(i + 1).trim()
            }
        }
        return m.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun cookiesFor(url: String, host: String): String {
        val cm = CookieManager.getInstance()
        return merge(
            runCatching { cm.getCookie(url) }.getOrNull(),
            runCatching { cm.getCookie("https://$host/") }.getOrNull(),
            DhPrefs.cookie(host).takeIf { it.isNotBlank() },
        )
    }

    private fun scrub(url: String, host: String) {
        DhPrefs.saveCookie(host, "")
        runCatching {
            val cm = CookieManager.getInstance()
            val exp = "Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT"
            listOf(url, "https://$host", "https://$host/").forEach { o ->
                listOf("cf_clearance", "__cf_bm", "_cfuvid").forEach { n ->
                    listOf("/", "/api").forEach { path ->
                        cm.setCookie(o, "$n=; $exp; Path=$path; Secure; HttpOnly")
                        cm.setCookie(o, "$n=; $exp; Domain=$host; Path=$path; Secure; HttpOnly")
                        cm.setCookie(o, "$n=; $exp; Domain=.$host; Path=$path; Secure; HttpOnly")
                    }
                }
            }
            cm.flush()
        }
    }

    private fun persist(url: String, host: String) {
        runCatching {
            val cm = CookieManager.getInstance()
            val c = cm.getCookie(url) ?: cm.getCookie("https://$host") ?: return
            if (token(c).isNotEmpty()) { DhPrefs.saveCookie(host, c); cm.flush() }
        }
    }

    // ── html cache ──

    fun storeHtml(url: String, html: String) {
        if (html.length <= 200) return
        val now = System.currentTimeMillis()
        htmlCache.entries.removeIf { now - it.value.first > 45_000L }
        if (htmlCache.size >= 32) htmlCache.minByOrNull { it.value.first }?.key?.let { htmlCache.remove(it) }
        htmlCache[url.trimEnd('/')] = now to html
    }

    fun cachedHtml(url: String): String? {
        val e = htmlCache[url.trimEnd('/')] ?: return null
        if (System.currentTimeMillis() - e.first > 45_000L) { htmlCache.remove(url.trimEnd('/')); return null }
        return e.second
    }

    // ── session CAS ──

    private fun begin(host: String, interactive: Boolean, force: Boolean): Pair<SolveSession, Boolean> {
        while (true) {
            val fresh = SolveSession(allowInteractive = AtomicBoolean(interactive))
            val existing = solving.putIfAbsent(host, fresh)
            if (existing == null) return fresh to true
            if (existing.deferred.isCompleted) {
                if (solving.replace(host, existing, fresh)) return fresh to true
                continue
            }
            if (interactive) existing.allowInteractive.set(true)
            if (force) existing.abortSilent?.invoke()
            return existing to false
        }
    }

    private fun end(host: String, s: SolveSession, r: Boolean) {
        solving.remove(host, s)
        if (!s.deferred.isCompleted) s.deferred.complete(r)
    }

    private fun inCooldown(host: String): Boolean {
        val u = failedUntil[host] ?: return false
        if (System.currentTimeMillis() > u) { failedUntil.remove(host); return false }
        return true
    }

    private fun activity(): Activity? {
        CommonActivity.activity?.let { return it }
        return null
    }

    // ── public solve ──

    suspend fun solve(
        url: String,
        invalidatedCookie: String? = null,
        forceInteractive: Boolean = false,
        silentOnly: Boolean = false,
    ): Boolean {
        val host = host(url)
        if (host.isBlank() || inCooldown(host)) return false
        val (session, owner) = begin(host, !silentOnly, forceInteractive)
        if (!owner) return session.deferred.await()

        val stale = token(invalidatedCookie)
        val current = token(DhPrefs.cookie(host))
        if (!forceInteractive && current.isNotEmpty() && current != stale) {
            end(host, session, true); return true
        }

        scope.launch {
            try {
                val act = activity() ?: run { end(host, session, false); return@launch }
                val residual = if (invalidatedCookie != null || forceInteractive)
                    token(CookieManager.getInstance().getCookie(url)) else ""
                val rejected = setOf(stale, residual).filter { it.isNotEmpty() }.toSet()
                if (invalidatedCookie != null || forceInteractive) scrub(url, host)

                val silent = if (!forceInteractive) silent(act, url, host, rejected, session) else false
                when {
                    silent -> { failedUntil.remove(host); end(host, session, true) }
                    !session.allowInteractive.get() -> { failedUntil[host] = System.currentTimeMillis() + FAIL_COOLDOWN; end(host, session, false) }
                    else -> dialog(act, url, host, rejected, session)
                }
            } catch (t: Throwable) {
                failedUntil[host] = System.currentTimeMillis() + FAIL_COOLDOWN
                end(host, session, false)
            }
        }
        return session.deferred.await()
    }

    // ── webview helpers ──

    private val SHADOW_HOOK = """
        (function(){ if(!Element.prototype.__cfOrigAttachShadow){
          Element.prototype.__cfOrigAttachShadow=Element.prototype.attachShadow;
          Element.prototype.attachShadow=function(i){var s=this.__cfOrigAttachShadow.call(this,i);window.__cfLastShadowRoot=s;return s;};}})();
    """.trimIndent()

    private fun decodeJs(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
    }

    private fun allowResource(req: WebResourceRequest?): Boolean {
        if (req == null || req.isForMainFrame) return true
        val h = req.url?.host?.lowercase().orEmpty()
        if (listOf("cloudflare", "gstatic", "google", "hcaptcha", "recaptcha").any { h.contains(it) }) return true
        val p = req.url?.path?.lowercase().orEmpty()
        return !listOf(".jpg", ".jpeg", ".png", ".gif", ".webp", ".woff", ".woff2", ".ttf", ".css", ".mp4")
            .any { p.endsWith(it) }
    }

    private fun ssl(host: String, h: SslErrorHandler?, e: SslError?) {
        if (h == null || e == null) return
        val eh = host(e.url ?: "")
        val trusted = eh.isEmpty() || eh == host || eh.endsWith(".$host") || eh.contains("cloudflare", true)
        if (e.primaryError == SslError.SSL_UNTRUSTED && trusted) h.proceed() else h.cancel()
    }

    private fun tap(web: WebView, handler: Handler, x: Float, y: Float) {
        runCatching {
            val t0 = SystemClock.uptimeMillis()
            val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
            val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f })
            fun ev(action: Int, time: Long) = MotionEvent.obtain(t0, time, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            web.dispatchTouchEvent(ev(MotionEvent.ACTION_DOWN, t0)).also { }
            handler.postDelayed({ runCatching { coords[0].x += 2f; coords[0].y += 2f
                web.dispatchTouchEvent(ev(MotionEvent.ACTION_MOVE, SystemClock.uptimeMillis())).recycle() } }, 30)
            handler.postDelayed({ runCatching { web.dispatchTouchEvent(ev(MotionEvent.ACTION_UP, SystemClock.uptimeMillis())).recycle() } }, 80)
        }
    }

    private fun autoTap(web: WebView, handler: Handler, active: () -> Boolean) {
        val js = """
            (function(){var d=window.devicePixelRatio||1;
             function p(e){if(!e||!e.getBoundingClientRect)return '';var r=e.getBoundingClientRect();
              if(r.width<180||r.height<40)return '';
              return Math.round((r.left+28)*d)+','+Math.round((r.top+r.height/2)*d);}
             if(window.__cfLastShadowRoot){var a=p(window.__cfLastShadowRoot.querySelector('iframe'));if(a)return a;}
             return p(document.querySelector('iframe[src*="challenges.cloudflare.com"],#turnstile-wrapper,.cf-turnstile,#challenge-stage'));})();
        """.trimIndent()
        web.evaluateJavascript(js) { res ->
            if (!active()) return@evaluateJavascript
            val parts = res?.trim('"')?.split(",") ?: return@evaluateJavascript
            if (parts.size < 2) return@evaluateJavascript
            val x = parts[0].toFloatOrNull(); val y = parts[1].toFloatOrNull()
            if (x != null && y != null) tap(web, handler, x, y)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun silent(act: Activity, url: String, host: String, rejected: Set<String>, session: SolveSession): Boolean =
        withContext(Dispatchers.Main) {
            if (act.isFinishing || act.isDestroyed) return@withContext false
            val decor = act.window?.decorView as? ViewGroup ?: return@withContext false
            suspendCancellableCoroutine { cont ->
                val done = AtomicBoolean(false); val settling = AtomicBoolean(false)
                var freshCount = 0; var mainError: String? = null
                val handler = Handler(Looper.getMainLooper())
                val cm = CookieManager.getInstance().apply { setAcceptCookie(true) }

                val box = object : FrameLayout(act) {
                    override fun dispatchTouchEvent(ev: MotionEvent?) = false
                }.apply {
                    layoutParams = ViewGroup.LayoutParams(380, 680)
                    translationX = 20000f; alpha = 0.01f
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                }
                val web = WebView(act).apply {
                    layoutParams = FrameLayout.LayoutParams(380, 680)
                    isFocusable = true; isFocusableInTouchMode = true
                    settings.apply {
                        javaScriptEnabled = true; domStorageEnabled = true
                        useWideViewPort = true; loadWithOverviewMode = true
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        userAgentString = ua()
                    }
                    webChromeClient = WebChromeClient()
                }
                cm.setAcceptThirdPartyCookies(web, true)
                box.addView(web)

                fun finish(ok: Boolean) {
                    if (!done.compareAndSet(false, true)) return
                    session.abortSilent = null
                    handler.removeCallbacksAndMessages(null)
                    if (ok) { persist(url, host); cm.flush() }
                    handler.post {
                        runCatching { decor.removeView(box) }
                        runCatching { web.stopLoading() }
                        runCatching { web.loadUrl("about:blank") }
                        runCatching { web.destroy() }
                    }
                    if (cont.isActive) cont.resume(ok)
                }
                session.abortSilent = { handler.post { finish(false) } }

                fun check(tick: Int) {
                    if (done.get() || settling.get()) return
                    val tok = token(cm.getCookie(url) ?: cm.getCookie("https://$host"))
                    val fresh = tok.isNotEmpty() && tok !in rejected
                    val html = decodeJs(null) // placeholder; real check below via title+token
                    if (fresh) {
                        if (!badTitle(web.title)) {
                            if (settling.compareAndSet(false, true)) handler.postDelayed({ finish(true) }, 800)
                            return
                        }
                        if (++freshCount >= 4 && settling.compareAndSet(false, true)) { finish(true); return }
                    } else freshCount = 0
                    if (tick >= 3 && tick % 3 == 0 && badTitle(web.title)) autoTap(web, handler) { !done.get() }
                }

                web.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(v: WebView?, r: WebResourceRequest?): WebResourceResponse? =
                        if (!allowResource(r)) WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                        else super.shouldInterceptRequest(v, r)
                    override fun onReceivedSslError(v: WebView?, h: SslErrorHandler?, e: SslError?) = ssl(host, h, e)
                    override fun onPageStarted(v: WebView?, u: String?, f: android.graphics.Bitmap?) {
                        if (done.get() || u == null || u == "about:blank") return
                        mainError = null; v?.evaluateJavascript(SHADOW_HOOK, null)
                    }
                    override fun onPageFinished(v: WebView?, u: String?) { if (!done.get()) check(0) }
                    override fun onReceivedError(v: WebView?, r: WebResourceRequest?, e: WebResourceError?) {
                        if (r?.isForMainFrame == true) mainError = "${e?.errorCode}"
                    }
                    override fun onReceivedHttpError(v: WebView?, r: WebResourceRequest?, e: WebResourceResponse?) {
                        if (r?.isForMainFrame == true && e?.statusCode in 500..599 && e?.statusCode != 503) finish(false)
                    }
                }

                val start = SystemClock.uptimeMillis()
                val poll = object : Runnable {
                    var t = 0
                    override fun run() {
                        if (done.get()) return
                        check(++t)
                        if (done.get()) return
                        // Confirm real content, not just a cookie.
                        web.evaluateJavascript("(function(){return document.documentElement?document.documentElement.outerHTML:'';})();") { raw ->
                            if (!done.get()) {
                                val h = decodeJs(raw).orEmpty()
                                if (isRealSite(h)) { storeHtml(url, h); web.url?.let { storeHtml(it, h) }; finish(true); return@evaluateJavascript }
                                if (humanOnly(h)) { finish(false); return@evaluateJavascript }
                            }
                        }
                        if (mainError != null && !badTitle(web.title)) { finish(false); return }
                        if (SystemClock.uptimeMillis() - start >= SILENT_TIMEOUT) { finish(false); return }
                        handler.postDelayed(this, 900)
                    }
                }
                cont.invokeOnCancellation { finish(false) }
                decor.addView(box)
                web.onResume(); web.resumeTimers(); web.onWindowFocusChanged(true); web.requestFocus()
                web.loadUrl(url, mapOf("Accept-Language" to "en-US,en;q=0.9"))
                handler.postDelayed(poll, 500)
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    private fun dialog(act: Activity, url: String, host: String, rejected: Set<String>, session: SolveSession) {
        if (act.isFinishing || act.isDestroyed) { end(host, session, false); return }
        val resolved = AtomicBoolean(false)
        val handler = Handler(Looper.getMainLooper())
        val cm = CookieManager.getInstance().apply { setAcceptCookie(true) }
        var webRef: WebView? = null; var dlgRef: Dialog? = null

        fun finish(ok: Boolean) {
            if (!resolved.compareAndSet(false, true)) return
            handler.removeCallbacksAndMessages(null)
            if (ok) { persist(url, host); cm.flush(); failedUntil.remove(host) }
            else failedUntil[host] = System.currentTimeMillis() + FAIL_COOLDOWN
            end(host, session, ok)
            handler.post {
                runCatching { webRef?.stopLoading() }; runCatching { webRef?.destroy() }
                webRef = null; runCatching { dlgRef?.dismiss() }
            }
        }

        try {
            val dlg = Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen); dlgRef = dlg
            val root = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0A0C12")) }
            root.addView(TextView(act).apply { text = "Verifying you are human…"; setTextColor(Color.WHITE); textSize = 17f; setPadding(50, 45, 50, 35) })
            val web = WebView(act).apply {
                isFocusable = true; isFocusableInTouchMode = true
                settings.apply {
                    javaScriptEnabled = true; domStorageEnabled = true
                    useWideViewPort = true; loadWithOverviewMode = true
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    userAgentString = ua()
                }
                webChromeClient = WebChromeClient()
            }
            webRef = web; cm.setAcceptThirdPartyCookies(web, true)

            var freshCount = 0
            fun check() {
                if (resolved.get()) return
                val tok = token(cm.getCookie(url) ?: cm.getCookie("https://$host"))
                if (tok.isNotEmpty() && tok !in rejected && !badTitle(web.title)) { finish(true); return }
                web.evaluateJavascript("(function(){return document.documentElement?document.documentElement.outerHTML:'';})();") { raw ->
                    if (resolved.get()) return@evaluateJavascript
                    val h = decodeJs(raw).orEmpty()
                    if (isRealSite(h)) { storeHtml(url, h); web.url?.let { storeHtml(it, h) }; finish(true) }
                }
            }

            web.webViewClient = object : WebViewClient() {
                override fun onReceivedSslError(v: WebView?, h: SslErrorHandler?, e: SslError?) = ssl(host, h, e)
                override fun onPageStarted(v: WebView?, u: String?, f: android.graphics.Bitmap?) {
                    if (u != null && u != "about:blank") v?.evaluateJavascript(SHADOW_HOOK, null)
                }
                override fun onPageFinished(v: WebView?, u: String?) { check() }
            }
            root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            dlg.setContentView(root)
            dlg.setOnDismissListener { finish(false) }
            dlg.show()

            val watchdog = object : Runnable {
                var n = 0
                override fun run() {
                    if (resolved.get()) return
                    check()
                    if (resolved.get()) return
                    if (++n % 3 == 0) autoTap(web, handler) { !resolved.get() }
                    if (n < 60) handler.postDelayed(this, 1500) else finish(false)
                }
            }
            handler.postDelayed(watchdog, 1500)
            web.loadUrl(url, mapOf("Accept-Language" to "en-US,en;q=0.9"))
        } catch (e: Exception) { finish(false) }
    }
}

// ────────────────────────── Interceptor ──────────────────────────

class DhInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val host = req.url.host
        val b = req.newBuilder()
        b.header("User-Agent", DhCf.ua())
        b.removeHeader("X-Requested-With")
        val merged = listOfNotNull(req.header("Cookie"), DhCf.cookiesFor(req.url.toString(), host))
            .filter { it.isNotBlank() }.joinToString("; ")
        if (merged.isNotBlank()) b.header("Cookie", merged)
        b.header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
        b.header("Accept-Language", "en-US,en;q=0.9")
        b.header("Upgrade-Insecure-Requests", "1")
        return chain.proceed(b.build())
    }
}

// ────────────────────────── Shared HTTP ──────────────────────────

object DhHttp {
    private val interceptor = DhInterceptor()

    fun headers(base: String) = mapOf(
        "User-Agent" to DhCf.ua(),
        "Referer" to "$base/",
        "Origin" to base,
    )

    /** GET a document, solving Cloudflare once if needed. Shared by every scraper. */
    suspend fun doc(url: String, base: String, cf: Boolean): Document? {
        DhCf.cachedHtml(url)?.let { if (DhCf.isRealSite(it)) return Jsoup.parse(it, url) }

        val first = runCatching {
            withTimeoutOrNull(15_000L) { app.get(url, headers = headers(base), interceptor = interceptor) }
        }.getOrNull()

        val body = first?.text.orEmpty()
        if (first != null && first.code in 200..299 && DhCf.isRealSite(body)) return first.document

        val challenged = first?.code in listOf(403, 503) || DhCf.isChallenge(body)
        if (!challenged) return first?.document
        if (!cf) return null

        val rejected = first?.headers?.toMap()?.entries
            ?.firstOrNull { it.key.equals("set-cookie", true) }?.value

        if (!DhCf.solve(url, invalidatedCookie = rejected)) return null
        DhCf.cachedHtml(url)?.let { if (DhCf.isRealSite(it)) return Jsoup.parse(it, url) }

        val retry = runCatching {
            withTimeoutOrNull(15_000L) { app.get(url, headers = headers(base), interceptor = interceptor) }
        }.getOrNull()
        return retry?.takeIf { it.code in 200..299 && DhCf.isRealSite(it.text) }?.document
    }

    suspend fun text(url: String, base: String, cf: Boolean): String? = doc(url, base, cf)?.html()
}
