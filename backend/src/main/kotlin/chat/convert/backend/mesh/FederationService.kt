package chat.convert.backend.mesh

import chat.convert.backend.db.Db
import chat.convert.backend.db.exec
import chat.convert.backend.db.instantOrNull
import chat.convert.backend.db.query
import chat.convert.backend.db.queryOne
import chat.convert.backend.db.strOrNull
import chat.convert.backend.repo.E2eeBundlesResponse
import chat.convert.backend.repo.ServiceException
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.HttpHeaders
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.UUID

@Serializable
data class FederationEnvelope(
    val envelopeId: String,
    val sourceServerId: String,
    val destinationServerId: String,
    val kind: String,
    val payload: JsonObject = JsonObject(emptyMap()),
    val createdAt: String,
    val nonce: String,
    val signature: String = "",
) {
    fun signingPayload(): ByteArray {
        // Canonical JSON (sorted object keys) so the signature survives JSONB key reordering.
        val payloadHash = MeshProtocol.hex(MeshCrypto.sha256(canonicalJson(payload).toByteArray(Charsets.UTF_8)))
        return listOf(
            FederationProtocol.ENVELOPE_DOMAIN,
            "envelope_id=" + MeshProtocol.b64(envelopeId),
            "source_server_id=" + MeshProtocol.b64(sourceServerId),
            "destination_server_id=" + MeshProtocol.b64(destinationServerId),
            "kind=" + MeshProtocol.b64(kind),
            "payload_sha256=" + payloadHash,
            "created_at=" + MeshProtocol.b64(createdAt),
            "nonce=" + MeshProtocol.b64(nonce),
        ).joinToString("\n").toByteArray(Charsets.UTF_8)
    }
}

/** Deterministic JSON representation: object keys sorted recursively, arrays keep order. */
internal fun canonicalJson(element: JsonElement): String = when (element) {
    is JsonObject -> element.entries.sortedBy { it.key }.joinToString(",", "{", "}") { (key, value) ->
        JsonPrimitive(key).toString() + ":" + canonicalJson(value)
    }
    is JsonArray -> element.joinToString(",", "[", "]") { canonicalJson(it) }
    else -> element.toString()
}

object FederationProtocol {
    const val VERSION = 1
    const val ENVELOPE_DOMAIN = "convert-mesh-envelope-v1"
    const val NODE_REQUEST_DOMAIN = "convert-mesh-node-request-v1"
    val kindPattern = Regex("^[a-z][a-z0-9_.-]{0,63}$")
    const val MAX_PAYLOAD_BYTES = 256 * 1024

    fun nodeRequestSigningPayload(method: String, pathAndQuery: String, timestamp: String, nonce: String, body: ByteArray): ByteArray {
        val bodyHash = MeshProtocol.hex(MeshCrypto.sha256(body))
        return listOf(
            NODE_REQUEST_DOMAIN,
            "method=" + MeshProtocol.b64(method.uppercase()),
            "path=" + MeshProtocol.b64(pathAndQuery),
            "timestamp=" + MeshProtocol.b64(timestamp),
            "nonce=" + MeshProtocol.b64(nonce),
            "body_sha256=" + bodyHash,
        ).joinToString("\n").toByteArray(Charsets.UTF_8)
    }
}

@Serializable
data class FederationAck(
    val accepted: Boolean,
    val duplicate: Boolean = false,
    val envelopeId: String,
    val code: String? = null,
    val message: String? = null,
)

