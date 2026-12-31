package com.uconnection.cellcon.data.remote

import com.uconnection.cellcon.BuildConfig
import com.uconnection.cellcon.crypto.KeyStoreVault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

sealed interface WsEvent {
    data class Connected(val deviceId: String, val latestSeq: Long) : WsEvent
    data class SyncItems(val items: List<SyncItemDto>, val latestSeq: Long) : WsEvent
    data class DevicePresence(val deviceId: String, val online: Boolean) : WsEvent
    data class DeviceRevoked(val deviceId: String) : WsEvent
}

class SyncWebSocket(
    private val vault: KeyStoreVault,
    private val client: OkHttpClient,
    private val json: Json,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var socket: WebSocket? = null
    private var reconnectJob: Job? = null
    private var shouldRun = false
    private var backoffMs = 2000L

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _events = MutableSharedFlow<WsEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<WsEvent> = _events.asSharedFlow()

    fun start() {
        shouldRun = true
        backoffMs = 2000L
        connectInternal()
    }

    fun stop() {
        shouldRun = false
        reconnectJob?.cancel()
        reconnectJob = null
        socket?.close(1000, "client_stop")
        socket = null
        _connected.value = false
    }

    fun requestSync(sinceSeq: Long) {
        socket?.send("""{"type":"sync.request","since":$sinceSeq}""")
    }

    private fun wsUrl(): String {
        val base = BuildConfig.API_BASE_URL.trim().trimEnd('/')
        val wsBase = when {
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            base.startsWith("http://") -> "ws://" + base.removePrefix("http://")
            else -> "wss://$base"
        }
        return "$wsBase/api/v1/ws"
    }

    private fun connectInternal() {
        if (!shouldRun || !vault.isSignedIn) return
        val token = vault.accessToken ?: return

        socket?.cancel()
        val req = Request.Builder()
            .url(wsUrl())
            .header("Authorization", "Bearer $token")
            .build()

        socket = client.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    _connected.value = true
                    backoffMs = 2000L
                    webSocket.send("""{"type":"ping"}""")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    parseAndEmit(text)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    _connected.value = false
                    if (shouldRun && code != 4001) {
                        scheduleReconnect()
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    _connected.value = false
                    if (shouldRun) {
                        scheduleReconnect()
                    }
                }
            },
        )
    }

    private fun scheduleReconnect() {
        reconnectJob?.cancel()
        val wait = backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
        reconnectJob = scope.launch {
            delay(wait)
            connectInternal()
        }
    }

    private fun parseAndEmit(text: String) {
        try {
            val obj: JsonObject = json.parseToJsonElement(text).jsonObject
            when (obj["type"]?.jsonPrimitive?.content) {
                "connected" -> _events.tryEmit(
                    WsEvent.Connected(
                        obj["deviceId"]?.jsonPrimitive?.content.orEmpty(),
                        obj["latestSeq"]?.jsonPrimitive?.longOrNull ?: 0L,
                    )
                )
                "sync.items" -> {
                    val itemsEl = obj["items"] ?: return
                    val items = json.decodeFromString<List<SyncItemDto>>(itemsEl.toString())
                    val latest = obj["latestSeq"]?.jsonPrimitive?.longOrNull ?: 0L
                    _events.tryEmit(WsEvent.SyncItems(items, latest))
                }
                "device.presence" -> _events.tryEmit(
                    WsEvent.DevicePresence(
                        obj["deviceId"]?.jsonPrimitive?.content.orEmpty(),
                        obj["online"]?.jsonPrimitive?.booleanOrNull ?: false,
                    )
                )
                "device.revoked" -> _events.tryEmit(
                    WsEvent.DeviceRevoked(obj["deviceId"]?.jsonPrimitive?.content.orEmpty())
                )
            }
        } catch (_: Exception) {
            // ignore malformed frames
        }
    }
}
