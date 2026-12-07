package com.donghuafun

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context
import android.util.Log

@CloudstreamPlugin
class DonghuafunPlugin : Plugin() {
    
    companion object {
        // =========================================================
        // VERBOSE LOGGING TOGGLE
        // Change to false to mute all debugging logs before release
        // =========================================================
        var VERBOSE_LOGGING = true

        fun dLog(tag: String, msg: String) {
            if (VERBOSE_LOGGING) Log.d(tag, msg)
        }

        fun eLog(tag: String, msg: String, e: Exception? = null) {
            if (VERBOSE_LOGGING) {
                if (e != null) Log.e(tag, msg, e) else Log.e(tag, msg)
            }
        }

        fun wLog(tag: String, msg: String) {
            if (VERBOSE_LOGGING) Log.w(tag, msg)
        }
    }

    override fun load(context: Context) {
        // Register your provider
        registerMainAPI(DonghuaFunProvider())
        
        // Register all available extractors locally
        registerExtractorAPI(DonghuaFunExtractor())
        registerExtractorAPI(GanjingWorld())
        registerExtractorAPI(Rumble())
    }
}
