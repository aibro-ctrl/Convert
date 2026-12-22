package chat.convert.shared.mesh

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Instant

data class MeshProbeResult(
    val success: Boolean,
    val health: MeshHealthReport? = null,
    val latencyMs: Int? = null,
    val error: String? = null,
)

data class MeshSyncResult(
    val cursor: String? = null,
    val events: List<String> = emptyList(),
)

/**
 * Network port used by [MeshConnectionManager]. The real implementation talks to mesh endpoints
 * over HTTPS; tests supply scripted implementations to simulate latency, failures and failover.
 */
interface MeshGatewayTransport {
    suspend fun fetchDirectory(directoryBaseUrl: String): MeshDirectoryResponse
    suspend fun probe(record: MeshServerRecord): MeshProbeResult
    /** Restores the existing authenticated session on [record]; must never create a new account. */
    suspend fun authenticate(record: MeshServerRecord): Boolean
    /** Pulls events missed since [cursor] from the selected gateway. */
    suspend fun sync(record: MeshServerRecord, cursor: String?): MeshSyncResult
    suspend fun send(record: MeshServerRecord, message: QueuedOutgoingMessage): DeliveryAck
}

enum class MeshConnectionStatus {
    IDLE, DISCOVERING, SELECTING, VERIFYING, CONNECTING, CONNECTED, RECONNECTING, SWITCHING, OFFLINE, AUTH_REQUIRED, SERVER_UNAVAILABLE
}

object MeshEventTypes {
    const val CONNECTED = "connected"
    const val SERVER_SWITCHED = "server_switched"
    const val FAILOVER = "failover"
    const val SERVER_FAILED = "server_failed"
    const val AUTH_FAILED = "auth_failed"
    const val SYNC_FAILED = "sync_failed"
    const val SYNCED = "synced"
    const val QUEUE_FLUSHED = "queue_flushed"
    const val NO_SERVER = "no_server"
    const val DIRECTORY_FAILED = "directory_failed"
}

data class MeshConnectionEvent(
    val type: String,
    val serverId: String? = null,
    val fromServerId: String? = null,
    val reason: String? = null,
    val message: String? = null,
    val atMs: Long,
)

data class MeshConnectResult(
    val connected: Boolean,
    val record: MeshServerRecord? = null,
    val previousServerId: String? = null,
    val switched: Boolean = false,
    val status: MeshConnectionStatus,
    val reason: String? = null,
    val candidatesConsidered: Int = 0,
)

/**
 * Client-side gateway connection manager: discovery -> signature/pin verification -> real latency
 * and health probes -> selection with hysteresis -> session restoration -> sync -> queue flush.
 *
 * Failover never asks the user to sign in again and never changes the home-server identity (that
 * is a protocol-level property of the account, independent of the gateway selected here). Unsent
 * messages stay in the durable [OfflineMessageQueue] and are resent with the same client ids.
 */
