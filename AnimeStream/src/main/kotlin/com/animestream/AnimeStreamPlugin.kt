package com.animestream

import android.content.Context
import com.animestream.settings.SourceSettingsFragment
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AnimeStreamPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AnimeStreamProvider())

        this.openSettings = { ctx ->
            (ctx as? androidx.appcompat.app.AppCompatActivity)?.let { activity ->
                SourceSettingsFragment().show(activity.supportFragmentManager, "AnimeStreamSources")
            }
        }
    }
}
