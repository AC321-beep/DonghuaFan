package com.donghua

import android.app.AlertDialog
import android.content.Context
import android.util.Log
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import com.donghua.scrapers.ScraperSpecs
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

object DhLog {
    @Volatile var verbose: Boolean = false
    private const val TAG = "Donghua"

    fun init(ctx: Context) {
        verbose = ctx.getSharedPreferences("donghua_settings", Context.MODE_PRIVATE)
            .getBoolean("verbose", false)
    }

    fun setVerbose(ctx: Context, on: Boolean) {
        verbose = on
        ctx.getSharedPreferences("donghua_settings", Context.MODE_PRIVATE)
            .edit().putBoolean("verbose", on).apply()
    }

    inline fun d(tag: String, msg: () -> String) { if (verbose) Log.d("$TAG/$tag", msg()) }
    fun i(tag: String, msg: String) { Log.i("$TAG/$tag", msg) }
    fun e(tag: String, msg: String, t: Throwable? = null) {
        if (t != null) Log.e("$TAG/$tag", msg, t) else Log.e("$TAG/$tag", msg)
    }
}

@CloudstreamPlugin
class DonghuaPlugin : Plugin() {
    override fun load(context: Context) {
        DhLog.init(context)
        DhPrefs.init(context)
        DhCf.init(context)

        // Register every site from the config table. Adding site #7 = one row in ScraperSpecs.
        ScraperSpecs.all().forEach { DhRegistry.register(GenericWpScraper(it)) }
        DhRegistry.register(MacCmsScraper(ScraperSpecs.DONGHUAFUN))

        registerMainAPI(DonghuaProvider())

        // Extractors — your existing Extractors.kt, package renamed.
        registerExtractorAPI(Rumble())
        registerExtractorAPI(AllsubRumble())
        registerExtractorAPI(Odysee())
        registerExtractorAPI(MegaNz())
        registerExtractorAPI(OkRu())
        registerExtractorAPI(Dtube())
        registerExtractorAPI(Vtbe())
        registerExtractorAPI(Waaw())
        registerExtractorAPI(Wishfast())
        registerExtractorAPI(FileMoonSx())
        registerExtractorAPI(DailymotionCustom())

        openSettings = { ctx ->
            val pad = (20 * ctx.resources.displayMetrics.density).toInt()
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
            }
            box.addView(Switch(ctx).apply {
                text = "Verbose logcat logging"
                isChecked = DhLog.verbose
                setOnCheckedChangeListener { _, v -> DhLog.setVerbose(ctx, v) }
            })
            box.addView(TextView(ctx).apply {
                text = "Logs under tag 'Donghua/'.\n\n" +
                    "Active sources: ${DhRegistry.all().joinToString { it.displayName }}\n\n" +
                    "Clear cached title mappings if episodes stop loading after a site redesign."
                textSize = 12f
                setPadding(0, pad / 2, 0, 0)
            })
            AlertDialog.Builder(ctx)
                .setTitle("Donghua Aggregator")
                .setView(box)
                .setNeutralButton("Clear mappings") { _, _ -> DhPrefs.clearAllMappings() }
                .setPositiveButton("Done", null)
                .show()
        }
    }
}
