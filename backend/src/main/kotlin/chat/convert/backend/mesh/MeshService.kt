package chat.convert.backend.mesh

import chat.convert.backend.AppConfig
import chat.convert.backend.auth.AuthGateway
import chat.convert.backend.db.Db
import chat.convert.backend.realtime.RealtimeHub
import chat.convert.backend.storage.FileStorage
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import kotlin.time.TimeSource

/**
 * Stage 1 mesh node service:
 *  - owns the persistent Ed25519 node identity and signs records/health reports;
 *  - stores self-signed records of other nodes in a pinned directory copy;
 *  - periodically probes peers (real health requests with latency), replicates directories and
 *    registers this node with bootstrap/known peers;
 *  - never trusts a directory entry without checking its self-signature and fingerprint.
 *
 * This service handles discovery, health and directory replication; federated message and group
 * delivery lives in FederationService and FederatedChatService.
 */
class MeshService(
    private val config: AppConfig,
    private val db: Db,
    auth: AuthGateway,
    storage: FileStorage,
    hub: RealtimeHub,
) {
    private val log = LoggerFactory.getLogger("MeshService")
    val identity: MeshIdentity = MeshIdentity.loadOrCreate(config.meshIdentityFile, config.meshServerId)
    val store: MeshDirectoryStore = PgMeshDirectoryStore(db)
    val health: MeshHealthService = MeshHealthService(config, db, auth, storage, hub, identity.serverId)
    val ownBaseUrl: String = MeshProtocol.normalizeBaseUrl(config.meshBaseUrl.ifBlank { config.publicUrl })
    private val syncMutex = Mutex()
    private val http = HttpClient(CIO) {
        install(HttpTimeout) {
            requestTimeoutMillis = config.meshHealthTimeoutSeconds.coerceAtLeast(1) * 1000 * 2
            connectTimeoutMillis = config.meshHealthTimeoutSeconds.coerceAtLeast(1) * 1000
            socketTimeoutMillis = config.meshHealthTimeoutSeconds.coerceAtLeast(1) * 1000 * 2
        }
        expectSuccess = false
    }

    init {
        require(ownBaseUrl.startsWith("https://") || ownBaseUrl.startsWith("http://")) {
            "Mesh base URL must start with https:// or http:// (got '$ownBaseUrl')"
        }
        log.info("Mesh node {} ({}) baseUrl={} region={} discovery={}", identity.serverId, identity.fingerprint, ownBaseUrl, config.meshRegion, config.meshPublicDiscovery)
    }

    /**
     * Trust policy for federation: the node itself is always trusted; when configured, a peer must be
     * listed in MESH_ALLOWLIST (by server id) and/or match a pinned MESH_TRUST_ANCHORS fingerprint or key.
     */
    fun isTrusted(record: ServerRecord): Boolean {
        if (record.serverId == identity.serverId) return true
        if (config.meshAllowlist.isNotEmpty() && record.serverId !in config.meshAllowlist) return false
        if (config.meshTrustAnchors.isNotEmpty()) {
            val fingerprint = record.fingerprint.lowercase()
            if (fingerprint !in config.meshTrustAnchors && record.publicKey !in config.meshTrustAnchors) return false
        }
        return true
    }

    fun buildOwnRecord(now: Instant = Instant.now()): ServerRecord = identity.signRecord(
        ServerRecord(
            serverId = identity.serverId,
            name = config.meshName,
            baseUrl = ownBaseUrl,
            region = config.meshRegion,
            publicKey = MeshProtocol.b64(identity.publicKey),
            fingerprint = identity.fingerprint,
            softwareVersion = MeshProtocol.SOFTWARE_VERSION,
            protocolVersion = MeshProtocol.VERSION,
            capabilities = config.meshCapabilities,
            services = config.meshServices,
            certificateFingerprint = config.meshCertificateFingerprint,
            publicDiscovery = config.meshPublicDiscovery,
            updatedAt = now.toString(),
        )
    )

    suspend fun signedHealth(force: Boolean = false): HealthReport {
        val now = Instant.now()
        val raw = health.current(force).copy(updatedAt = now.toString())
        return identity.signHealth(raw)
    }

    suspend fun node(): MeshNodeResponse {
        val now = Instant.now()
        val record = buildOwnRecord(now)
        val signed = signSelf(record, health.current(true).copy(updatedAt = now.toString()), now)
        return MeshNodeResponse(record = record, health = signed)
    }

    suspend fun directory(): MeshDirectoryResponse {
        refreshSelf()
        val issued = Instant.now().toString()
        val entries = store.list()
            .filter { it.record.serverId == identity.serverId || (it.record.publicDiscovery && isTrusted(it.record)) }
            .sortedWith(compareBy<MeshDirectoryEntry> { if (it.record.serverId == identity.serverId) 0 else 1 }.thenBy { it.record.serverId })
        return MeshDirectoryResponse(issuedAt = issued, entries = entries)
    }

    suspend fun validateRegistration(registration: MeshRegistration): MeshRegistrationResponse {
        val record = registration.record
        val report = registration.health
        if (registration.protocolVersion != MeshProtocol.VERSION || record.protocolVersion != MeshProtocol.VERSION) {
            return MeshRegistrationResponse(false, record.serverId, "PROTOCOL_UNSUPPORTED", "Unsupported mesh protocol version")
        }
        if (!record.verify()) {
            return MeshRegistrationResponse(false, record.serverId, "INVALID_RECORD_SIGNATURE", "Server record signature or fingerprint is invalid")
        }
        if (!report.verify(record)) {
            return MeshRegistrationResponse(false, record.serverId, "INVALID_HEALTH_SIGNATURE", "Health report signature does not match the server record")
        }
        if (record.serverId == identity.serverId) {
            return MeshRegistrationResponse(false, record.serverId, "SERVER_ID_CONFLICT", "A peer may not register this node's own server id")
        }
        if (config.meshAllowlist.isNotEmpty() && record.serverId !in config.meshAllowlist) {
            return MeshRegistrationResponse(false, record.serverId, "SERVER_NOT_ALLOWED", "Server id is not in this node's federation allow-list")
        }
        if (config.meshTrustAnchors.isNotEmpty() && record.fingerprint.lowercase() !in config.meshTrustAnchors && record.publicKey !in config.meshTrustAnchors) {
            return MeshRegistrationResponse(false, record.serverId, "SERVER_UNTRUSTED", "Server key does not match a configured trust anchor")
        }
        val now = Instant.now()
        val recordAge = runCatching { Duration.between(Instant.parse(record.updatedAt), now).abs() }.getOrNull()
        val healthAge = runCatching { Duration.between(Instant.parse(report.updatedAt), now).abs() }.getOrNull()
        val maxRecordAge = Duration.ofSeconds(maxOf(600, config.meshHealthIntervalSeconds * 10))
        val maxHealthAge = Duration.ofSeconds(maxOf(60, config.meshHealthIntervalSeconds * 4))
        if (recordAge == null || healthAge == null) {
            return MeshRegistrationResponse(false, record.serverId, "INVALID_TIMESTAMP", "Missing or malformed timestamps")
        }
        if (recordAge > maxRecordAge || healthAge > maxHealthAge) {
            return MeshRegistrationResponse(false, record.serverId, "STALE_REGISTRATION", "Server record or health report is stale")
        }
        val existing = store.get(record.serverId)
        val entry = MeshDirectoryEntry(
            record = record.canonical(),
            health = report,
            source = "peer",
            observedStatus = existing?.observedStatus ?: "UNVERIFIED",
            observedAt = existing?.observedAt,
            lastSeenAt = existing?.lastSeenAt,
            latencyMs = existing?.latencyMs,
            lastError = null,
        )
        return when (store.upsert(entry)) {
            MeshUpsertResult.REJECTED_KEY_CHANGE -> {
                log.warn("Rejected key change for mesh server {} (presented fingerprint {})", record.serverId, record.fingerprint)
                MeshRegistrationResponse(false, record.serverId, "SERVER_KEY_CHANGE", "Server id is already pinned to a different public key")
            }
            else -> MeshRegistrationResponse(true, record.serverId)
        }
    }

    fun start(scope: CoroutineScope): Job = scope.launch(Dispatchers.IO) {
        while (isActive) {
            runCatching { syncOnce() }.onFailure { error -> log.warn("Mesh sync failed: {}", error.message) }
            delay(config.meshHealthIntervalSeconds.coerceAtLeast(1) * 1000)
        }
    }

    suspend fun syncOnce() = syncMutex.withLock {
        val now = Instant.now()
        val record = buildOwnRecord(now)
        val report = signedHealth(force = true)
        store.upsert(selfEntry(record, report, now))

        val ownUrl = ownBaseUrl
        val bootstraps = config.meshBootstrapUrls.map { MeshProtocol.normalizeBaseUrl(it) }.filter { it != ownUrl }.distinct()
        for (url in bootstraps) {
            fetchDirectoryFrom(url)
            val target = store.list().map { it.record }.firstOrNull { it.baseUrl == url }
            if (target != null) probePeer(target)
            if (config.meshPublicDiscovery) registerAt(url, record, report)
        }

        val peers = store.list().map { it.record }.filter { it.serverId != identity.serverId && it.baseUrl != ownUrl && it.baseUrl !in bootstraps && isTrusted(it) }
        for (peer in peers) {
            val reachable = probePeer(peer)
            if (reachable) {
                if (config.meshPublicDiscovery) registerAt(peer.baseUrl, record, report)
                fetchDirectoryFrom(peer.baseUrl)
            }
        }
    }

    /** True while this process is a read-only hot standby and must not write mesh state. */
    @Volatile private var readOnlyReplica = config.meshReplicaMode

    /** Called when the standby database is promoted; mesh writes may resume without a JVM restart. */
    fun markPromoted() {
        readOnlyReplica = false
    }

    private suspend fun refreshSelf() {
        if (readOnlyReplica) return
        val now = Instant.now()
        val record = buildOwnRecord(now)
        val report = signedHealth(force = false)
        store.upsert(selfEntry(record, report, now))
    }

    private fun signSelf(record: ServerRecord, raw: HealthReport, now: Instant): HealthReport {
        val signed = identity.signHealth(raw.copy(serverId = identity.serverId, status = raw.status, updatedAt = now.toString()))
        if (!readOnlyReplica) store.upsert(selfEntry(record, signed, now))
        return signed
    }

    private fun selfEntry(record: ServerRecord, report: HealthReport, now: Instant): MeshDirectoryEntry = MeshDirectoryEntry(
        record = record,
        health = report,
        source = "self",
        observedStatus = report.status,
        observedAt = now.toString(),
        lastSeenAt = now.toString(),
        latencyMs = 0,
    )

    private suspend fun probePeer(peer: ServerRecord): Boolean {
        if (!isTrusted(peer)) return false
        val started = TimeSource.Monotonic.markNow()
        return try {
            val response = http.get("${peer.baseUrl}/api/v1/mesh/health")
            val latency = started.elapsedNow().inWholeMilliseconds.toInt().coerceAtLeast(0)
            if (!response.status.isSuccess()) {
                store.updateObservation(peer.serverId, false, null, null, "HTTP ${response.status.value}", config.meshFailureThreshold, config.meshRecoveryThreshold, Instant.now())
                return false
            }
            val report = meshJson.decodeFromString<HealthReport>(response.bodyAsText())
            if (!report.verify(peer)) {
                log.warn("Mesh peer {} returned a health report with an invalid signature", peer.serverId)
                store.updateObservation(peer.serverId, false, null, null, "Invalid health signature", config.meshFailureThreshold, config.meshRecoveryThreshold, Instant.now())
                return false
            }
            store.updateObservation(peer.serverId, true, report.status, latency, null, config.meshFailureThreshold, config.meshRecoveryThreshold, Instant.now())
            true
        } catch (e: Exception) {
            store.updateObservation(peer.serverId, false, null, null, e.message ?: e.javaClass.simpleName, config.meshFailureThreshold, config.meshRecoveryThreshold, Instant.now())
            false
        }
    }

    private suspend fun registerAt(baseUrl: String, record: ServerRecord, report: HealthReport) {
        try {
            val response = http.post("$baseUrl/api/v1/mesh/register") {
                contentType(ContentType.Application.Json)
                setBody(meshJson.encodeToString(MeshRegistration(record = record, health = report)))
            }
            val text = response.bodyAsText()
            if (!response.status.isSuccess()) {
                log.warn("Mesh registration at {} was rejected: HTTP {} {}", baseUrl, response.status.value, text.take(200))
            } else {
                val parsed = runCatching { meshJson.decodeFromString<MeshRegistrationResponse>(text) }.getOrNull()
                if (parsed?.accepted != true) log.warn("Mesh registration at {} was not accepted: {}", baseUrl, parsed?.code ?: "unknown")
            }
        } catch (e: Exception) {
            log.debug("Mesh registration at {} failed: {}", baseUrl, e.message)
        }
    }

    private suspend fun fetchDirectoryFrom(baseUrl: String) {
        try {
            val response = http.get("$baseUrl/api/v1/mesh/directory")
            if (!response.status.isSuccess()) return
            val directory = meshJson.decodeFromString<MeshDirectoryResponse>(response.bodyAsText())
            if (directory.protocolVersion != MeshProtocol.VERSION) return
            val now = Instant.now()
            val maxRecordAge = Duration.ofSeconds(maxOf(3600, config.meshHealthIntervalSeconds * 20))
            for (entry in directory.entries) {
                val record = entry.record
                if (record.serverId == identity.serverId) continue
                if (!isTrusted(record)) {
                    log.debug("Ignoring mesh record for {}: not in allow-list or trust anchors", record.serverId)
                    continue
                }
                if (!record.verify()) {
                    log.warn("Ignoring mesh record from {} with invalid signature (serverId={})", baseUrl, record.serverId)
                    continue
                }
                val health = entry.health
                if (health != null && !health.verify(record)) {
                    log.warn("Ignoring mesh entry from {} with invalid health signature (serverId={})", baseUrl, record.serverId)
                    continue
                }
                val age = runCatching { Duration.between(Instant.parse(record.updatedAt), now).abs() }.getOrNull()
                if (age == null || age > maxRecordAge) {
                    log.debug("Ignoring stale mesh record for {}", record.serverId)
                    continue
                }
                val existing = store.get(record.serverId)
                if (existing != null && existing.record.fingerprint != record.fingerprint) {
                    log.warn("Ignoring key change for pinned mesh server {} from {}", record.serverId, baseUrl)
                    continue
                }
                val merged = MeshDirectoryEntry(
                    record = record.canonical(),
                    health = health,
                    source = "peer",
                    observedStatus = existing?.observedStatus ?: "UNVERIFIED",
                    observedAt = existing?.observedAt,
                    lastSeenAt = existing?.lastSeenAt,
                    latencyMs = existing?.latencyMs,
                    lastError = existing?.lastError,
                )
                store.upsert(merged)
            }
        } catch (e: Exception) {
            log.debug("Mesh directory fetch from {} failed: {}", baseUrl, e.message)
        }
    }
}
