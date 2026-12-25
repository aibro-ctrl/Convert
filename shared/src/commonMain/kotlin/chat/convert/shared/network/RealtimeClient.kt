package chat.convert.shared.network

import chat.convert.shared.model.RealtimeEvent
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.http.encodeURLParameter
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * WebSocket realtime channel shared by Android and Windows clients.
 * Authenticates with the first frame (token never appears in URLs/logs), sends periodic pings
 * and reconnects with exponential backoff. Events missed during a disconnect are recovered by
 * the caller via REST refresh on [connected] transitions.
 */
class RealtimeClient(private val http: HttpClient, private val api: ConvertApi) {
    private val _events = MutableSharedFlow<RealtimeEvent>(extraBufferCapacity = 128)
    val events: SharedFlow<RealtimeEvent> = _events.asSharedFlow()
    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()
    private var job: Job? = null
    private var activeSocket: io.ktor.client.plugins.websocket.DefaultClientWebSocketSession? = null
    private var lastScope: CoroutineScope? = null

    fun start(scope: CoroutineScope) {
        lastScope = scope
        if (job?.isActive == true) return
        job = scope.launch {
            var attempt = 0
            while (isActive) {
                if (api.currentAccessToken().isNullOrBlank()) {
                    delay(500)
                    continue
                }
                try {
                    // When connected through a regional gateway, relay realtime frames to the home server.
                    val gateway = api.gatewayHomeId?.let { "/gateway/${it.encodeURLParameter()}" } ?: ""
                    val url = api.baseUrl.trimEnd('/')
                        .replaceFirst("https://", "wss://")
                        .replaceFirst("http://", "ws://") + "/api/v1$gateway/ws"
                    val socket = http.webSocketSession(url)
                    activeSocket = socket
                    try {
                        socket.send(Frame.Text("""{"type":"auth","token":"${api.currentAccessToken()}"}"""))
                        var pongJob: Job? = null
                        try {
                            for (frame in socket.incoming) {
                                if (frame !is Frame.Text) continue
                                val text = frame.readText()
                                val event = runCatching { convertJson.decodeFromString<RealtimeEvent>(text) }.getOrNull() ?: continue
                                when (event.type) {
                                    "hello" -> {
                                        attempt = 0
                                        _connected.value = true
                                        _events.tryEmit(event)
                                        pongJob?.cancel()
                                        pongJob = launch {
                                            while (isActive) {
                                                delay(20_000)
                                                runCatching { socket.send(Frame.Text("""{"type":"ping"}""")) }
                                            }
                                        }
                                    }
                                    "pong" -> {}
                                    else -> _events.tryEmit(event)
                                }
                            }
                        } finally {
                            pongJob?.cancel()
                        }
                    } finally {
                        if (activeSocket === socket) activeSocket = null
                        runCatching { socket.close(CloseReason(CloseReason.Codes.NORMAL, "client reconnect")) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // reconnect below
                }
                _connected.value = false
                attempt++
                if (attempt == 1) {
                    val switched = runCatching { api.onNetworkFailure?.invoke() ?: false }.getOrDefault(false)
                    if (switched) {
                        attempt = 0
                        continue
                    }
                }
                val delayMs = when {
                    attempt <= 1 -> 1_000L
                    attempt <= 3 -> 3_000L
                    attempt <= 6 -> 8_000L
                    else -> 20_000L
                }
                delay(delayMs)
                if (attempt >= 2) runCatching { api.refreshAccessToken() }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        activeSocket = null
        _connected.value = false
    }

    /** Closes the current socket and reconnects to the current [ConvertApi.baseUrl] (after gateway failover). */
    fun reconnect() {
        val scope = lastScope ?: return
        stop()
        start(scope)
    }

    /** Best-effort typing signal over the already authenticated socket. */
    suspend fun sendTyping(conversationId: String, typing: Boolean = true) {
        val socket = activeSocket ?: return
        if (!_connected.value) return
        runCatching {
            socket.send(Frame.Text(buildJsonObject { put("type", "typing"); put("conversationId", conversationId); put("typing", typing) }.toString()))
        }
    }
}
