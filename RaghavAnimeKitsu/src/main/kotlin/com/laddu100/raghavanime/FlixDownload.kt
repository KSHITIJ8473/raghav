package com.laddu100.raghavanime

import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson

object FlixDownload {

    private const val TAG = "FlixDownload"

    const val BASE = "https://flixcloud.cc"
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    class File(
        val url: String,
        val quality: Int?,
        val size: String?,
        val headers: Map<String, String>
    )

    private class Page(
        val fileId: String,
        val base: String,
        val token: String,
        val disabled: Boolean,
        val quality: Int?,
        val size: String?
    )

    private const val PAGE_TIMEOUT = 15L
    private const val DEFAULT_PROBE_TIMEOUT = 3L

    private val statusRegex = Regex(""""status":"(\w+)"""")
    private val qualityRegex = Regex("""(\d{3,4})p""")

    private fun headers(): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to "$BASE/",
        "Accept" to "*/*"
    )

    private fun parsePage(body: String): Page? {
        val root = try {
            parseJson<Map<String, Any?>>(body)
        } catch (_: Exception) {
            return null
        }
        val nodes = root["nodes"] as? List<*> ?: return null
        val data = (nodes.getOrNull(1) as? Map<*, *>)?.get("data") as? List<*> ?: return null
        val slots = data.getOrNull(0) as? Map<*, *> ?: return null
        val videoSlots = slot(data, slots, "video") as? Map<*, *> ?: return null
        val downloadSlots = slot(data, slots, "download") as? Map<*, *> ?: return null
        val fileId = slot(data, videoSlots, "fileId") as? String ?: return null
        val base = (slot(data, downloadSlots, "base") as? String)?.takeIf { it.startsWith("https://") } ?: BASE
        val token = slot(data, downloadSlots, "token") as? String ?: return null
        val disabled = slot(data, downloadSlots, "disabled") == true
        val resolution = slot(data, videoSlots, "resolution") as? String
        val size = slot(data, videoSlots, "sizeHuman") as? String
        return Page(fileId, base, token, disabled, qualityRegex.find(resolution ?: "")?.groupValues?.get(1)?.toIntOrNull(), size)
    }

    private fun slot(data: List<*>, slots: Map<*, *>, key: String): Any? {
        val index = (slots[key] as? Number)?.toInt() ?: return null
        return data.getOrNull(index)
    }

    suspend fun resolve(embedId: String, variant: Int, probeTimeout: Long = DEFAULT_PROBE_TIMEOUT): File? {
        val headers = headers()
        val info = try {
            val page = app.get("$BASE/d/$embedId/__data.json?v=$variant", headers = headers, timeout = PAGE_TIMEOUT)
            if (!page.isSuccessful) null else parsePage(page.text)
        } catch (e: Exception) {
            Log.d(TAG, "embed request failed: ${e.javaClass.simpleName}")
            null
        } ?: return null
        if (info.disabled) return null

        probeBuildState(info, headers, probeTimeout)

        return File(
            url = "${info.base}/download/${info.fileId}?token=${info.token}",
            quality = info.quality,
            size = info.size,
            headers = headers - "Accept"
        )
    }

    // the progress request also kicks off the server-side build, so a short
    // probe is enough and the deterministic download link is returned right away
    private suspend fun probeBuildState(info: Page, headers: Map<String, String>, probeTimeout: Long) {
        val state = try {
            val progress = app.get(
                "${info.base}/download/${info.fileId}/progress?token=${info.token}",
                headers = headers,
                timeout = probeTimeout
            )
            if (!progress.isSuccessful) null
            else statusRegex.findAll(progress.text).lastOrNull()?.groupValues?.get(1)
        } catch (e: Exception) {
            Log.d(TAG, "progress probe stopped early: ${e.javaClass.simpleName}")
            null
        }
        Log.d(TAG, "build state: $state")
    }
}
