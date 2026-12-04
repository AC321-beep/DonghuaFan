package com.donghuaaggregator

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.lagradost.cloudstream3.CommonActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

object UnifiedCFState {
    const val GLOBAL_MOBILE_UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    
    private val solving = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    val solverScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun hostOf(url: String): String = runCatching { URI(url).host }.getOrNull()?.lowercase(Locale.ROOT) ?: ""

    fun extractClearanceToken(cookieHeader: String?): String = 
        cookieHeader?.let { Regex("(?:^|;\\s*)cf_clearance=([^;]+)").find(it)?.groupValues?.getOrNull(1) }.orEmpty()

    fun mergeCookies(existing: String?, managed: String?): String {
        val map = LinkedHashMap<String, String>()
        listOfNotNull(existing, managed).forEach { header ->
            header.split(";").forEach { pair ->
                val trimmed = pair.trim()
                val eqIdx = trimmed.indexOf('=')
                if (eqIdx > 0) map[trimmed.substring(0, eqIdx).trim()] = trimmed.substring(eqIdx + 1).trim()
            }
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun beginSolve(host: String): Pair<CompletableDeferred<Boolean>, Boolean> {
        val fresh = CompletableDeferred<Boolean>()
        val existing = solving.putIfAbsent(host, fresh)
        return if (existing == null) fresh to true else existing to false
    }

    fun endSolve(host: String, deferred: CompletableDeferred<Boolean>) {
        if (!deferred.isCompleted) deferred.complete(false)
        solving.remove(host, deferred)
    }

    fun isCfChallenge(text: String): Boolean {
        if (text.length > 6000 && !text.contains("cf-browser-verification")) return false
        val l = text.lowercase()
        return l.contains("cf-browser-verification") ||
               l.contains("cf-turnstile") ||
               l.contains("challenges.cloudflare.com") ||
               l.contains("cf_chl_opt") ||
               l.contains("<title>just a moment")
    }
}

class UnifiedCloudflareInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val host = UnifiedCFState.hostOf(original.url.toString())
        
        val builder = original.newBuilder()
            .header("User-Agent", UnifiedCFState.GLOBAL_MOBILE_UA)
            .removeHeader("X-Requested-With")
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Upgrade-Insecure-Requests", "1")

        val cm = CookieManager.getInstance()
        val managedCookies = listOfNotNull(
            runCatching { cm.getCookie("https://$host/") }.getOrNull(),
            runCatching { cm.getCookie(original.url.toString()) }.getOrNull()
        ).joinToString("; ")

        val existingCookies = original.header("Cookie")
        val mergedCookies = UnifiedCFState.mergeCookies(existingCookies, managedCookies)
        if (mergedCookies.isNotEmpty()) builder.header("Cookie", mergedCookies)

        val request = builder.build()
        var response = chain.proceed(request)

        val code = response.code
        val cfMitigated = response.headers("cf-mitigated").any { it.contains("challenge", true) }
        
        val responseBodyString = if (code in listOf(403, 503) || cfMitigated) {
            response.peekBody(1024 * 1024).string()
        } else ""

        val isChallenge = cfMitigated || (code in listOf(403, 503) && UnifiedCFState.isCfChallenge(responseBodyString))

        if (isChallenge) {
            response.close()
            
            val solved = kotlinx.coroutines.runBlocking {
                UnifiedCFSolver(original.url.toString()).solve()
            }

            if (solved) {
                val newManagedCookies = runCatching { cm.getCookie("https://$host/") }.getOrNull() ?: ""
                val newReqBuilder = request.newBuilder().header("Cookie", UnifiedCFState.mergeCookies(mergedCookies, newManagedCookies))
                response = chain.proceed(newReqBuilder.build())
            } else {
                throw RuntimeException("Cloudflare challenge failed or timed out for $host")
            }
        }

        return response
    }
}

class UnifiedCFSolver(private val url: String) {
    private val host = UnifiedCFState.hostOf(url)
    
    private val shadowHookJs = """
        (function() {
            if (!Element.prototype.__cfOrigAttachShadow) {
                Element.prototype.__cfOrigAttachShadow = Element.prototype.attachShadow;
                Element.prototype.attachShadow = function(init) {
                    var sr = this.__cfOrigAttachShadow.call(this, init);
                    window.__cfLastShadowRoot = sr;
                    return sr;
                };
            }
        })();
    """.trimIndent()

