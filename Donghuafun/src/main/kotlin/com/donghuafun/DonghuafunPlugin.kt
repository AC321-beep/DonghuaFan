package com.donghuafun

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class DonghuafunPlugin : Plugin() {
    override fun load(context: Context) {
        // Register your provider
        registerMainAPI(DonghuaFunProvider())
        
        // Register all available extractors locally so CloudStream can intercept 
        // global unmapped requests without dropping payload traces.
        registerExtractorAPI(DonghuaFunExtractor())
        registerExtractorAPI(GanjingWorld())
        registerExtractorAPI(Rumble())
    }
}
