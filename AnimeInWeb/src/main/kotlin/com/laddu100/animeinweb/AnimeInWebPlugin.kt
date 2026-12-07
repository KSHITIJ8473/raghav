package com.laddu100.animeinweb

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AnimeInWebPlugin : Plugin() {
    override fun load(context: Context) {
        AnimeInWebSettings.init(context)
        registerMainAPI(AnimeInWebProvider())
        openSettings = { ctx ->
            try {
                AnimeInWebSettings.show(ctx)
            } catch (e: Exception) {
                android.util.Log.d("AnimeInWeb", "settings failed to open: ${e.message}")
            }
        }
    }
}