    suspend fun solve(): Boolean {
        val (deferred, isOwner) = UnifiedCFState.beginSolve(host)
        if (!isOwner) return deferred.await()

        UnifiedCFState.solverScope.launch {
            try {
                val act = CommonActivity.activity ?: throw Exception("No activity")
                
                // Scrub stale clearance before starting
                scrubStaleClearance(url, host)
                
                val silentSuccess = attemptSilent(act)
                if (silentSuccess) {
                    deferred.complete(true)
                } else {
                    val dialogSuccess = showInteractiveDialog(act)
                    deferred.complete(dialogSuccess)
                }
            } catch (e: Exception) {
                if (!deferred.isCompleted) deferred.complete(false)
            } finally {
                UnifiedCFState.endSolve(host, deferred)
            }
        }
        return deferred.await()
    }

    private fun scrubStaleClearance(url: String, host: String) {
        runCatching {
            val cm = CookieManager.getInstance()
            val origins = listOf(url, "https://$host", "https://$host/")
            val cookieNames = linkedSetOf("cf_clearance", "__cf_bm", "_cfuvid")
            val expireAttrs = "Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT"
            
            for (origin in origins) {
                for (name in cookieNames) {
                    for (path in listOf("/", "/api")) {
                        cm.setCookie(origin, "$name=; $expireAttrs; Path=$path; Secure; HttpOnly")
                        cm.setCookie(origin, "$name=; $expireAttrs; Domain=$host; Path=$path; Secure; HttpOnly")
                        cm.setCookie(origin, "$name=; $expireAttrs; Domain=.$host; Path=$path; Secure; HttpOnly")
                    }
                }
            }
            cm.flush()
        }
    }

