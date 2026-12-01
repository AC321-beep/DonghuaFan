package com.donghuaaggregator

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

object Store {
    private const val FILE = "donghua_aggregator"
    private const val POS_TTL = 30L * 24 * 60 * 60 * 1000
    private const val NEG_TTL = 6L * 60 * 60 * 1000

    @Volatile private var p: SharedPreferences? = null

    fun init(ctx: Context) {
        if (p == null) p = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }

    // ---- AniList ID -> scraper mapping ----

    fun getMapping(id: Int): ResolvedSource? {
        val raw = p?.getString("map:$id", null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            if (System.currentTimeMillis() - o.getLong("ts") > POS_TTL) {
                p?.edit()?.remove("map:$id")?.apply(); return null
            }
            ResolvedSource(
                o.getString("sid"), o.getString("url"),
                o.optString("title"), o.optDouble("score", 1.0).toFloat()
            )
        }.getOrNull()
    }

    fun putMapping(id: Int, s: ResolvedSource) {
        val o = JSONObject().apply {
            put("sid", s.scraperId); put("url", s.url); put("title", s.matchedTitle)
            put("score", s.score.toDouble()); put("ts", System.currentTimeMillis())
        }
        p?.edit()?.putString("map:$id", o.toString())?.apply()
    }

    fun clearMapping(id: Int) { p?.edit()?.remove("map:$id")?.apply() }

    // ---- Negative cache: don't re-search 6 sites on every tap ----

    fun isMissing(id: Int): Boolean {
        val ts = p?.getLong("miss:$id", 0L) ?: return false
        if (System.currentTimeMillis() - ts > NEG_TTL) {
            p?.edit()?.remove("miss:$id")?.apply(); return false
        }
        return true
    }

    fun markMissing(id: Int) { p?.edit()?.putLong("miss:$id", System.currentTimeMillis())?.apply() }
    fun clearMissing(id: Int) { p?.edit()?.remove("miss:$id")?.apply() }

    // ---- CF persistence (consumed by Cloudflare.kt) ----

    fun saveCookie(host: String, c: String) { p?.edit()?.putString("ck:$host", c)?.apply() }
    fun cookie(host: String): String = p?.getString("ck:$host", "").orEmpty()
    fun saveUa(ua: String) { p?.edit()?.putString("ua", ua)?.apply() }
    fun ua(): String = p?.getString("ua", "").orEmpty()
}
