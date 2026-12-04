package com.donghuaaggregator

import android.app.AlertDialog
import android.content.Context
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DonghuaAggregatorPlugin : Plugin() {
    override fun load(context: Context) {
        // Register the aggregator exactly once on boot
        registerMainAPI(DonghuaAggregator())

        openSettings = {
            val activity = CommonActivity.activity
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                
                // Alphabetical list of your 10 providers
                val providerNames = arrayOf(
                    "Anime4i",
                    "AnimeKhor",
                    "AnimeXin",
                    "Donghuafun (4K)",
                    "DonghuaStream",
                    "DonghuaWorld",
                    "Dongsub",
                    "LMANIME",
                    "Lucifer Donghua",
                    "NarulDonghua"
                )

                val prefs = context.getSharedPreferences("donghua_sources_prefs", Context.MODE_PRIVATE)
                val checkedStates = BooleanArray(providerNames.size)
                
                // Defaults for a fresh install (true for the 5 you requested, false for the rest)
                val defaultEnabled = setOf("AnimeXin", "AnimeKhor", "Anime4i", "DonghuaStream", "Donghuafun (4K)")

                // Load current states
                for (i in providerNames.indices) {
                    checkedStates[i] = prefs.getBoolean("enable_source_${providerNames[i]}", defaultEnabled.contains(providerNames[i]))
                }

                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    
                    AlertDialog.Builder(activity)
                        .setTitle("Enable Donghua Providers")
                        .setMultiChoiceItems(providerNames, checkedStates) { _, which, isChecked ->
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
                            
                            if (changed) {
                                editor.apply()
                                Toast.makeText(activity, "Providers updated! Please reload the Home Page.", Toast.LENGTH_LONG).show()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            } else {
                Toast.makeText(context, "Cannot open settings right now", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