    private fun handleSslError(targetHost: String, sslHandler: SslErrorHandler?, error: SslError?) {
        if (sslHandler == null || error == null) return
        val errHost = UnifiedCFState.hostOf(error.url ?: "")
        val isTrustedDomain = errHost.isEmpty() || errHost == targetHost || errHost.endsWith(".$targetHost") || errHost.contains("cloudflare", ignoreCase = true)
        if (error.primaryError == SslError.SSL_UNTRUSTED && isTrustedDomain) sslHandler.proceed() else sslHandler.cancel()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun attemptSilent(activity: Activity): Boolean = withContext(Dispatchers.Main) {
        if (activity.isFinishing || activity.isDestroyed) return@withContext false
        val decor = activity.window?.decorView as? ViewGroup ?: return@withContext false

        suspendCancellableCoroutine { cont ->
            val done = AtomicBoolean(false)
            val handler = Handler(Looper.getMainLooper())
            val cookies = CookieManager.getInstance().apply { setAcceptCookie(true) }
            
            val container = object : FrameLayout(activity) { override fun dispatchTouchEvent(ev: MotionEvent?) = false }.apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1200)
                alpha = 0.01f
                isClickable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }

            val web = WebView(activity).apply {
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1200)
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    userAgentString = UnifiedCFState.GLOBAL_MOBILE_UA
                }
                webChromeClient = WebChromeClient()
            }
            cookies.setAcceptThirdPartyCookies(web, true)
            container.addView(web)
            decor.addView(container)

            fun finish(success: Boolean) {
                if (!done.compareAndSet(false, true)) return
                handler.removeCallbacksAndMessages(null)
                if (success) cookies.flush()
                handler.post { runCatching { container.removeView(web); decor.removeView(container); web.destroy() } }
                if (cont.isActive) cont.resume(success)
            }

            fun checkAndAutoInteract(tick: Int) {
                if (done.get()) return
                val token = UnifiedCFState.extractClearanceToken(cookies.getCookie("https://$host"))
                
                if (token.isNotEmpty()) {
                    finish(true)
                    return
                }

                if (tick >= 4 && tick % 4 == 0) {
                    val locateJs = """
                        (function() {
                            var dpr = window.devicePixelRatio || 1;
                            function toPhys(el) {
                                if (!el || !el.getBoundingClientRect) return '';
                                var r = el.getBoundingClientRect();
                                if (r.width < 180 || r.height < 40) return '';
                                return Math.round((r.left + 28) * dpr) + ',' + Math.round((r.top + (r.height / 2)) * dpr);
                            }
                            if (window.__cfLastShadowRoot) return toPhys(window.__cfLastShadowRoot.querySelector('iframe'));
                            if (window.__cfLastShadowHost) return toPhys(window.__cfLastShadowHost);
                            return toPhys(document.querySelector('iframe[src*="challenges.cloudflare.com"], #turnstile-wrapper, .cf-turnstile'));
                        })();
                    """.trimIndent()
                    
                    web.evaluateJavascript(locateJs) { res ->
                        if (done.get() || res.isNullOrBlank() || res == "\"\"") return@evaluateJavascript
                        val parts = res.trim('"').split(",")
                        if (parts.size >= 2) simulateTouchTap(web, handler, parts[0].toFloat(), parts[1].toFloat())
                    }
                }
            }

            web.webViewClient = object : WebViewClient() {
                override fun onReceivedSslError(v: WebView?, sh: SslErrorHandler?, e: SslError?) = handleSslError(host, sh, e)
                
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val reqHost = request?.url?.host?.lowercase() ?: ""
                    if (!request!!.isForMainFrame && !reqHost.contains(host) && !reqHost.contains("cloudflare")) {
                        return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                    }
                    return super.shouldInterceptRequest(view, request)
                }
                
                override fun onPageStarted(v: WebView?, u: String?, f: Bitmap?) {
                    v?.evaluateJavascript(shadowHookJs, null)
                }
            }

            val pollRunnable = object : Runnable {
                var ticks = 0
                override fun run() {
                    if (done.get()) return
                    checkAndAutoInteract(++ticks)
                    handler.postDelayed(this, 1000L)
                }
            }

            cont.invokeOnCancellation { finish(false) }
            handler.postDelayed(pollRunnable, 1000L)
            handler.postDelayed({ finish(false) }, 20_000L)
            
            web.loadUrl(url)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun showInteractiveDialog(activity: Activity): Boolean = withContext(Dispatchers.Main) {
        if (activity.isFinishing || activity.isDestroyed) return@withContext false

        suspendCancellableCoroutine { cont ->
            val resolved = AtomicBoolean(false)
            val handler = Handler(Looper.getMainLooper())
            var webRef: WebView? = null
            var dialogRef: Dialog? = null
            val cookies = CookieManager.getInstance().apply { setAcceptCookie(true) }

            fun finish(success: Boolean) {
                if (!resolved.compareAndSet(false, true)) return
                handler.removeCallbacksAndMessages(null)
                if (success) cookies.flush()
                handler.post { runCatching { webRef?.destroy(); dialogRef?.dismiss() } }
                if (cont.isActive) cont.resume(success)
            }

            try {
                val dlg = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
                dialogRef = dlg
                val layout = LinearLayout(activity).apply { 
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.parseColor("#0A0C12")) 
                }
                layout.addView(TextView(activity).apply { 
                    text = "Verifying you are human..."
                    setTextColor(Color.WHITE)
                    textSize = 18f
                    setPadding(50, 40, 50, 40) 
                })

                val wv = WebView(activity).apply {
                    settings.apply { 
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        userAgentString = UnifiedCFState.GLOBAL_MOBILE_UA 
                    }
                    webChromeClient = WebChromeClient()
                }
                webRef = wv
                cookies.setAcceptThirdPartyCookies(wv, true)

                wv.webViewClient = object : WebViewClient() {
                    override fun onReceivedSslError(v: WebView?, sh: SslErrorHandler?, e: SslError?) = handleSslError(host, sh, e)
                    
                    override fun onPageStarted(v: WebView?, u: String?, f: Bitmap?) {
                        v?.evaluateJavascript(shadowHookJs, null)
                    }
                }

                layout.addView(wv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                dlg.setContentView(layout)
                dlg.setOnDismissListener { finish(false) }
                cont.invokeOnCancellation { finish(false) }
                
                dlg.show()
                wv.loadUrl(url)

                val watchdog = object : Runnable {
                    override fun run() {
                        if (resolved.get()) return
                        val token = UnifiedCFState.extractClearanceToken(cookies.getCookie("https://$host"))
                        if (token.isNotEmpty()) {
                            finish(true)
                            return
                        }
                        handler.postDelayed(this, 1000L)
                    }
                }
                handler.postDelayed(watchdog, 1000L)
                handler.postDelayed({ finish(false) }, 60_000L)

            } catch (e: Exception) { 
                finish(false) 
            }
        }
    }

    private fun simulateTouchTap(web: WebView, handler: Handler, x: Float, y: Float) {
        runCatching {
            val downTime = SystemClock.uptimeMillis()
            val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
            val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1.0f; size = 1.0f })
            
            web.dispatchTouchEvent(MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, 1, props, coords, 0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0))
            
            handler.postDelayed({
                coords[0].x += 2f
                coords[0].y += 2f
                web.dispatchTouchEvent(MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, 1, props, coords, 0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0))
            }, 30L)
            
            handler.postDelayed({
                web.dispatchTouchEvent(MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 1, props, coords, 0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0))
            }, 80L)
        }
    }
}
