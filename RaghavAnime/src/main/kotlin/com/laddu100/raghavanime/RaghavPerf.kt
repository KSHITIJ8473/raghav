package com.laddu100.raghavanime

import android.app.ActivityManager
import android.content.Context
import com.lagradost.api.Log
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

object RaghavPerf {

    private const val TAG = "RaghavPerf"

    enum class DeviceProfile {
        LOW_END, MID_RANGE, HIGH_END
    }

    @Volatile
    private var cachedProfile: DeviceProfile? = null

    fun profile(): DeviceProfile {
        cachedProfile?.let { return it }
        val cores = Runtime.getRuntime().availableProcessors()
        val ramMb = runCatching {
            val am = CommonActivity.activity
                ?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return@runCatching 0L
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            info.totalMem / (1024L * 1024L)
        }.getOrDefault(0L)
        val p = when {
            (ramMb > 0 && ramMb < 2048) || cores < 4 -> DeviceProfile.LOW_END
            (ramMb > 0 && ramMb < 4096) || cores < 6 -> DeviceProfile.MID_RANGE
            else -> DeviceProfile.HIGH_END
        }
        cachedProfile = p
        return p
    }

    private const val USER_CONCURRENCY_KEY = "raghavanime_source_concurrency"
    fun setUserConcurrency(value: Int) {
        try {
            setKey(USER_CONCURRENCY_KEY, value.coerceIn(0, 40))
        } catch (_: Exception) {}
    }

    fun userConcurrency(): Int? {
        val saved = try {
            getKey<Int>(USER_CONCURRENCY_KEY) ?: 0
        } catch (_: Exception) {
            0
        }
        return if (saved in 6..40) saved else null
    }
    fun sourceConcurrency(): Int = userConcurrency() ?: when (profile()) {
        DeviceProfile.LOW_END -> 10
        DeviceProfile.MID_RANGE -> 10
        DeviceProfile.HIGH_END -> 16
    }

    fun prefetchConcurrency(): Int = when (profile()) {
        DeviceProfile.LOW_END -> 2
        DeviceProfile.MID_RANGE -> 4
        DeviceProfile.HIGH_END -> 6
    }

    private val backgroundDepth = AtomicInteger()

    fun isBackgroundWork(): Boolean = backgroundDepth.get() > 0

    suspend fun <T> inBackground(block: suspend () -> T): T {
        backgroundDepth.incrementAndGet()
        try {
            return block()
        } finally {
            backgroundDepth.decrementAndGet()
        }
    }

    fun allowsWebViewWarmup(): Boolean = profile() != DeviceProfile.LOW_END

    suspend fun runLimitedAsync(concurrency: Int, tasks: List<suspend () -> Unit>) {
        if (tasks.isEmpty()) return
        if (tasks.size == 1) {
            tasks.first().invoke()
            return
        }
        val gate = Semaphore(concurrency.coerceAtLeast(1))
        coroutineScope {
            tasks.map { task ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        try {
                            task()
                        } catch (c: CancellationException) {
                            throw c
                        } catch (e: Throwable) {
                            Log.d(TAG, "source task failed: ${e.javaClass.simpleName}")
                        }
                    }
                }
            }.awaitAll()
        }
    }
    private val webViewGate by lazy {
        Semaphore(2)
    }

    suspend fun <T> withWebView(block: suspend () -> T): T {
        webViewGate.acquire()
        try {
            return block()
        } finally {
            webViewGate.release()
        }
    }
}

object RaghavSourceStats {

    private const val TAG = "RaghavSourceStats"
    private const val PREFS = "raghavanime_perf"
    private const val KEY_PREFIX = "source_stats_"
    private const val PERSIST_DEBOUNCE_MS = 5_000L

    private class Stat {
        var success = 0
        var fail = 0
        var totalMs = 0L
    }

    private val stats = ConcurrentHashMap<String, Stat>()
    private val lock = Any()

    @Volatile
    private var loaded = false

    // writes are coalesced onto one background thread so a burst of
    // completions does not rewrite the prefs file for every single source
    private val persistExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "raghavanime-stats").apply { isDaemon = true }
    }

    @Volatile
    private var persistPending = false

    private fun prefs() = CommonActivity.activity?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val saved = runCatching { prefs()?.all }.getOrNull()
            if (saved != null) {
                for ((key, value) in saved) {
                    if (!key.startsWith(KEY_PREFIX) || value !is String) continue
                    val parts = value.split(",")
                    if (parts.size < 3) continue
                    val s = Stat()
                    s.success = parts[0].toIntOrNull() ?: 0
                    s.fail = parts[1].toIntOrNull() ?: 0
                    s.totalMs = parts[2].toLongOrNull() ?: 0L
                    stats[key.removePrefix(KEY_PREFIX)] = s
                }
            }
            loaded = true
        }
    }

    private fun persist() {
        val p = prefs() ?: return
        val editor = p.edit()
        synchronized(lock) {
            for ((name, s) in stats) {
                editor.putString(KEY_PREFIX + name, "${s.success},${s.fail},${s.totalMs}")
            }
        }
        editor.apply()
    }

    private fun schedulePersist() {
        if (persistPending) return
        persistPending = true
        try {
            persistExecutor.schedule({
                persistPending = false
                try {
                    persist()
                } catch (e: Exception) {
                    Log.e(TAG, "stats persist failed: ${e.javaClass.simpleName}")
                }
            }, PERSIST_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            persistPending = false
            Log.e(TAG, "stats persist scheduling failed: ${e.javaClass.simpleName}")
        }
    }

    fun record(source: String, success: Boolean, durationMs: Long) {
        ensureLoaded()
        synchronized(lock) {
            val s = stats.getOrPut(source) { Stat() }
            if (success) {
                s.success++
                s.totalMs += durationMs
                // one good run clears old failures so a source is never
                // parked at the back of the queue forever
                s.fail = 0
            } else {
                s.fail++
            }
        }
        schedulePersist()
    }

    fun priority(source: String): Double {
        ensureLoaded()
        val s = stats[source] ?: return 0.0
        val runs = s.success + s.fail
        if (runs <= 0) return 0.0
        val successRate = s.success.toDouble() / runs
        val avgSec = if (s.success > 0) s.totalMs / s.success / 1000.0 else 0.0
        // a slow but working source loses at most a fixed slice of score,
        // keeping it ahead of sources that outright fail
        return successRate * 100.0 - avgSec.coerceAtMost(10.0)
    }
}
