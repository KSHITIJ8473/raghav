package com.play4u

import android.util.Base64
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import java.net.URLEncoder
import java.security.MessageDigest

object Play4uApi {

    private const val TAG = "Play4u"

    @Volatile
    var MAIN_URL = "https://play4u.org"
        private set

    private const val SEAL_PREFIX = "pa!~"
    private const val DEFAULT_SEAL_KEY = "pa4u-stream-seal-v1"

    private const val LOCK_SALT =
        "f7329be5140bfa12d1865b74cb5b39a310bf83344e86a977dce89065d549f926"

    private val lockMapper = ObjectMapper()

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/157.0.0.0 Safari/537.36"

    suspend fun refreshDomain() {
        FirebaseDomainHelper.getDomain("play4u")
            ?.takeIf { it.contains("play4u") }
            ?.let { MAIN_URL = it.trimEnd('/') }
    }

    val browserHeaders: Map<String, String>
        get() = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "text/html,application/json;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9",
            "Referer" to "$MAIN_URL/"
        )

    val streamHeaders: Map<String, String>
        get() = mapOf(
            "Referer" to "$MAIN_URL/",
            "Origin" to MAIN_URL
        )

    fun unseal(value: String?, key: String = DEFAULT_SEAL_KEY): String {
        if (value.isNullOrBlank()) return ""
        if (!value.startsWith(SEAL_PREFIX)) return value
        var b64 = value.substring(SEAL_PREFIX.length)
            .replace("-", "+")
            .replace("_", "/")
        when (b64.length % 4) {
            1 -> return ""
            2 -> b64 += "=="
            3 -> b64 += "="
        }
        return try {
            val raw = Base64.decode(b64, Base64.NO_WRAP)
            val kb = key.toByteArray(Charsets.UTF_8)
            val out = StringBuilder(raw.size)
            for (i in raw.indices) {
                out.append(((raw[i].toInt() and 0xFF) xor (kb[i % kb.size].toInt() and 0xFF)).toChar())
            }
            val text = out.toString()

            if (text.isEmpty() || text.any { it < ' ' || it > '~' }) "" else text
        } catch (e: IllegalArgumentException) {
            Log.d(TAG, "unseal: ${e.message}")
            ""
        }
    }

    private val SEAL_KEY_PATTERN = Regex("""window\.__PA_SEAL_KEY__\s*=\s*"([^"]*)"""")

    fun sealKeyOf(html: String): String =
        SEAL_KEY_PATTERN.find(html)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            ?: DEFAULT_SEAL_KEY

    fun urlEncode(s: String): String = URLEncoder.encode(s, "UTF-8")

    suspend fun page(path: String): String? {
        val target = if (path.startsWith("http")) path else "$MAIN_URL$path"
        return try {
            val res = app.get(target, headers = browserHeaders, timeout = 25L)
            if (res.isSuccessful) res.text else null
        } catch (e: Exception) {
            Log.d(TAG, "page $target: ${e.message}")
            null
        }
    }

    suspend fun search(
        query: String?,
        page: Int,
        perPage: Int = 24,
        type: String? = null,
        genre: String? = null,
        industry: String? = null,
        lang: String? = null
    ): SearchPage? {
        val url = buildString {
            append("$MAIN_URL/api/search.php?q=")
            append(urlEncode(query ?: ""))
            append("&page=")
            append(page.coerceAtLeast(1))
            append("&per_page=")
            append(perPage)
            type?.let { append("&type=").append(it) }
            genre?.let { append("&genre=").append(it) }
            industry?.let { append("&industry=").append(it) }
            lang?.let { append("&lang=").append(it) }
        }
        return try {
            val res = app.get(url, headers = browserHeaders, timeout = 20L)
            if (!res.isSuccessful) return null
            parseJson<SearchPage>(res.text)
        } catch (e: Exception) {
            Log.d(TAG, "search: ${e.message}")
            null
        }
    }

    fun extractVar(html: String, name: String): String? {
        val marker = "window.$name = "
        val at = html.indexOf(marker)
        if (at < 0) return null
        var start = html.indexOf('=', at) + 1
        while (start < html.length && html[start].isWhitespace()) start++
        if (start >= html.length || html[start] != '{') return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until html.length) {
            val c = html[i]
            if (escaped) {
                escaped = false
                continue
            }
            when (c) {
                '\\' -> escaped = true
                '"' -> inString = !inString
                '{', '[' -> if (!inString) depth++
                '}', ']' -> if (!inString) {
                    depth--
                    if (depth == 0) return html.substring(start, i + 1)
                }
            }
        }
        return null
    }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun hexToBytes(hex: String?): ByteArray? {
        val text = hex?.trim() ?: return null
        if (text.isEmpty() || text.length % 2 != 0) return null
        return try {
            ByteArray(text.length / 2) { i -> text.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } catch (e: NumberFormatException) {
            null
        }
    }

    private fun solveLock(box: LockBox): Int? {
        val prefix = (box.s ?: return null).toByteArray(Charsets.UTF_8)
        val target = hexToBytes(box.c) ?: return null
        val limit = box.m ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(prefix.size + 10)
        prefix.copyInto(buffer)
        for (n in 0..limit) {
            val length = prefix.size + writeDecimal(buffer, prefix.size, n)
            digest.update(buffer, 0, length)
            if (digest.digest().contentEquals(target)) return n
        }
        return null
    }

    private fun writeDecimal(buffer: ByteArray, offset: Int, value: Int): Int {
        if (value == 0) {
            buffer[offset] = '0'.code.toByte()
            return 1
        }
        var digits = 0
        var probe = value
        while (probe > 0) {
            digits++
            probe /= 10
        }
        var rest = value
        for (i in digits - 1 downTo 0) {
            buffer[offset + i] = ('0'.code + rest % 10).toByte()
            rest /= 10
        }
        return digits
    }

    private fun readTree(json: String): JsonNode? = try {
        lockMapper.readTree(json)
    } catch (e: Exception) {
        Log.d(TAG, "json: ${e.message}")
        null
    }

    fun unlock(box: LockBox?): List<Pair<List<JsonNode>, JsonNode>> {
        if (box == null || box.v != 2) return emptyList()
        val solution = solveLock(box) ?: return emptyList()
        val encoded = box.b ?: return emptyList()
        val data = try {
            java.util.Base64.getDecoder().decode(encoded)
        } catch (e: IllegalArgumentException) {
            Log.d(TAG, "payload: ${e.message}")
            return emptyList()
        }
        val key = sha256("${box.s}:$solution:$LOCK_SALT".toByteArray(Charsets.UTF_8))
        val plain = ByteArray(data.size)
        var block = 0
        while (block * 32 < data.size) {
            val index = ByteArray(4) { i -> (block ushr (24 - i * 8)).toByte() }
            val mask = sha256(key + index)
            for (i in 0 until 32) {
                val at = block * 32 + i
                if (at >= data.size) break
                plain[at] = (data[at].toInt() xor mask[i].toInt()).toByte()
            }
            block++
        }
        var end = plain.size
        while (end > 0 && plain[end - 1].toInt() == 0) end--
        val tree = readTree(String(plain, 0, end, Charsets.UTF_8)) as? ArrayNode ?: return emptyList()
        return tree.mapNotNull { entry ->
            if (entry !is ArrayNode || entry.size() != 2 || !entry[0].isArray) return@mapNotNull null
            entry[0].toList() to entry[1]
        }
    }

    private fun child(node: JsonNode, step: JsonNode, next: JsonNode): JsonNode? {
        if (node is ObjectNode) {
            val name = step.asText()
            val existing = node.get(name)
            if (existing != null && !existing.isNull) return existing
            val created: JsonNode =
                if (next.isNumber) lockMapper.createArrayNode() else lockMapper.createObjectNode()
            node.set<JsonNode>(name, created)
            return created
        }
        if (node is ArrayNode) {
            val index = step.asInt()
            while (node.size() <= index) node.addNull()
            val existing = node.get(index)
            if (existing != null && !existing.isNull) return existing
            val created: JsonNode =
                if (next.isNumber) lockMapper.createArrayNode() else lockMapper.createObjectNode()
            node.set(index, created)
            return created
        }
        return null
    }

    fun applyPatches(
        json: String,
        patches: List<Pair<List<JsonNode>, JsonNode>>,
        root: String
    ): String {
        if (patches.isEmpty()) return json
        val tree = readTree(json) ?: return json
        for ((path, value) in patches) {
            if (path.isEmpty() || path[0].asText() != root) continue
            var node: JsonNode? = tree
            for (i in 1 until path.size - 1) {
                node = child(node ?: break, path[i], path[i + 1])
            }
            when (val target = node) {
                is ObjectNode -> target.set<JsonNode>(path.last().asText(), value)
                is ArrayNode -> {
                    val index = path.last().asInt()
                    while (target.size() <= index) target.addNull()
                    target.set(index, value)
                }
                else -> {}
            }
        }
        return lockMapper.writeValueAsString(tree)
    }

    data class Unlocked(val play: PlayPayload?, val series: SeriesPayload?)

    private inline fun <reified T : Any> parseOrNull(json: String): T? = try {
        parseJson<T>(json)
    } catch (e: Exception) {
        Log.d(TAG, "parse: ${e.message}")
        null
    }

    fun unlockedVars(html: String): Unlocked {
        val playJson = extractVar(html, "__PA_PLAY__")
        val seriesJson = extractVar(html, "__PA_SERIES__")
        val rawPlay = playJson?.let { parseOrNull<PlayPayload>(it) }
        val patches = unlock(rawPlay?.k)
        val play = playJson?.let { parseOrNull<PlayPayload>(applyPatches(it, patches, "p")) }
        val series = seriesJson?.let { parseOrNull<SeriesPayload>(applyPatches(it, patches, "c")) }
        return Unlocked(play, series)
    }
}
