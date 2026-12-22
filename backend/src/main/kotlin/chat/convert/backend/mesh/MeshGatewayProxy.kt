package chat.convert.backend.mesh

import chat.convert.backend.repo.ServiceException
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.readBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLParameter
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant

/**
 * Regional gateway proxy. Any verified mesh node can relay `/api/v1/gateway/{homeServerId}/...`
 * to the home server's own API. The gateway only forwards HTTP bytes; it does not store sessions,
 * impersonate the home server or (in future E2EE) hold user encryption keys.
 *
 * Only server ids present in this node's signature-verified directory can be targets, so the route
 * cannot be abused as an open proxy / SSRF primitive. Request and response sizes are bounded.
 */
class MeshGatewayProxy(
    private val mesh: MeshService,
    private val maxBodyBytes: Long = 60L * 1024 * 1024,
) {
    private val log = org.slf4j.LoggerFactory.getLogger("MeshGatewayProxy")
    private val client = HttpClient(CIO) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 5_000
            requestTimeoutMillis = 90_000
            socketTimeoutMillis = 90_000
        }
    }

    suspend fun forward(call: ApplicationCall) = withContext(Dispatchers.IO) {
        val homeId = call.parameters["homeServerId"]?.trim().orEmpty()
        if (homeId.isEmpty()) throw ServiceException(400, "Не указан домашний сервер", "HOME_SERVER_REQUIRED")
        val segments = call.parameters.getAll("path")?.filter { it.isNotEmpty() } ?: emptyList()
        if (segments.isEmpty() || segments.any { it == "." || it == ".." || it.length > 512 }) {
            throw ServiceException(400, "Некорректный путь запроса", "INVALID_GATEWAY_PATH")
        }
        val entry = mesh.store.get(homeId) ?: throw ServiceException(404, "Домашний сервер не найден в проверенной директории", "HOME_SERVER_NOT_FOUND")
        val record = entry.record
        // Re-check the self-signature and pinned fingerprint before relaying anything.
        if (record.serverId != homeId || record.fingerprint != entry.record.fingerprint || !record.verify()) {
            throw ServiceException(409, "Идентичность домашнего сервера не прошла проверку", "HOME_SERVER_UNTRUSTED")
        }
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

        val started = System.nanoTime()
        val upstream = try {
            client.request(target) {
                this.method = method
                for (name in listOf(HttpHeaders.Authorization, HttpHeaders.Accept, HttpHeaders.ContentType, HttpHeaders.Range, HttpHeaders.IfNoneMatch, "X-Requested-With")) {
                    call.request.headers[name]?.let { header(name, it) }
                }
                if (body != null) setBody(body)
            }
        } catch (e: Exception) {
            log.debug("Gateway proxy to {} ({}) failed: {}", homeId, target, e.message)
            throw ServiceException(502, "Домашний сервер недоступен", "HOME_SERVER_UNAVAILABLE")
        }
        val responseBytes = try { upstream.readBytes() } catch (e: Exception) {
            throw ServiceException(502, "Домашний сервер прервал ответ", "HOME_SERVER_UNAVAILABLE")
        }
        for (name in listOf(HttpHeaders.ContentType, HttpHeaders.ContentDisposition, HttpHeaders.ContentRange, HttpHeaders.AcceptRanges, HttpHeaders.CacheControl, HttpHeaders.ETag, HttpHeaders.RetryAfter)) {
            upstream.headers[name]?.let { call.response.header(name, it) }
        }
        call.response.header("X-Convert-Gateway", mesh.identity.serverId)
        call.response.header("X-Convert-Home-Server", homeId)
        call.response.header("X-Convert-Gateway-Latency-Ms", ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(0).toString())
        call.respondBytes(responseBytes, status = upstream.status)
    }
}
