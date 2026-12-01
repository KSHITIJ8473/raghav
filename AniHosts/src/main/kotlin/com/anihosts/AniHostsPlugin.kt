package com.anihosts

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AniHostsPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AniHostsProvider())
    }
}
