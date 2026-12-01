package com.donghuaaggregator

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
        DhLog.init(context)
        DhPrefs.init(context)
        DhCf.init(context)

        ScraperSpecs.all().forEach { DhRegistry.register(GenericWpScraper(it)) }
        DhRegistry.register(MacCmsScraper(ScraperSpecs.DONGHUAFUN))

        registerMainAPI(DonghuaProvider())
        ALL_EXTRACTORS.forEach { registerExtractorAPI(it) }

        openSettings = { ctx ->
            val pad = (20 * ctx.resources.displayMetrics.density).toInt()
            val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
            box.addView(Switch(ctx).apply {
                text = "Enable Verbose Logcat Logging"
                isChecked = DhLog.verbose
                setOnCheckedChangeListener { _, v -> DhLog.setVerbose(ctx, v) }
            })
            box.addView(TextView(ctx).apply {
                text = "Watch Chinese Donghua & Anime with Multi-Sub.\n\nActive Sources: ${DhRegistry.all().joinToString { it.displayName }}\n\nLogs under tag 'DonghuaAggregator/'. Clear mappings if episodes stop loading after site redesigns."
                textSize = 12f; setPadding(0, pad / 2, 0, 0)
            })
            AlertDialog.Builder(ctx).setTitle("Donghua Aggregator").setView(box)
                .setNeutralButton("Clear Mappings") { _, _ -> DhPrefs.clearAllMappings() }
                .setPositiveButton("Done", null).show()
        }
    }
}
