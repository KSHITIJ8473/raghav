package com.hdhub4u

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class HDHub4uPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(HDHub4uProvider())
    }
}
