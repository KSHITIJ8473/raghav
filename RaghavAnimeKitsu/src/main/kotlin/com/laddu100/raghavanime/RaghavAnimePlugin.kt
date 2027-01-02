package com.laddu100.raghavanime

import android.content.Context
import com.lagradost.api.Log
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import kotlinx.coroutines.launch

@CloudstreamPlugin
class RaghavAnimePlugin : Plugin() {
    override fun load(context: Context) {

        RaghavAniChanWeb.init(context)

        val api = RaghavAnime()
        registerMainAPI(api)
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching { api.warmHome() }.onFailure {
                Log.d("RaghavAnimePlugin", "home warmup failed: ${it.javaClass.simpleName}")
            }
        }

        registerExtractorAPI(MiruroMegaPlay())
        registerExtractorAPI(MiruroVidWish())
        registerExtractorAPI(VidTubeExtractor())

        registerExtractorAPI(AniWavesEchoVideo())
        registerExtractorAPI(AniWavesFilemoon())
        registerExtractorAPI(AniWavesMyVidPlay())

        registerExtractorAPI(KwikExtractor())

        this.openSettings = { ctx ->
            try {
                RaghavAnimeSettings.show(ctx)
            } catch (e: Exception) {
                Log.d("RaghavAnimePlugin", "settings open failed: ${e.javaClass.simpleName}")
            }
        }
    }
}
