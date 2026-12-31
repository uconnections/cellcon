package com.cellcon.app.data.remote

import com.cellcon.app.crypto.KeyStoreVault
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

class CellConApi(
    private val vault: KeyStoreVault,
    val okHttpClient: OkHttpClient = defaultClient(),
) {
    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val refreshMutex = Mutex()

    private fun baseUrl(): String {
        val url = vault.serverUrl.trim().trimEnd('/')
        if (url.isEmpty()) throw ApiException(0, "no_server_url", "Server URL is not configured")
        return url
    }

    // ---- Health & Auth ----

    suspend fun health(serverUrlOverride: String? = null): HealthResponse {
        val base = (serverUrlOverride ?: baseUrl()).trim().trimEnd('/')
        return executeRaw("GET", "$base/api/v1/health", null, null) { json.decodeFromString(it) }
    }

    suspend fun prelogin(serverUrl: String, username: String): PreloginResponse {
        val body = json.encodeToString(PreloginRequest(username.trim().lowercase()))
        return executeRaw("POST", "${serverUrl.trimEnd('/')}/api/v1/auth/prelogin", body, null) {
            json.decodeFromString(it)
        }
    }

    suspend fun register(serverUrl: String, request: RegisterRequest): AuthResponse {
        val body = json.encodeToString(request)
        return executeRaw("POST", "${serverUrl.trimEnd('/')}/api/v1/auth/register", body, null) {
            json.decodeFromString(it)
        }
    }

    suspend fun login(serverUrl: String, request: LoginRequest): AuthResponse {
        val body = json.encodeToString(request)
        return executeRaw("POST", "${serverUrl.trimEnd('/')}/api/v1/auth/login", body, null) {
            json.decodeFromString(it)
        }
    }

    suspend fun logout() {
        authedRequest("POST", "/api/v1/auth/logout", "{}") { it }
    }

    // ---- Devices ----

    suspend fun listDevices(): DevicesResponse =
        authedRequest("GET", "/api/v1/devices", null) { json.decodeFromString(it) }

    suspend fun revokeDevice(deviceId: String) {
        authedRequest("DELETE", "/api/v1/devices/$deviceId", null) { it }
    }

    // ---- Sync ----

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

    // ---- Remote Commands ----

    suspend fun createCommand(request: CreateCommandRequest): RemoteCommandDto {
        val body = json.encodeToString(request)
        return authedRequest("POST", "/api/v1/commands", body) { json.decodeFromString(it) }
    }

    suspend fun listCommands(scope: String = "all", status: String? = null): CommandsListResponse {
        val statusParam = if (status != null) "&status=$status" else ""
        return authedRequest("GET", "/api/v1/commands?scope=$scope$statusParam", null) {
            json.decodeFromString(it)
        }
    }

    suspend fun ackCommand(commandId: String, request: AckCommandRequest): RemoteCommandDto {
        val body = json.encodeToString(request)
        return authedRequest("POST", "/api/v1/commands/$commandId/ack", body) {
            json.decodeFromString(it)
        }
    }

    // ---- Chunked Cloud Backup ----

    suspend fun backupStatus(): BackupStatusResponse =
        authedRequest("GET", "/api/v1/backup/status", null) { json.decodeFromString(it) }

    suspend fun backupTrigger(): BackupTriggerResponse =
        authedRequest("POST", "/api/v1/backup/trigger", "{}") { json.decodeFromString(it) }

    suspend fun backupChunks(): BackupChunksResponse =
        authedRequest("GET", "/api/v1/backup/chunks", null) { json.decodeFromString(it) }

    suspend fun backupVerify(): BackupVerifyResponse =
        authedRequest("POST", "/api/v1/backup/verify", "{}") { json.decodeFromString(it) }

    suspend fun backupRestore(chunkIds: List<String>? = null): BackupRestoreResponse {
        val body = json.encodeToString(BackupRestoreRequest(chunkIds))
        return authedRequest("POST", "/api/v1/backup/restore", body) { json.decodeFromString(it) }
    }

    suspend fun backupRebuildIndex(): BackupRebuildIndexResponse =
        authedRequest("POST", "/api/v1/backup/rebuild-index", "{}") { json.decodeFromString(it) }

    // ---- Internals with single-flight token refresh ----

    private suspend fun <T> authedRequest(
        method: String,
        path: String,
        body: String?,
        parser: (String) -> T,
    ): T {
        val url = "${baseUrl()}$path"
        val token = vault.accessToken ?: throw ApiException(401, "unauthorized", "Not signed in")
        return try {
            executeRaw(method, url, body, token, parser)
        } catch (exc: ApiException) {
            if (exc.statusCode == 401 && refreshAccessToken()) {
                val refreshedToken = vault.accessToken ?: throw exc
                executeRaw(method, url, body, refreshedToken, parser)
            } else {
                throw exc
            }
        }
    }

    suspend fun refreshAccessToken(): Boolean = refreshMutex.withLock {
        val refreshToken = vault.refreshToken ?: return@withLock false
        return@withLock try {
            val url = "${baseUrl()}/api/v1/auth/refresh"
            val body = json.encodeToString(RefreshRequest(refreshToken))
            val res = executeRaw("POST", url, body, null) {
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
            "PUT" -> builder.put(reqBody ?: "".toRequestBody(jsonMedia))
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
