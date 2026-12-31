package com.uconnection.cellcon.data.remote

import com.uconnection.cellcon.BuildConfig
import com.uconnection.cellcon.crypto.KeyStoreVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

class ApiException(val statusCode: Int, val code: String, override val message: String) :
    IOException("HTTP $statusCode ($code): $message")

/**
 * REST client pointing at the hardcoded CellCon Cloudflare Worker backend (BuildConfig.API_BASE_URL).
 */
class CellConApi(
    private val vault: KeyStoreVault,
    val okHttpClient: OkHttpClient = defaultClient(),
) {
    val baseUrl: String = BuildConfig.API_BASE_URL.trimEnd('/')

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val refreshMutex = Mutex()

    suspend fun prelogin(username: String): PreloginResponse {
        val body = json.encodeToString(PreloginRequest(username.trim().lowercase()))
        return executeRaw("POST", "$baseUrl/api/v1/auth/prelogin", body, null) {
            json.decodeFromString(it)
        }
    }

    suspend fun register(request: RegisterRequest): AuthResponse {
        val body = json.encodeToString(request)
        return executeRaw("POST", "$baseUrl/api/v1/auth/register", body, null) {
            json.decodeFromString(it)
        }
    }

    suspend fun login(request: LoginRequest): AuthResponse {
        val body = json.encodeToString(request)
        return executeRaw("POST", "$baseUrl/api/v1/auth/login", body, null) {
            json.decodeFromString(it)
        }
    }

    suspend fun logout() {
        authedRequest("POST", "/api/v1/auth/logout", "{}") { it }
    }

    suspend fun listDevices(): DevicesResponse =
        authedRequest("GET", "/api/v1/devices", null) { json.decodeFromString(it) }

    suspend fun revokeDevice(deviceId: String) {
        authedRequest("DELETE", "/api/v1/devices/$deviceId", null) { it }
    }

    suspend fun pushSync(items: List<SyncPushItemDto>): SyncPushResponse {
        val body = json.encodeToString(SyncPushRequest(items))
        return authedRequest("POST", "/api/v1/sync/push", body) { json.decodeFromString(it) }
    }

    suspend fun pullSync(sinceSeq: Long, limit: Int = 200, kind: String? = null): SyncPullResponse {
        val kindParam = if (kind != null) "&kind=$kind" else ""
        return authedRequest("GET", "/api/v1/sync/pull?since=$sinceSeq&limit=$limit$kindParam", null) {
            json.decodeFromString(it)
        }
    }

    suspend fun vaultStats(): VaultStatsResponse =
        authedRequest("GET", "/api/v1/vault/stats", null) { json.decodeFromString(it) }

    suspend fun wipeVault() {
        authedRequest("DELETE", "/api/v1/vault", null) { it }
    }

    private suspend fun <T> authedRequest(
        method: String,
        path: String,
        body: String?,
        parser: (String) -> T,
    ): T {
        val token = vault.accessToken ?: throw ApiException(401, "unauthorized", "Not signed in")
        return try {
            executeRaw(method, "$baseUrl$path", body, token, parser)
        } catch (exc: ApiException) {
            if (exc.statusCode == 401 && refreshAccessToken()) {
                val refreshed = vault.accessToken ?: throw exc
                executeRaw(method, "$baseUrl$path", body, refreshed, parser)
            } else {
                throw exc
            }
        }
    }

    private suspend fun refreshAccessToken(): Boolean = refreshMutex.withLock {
        val refreshToken = vault.refreshToken ?: return@withLock false
        return@withLock try {
            val body = json.encodeToString(RefreshRequest(refreshToken))
            val res = executeRaw("POST", "$baseUrl/api/v1/auth/refresh", body, null) {
                json.decodeFromString<RefreshResponse>(it)
            }
            vault.accessToken = res.accessToken
            vault.refreshToken = res.refreshToken
            true
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun <T> executeRaw(
        method: String,
        url: String,
        body: String?,
        bearerToken: String?,
        parser: (String) -> T,
    ): T = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url)
        if (!bearerToken.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $bearerToken")
        }
        val reqBody = body?.toRequestBody(jsonMedia)
        when (method.uppercase()) {
            "GET" -> builder.get()
            "DELETE" -> if (reqBody != null) builder.delete(reqBody) else builder.delete()
            "POST" -> builder.post(reqBody ?: "".toRequestBody(jsonMedia))
            else -> builder.method(method.uppercase(), reqBody)
        }
        okHttpClient.newCall(builder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val parsedErr = runCatching { json.decodeFromString<ErrorWrapper>(raw).error }.getOrNull()
                throw ApiException(
                    resp.code,
                    parsedErr?.code ?: "http_${resp.code}",
                    parsedErr?.message ?: raw.ifBlank { resp.message },
                )
            }
            parser(raw)
        }
    }

    companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .pingInterval(25, TimeUnit.SECONDS)
            .build()
    }
}