class MeshConnectionManager(
    directoryUrls: List<String>,
    private val transport: MeshGatewayTransport,
    private val queue: OfflineMessageQueue,
    private val selectionConfig: MeshSelectionConfig = MeshSelectionConfig(),
    pins: MeshPinnedServerStore = InMemoryMeshPinnedServerStore(),
    failureThreshold: Int = 2,
    recoveryThreshold: Int = 2,
    private val failureCooldownMs: Long = 30_000,
    private val maxRecordAgeMs: Long = 24 * 60 * 60 * 1000L,
) {
    private var directoryUrls: List<String> = directoryUrls.distinct()

    /** Replaces discovery endpoints (for example after LAN UDP discovery finds a local node). */
    fun updateDirectoryUrls(urls: List<String>) {
        directoryUrls = urls.map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct()
    }

    private val verifier = ServerIdentityVerifier(pins)
    private val selector = ServerSelectionEngine(selectionConfig)
    // Secondary selector: when no ONLINE node is eligible, a DEGRADED node that still serves
    // messaging (for example without a configured media/LiveKit service) is used as a fallback.
    private val degradedFallbackSelector = ServerSelectionEngine(selectionConfig.copy(allowDegraded = true))
    private val healthTracker = ServerHealthTracker(failureThreshold, recoveryThreshold)

    var status: MeshConnectionStatus = MeshConnectionStatus.IDLE
        private set
    var currentRecord: MeshServerRecord? = null
        private set
    var connectedSinceMs: Long? = null
        private set
    var sessionRestored: Boolean = false
        private set
    var syncCursor: String? = null
        private set
    var lastSyncAtMs: Long? = null
        private set
    var pendingEvents: List<String> = emptyList()
        private set
    /** Last selection decision, including eligible ranking and exclusion reasons (for diagnostics/UI). */
    var lastDecision: MeshSelectionDecision? = null
        private set
    /** Fastest verified record seen in the last selection, even if session restoration later failed (pre-login routing). */
    var preferredRecord: MeshServerRecord? = null
        private set

    private val directoryCache = LinkedHashMap<String, MeshDirectoryEntry>()
    private val unhealthyUntilMs = mutableMapOf<String, Long>()
    private val eventLog = mutableListOf<MeshConnectionEvent>()

    fun events(): List<MeshConnectionEvent> = eventLog.toList()

    /** Verified directory entries currently known to the client (safe to show in settings). */
    fun verifiedEntries(): List<MeshDirectoryEntry> = directoryCache.values.toList()

    suspend fun connect(nowMs: Long): MeshConnectResult = connectInternal(nowMs)

    /**
     * Called when the active gateway stops responding. It is put into a cooldown so discovery does
     * not immediately reconnect to it, then the best alternative is selected and restored.
     */
    suspend fun onCurrentServerFailed(nowMs: Long): MeshConnectResult {
        val failed = currentRecord
        if (failed != null) {
            unhealthyUntilMs[failed.serverId] = nowMs + failureCooldownMs
            healthTracker.reportProbe(failed.serverId, false, nowMs)
            emit(MeshEventTypes.SERVER_FAILED, failed.serverId, null, null, "Current gateway became unavailable", nowMs)
        }
        status = MeshConnectionStatus.RECONNECTING
        return connectInternal(nowMs)
    }

    private fun emit(type: String, serverId: String? = null, fromServerId: String? = null, reason: String? = null, message: String? = null, atMs: Long) {
        eventLog.add(MeshConnectionEvent(type, serverId, fromServerId, reason, message, atMs))
    }

    private suspend fun connectInternal(nowMs: Long): MeshConnectResult {
        status = MeshConnectionStatus.DISCOVERING

        // Merge fresh directory responses over the last verified snapshot. A directory outage does
        // not prevent probing/keeping an already known gateway, but unverified records are ignored.
        val entries = LinkedHashMap(directoryCache)
        var directoryOk = false
        // Probe all directory/bootstrap and LAN-discovered URLs in parallel with a short timeout so one
        // unreachable fallback (for example an emulator alias on a physical phone) never stalls discovery.
        val directoryResponses = coroutineScope {
            directoryUrls.distinct().map { url ->
                async {
                    val response = try {
                        withTimeoutOrNull(2_500L) { transport.fetchDirectory(url) }
                    } catch (e: Exception) {
                        emit(MeshEventTypes.DIRECTORY_FAILED, null, null, null, e.message ?: "Directory request failed", nowMs)
                        null
                    }
                    url to response
                }
            }.awaitAll()
        }
        for ((url, response) in directoryResponses) {
            if (response == null) {
                if (url.isNotBlank()) emit(MeshEventTypes.DIRECTORY_FAILED, null, null, null, "Directory request failed", nowMs)
                continue
            }
            if (response.protocolVersion != MeshProtocol.VERSION) continue
            directoryOk = true
            val directoryOrigin = url.trim().trimEnd('/')
            val loopbackDirectory = UrlParts(directoryOrigin).let { it.host == "127.0.0.1" || it.host == "localhost" || it.host == "10.0.2.2" }
            for (entry in response.entries) {
                if (!verifier.verifyEntry(entry).ok) continue
                if (recordAgeMs(entry.record, nowMs) > maxRecordAgeMs) continue
                // Debug convenience: if the directory itself was reached over loopback / emulator alias
                // (adb reverse or Android emulator), route to that same origin instead of an unreachable LAN IP.
                val effective = if (loopbackDirectory && directoryOrigin.isNotBlank() &&
                    !entry.record.baseUrl.startsWith("http://127.0.0.1") && !entry.record.baseUrl.startsWith("http://localhost") && !entry.record.baseUrl.startsWith("http://10.0.2.2")
                ) entry.copy(record = entry.record.copy(baseUrl = directoryOrigin)) else entry
                entries[effective.record.serverId] = effective
            }
        }
        directoryCache.clear()
        directoryCache.putAll(entries)

        if (entries.isEmpty()) {
            status = MeshConnectionStatus.OFFLINE
            clearCurrent()
            emit(MeshEventTypes.NO_SERVER, null, null, null, "No verified servers discovered", nowMs)
            return MeshConnectResult(false, null, null, false, status, "NO_SERVERS", 0)
        }

        status = MeshConnectionStatus.SELECTING
        val candidates = coroutineScope {
            entries.values.map { entry -> async { probeEntry(entry, nowMs) } }.awaitAll()
        }
        val byId = candidates.associateBy { it.record.serverId }
        val blocked = mutableSetOf<String>()
        var authFailures = 0
        var syncFailures = 0

        while (true) {
            val usable = candidates.filter { it.record.serverId !in blocked }
            val decision = selector.select(usable, nowMs, currentRecord?.serverId, connectedSinceMs)
                ?: degradedFallbackSelector.select(usable, nowMs, currentRecord?.serverId, connectedSinceMs)
            lastDecision = decision
            if (decision == null) {
                val previous = currentRecord
                val previousFailed = previous != null && (nowMs < (unhealthyUntilMs[previous.serverId] ?: Long.MIN_VALUE))
                val nextStatus = when {
                    previousFailed && authFailures == 0 && syncFailures == 0 -> MeshConnectionStatus.SERVER_UNAVAILABLE
                    authFailures > 0 && authFailures >= blocked.size -> MeshConnectionStatus.AUTH_REQUIRED
                    !directoryOk && previous == null -> MeshConnectionStatus.OFFLINE
                    else -> MeshConnectionStatus.SERVER_UNAVAILABLE
                }
                status = nextStatus
                if (previous != null) clearCurrent()
                emit(MeshEventTypes.NO_SERVER, null, previous?.serverId, nextStatus.name, "No healthy eligible gateway", nowMs)
                return MeshConnectResult(false, null, previous?.serverId, previous != null, status, nextStatus.name, candidates.size)
            }

            val chosenId = decision.selectedServerId
            val chosen = byId.getValue(chosenId)
            preferredRecord = chosen.record

            if (currentRecord?.serverId == chosenId && !decision.switched) {
                status = MeshConnectionStatus.CONNECTED
                flushQueue(chosen.record, nowMs)
                return MeshConnectResult(true, chosen.record, chosenId, false, status, decision.reason, candidates.size)
            }

            val previous = currentRecord
            status = if (previous == null) MeshConnectionStatus.CONNECTING else MeshConnectionStatus.SWITCHING
            emit(MeshConnectionStatus.VERIFYING.name.lowercase(), chosenId, previous?.serverId, decision.reason, null, nowMs)

            val authenticated = try {
                withTimeoutOrNull(4_000L) { transport.authenticate(chosen.record) } ?: false
            } catch (e: Exception) {
                false
            }
            if (!authenticated) {
                blocked.add(chosenId)
                authFailures++
                emit(MeshEventTypes.AUTH_FAILED, chosenId, previous?.serverId, decision.reason, "Session restoration failed", nowMs)
                continue
            }

            status = MeshConnectionStatus.RECONNECTING
            val sync = try {
                withTimeoutOrNull(4_000L) { transport.sync(chosen.record, syncCursor) }
            } catch (e: Exception) {
                null
            }
            if (sync == null) {
                blocked.add(chosenId)
                syncFailures++
                emit(MeshEventTypes.SYNC_FAILED, chosenId, previous?.serverId, decision.reason, "Event synchronization failed", nowMs)
                continue
            }

            val failedOver = previous != null && previous.serverId != chosenId &&
                (nowMs < (unhealthyUntilMs[previous.serverId] ?: Long.MIN_VALUE))
            currentRecord = chosen.record
            connectedSinceMs = nowMs
            sessionRestored = true
            syncCursor = sync.cursor ?: syncCursor
            lastSyncAtMs = nowMs
            pendingEvents = sync.events
            unhealthyUntilMs.remove(chosenId)
            status = MeshConnectionStatus.CONNECTED
            if (sync.events.isNotEmpty()) emit(MeshEventTypes.SYNCED, chosenId, previous?.serverId, null, "${sync.events.size} event(s) applied", nowMs)
            emit(if (previous == null) MeshEventTypes.CONNECTED else if (failedOver) MeshEventTypes.FAILOVER else MeshEventTypes.SERVER_SWITCHED, chosenId, previous?.serverId, decision.reason, null, nowMs)
            flushQueue(chosen.record, nowMs)
            return MeshConnectResult(
                connected = true,
                record = chosen.record,
                previousServerId = previous?.serverId,
                switched = previous != null && previous.serverId != chosenId,
                status = status,
                reason = decision.reason,
                candidatesConsidered = candidates.size,
            )
        }
    }

    private suspend fun probeEntry(entry: MeshDirectoryEntry, nowMs: Long): MeshCandidate {
        val record = entry.record
        val failed = MeshCandidate(record, entry.health, latencyMs = null, healthAgeMs = Long.MAX_VALUE, statusOverride = "OFFLINE")
        val result = try {
            withTimeoutOrNull(2_500L) { transport.probe(record) } ?: MeshProbeResult(false, error = "probe timeout")
        } catch (e: Exception) {
            MeshProbeResult(false, error = e.message)
        }
        if (!result.success || result.health == null || result.latencyMs == null) {
            healthTracker.reportProbe(record.serverId, false, nowMs)
            return failed
        }
        if (!verifier.verifyHealth(record, result.health).ok) {
            healthTracker.reportProbe(record.serverId, false, nowMs)
            return failed
        }
        val healthy = healthTracker.reportProbe(record.serverId, true, nowMs)
        val age = timestampAgeMs(result.health.updatedAt, nowMs)
        val coolingDown = nowMs < (unhealthyUntilMs[record.serverId] ?: Long.MIN_VALUE)
        if (coolingDown) {
            return MeshCandidate(record, result.health, result.latencyMs, age, statusOverride = "OFFLINE")
        }
        if (!healthy) {
            // Previously failed and still in recovery: keep it out of routing until enough consecutive probes pass.
            return MeshCandidate(record, result.health, result.latencyMs, age, statusOverride = "OFFLINE")
        }
        unhealthyUntilMs.remove(record.serverId)
        return MeshCandidate(record, result.health, result.latencyMs, age)
    }

    private suspend fun flushQueue(record: MeshServerRecord, nowMs: Long) {
        val flush = queue.flush(OutgoingDelivery { message -> transport.send(record, message) }, nowMs)
        if (flush.attempted > 0) {
            emit(MeshEventTypes.QUEUE_FLUSHED, record.serverId, null, null, "acknowledged=${flush.acknowledged}, retried=${flush.retried}, failed=${flush.failed}", nowMs)
        }
    }

    private fun clearCurrent() {
        currentRecord = null
        connectedSinceMs = null
    }

    private fun recordAgeMs(record: MeshServerRecord, nowMs: Long): Long = timestampAgeMs(record.updatedAt, nowMs)

    private fun timestampAgeMs(value: String, nowMs: Long): Long {
        val instant = runCatching { Instant.parse(value) }.getOrNull() ?: return Long.MAX_VALUE
        return (nowMs - instant.toEpochMilliseconds()).coerceAtLeast(0)
    }
}

private data class UrlParts(val raw: String) {
    val host: String get() = raw.substringAfter("://", raw).substringBefore('/').substringBefore(':').lowercase()
}
