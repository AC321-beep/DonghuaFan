package com.donghua

import android.app.AlertDialog
import android.content.Context
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DonghuaPlugin : Plugin() {
    override fun load(context: Context) {
        // Initialize shared components
        DhLog.init(context)
        DhPrefs.init(context)
        DhCf.init(context)

        // Register scrapers (Generic WP + MacCMS)
        ScraperSpecs.all().forEach { DhRegistry.register(GenericWpScraper(it)) }
        DhRegistry.register(MacCmsScraper(ScraperSpecs.DONGHUAFUN))

        // Register main provider & extractors
        registerMainAPI(DonghuaProvider())
        ALL_EXTRACTORS.forEach { registerExtractorAPI(it) }

        // Settings dialog with multi-sub info & verbose logging toggle
        openSettings = { ctx ->
            val pad = (20 * ctx.resources.displayMetrics.density).toInt()
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
            }

            // Verbose logging switch (mirrors Animexin pattern)
            box.addView(Switch(ctx).apply {
                text = "Enable Verbose Logcat Logging"
                isChecked = DhLog.verbose
                setOnCheckedChangeListener { _, v -> DhLog.setVerbose(ctx, v) }
            })

            // Multi-sub description & active sources info
            box.addView(TextView(ctx).apply {
                text = "Watch Chinese Donghua & Anime with Multi-Sub — English, Indo, Portuguese, Bengali, Spanish, Thai, Turkish & Vietnamese.\n\n" +
                    "Active Sources: ${DhRegistry.all().joinToString { it.displayName }}\n\n" +
                    "Logs under tag 'Donghua/'. Clear mappings if episodes stop loading after site redesigns."
                textSize = 12f
                setPadding(0, pad / 2, 0, 0)
            })

            AlertDialog.Builder(ctx)
                .setTitle("Donghua Aggregator")
                .setView(box)
                .setNeutralButton("Clear Mappings") { _, _ -> DhPrefs.clearAllMappings() }
                .setPositiveButton("Done", null)
                .show()
        }
    }
}
