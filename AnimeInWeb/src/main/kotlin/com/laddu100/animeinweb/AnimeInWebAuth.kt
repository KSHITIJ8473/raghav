package com.laddu100.animeinweb

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AnimeInWebLoginRequired(message: String = "Login required. Open AnimeInWeb settings to sign in.") :
    Exception(message)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AnimeInWebTokens(
    val token_type: String? = null,
    val access_token: String? = null,
    val refresh_token: String? = null,
    val expires_in: Long = 0,
    val access_expires_at: Long = 0,
    val refresh_expires_at: Long = 0,
    val session_id: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AnimeInWebAuthUser(
    val id: Any? = null,
    val username: String? = null,
    val email: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AnimeInWebAuthData(
    val user: AnimeInWebAuthUser? = null,
    val tokens: AnimeInWebTokens? = null,
    val registration_required: Boolean? = null,
    val message: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AnimeInWebAuthEnvelope(
    val status: Int = 0,
    val error: Boolean = false,
    val code: String? = null,
    val message: String? = null,
    val data: AnimeInWebAuthData? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AnimeInWebProfileUser(
    val id: Any? = null,
    val username: String? = null,
    val email: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AnimeInWebProfileData(val user: AnimeInWebProfileUser? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AnimeInWebProfileEnvelope(
    val status: Int = 0,
    val error: Boolean = false,
    val data: AnimeInWebProfileData? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AnimeInWebSession(
    val userId: String = "",
    val username: String? = null,
    val accessToken: String = "",
    val refreshToken: String = "",
    val sessionId: String = "",
    val accessExpiresAt: Long = 0,
    val refreshExpiresAt: Long = 0,
    val renewAt: Long = 0
) {
    val valid: Boolean
        get() = accessToken.isNotBlank() && refreshToken.isNotBlank() &&
            sessionId.isNotBlank() && userId.isNotBlank() &&
            refreshExpiresAt > System.currentTimeMillis() / 1000
}

object AnimeInWebAuth {

    const val MAIN_URL = "https://animeinweb.com"
    const val PROXY_SECRET = "animein-secure-proxy-key-123"
    private const val DEVICE_NAME = "ANIMEIN PWA"
    private const val PREFS = "animeinweb_auth"
    private const val KEY_SESSION = "session_v1"

    private val refreshLock = Mutex()

    @Volatile
    private var prefs: SharedPreferences? = null

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        }
    }

    private fun store(): SharedPreferences =
        prefs ?: throw AnimeInWebLoginRequired("AnimeInWeb is not initialized.")

    fun session(): AnimeInWebSession? = try {
        store().getString(KEY_SESSION, null)?.let { parseJson<AnimeInWebSession>(it) }
    } catch (e: Exception) {
        Log.d("AnimeInWeb", "stored session unreadable: ${e.message}")
        null
    }

    fun isLoggedIn(): Boolean = session()?.valid == true

    fun username(): String? = session()?.username

    private fun save(session: AnimeInWebSession) {
        store().edit().putString(KEY_SESSION, session.toJson()).apply()
    }

    fun storeRaw(session: AnimeInWebSession) {
        save(session)
    }

    fun clear() {
        store().edit().remove(KEY_SESSION).apply()
    }

    suspend fun loadProfile(): String? {
        val current = session() ?: return null
        return try {
            val response = app.get(
                "$MAIN_URL/api/proxy/3/2/user/profile/data",
                headers = authHeaders(),
                timeout = 15_000L
            )
            if (!response.isSuccessful) return null
            val envelope = parseJson<AnimeInWebProfileEnvelope>(response.text)
            val username = envelope.data?.user?.username ?: return null
            save(current.copy(username = username))
            username
        } catch (e: Exception) {
            Log.d("AnimeInWeb", "profile fetch failed: ${e.message}")
            null
        }
    }

    private fun baseHeaders(): MutableMap<String, String> = mutableMapOf(
        "x-proxy-secret" to PROXY_SECRET,
        "Accept" to "application/json",
        "User-Agent" to USER_AGENT
    )

    private fun sessionFrom(data: AnimeInWebAuthData, fallbackUser: AnimeInWebAuthUser? = null): AnimeInWebSession {
        val tokens = data.tokens ?: throw Exception(data.message ?: "Login response has no session.")
        val access = tokens.access_token?.takeIf { it.isNotBlank() }
            ?: throw Exception("Login response has no access token.")
        val refresh = tokens.refresh_token?.takeIf { it.isNotBlank() }
            ?: throw Exception("Login response has no refresh token.")
        val sessionId = tokens.session_id?.takeIf { it.isNotBlank() }
            ?: throw Exception("Login response has no session id.")
        val user = data.user ?: fallbackUser
        val userId = user?.id?.toString()?.takeIf { it.isNotBlank() && it != "null" }
            ?: throw Exception("Login response has no user id.")
        val expiresIn = tokens.expires_in.takeIf { it > 0 } ?: 900L
        return AnimeInWebSession(
            userId = userId,
            username = user.username,
            accessToken = access,
            refreshToken = refresh,
            sessionId = sessionId,
            accessExpiresAt = tokens.access_expires_at,
            refreshExpiresAt = tokens.refresh_expires_at,
            renewAt = minOf(tokens.access_expires_at, System.currentTimeMillis() / 1000 + minOf(expiresIn, 900L)) - 30L
        )
    }

    private suspend fun post(path: String, form: Map<String, String>): AnimeInWebAuthEnvelope {
        val response = app.post(
            "$MAIN_URL/api/proxy$path",
            data = form,
            headers = baseHeaders(),
            timeout = 20_000L
        )
        val text = response.text
        return try {
            parseJson<AnimeInWebAuthEnvelope>(text)
        } catch (e: Exception) {
            throw Exception(if (response.code == 401) "Wrong username or password." else "Login failed (${response.code}).")
        }
    }

    suspend fun login(identifier: String, password: String): AnimeInWebSession {
        val envelope = post(
            "/auth/login",
            mapOf(
                "username_or_email" to identifier.trim(),
                "password" to password,
                "device_name" to DEVICE_NAME
            )
        )
        val data = envelope.data
        if (envelope.status != 200 || envelope.error || data == null) {
            throw Exception(envelope.message ?: data?.message ?: "Login failed.")
        }
        if (data.registration_required == true) {
            throw Exception("Finish registering this account on the website first.")
        }
        return sessionFrom(data).also { save(it) }
    }

    suspend fun register(email: String, username: String, password: String, pokemon: String): String {
        val envelope = post(
            "/auth/register",
            mapOf(
                "email" to email.trim(),
                "username" to username.trim(),
                "password" to password,
                "pokemon" to pokemon,
                "device_name" to DEVICE_NAME
            )
        )
        return envelope.data?.message ?: envelope.message ?: "Registration submitted."
    }

    suspend fun google(idToken: String): Boolean {
        val envelope = post(
            "/auth/google",
            mapOf("id_token" to idToken, "device_name" to DEVICE_NAME)
        )
        val data = envelope.data
        if (envelope.status != 200 || envelope.error || data == null) {
            throw Exception(envelope.message ?: data?.message ?: "Google login failed.")
        }
        if (data.registration_required == true) return false
        save(sessionFrom(data))
        return true
    }

    suspend fun completeGoogle(idToken: String, username: String, pokemon: String) {
        val envelope = post(
            "/auth/token",
            mapOf(
                "id_token" to idToken,
                "username" to username.trim(),
                "pokemon" to pokemon,
                "device_name" to DEVICE_NAME
            )
        )
        val data = envelope.data
        if (envelope.status != 200 || envelope.error || data == null) {
            throw Exception(envelope.message ?: data?.message ?: "Google registration failed.")
        }
        save(sessionFrom(data))
    }

    suspend fun refresh(): AnimeInWebSession {
        val current = session() ?: throw AnimeInWebLoginRequired()
        if (!current.valid) {
            clear()
            throw AnimeInWebLoginRequired()
        }
        return refreshLock.withLock {
            val latest = session()
            if (latest != null && latest.accessToken != current.accessToken && latest.valid) {
                return@withLock latest
            }
            val response = app.post(
                "$MAIN_URL/api/proxy/auth/refresh",
                data = mapOf("refresh_token" to current.refreshToken),
                headers = baseHeaders(),
                timeout = 20_000L
            )
            val envelope = try {
                parseJson<AnimeInWebAuthEnvelope>(response.text)
            } catch (e: Exception) {
                throw AnimeInWebLoginRequired("Session expired. Please login again.")
            }
            val data = envelope.data
            if (envelope.status != 200 || envelope.error || data == null) {
                clear()
                throw AnimeInWebLoginRequired(envelope.message ?: "Session expired. Please login again.")
            }
            val next = try {
                sessionFrom(data, AnimeInWebAuthUser(id = current.userId, username = current.username))
            } catch (e: Exception) {
                clear()
                throw AnimeInWebLoginRequired("Session expired. Please login again.")
            }
            save(next)
            next
        }
    }

    suspend fun logout() {
        val current = session()
        if (current != null) {
            try {
                app.post(
                    "$MAIN_URL/api/proxy/auth/logout",
                    data = emptyMap(),
                    headers = baseHeaders() + ("Authorization" to "Bearer ${current.accessToken}"),
                    timeout = 10_000L
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d("AnimeInWeb", "logout request failed: ${e.message}")
            }
        }
        clear()
        appContext?.let { AnimeInWebLoginWeb.clearSiteStorage(it) }
    }

    private suspend fun validSession(): AnimeInWebSession {
        val current = session() ?: throw AnimeInWebLoginRequired()
        if (System.currentTimeMillis() / 1000 < current.renewAt && current.valid) return current
        return refresh()
    }

    suspend fun authHeaders(): Map<String, String> {
        val session = validSession()
        return baseHeaders() + ("Authorization" to "Bearer ${session.accessToken}")
    }

    suspend fun validateSession(): Boolean {
        val current = session() ?: return false
        return try {
            val response = app.get(
                "$MAIN_URL/api/proxy/3/2/user/profile/data",
                headers = baseHeaders() + ("Authorization" to "Bearer ${current.accessToken}"),
                timeout = 10_000L
            )
            if (response.isSuccessful) {
                true
            } else {
                if (response.code == 401) clear()
                false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d("AnimeInWeb", "session check failed: ${e.message}")
            false
        }
    }

    suspend fun ensureSession(): AnimeInWebSession = validSession()

    suspend fun retryAfterAuthFailure(): Map<String, String> {
        val refreshed = refresh()
        return baseHeaders() + ("Authorization" to "Bearer ${refreshed.accessToken}")
    }

    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
}
