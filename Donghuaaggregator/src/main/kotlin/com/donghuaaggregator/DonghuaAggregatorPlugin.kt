package com.donghuaaggregator

import android.app.AlertDialog
import android.content.Context
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@CloudstreamPlugin
class DonghuaAggregatorPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(DonghuaAggregator())

        openSettings = {
            val activity = CommonActivity.activity
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                
                val providerNames = arrayOf(
                    "Anime4i", "AnimeKhor", "AnimeXin", "Donghuafun (4K)", 
                    "DonghuaStream", "DonghuaWorld", "Dongsub", 
                    "LMANIME", "Lucifer Donghua", "NarulDonghua"
                )
                val options = providerNames + "🔧 [DEBUG] Enable Verbose Logging"

                val prefs = context.getSharedPreferences("donghua_sources_prefs", Context.MODE_PRIVATE)
                val checkedStates = BooleanArray(options.size)
                
                val defaultEnabled = setOf("AnimeXin", "AnimeKhor", "Anime4i", "DonghuaStream", "Donghuafun (4K)")

                // Load Providers
                for (i in providerNames.indices) {
                    checkedStates[i] = prefs.getBoolean("enable_source_${providerNames[i]}", defaultEnabled.contains(providerNames[i]))
                }
                // Load Verbose Logging
                checkedStates[providerNames.size] = prefs.getBoolean("enable_verbose_logging", false)

                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    
                    AlertDialog.Builder(activity)
                        .setTitle("Aggregator Settings")
                        .setMultiChoiceItems(options, checkedStates) { _, which, isChecked ->
                            checkedStates[which] = isChecked
                        }
                        .setPositiveButton("Save") { _, _ ->
                            val editor = prefs.edit()
                            var changed = false
                            
                            for (i in providerNames.indices) {
                                val sourceName = providerNames[i]
                                val wasEnabled = prefs.getBoolean("enable_source_$sourceName", defaultEnabled.contains(sourceName))
                                val isNowEnabled = checkedStates[i]
                                
                                if (wasEnabled != isNowEnabled) {
                                    editor.putBoolean("enable_source_$sourceName", isNowEnabled)
                                    changed = true
                                }
                            }
                            
                            val wasVerbose = prefs.getBoolean("enable_verbose_logging", false)
                            if (wasVerbose != checkedStates[providerNames.size]) {
                                editor.putBoolean("enable_verbose_logging", checkedStates[providerNames.size])
                                changed = true
                            }
                            
                            if (changed) {
                                editor.apply()
                                Toast.makeText(activity, "Settings saved! Please reload the page.", Toast.LENGTH_LONG).show()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .setNeutralButton("Clear Cookies") { _, _ ->
                            CoroutineScope(Dispatchers.IO).launch {
                                android.webkit.CookieManager.getInstance().removeAllCookies(null)
                                android.webkit.CookieManager.getInstance().flush()
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(activity, "Cloudflare Cookies Cleared!", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                        .show()
                }
            } else {
                Toast.makeText(context, "Cannot open settings right now", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