@Serializable
data class FederationSendRequest(
    val destinationServerId: String,
    val kind: String,
    val payload: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class FederationOutboxDto(
    val id: Long,
    val envelopeId: String,
    val destinationServerId: String,
    val kind: String,
    val attempts: Int,
    val delivered: Boolean,
    val deliveredAt: String? = null,
    val nextAttemptAt: String,
    val lastError: String? = null,
    val createdAt: String,
)

@Serializable
data class FederationInboxEntryDto(
    val envelope: FederationEnvelope,
    val receivedAt: String,
)

@Serializable
data class FederationPublicUser(
    val id: String,
    val username: String,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val status: String = "offline",
    val privacyProfile: String = "everyone",
)

@Serializable
data class FederationUserResolution(
    val address: String,
    val homeServerId: String,
    val user: FederationPublicUser,
    val serverName: String? = null,
    val serverRegion: String? = null,
    val baseUrl: String? = null,
)

@Serializable
data class FederationUserSearchResponse(val users: List<FederationPublicUser> = emptyList())

@Serializable
data class FederationAccountResolution(
    val homeServerId: String,
    val user: FederationPublicUser,
)

@Serializable
data class FederationOutboxResponse(val items: List<FederationOutboxDto>)
@Serializable
data class FederationInboxResponse(val items: List<FederationInboxEntryDto>)

/**
 * Federation v1 envelope transport:
 *  - envelopes are Ed25519-signed by the source node and bound to source, destination, kind, payload hash, time and nonce;
 *  - the receiver checks the source against its pinned directory, signature, destination, freshness and kind;
 *  - `envelope_id` is a primary key in the inbox, so retries/duplicates are acknowledged idempotently;
 *  - the sender retries failed deliveries with exponential backoff from a durable outbox.
 *
 * Payloads are opaque. Message routing and E2EE content encryption are layered on top in later stages.
 */
class FederationService(
    private val mesh: MeshService,
    private val db: Db,
    private val failoverResolver: MeshFailoverResolver? = null,
    /** Looks up a local (non-deleted) profile by username for federated address resolution. */
    private val localUserByUsername: (String) -> FederationPublicUser? = { null },
) {
    private val usedNodeNonces = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, Instant>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Instant>?) = size > 4096
    })

    private val log = LoggerFactory.getLogger("Federation")
    private val http = HttpClient(CIO) {
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = 3_000
            requestTimeoutMillis = 8_000
            socketTimeoutMillis = 8_000
        }
    }

    fun start(scope: CoroutineScope): Job = scope.launch(Dispatchers.IO) {
        while (isActive) {
            runCatching { processOutboxOnce() }.onFailure { error -> log.warn("Federation outbox failed: {}", error.message) }
            delay(1_000)
        }
    }

    fun enqueue(destinationServerId: String, kind: String, payload: JsonObject): FederationOutboxDto {
        val destinationId = destinationServerId.trim()
        if (destinationId.isEmpty()) throw ServiceException(400, "Не указан сервер назначения", "FEDERATION_DESTINATION_REQUIRED")
        if (!FederationProtocol.kindPattern.matches(kind)) throw ServiceException(400, "Недопустимый тип федеративного конверта", "INVALID_ENVELOPE_KIND")
        val payloadSize = payload.toString().toByteArray(Charsets.UTF_8).size
        if (payloadSize > FederationProtocol.MAX_PAYLOAD_BYTES) throw ServiceException(413, "Слишком большой федеративный конверт", "ENVELOPE_TOO_LARGE")
        if (destinationId == mesh.identity.serverId) throw ServiceException(400, "Нельзя отправить конверт самому себе", "FEDERATION_SELF_DESTINATION")
        val record = mesh.store.get(destinationId)?.record ?: throw ServiceException(404, "Сервер назначения не найден в проверенной директории", "FEDERATION_UNKNOWN_SERVER")
        if (!record.verify() || !mesh.isTrusted(record)) throw ServiceException(409, "Идентичность сервера назначения не прошла проверку", "FEDERATION_UNTRUSTED_SERVER")

        val now = Instant.now()
        val unsigned = FederationEnvelope(
            envelopeId = UUID.randomUUID().toString(),
            sourceServerId = mesh.identity.serverId,
            destinationServerId = destinationId,
            kind = kind,
            payload = payload,
            createdAt = now.toString(),
            nonce = UUID.randomUUID().toString(),
        )
        val envelope = unsigned.copy(signature = MeshProtocol.b64(mesh.identity.sign(unsigned.signingPayload())))
        db.tx { c ->
            c.exec(
                "insert into federation_outbox (envelope_id, destination_server_id, envelope_json) values (?, ?, ?::jsonb)",
                envelope.envelopeId, destinationId, meshJson.encodeToString(envelope),
            )
        }
        return outboxItem(envelope.envelopeId) ?: throw ServiceException(500, "Не удалось поставить конверт в очередь")
    }

    /** Processes due outbox items concurrently so a slow/unreachable peer never delays other peers. */
    fun processOutboxOnce(force: Boolean = false): Int = kotlinx.coroutines.runBlocking {
        val due = db.readOnly { c ->
            c.query(
                """select envelope_id, destination_server_id, envelope_json, attempts from federation_outbox
                   where delivered_at is null and (next_attempt_at <= now() or ?) order by id limit 50""",
                force,
            ) { Quad(it.getString("envelope_id"), it.getString("destination_server_id"), it.getString("envelope_json"), it.getInt("attempts")) }
        }
        if (due.isEmpty()) return@runBlocking 0
        coroutineScope {
            due.map { item ->
                async(Dispatchers.IO) { deliverOutboxItem(item) }
            }.awaitAll().count { it }
        }
    }

    private suspend fun deliverOutboxItem(item: Quad): Boolean {
        val envelope = runCatching { meshJson.decodeFromString<FederationEnvelope>(item.envelopeJson) }.getOrNull()
        if (envelope == null) {
            markFailed(item.envelopeId, item.attempts, "Stored envelope is corrupted")
            return false
        }
        val destination = mesh.store.get(item.destinationServerId)?.record
        if (destination == null || !destination.verify() || !mesh.isTrusted(destination)) {
            markFailed(item.envelopeId, item.attempts, "Destination is not in the verified directory")
            return false
        }
        suspend fun deliverTo(baseUrl: String): Boolean {
            return try {
                val response = http.post("${baseUrl.trimEnd('/')}/api/v1/federation/v1/envelope") {
                    contentType(ContentType.Application.Json)
                    setBody(meshJson.encodeToString(envelope))
                }
                val text = response.bodyAsText()
                val ack = runCatching { meshJson.decodeFromString<FederationAck>(text) }.getOrNull()
                response.status.isSuccess() && ack?.accepted == true
            } catch (e: Exception) {
                log.debug("Federation delivery to {} ({}) failed: {}", destination.serverId, baseUrl, e.message)
                false
            }
        }
        var ok = deliverTo(destination.baseUrl)
        if (!ok) {
            val standby = failoverResolver?.resolve(destination, http)
            if (standby != null) ok = deliverTo(standby)
        }
        if (ok) {
            db.tx { c ->
                c.exec("update federation_outbox set delivered_at = now(), attempts = attempts + 1, last_error = null where envelope_id = ? and delivered_at is null", item.envelopeId)
            }
            return true
        }
        markFailed(item.envelopeId, item.attempts, "Delivery failed or rejected")
        return false
    }

    private fun markFailed(envelopeId: String, attempts: Int, error: String) {
        val nextAttempts = attempts + 1
        val shift = (nextAttempts - 1).coerceIn(0, 8)
        val delaySeconds = minOf(300L, 2L shl shift)
        db.tx { c ->
            c.exec(
                "update federation_outbox set attempts = ?, next_attempt_at = now() + make_interval(secs => ?), last_error = ? where envelope_id = ? and delivered_at is null",
                nextAttempts, delaySeconds.toDouble(), error.take(300), envelopeId,
            )
        }
    }

    /**
     * Receives one envelope. Returns an idempotent ack. Throws [ServiceException] with 4xx/5xx status
     * for unknown/untrusted sources, wrong destination, invalid signature, stale timestamps or bad kind.
     */
    fun receive(envelope: FederationEnvelope): FederationAck {
        val sourceRecord = mesh.store.get(envelope.sourceServerId)?.record
            ?: throw ServiceException(403, "Источник отсутствует в проверенной директории", "FEDERATION_UNKNOWN_SOURCE")
        if (!sourceRecord.verify() || !mesh.isTrusted(sourceRecord)) throw ServiceException(403, "Идентичность источника недействительна", "FEDERATION_UNTRUSTED_SOURCE")
        if (envelope.destinationServerId != mesh.identity.serverId) throw ServiceException(409, "Конверт адресован другому серверу", "FEDERATION_WRONG_DESTINATION")
        if (!FederationProtocol.kindPattern.matches(envelope.kind)) throw ServiceException(400, "Недопустимый тип конверта", "INVALID_ENVELOPE_KIND")
        if (envelope.payload.toString().toByteArray(Charsets.UTF_8).size > FederationProtocol.MAX_PAYLOAD_BYTES) throw ServiceException(413, "Слишком большой конверт", "ENVELOPE_TOO_LARGE")
        val key = runCatching { MeshProtocol.unb64(sourceRecord.publicKey) }.getOrNull() ?: throw ServiceException(403, "Некорректный ключ источника", "FEDERATION_UNTRUSTED_SOURCE")
        val sig = runCatching { MeshProtocol.unb64(envelope.signature) }.getOrNull()
        if (sig == null || sig.size != 64 || !MeshCrypto.verify(key, envelope.signingPayload(), sig)) {
            throw ServiceException(403, "Подпись федеративного конверта недействительна", "INVALID_ENVELOPE_SIGNATURE")
        }
        val created = runCatching { Instant.parse(envelope.createdAt) }.getOrNull() ?: throw ServiceException(400, "Некорректная метка времени конверта", "INVALID_ENVELOPE_TIMESTAMP")
        val now = Instant.now()
        val age = Duration.between(created, now)
        if (age.isNegative && age.abs() > Duration.ofMinutes(5)) throw ServiceException(400, "Метка времени конверта из будущего", "INVALID_ENVELOPE_TIMESTAMP")
        if (!age.isNegative && age > Duration.ofDays(7)) throw ServiceException(400, "Срок действия конверта истёк", "STALE_ENVELOPE")
        if (envelope.nonce.length !in 8..128) throw ServiceException(400, "Некорректный nonce конверта", "INVALID_ENVELOPE_NONCE")

        val inserted = db.tx { c ->
            c.exec(
                """insert into federation_inbox (envelope_id, source_server_id, destination_server_id, kind, envelope_json, created_at)
                   values (?, ?, ?, ?, ?::jsonb, ?) on conflict (envelope_id) do nothing""",
                envelope.envelopeId, envelope.sourceServerId, envelope.destinationServerId, envelope.kind, meshJson.encodeToString(envelope), created,
            )
        }
        return FederationAck(accepted = true, duplicate = inserted == 0, envelopeId = envelope.envelopeId)
    }

    // -----------------------------------------------------------------------
    // Node-authenticated requests and global username@server resolution
    // -----------------------------------------------------------------------

    /** Canonical request bytes signed by the calling node for server-to-server federation requests. */
    fun nodeRequestSigningPayload(method: String, pathAndQuery: String, timestamp: String, nonce: String, body: ByteArray): ByteArray =
        FederationProtocol.nodeRequestSigningPayload(method, pathAndQuery, timestamp, nonce, body)

    /** Verifies a node-signed incoming HTTP request (trusted pinned node, Ed25519 signature, freshness, nonce). */
    fun verifyNodeRequest(method: String, pathAndQuery: String, nodeId: String?, timestamp: String?, nonce: String?, signature: String?, body: ByteArray): Boolean {
        val id = nodeId?.trim().orEmpty()
        if (id.isEmpty() || timestamp.isNullOrBlank() || nonce.isNullOrBlank() || signature.isNullOrBlank()) return false
        if (nonce.length !in 8..128) return false
        val ts = runCatching { Instant.parse(timestamp) }.getOrNull() ?: return false
        if (Duration.between(ts, Instant.now()).abs() > Duration.ofMinutes(5)) return false
        val record = mesh.store.get(id)?.record ?: return false
        if (record.serverId != id || !record.verify() || !mesh.isTrusted(record)) return false
        val key = runCatching { MeshProtocol.unb64(record.publicKey) }.getOrNull() ?: return false
        val sig = runCatching { MeshProtocol.unb64(signature) }.getOrNull() ?: return false
        if (sig.size != 64 || !MeshCrypto.verify(key, nodeRequestSigningPayload(method, pathAndQuery, timestamp, nonce, body), sig)) return false
        val nonceKey = "$id:$nonce"
        synchronized(usedNodeNonces) {
            val existing = usedNodeNonces[nonceKey]
            if (existing != null && Duration.between(existing, Instant.now()).abs() <= Duration.ofMinutes(10)) return false
            usedNodeNonces[nonceKey] = Instant.now()
        }
        return true
    }

    /** Local profile shaped for federation responses. */
    fun federationPublicUser(user: chat.convert.backend.api.UserDto): FederationPublicUser = FederationPublicUser(
        id = user.id,
        username = user.username,
        displayName = user.displayName.takeIf { user.privacyProfile == "everyone" && !it.isNullOrBlank() },
        avatarUrl = user.avatarUrl.takeIf { user.privacyProfile == "everyone" },
        status = user.status,
        privacyProfile = user.privacyProfile,
    )

    /**
     * Resolves `username@serverId` to its home server and public profile.
     * Local addresses are answered from this node's database; remote addresses use a signed
     * server-to-server request to the home server (which must be pinned/trusted).
     */
    suspend fun resolveUserAddress(rawAddress: String): FederationUserResolution {
        val address = rawAddress.trim().removePrefix("@")
        if (address.isEmpty()) throw ServiceException(400, "Укажите адрес пользователя", "ADDRESS_REQUIRED")
        val at = address.lastIndexOf('@')
        if (at <= 0 || at == address.length - 1) throw ServiceException(400, "Адрес должен быть в формате username@server", "INVALID_ADDRESS")
        val username = chat.convert.backend.repo.UsersRepository.sanitizeUsername(address.substring(0, at))
        val serverId = address.substring(at + 1).trim()
        if (serverId == mesh.identity.serverId) {
            val user = localUserByUsername(username) ?: throw ServiceException(404, "Пользователь не найден", "USER_NOT_FOUND")
            return FederationUserResolution("@$username@$serverId", serverId, user)
        }
        val record = mesh.store.get(serverId)?.record ?: throw ServiceException(404, "Сервер не найден в проверенной директории", "FEDERATION_UNKNOWN_SERVER")
        if (!record.verify() || !mesh.isTrusted(record)) throw ServiceException(409, "Сервер не прошёл проверку доверия", "FEDERATION_UNTRUSTED_SERVER")
        val path = "/api/v1/federation/v1/users/${username.encodeURLParameter()}"
        val timestamp = Instant.now().toString()
        val nonce = UUID.randomUUID().toString()
        val signature = MeshProtocol.b64(mesh.identity.sign(nodeRequestSigningPayload("GET", path, timestamp, nonce, ByteArray(0))))
        val response = try {
            http.get("${record.baseUrl.trimEnd('/')}$path") {
                header("X-Convert-Node", mesh.identity.serverId)
                header("X-Convert-Timestamp", timestamp)
                header("X-Convert-Nonce", nonce)
                header("X-Convert-Signature", signature)
                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
            }
        } catch (e: Exception) {
            log.debug("Federation user resolution at {} failed: {}", serverId, e.message)
            throw ServiceException(502, "Домашний сервер пользователя недоступен", "FEDERATION_UNAVAILABLE")
        }
        val text = response.bodyAsText()
        if (response.status.value == 404) throw ServiceException(404, "Пользователь не найден на домашнем сервере", "USER_NOT_FOUND")
        if (!response.status.isSuccess()) throw ServiceException(502, "Домашний сервер отклонил запрос", "FEDERATION_REQUEST_FAILED")
        val remote = runCatching { meshJson.decodeFromString<FederationUserResolution>(text) }.getOrNull()
            ?: throw ServiceException(502, "Некорректный ответ домашнего сервера", "FEDERATION_BAD_RESPONSE")
        if (remote.homeServerId != serverId) throw ServiceException(502, "Ответ получен не от домашнего сервера", "FEDERATION_BAD_RESPONSE")
        return remote.copy(
            address = "@$username@$serverId",
            serverName = record.name,
            serverRegion = record.region,
            baseUrl = record.baseUrl,
        )
    }

    /**
     * Finds which trusted federation node owns an account by exact email or username.
     * Only the identifier is sent over a signed server-to-server request; passwords never leave the
     * entry node until the owning home server has been identified.
     */
    suspend fun findRemoteAccount(identifier: String): Pair<ServerRecord, FederationAccountResolution>? = coroutineScope {
        val value = identifier.trim().take(254)
        if (value.isEmpty()) return@coroutineScope null
        val peers = mesh.store.list().map { it.record }.filter {
            it.serverId != mesh.identity.serverId && it.verify() && mesh.isTrusted(it)
        }
        peers.map { record ->
            async(Dispatchers.IO) {
                runCatching {
                    val path = "/api/v1/federation/v1/accounts/lookup?identifier=${value.encodeURLParameter()}"
                    val timestamp = Instant.now().toString()
                    val nonce = UUID.randomUUID().toString()
                    val signature = MeshProtocol.b64(mesh.identity.sign(nodeRequestSigningPayload("GET", path, timestamp, nonce, ByteArray(0))))
                    val response = http.get("${record.baseUrl.trimEnd('/')}$path") {
                        header("X-Convert-Node", mesh.identity.serverId)
                        header("X-Convert-Timestamp", timestamp)
                        header("X-Convert-Nonce", nonce)
                        header("X-Convert-Signature", signature)
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }
                    if (!response.status.isSuccess()) return@runCatching null
                    val parsed = meshJson.decodeFromString<FederationAccountResolution>(response.bodyAsText())
                    if (parsed.homeServerId != record.serverId) null else record to parsed
                }.onFailure { error -> log.debug("Federation account lookup at {} failed: {}", record.serverId, error.message) }.getOrNull()
            }
        }.awaitAll().firstOrNull { it != null }
    }

    /** Signed server-to-server login search on a trusted peer node. Failures are returned as an empty list. */
    suspend fun searchUsersOn(record: ServerRecord, query: String, limit: Int = 10): List<FederationPublicUser> {
        val q = query.trim().take(64)
        if (q.isEmpty()) return emptyList()
        val path = "/api/v1/federation/v1/users/search?q=${q.encodeURLParameter()}"
        val timestamp = Instant.now().toString()
        val nonce = UUID.randomUUID().toString()
        val signature = MeshProtocol.b64(mesh.identity.sign(nodeRequestSigningPayload("GET", path, timestamp, nonce, ByteArray(0))))
        return try {
            val response = http.get("${record.baseUrl.trimEnd('/')}$path") {
                header("X-Convert-Node", mesh.identity.serverId)
                header("X-Convert-Timestamp", timestamp)
                header("X-Convert-Nonce", nonce)
                header("X-Convert-Signature", signature)
                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
            }
            if (!response.status.isSuccess()) return emptyList()
            val parsed = meshJson.decodeFromString<FederationUserSearchResponse>(response.bodyAsText())
            parsed.users.take(limit.coerceIn(1, 30))
        } catch (e: Exception) {
            log.debug("Federation user search at {} failed: {}", record.serverId, e.message)
            emptyList()
        }
    }

    /** Signed server-to-server fetch of a user's public E2EE prekey bundles from their home node. */
    suspend fun fetchE2eeBundles(record: ServerRecord, userId: String): E2eeBundlesResponse {
        val path = "/api/v1/federation/v1/e2ee/users/${userId.encodeURLParameter()}/bundles"
        val timestamp = Instant.now().toString()
        val nonce = UUID.randomUUID().toString()
        val signature = MeshProtocol.b64(mesh.identity.sign(nodeRequestSigningPayload("GET", path, timestamp, nonce, ByteArray(0))))
        val response = try {
            http.get("${record.baseUrl.trimEnd('/')}$path") {
                header("X-Convert-Node", mesh.identity.serverId)
                header("X-Convert-Timestamp", timestamp)
                header("X-Convert-Nonce", nonce)
                header("X-Convert-Signature", signature)
                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
            }
        } catch (e: Exception) {
            log.debug("Federation E2EE bundle fetch at {} failed: {}", record.serverId, e.message)
            throw ServiceException(502, "Домашний сервер пользователя недоступен", "FEDERATION_UNAVAILABLE")
        }
        val text = response.bodyAsText()
        if (!response.status.isSuccess()) throw ServiceException(502, "Домашний сервер отклонил запрос ключей", "FEDERATION_REQUEST_FAILED")
        return runCatching { meshJson.decodeFromString<E2eeBundlesResponse>(text) }.getOrNull()
            ?: throw ServiceException(502, "Некорректный ответ каталога ключей", "FEDERATION_BAD_RESPONSE")
    }

    fun outbox(limit: Int = 200): List<FederationOutboxDto> = db.readOnly { c ->
        c.query("select * from federation_outbox order by id desc limit ?", limit.coerceIn(1, 500)) { it.toOutbox() }
    }

    fun inbox(limit: Int = 200): List<FederationInboxEntryDto> = db.readOnly { c ->
        c.query("select envelope_json, received_at from federation_inbox order by received_at desc limit ?", limit.coerceIn(1, 500)) {
            FederationInboxEntryDto(
                envelope = meshJson.decodeFromString<FederationEnvelope>(it.getString("envelope_json")),
                receivedAt = it.getTimestamp("received_at").toInstant().toString(),
            )
        }
    }

    private fun outboxItem(envelopeId: String): FederationOutboxDto? = db.readOnly { c ->
        c.queryOne("select * from federation_outbox where envelope_id = ?", envelopeId) { it.toOutbox() }
    }

    private fun java.sql.ResultSet.toOutbox(): FederationOutboxDto {
        val envelope = meshJson.decodeFromString<FederationEnvelope>(getString("envelope_json"))
        return FederationOutboxDto(
            id = getLong("id"),
            envelopeId = getString("envelope_id"),
            destinationServerId = getString("destination_server_id"),
            kind = envelope.kind,
            attempts = getInt("attempts"),
            delivered = instantOrNull("delivered_at") != null,
            deliveredAt = instantOrNull("delivered_at")?.toString(),
            nextAttemptAt = getTimestamp("next_attempt_at").toInstant().toString(),
            lastError = strOrNull("last_error"),
            createdAt = getTimestamp("created_at").toInstant().toString(),
        )
    }

    private data class Quad(val envelopeId: String, val destinationServerId: String, val envelopeJson: String, val attempts: Int)
}
