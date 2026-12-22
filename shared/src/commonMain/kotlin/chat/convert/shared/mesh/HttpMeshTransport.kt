package chat.convert.shared.mesh

import chat.convert.shared.network.convertJson
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.time.TimeSource

class MeshHttpException(message: String, val status: Int, val code: String? = null) : Exception(message)

@Serializable
private data class RefreshRequest(val refreshToken: String, val refresh_token: String)

@Serializable
private data class RefreshResponse(val accessToken: String = "", val refreshToken: String? = null)

@Serializable
private data class SyncWireResponse(
    val events: List<JsonElement> = emptyList(),
    @SerialName("nextCursor") val nextCursor: JsonElement? = null,
)

/**
 * Real HTTP adapter for [MeshGatewayTransport] on Kotlin clients (Android/Desktop).
 * Mirrors `src/services/mesh/httpTransport.ts`: public directory/health, bearer session restoration
 * with one refresh retry, cursor sync and idempotent text message delivery (SENT_HOME, not DELIVERED).
 */
class HttpMeshTransport(
    private val http: HttpClient,
    private val getAccessToken: () -> String? = { null },
    private val getRefreshToken: () -> String? = { null },
    private val onTokensRefreshed: (accessToken: String, refreshToken: String?) -> Unit = { _, _ -> },
    private val getHomeServerId: () -> String? = { null },
    private val sendMessage: (suspend (MeshServerRecord, QueuedOutgoingMessage) -> DeliveryAck)? = null,
) : MeshGatewayTransport {
    /** Routes through `/gateway/{homeServerId}` when the selected node is not the account's home server. */
    private fun pathFor(record: MeshServerRecord, path: String): String {
        val home = getHomeServerId()?.trim().orEmpty()
        return if (home.isNotEmpty() && home != record.serverId) "/gateway/${home.encodeURLParameter()}$path" else path
    }

    private suspend fun withToken(url: String, token: String?): HttpResponse = http.get(url) {
        if (!token.isNullOrBlank()) header(HttpHeaders.Authorization, "Bearer $token")
    }

    private suspend fun parseError(response: HttpResponse): MeshHttpException {
        val text = runCatching { response.bodyAsText() }.getOrDefault("")
        val obj = runCatching { convertJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
        val message = obj?.get("error")?.jsonPrimitive?.contentOrNull ?: "HTTP ${response.status.value}"
        val code = obj?.get("code")?.jsonPrimitive?.contentOrNull
        return MeshHttpException(message, response.status.value, code)
    }

    private suspend fun <T> decode(response: HttpResponse, deserializer: kotlinx.serialization.DeserializationStrategy<T>): T {
        val text = response.bodyAsText()
        if (!response.status.isSuccess()) {
            val obj = runCatching { convertJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            throw MeshHttpException(
                obj?.get("error")?.jsonPrimitive?.contentOrNull ?: "HTTP ${response.status.value}",
                response.status.value,
                obj?.get("code")?.jsonPrimitive?.contentOrNull,
            )
        }
        return convertJson.decodeFromString(deserializer, text)
    }

    private suspend fun refresh(record: MeshServerRecord): String? {
        val refreshToken = getRefreshToken()?.takeIf { it.isNotBlank() } ?: return null
        suspend fun postRefresh(path: String) = runCatching {
            http.post("${meshApiRoot(record.baseUrl)}$path") {
                contentType(ContentType.Application.Json)
                setBody(convertJson.encodeToString(RefreshRequest.serializer(), RefreshRequest(refreshToken, refreshToken)))
            }
        }.getOrNull()
        val routed = pathFor(record, "/auth/refresh")
        var response = postRefresh(routed)
        if (response?.status == HttpStatusCode.NotFound && routed != "/auth/refresh") {
            // Stale home-server id in the stored session: fall back to the selected node directly.
            response = postRefresh("/auth/refresh")
        }
        if (response == null || !response.status.isSuccess()) return null
        val parsed = runCatching { convertJson.decodeFromString(RefreshResponse.serializer(), response.bodyAsText()) }.getOrNull() ?: return null
        if (parsed.accessToken.isBlank()) return null
        onTokensRefreshed(parsed.accessToken, parsed.refreshToken)
        return parsed.accessToken
    }

    /** Performs an authorized request against a gateway, refreshing an expired token once. */
    private suspend fun authorized(
        record: MeshServerRecord,
        path: String,
        token: String?,
        call: suspend (String, String?) -> HttpResponse,
    ): HttpResponse {
        val routed = pathFor(record, path)
        var active = token
        var response = call("${meshApiRoot(record.baseUrl)}$routed", active)
        // A 404 through /gateway/{home} means the stored home-server id is stale on this node.
        // Retry directly so a server re-identity never leaves the client stuck as "unavailable".
        if (response.status == HttpStatusCode.NotFound && routed != path) {
            response = call("${meshApiRoot(record.baseUrl)}$path", active)
        }
        if (response.status == HttpStatusCode.Unauthorized) {
            active = refresh(record)
            if (active != null) response = call("${meshApiRoot(record.baseUrl)}$path", active)
        }
        return response
    }

    override suspend fun fetchDirectory(directoryBaseUrl: String): MeshDirectoryResponse {
        val response = http.get("${meshApiRoot(directoryBaseUrl)}/mesh/directory")
        return decode(response, MeshDirectoryResponse.serializer())
    }

    override suspend fun probe(record: MeshServerRecord): MeshProbeResult {
        val started = TimeSource.Monotonic.markNow()
        return try {
            val response = http.get("${meshApiRoot(record.baseUrl)}/mesh/health")
            val latency = started.elapsedNow().inWholeMilliseconds.toInt().coerceAtLeast(0)
            if (!response.status.isSuccess()) return MeshProbeResult(false, error = "HTTP ${response.status.value}")
            val health = convertJson.decodeFromString(MeshHealthReport.serializer(), response.bodyAsText())
            MeshProbeResult(true, health, latency)
        } catch (e: Exception) {
            MeshProbeResult(false, error = e.message ?: "probe failed")
        }
    }

    override suspend fun authenticate(record: MeshServerRecord): Boolean {
        val token = getAccessToken()?.takeIf { it.isNotBlank() } ?: return false
        return try {
            val response = authorized(record, "/auth/me", token) { url, bearer -> withToken(url, bearer) }
            response.status.isSuccess()
        } catch (e: Exception) {
            false
        }
    }

    override suspend fun sync(record: MeshServerRecord, cursor: String?): MeshSyncResult {
        val query = if (cursor != null) "?cursor=${cursor.encodeURLParameter()}&limit=200" else "?limit=200"
        val response = authorized(record, "/sync$query", getAccessToken()) { url, bearer -> withToken(url, bearer) }
        val wire = decode(response, SyncWireResponse.serializer())
        val next = (wire.nextCursor as? JsonPrimitive)?.contentOrNull ?: cursor
        return MeshSyncResult(cursor = next, events = wire.events.map { it.toString() })
    }

    override suspend fun send(record: MeshServerRecord, message: QueuedOutgoingMessage): DeliveryAck {
        sendMessage?.let { return it(record, message) }
        val body = buildJsonObject {
            put("clientId", message.clientMessageId)
            put("content", message.payload)
            put("type", "text")
        }.toString()
        val response = authorized(record, "/conversations/${message.conversationId.encodeURLParameter()}/messages", getAccessToken()) { url, bearer ->
            http.post(url) {
                if (!bearer.isNullOrBlank()) header(HttpHeaders.Authorization, "Bearer $bearer")
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }
        val created = decode(response, JsonObject.serializer())
        // Accepted by the home server; delivery confirmation is a later protocol state.
        return DeliveryAck(message.clientMessageId, DeliveryState.SENT_HOME, created["id"]?.jsonPrimitive?.contentOrNull)
    }
}

fun meshApiRoot(baseUrl: String): String {
    val trimmed = baseUrl.trim().trimEnd('/')
    return if (trimmed.endsWith("/api/v1")) trimmed else "$trimmed/api/v1"
}
