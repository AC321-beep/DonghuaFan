package com.donghuaaggregator

import android.content.Context
import androidx.preference.PreferenceDataStore
import androidx.preference.SwitchPreferenceCompat
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DonghuaAggregatorPlugin : Plugin() {

    override fun load(context: Context) {
        registerMainAPI(DonghuaAggregator())

        // Build the Extension Settings menu
        this.registerSettings(context) {
            
            // Providers arranged in alphabetical order
            val allSources = listOf(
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
            
            // Specify which providers should be ON by default on a fresh install
            val defaultEnabledSources = setOf(
                "Anime4i", 
                "AnimeKhor", 
                "AnimeXin", 
                "Donghuafun (4K)", 
                "DonghuaStream"
            )

            allSources.forEach { sourceName ->
                val pref = SwitchPreferenceCompat(context).apply {
                    key = "enable_source_$sourceName"
                    title = "Enable $sourceName"
                    setDefaultValue(defaultEnabledSources.contains(sourceName))
                }
                
                // Read and write directly to the SharedPreferences file checked by DonghuaAggregator.kt
                pref.preferenceDataStore = object : PreferenceDataStore() {
                    val sharedPrefs = context.getSharedPreferences("donghua_sources_prefs", Context.MODE_PRIVATE)
                    
                    override fun putBoolean(key: String, value: Boolean) {
                        sharedPrefs.edit().putBoolean(key, value).apply()
                    }
                    
                    override fun getBoolean(key: String, defValue: Boolean): Boolean {
                        return sharedPrefs.getBoolean(key, defValue)
                    }
                }
                
                screen.addPreference(pref)
            }
        }
    }
}
