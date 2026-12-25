package chat.convert.backend.mesh

import chat.convert.backend.repo.ServiceException
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLParameter
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import io.ktor.websocket.send
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant

/**
 * Regional gateway proxy. Any verified mesh node can relay `/api/v1/gateway/{homeServerId}/...`
 * (HTTP) and `/api/v1/gateway/{homeServerId}/ws` (realtime WebSocket) to the home server.
 *
 * The gateway only forwards bytes/frames; it does not store sessions, impersonate the home server
 * or hold user encryption keys. Only server ids present in this node's signature-verified directory
 * can be targets, so the route cannot be abused as an open proxy / SSRF primitive.
 */
class MeshGatewayProxy(
    private val mesh: MeshService,
    private val maxBodyBytes: Long = 60L * 1024 * 1024,
    private val failoverResolver: MeshFailoverResolver? = null,
) {
    private val log = LoggerFactory.getLogger("MeshGatewayProxy")
    private val client = HttpClient(CIO) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 5_000
            requestTimeoutMillis = 90_000
            socketTimeoutMillis = 90_000
        }
        install(WebSockets) {
            pingIntervalMillis = 20_000
            maxFrameSize = 512L * 1024
        }
    }

    private data class CachedMedia(val url: String, val atMillis: Long)
    private val mediaCacheMap = java.util.concurrent.ConcurrentHashMap<String, CachedMedia>()

    private suspend fun livekitBase(home: ServerRecord): String {
        val cached = mediaCacheMap[home.serverId]
        if (cached != null && System.currentTimeMillis() - cached.atMillis < 60_000) return cached.url
        val path = "/api/v1/federation/v1/services/media"
        val timestamp = Instant.now().toString()
        val nonce = java.util.UUID.randomUUID().toString()
        val signature = MeshProtocol.b64(mesh.identity.sign(FederationProtocol.nodeRequestSigningPayload("GET", path, timestamp, nonce, ByteArray(0))))
        val response = client.request("${home.baseUrl.trimEnd('/')}$path") {
            method = HttpMethod.Get
            header("X-Convert-Node", mesh.identity.serverId)
            header("X-Convert-Timestamp", timestamp)
            header("X-Convert-Nonce", nonce)
            header("X-Convert-Signature", signature)
        }
        if (!response.status.value.let { it in 200..299 }) throw ServiceException(502, "Медиасервис домашнего сервера недоступен", "MEDIA_SERVER_UNAVAILABLE")
        val text = response.readBytes().decodeToString()
        val url = runCatching { meshJson.parseToJsonElement(text).jsonObject["livekitUrl"]?.jsonPrimitive?.contentOrNull }.getOrNull()
            ?: throw ServiceException(502, "Домашний сервер не сообщил адрес медиасервиса", "MEDIA_SERVER_UNAVAILABLE")
        // Normalize to ws(s) base; proxy connects with the same scheme (Ktor CIO websockets support ws/wss).
        val normalized = url.trimEnd('/').replaceFirst("http://", "ws://").replaceFirst("https://", "wss://")
        mediaCacheMap[home.serverId] = CachedMedia(normalized, System.currentTimeMillis())
        return normalized
    }

    private suspend fun livekitTarget(homeId: String, segments: List<String>, query: String): Pair<ServerRecord, String> {
        if (homeId.isEmpty() || segments.isEmpty() || segments.any { it == "." || it == ".." || it.length > 512 }) {
            throw ServiceException(400, "Некорректный путь медиарелея", "INVALID_GATEWAY_PATH")
        }
        val record = resolveHome(homeId)
        val base = livekitBase(record) // ws:// or wss://
        val httpBase = base.replaceFirst("ws://", "http://").replaceFirst("wss://", "https://")
        val target = buildString {
            append(httpBase).append('/')
            append(segments.joinToString("/") { it.encodeURLParameter() })
            if (query.isNotEmpty()) append('?').append(query)
        }
        return record to target
    }

    private fun queryString(call: ApplicationCall): String =
        call.request.queryParameters.entries().joinToString("&") { (key, values) ->
            values.joinToString("&") { value -> "${key.encodeURLParameter()}=${value.encodeURLParameter()}" }
        }

    /** Relays LiveKit HTTP signaling endpoints through a regional gateway. */
    suspend fun forwardLiveKitHttp(call: ApplicationCall) = withContext(Dispatchers.IO) {
        val homeId = call.parameters["homeServerId"]?.trim().orEmpty()
        val segments = call.parameters.getAll("path")?.filter { it.isNotEmpty() } ?: emptyList()
        val (home, target) = livekitTarget(homeId, segments, queryString(call))
        val method = call.request.httpMethod
        val body: ByteArray? = if (method == HttpMethod.Get || method == HttpMethod.Head) null else call.receive<ByteArray>()
        if (body != null && body.size > maxBodyBytes) throw ServiceException(413, "Слишком большой запрос", "PAYLOAD_TOO_LARGE")
        val upstream = try {
            client.request(target) {
                this.method = method
                for (name in listOf(HttpHeaders.Authorization, HttpHeaders.Accept, HttpHeaders.ContentType, HttpHeaders.Range)) {
                    call.request.headers[name]?.let { header(name, it) }
                }
                if (body != null) setBody(body)
            }
        } catch (e: Exception) {
            throw ServiceException(502, "Медиасервис домашнего сервера недоступен", "MEDIA_SERVER_UNAVAILABLE")
        }
        val bytes = try { upstream.readBytes() } catch (e: Exception) {
            throw ServiceException(502, "Медиасервис прервал ответ", "MEDIA_SERVER_UNAVAILABLE")
        }
        for (name in listOf(HttpHeaders.ContentType, HttpHeaders.CacheControl, HttpHeaders.ETag)) {
            upstream.headers[name]?.let { call.response.header(name, it) }
        }
        call.response.header("X-Convert-Gateway", mesh.identity.serverId)
        call.response.header("X-Convert-Home-Server", home.serverId)
        call.respondBytes(bytes, status = upstream.status)
    }

    /** Relays the LiveKit signaling WebSocket through a regional gateway. */
    suspend fun forwardLiveKitWebSocket(session: DefaultWebSocketServerSession, homeId: String, segments: List<String>, query: Map<String, String>) {
        val record: ServerRecord
        val wsTarget: String
        try {
            val qs = query.entries.joinToString("&") { (k, v) -> "${k.encodeURLParameter()}=${v.encodeURLParameter()}" }
            val (home, _) = livekitTarget(homeId, segments, qs)
            record = home
            val base = livekitBase(home)
            wsTarget = buildString {
                append(base).append('/')
                append(segments.joinToString("/") { it.encodeURLParameter() })
                if (qs.isNotEmpty()) append('?').append(qs)
            }
        } catch (e: Exception) {
            runCatching { session.close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "media server unavailable")) }
            return
        }
        val upstream = try {
            client.webSocketSession(wsTarget)
        } catch (e: Exception) {
            runCatching { session.close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "media server unavailable")) }
            return
        }
        try {
            coroutineScope {
                val toHome = launch {
                    try { for (frame in session.incoming) upstream.send(frame) } catch (_: Exception) {} finally { runCatching { upstream.close() } }
                }
                val toClient = launch {
                    try { for (frame in upstream.incoming) session.send(frame) } catch (_: Exception) {} finally { runCatching { session.close() } }
                }
                toHome.invokeOnCompletion { if (!toClient.isCompleted) toClient.cancel() }
                toClient.invokeOnCompletion { if (!toHome.isCompleted) toHome.cancel() }
                toHome.join(); toClient.join()
            }
        } finally {
            runCatching { upstream.close() }
            runCatching { session.close() }
        }
    }

    /** Resolves a home server strictly through the verified, pinned directory. */
    private fun resolveHome(homeId: String): ServerRecord {
        val entry = mesh.store.get(homeId) ?: throw ServiceException(404, "Домашний сервер не найден в проверенной директории", "HOME_SERVER_NOT_FOUND")
        val record = entry.record
        if (record.serverId != homeId || !record.verify()) {
            throw ServiceException(409, "Идентичность домашнего сервера не прошла проверку", "HOME_SERVER_UNTRUSTED")
        }
        if (!mesh.isTrusted(record)) {
            throw ServiceException(403, "Домашний сервер не входит в доверенную федерацию", "HOME_SERVER_UNTRUSTED")
        }
        return record
    }

    /** Relays a trusted server-side JSON POST (for example login) to a verified home server. */
    suspend fun relayJsonPost(homeId: String, path: String, body: ByteArray): Pair<Int, ByteArray> = withContext(Dispatchers.IO) {
        val record = resolveHome(homeId)
        val target = "${record.baseUrl.trimEnd('/')}/api/v1/${path.trimStart('/')}"
        val response = try {
            client.request(target) {
                method = HttpMethod.Post
                header(HttpHeaders.ContentType, "application/json")
                header(HttpHeaders.Accept, "application/json")
                setBody(body)
            }
        } catch (e: Exception) {
            log.debug("Gateway POST to {} ({}) failed: {}", homeId, target, e.message)
            throw ServiceException(502, "Домашний сервер недоступен", "GATEWAY_UNAVAILABLE")
        }
        response.status.value to response.readBytes()
    }

    suspend fun forward(call: ApplicationCall) = withContext(Dispatchers.IO) {
        val homeId = call.parameters["homeServerId"]?.trim().orEmpty()
        if (homeId.isEmpty()) throw ServiceException(400, "Не указан домашний сервер", "HOME_SERVER_REQUIRED")
        val segments = call.parameters.getAll("path")?.filter { it.isNotEmpty() } ?: emptyList()
        if (segments.isEmpty() || segments.any { it == "." || it == ".." || it.length > 512 }) {
            throw ServiceException(400, "Некорректный путь запроса", "INVALID_GATEWAY_PATH")
        }
        val record = resolveHome(homeId)
        val method = call.request.httpMethod
        val query = call.request.queryParameters.entries().joinToString("&") { (key, values) ->
            values.joinToString("&") { value -> "${key.encodeURLParameter()}=${value.encodeURLParameter()}" }
        }
        val target = buildString {
            append(record.baseUrl.trimEnd('/')).append("/api/v1/")
            append(segments.joinToString("/") { it.encodeURLParameter() })
            if (query.isNotEmpty()) append('?').append(query)
        }

        val declaredLength = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declaredLength != null && declaredLength > maxBodyBytes) throw ServiceException(413, "Слишком большой запрос", "PAYLOAD_TOO_LARGE")
        val body: ByteArray? = if (method == HttpMethod.Get || method == HttpMethod.Head || method == HttpMethod.Options) {
            null
        } else {
            val bytes = call.receive<ByteArray>()
            if (bytes.size > maxBodyBytes) throw ServiceException(413, "Слишком большой запрос", "PAYLOAD_TOO_LARGE")
            bytes
        }

        suspend fun requestUpstream(baseUrl: String) = client.request("$baseUrl/api/v1/${segments.joinToString("/") { it.encodeURLParameter() }}" + (if (query.isNotEmpty()) "?$query" else "")) {
            this.method = method
            for (name in listOf(HttpHeaders.Authorization, HttpHeaders.Accept, HttpHeaders.ContentType, HttpHeaders.Range, HttpHeaders.IfNoneMatch, "X-Requested-With")) {
                call.request.headers[name]?.let { header(name, it) }
            }
            if (body != null) setBody(body)
        }
        val started = System.nanoTime()
        var usedStandby = false
        val primaryUpstream = try {
            requestUpstream(record.baseUrl)
        } catch (e: Exception) {
            log.debug("Gateway proxy to {} ({}) failed: {}", homeId, target, e.message)
            null
        }
        // A fenced/restarting home node may still answer through its local proxy with 502/503/504.
        // Treat those gateway errors like an unreachable home server and retry on the verified standby.
        val primaryUnavailable = primaryUpstream == null || primaryUpstream.status.value in setOf(502, 503, 504)
        val upstream = if (primaryUnavailable) {
            if (primaryUpstream != null) runCatching { primaryUpstream.readBytes() }
            val standby = failoverResolver?.resolve(record, client)
            if (standby != null) {
                usedStandby = true
                // The standby may still be in recovery for a few seconds between primary fencing and
                // its promotion. Writes then answer 503 HOME_STANDBY_READ_ONLY; wait briefly and retry
                // so in-flight requests survive the promotion window instead of failing once.
                val deadline = System.currentTimeMillis() + 15_000
                var lastError: Exception? = null
                var result: io.ktor.client.statement.HttpResponse? = null
                while (true) {
                    try {
                        val attempt = requestUpstream(standby)
                        if (attempt.status.value == 503 && System.currentTimeMillis() < deadline) {
                            runCatching { attempt.bodyAsText() }
                        } else {
                            result = attempt
                            break
                        }
                    } catch (standbyError: Exception) {
                        lastError = standbyError
                        if (System.currentTimeMillis() >= deadline) break
                    }
                    delay(500)
                }
                if (result != null) {
                    result
                } else {
                    log.debug("Standby proxy for {} ({}) failed: {}", homeId, standby, lastError?.message)
                    failoverResolver.invalidate(record.serverId)
                    throw ServiceException(502, "Домашний сервер недоступен", "HOME_SERVER_UNAVAILABLE")
                }
            } else {
                if (primaryUpstream != null) {
                    val body = runCatching { primaryUpstream.readBytes() }.getOrDefault(ByteArray(0))
                    call.respondBytes(body, status = primaryUpstream.status)
                    return@withContext
                }
                throw ServiceException(502, "Домашний сервер недоступен", "HOME_SERVER_UNAVAILABLE")
            }
        } else primaryUpstream!!
        val responseBytes = try { upstream.readBytes() } catch (e: Exception) {
            throw ServiceException(502, "Домашний сервер прервал ответ", "HOME_SERVER_UNAVAILABLE")
        }
        if (usedStandby) call.response.header("X-Convert-Home-Standby", "1")
        for (name in listOf(HttpHeaders.ContentType, HttpHeaders.ContentDisposition, HttpHeaders.ContentRange, HttpHeaders.AcceptRanges, HttpHeaders.CacheControl, HttpHeaders.ETag, HttpHeaders.RetryAfter)) {
            upstream.headers[name]?.let { call.response.header(name, it) }
        }
        call.response.header("X-Convert-Gateway", mesh.identity.serverId)
        call.response.header("X-Convert-Home-Server", homeId)
        call.response.header("X-Convert-Gateway-Latency-Ms", ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(0).toString())
        call.respondBytes(responseBytes, status = upstream.status)
    }

    /**
     * Relays the authenticated realtime WebSocket to the home server. Authentication stays end-to-end:
     * the first `{"type":"auth","token":...}` frame is forwarded unchanged and only the home server
     * validates it. Frames are streamed in both directions; no message contents are logged.
     */
    suspend fun forwardWebSocket(session: DefaultWebSocketServerSession, homeId: String) {
        val record = try {
            resolveHome(homeId)
        } catch (e: Exception) {
            log.debug("Gateway WebSocket to {} rejected: {}", homeId, e.message)
            runCatching { session.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "home server unavailable")) }
            return
        }
        fun wsUrl(baseUrl: String): String {
            val wsBase = baseUrl.trimEnd('/')
                .replaceFirst("https://", "wss://")
                .replaceFirst("http://", "ws://")
            return "$wsBase/api/v1/ws"
        }
        var upstream = try {
            client.webSocketSession(wsUrl(record.baseUrl))
        } catch (e: Exception) {
            log.debug("Gateway WebSocket to {} failed: {}", homeId, e.message)
            val standby = failoverResolver?.resolve(record, client)
            if (standby != null) {
                try {
                    client.webSocketSession(wsUrl(standby))
                } catch (standbyError: Exception) {
                    log.debug("Gateway WebSocket standby for {} failed: {}", homeId, standbyError.message)
                    failoverResolver.invalidate(record.serverId)
                    null
                }
            } else null
        }
        if (upstream == null) {
            runCatching { session.close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "home server unavailable")) }
            return
        }
        try {
            coroutineScope {
                val clientToHome = launch {
                    try {
                        for (frame in session.incoming) upstream.send(frame)
                    } catch (_: Exception) {
                        // Connection closed by either side.
                    } finally {
                        runCatching { upstream.close() }
                    }
                }
                val homeToClient = launch {
                    try {
                        for (frame in upstream.incoming) session.send(frame)
                    } catch (_: Exception) {
                        // Connection closed by either side.
                    } finally {
                        runCatching { session.close() }
                    }
                }
                clientToHome.invokeOnCompletion { if (!homeToClient.isCompleted) homeToClient.cancel() }
                homeToClient.invokeOnCompletion { if (!clientToHome.isCompleted) clientToHome.cancel() }
                clientToHome.join()
                homeToClient.join()
            }
        } finally {
            runCatching { upstream.close() }
            runCatching { session.close() }
        }
    }
}
