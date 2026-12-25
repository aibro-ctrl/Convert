package chat.convert.backend.mesh

import chat.convert.backend.AppConfig
import chat.convert.backend.auth.AuthGateway
import chat.convert.backend.db.Db
import chat.convert.backend.db.queryOne
import chat.convert.backend.realtime.RealtimeHub
import chat.convert.backend.storage.FileStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.io.File
import java.lang.management.ManagementFactory
import java.time.Instant
import java.util.UUID

/**
 * Multi-signal node health. HTTP reachability alone is not health: the report aggregates database,
 * authentication, realtime, storage, media and federation checks plus CPU/RAM/disk/connections.
 *
 * The published status is stabilized with failure/recovery thresholds so a single transient probe
 * failure does not flap the directory status. Raw values are kept in the checks and resource gauges.
 */
class MeshHealthService(
    private val config: AppConfig,
    private val db: Db,
    private val auth: AuthGateway,
    private val storage: FileStorage,
    private val hub: RealtimeHub,
    private val serverId: String,
    private val mediaProbe: suspend () -> Boolean = { defaultMediaProbe(config.livekitUrl, config.meshHealthTimeoutSeconds) },
) {
    private val log = LoggerFactory.getLogger("MeshHealth")
    private val mutex = Mutex()
    private val stateLock = Any()
    private var cached: RawHealth? = null
    private var everEvaluated = false
    private var publishedStatus = "UNVERIFIED"
    private var pendingUnhealthy = 0
    private var pendingHealthy = 0

    private data class RawHealth(val report: HealthReport, val rawStatus: String)

    suspend fun current(force: Boolean = false): HealthReport {
        mutex.lock()
        try {
            val now = Instant.now()
            val existing = cached
            if (!force && existing != null && Instant.parse(existing.report.updatedAt).plusSeconds(2).isAfter(now)) {
                return existing.report
            }
            val raw = evaluateRaw(now)
            val report = synchronized(stateLock) {
                val published = stabilize(raw.rawStatus)
                raw.report.copy(status = published, updatedAt = now.toString())
            }
            cached = RawHealth(report, raw.rawStatus)
            return report
        } finally {
            mutex.unlock()
        }
    }

    /** True when the currently published health is acceptable for routing. */
    suspend fun rawStatus(force: Boolean = false): String {
        current(force)
        return cached?.rawStatus ?: "UNVERIFIED"
    }

    private fun stabilize(raw: String): String {
        if (!everEvaluated) {
            everEvaluated = true
            publishedStatus = raw
            pendingHealthy = 0
            pendingUnhealthy = 0
            return publishedStatus
        }
        if (raw == publishedStatus) {
            pendingHealthy = 0
            pendingUnhealthy = 0
            return publishedStatus
        }
        return if (raw == "ONLINE") {
            pendingUnhealthy = 0
            pendingHealthy++
            if (pendingHealthy >= config.meshRecoveryThreshold.coerceAtLeast(1)) {
                pendingHealthy = 0
                publishedStatus = "ONLINE"
            }
            publishedStatus
        } else {
            pendingHealthy = 0
            pendingUnhealthy++
            if (pendingUnhealthy >= config.meshFailureThreshold.coerceAtLeast(1)) {
                pendingUnhealthy = 0
                publishedStatus = raw
            }
            publishedStatus
        }
    }

    private suspend fun evaluateRaw(now: Instant): RawHealth {
        val timeoutMs = (config.meshHealthTimeoutSeconds.coerceAtLeast(1) * 1000)
        val checks = coroutineScope {
            val dbCheck = async { probe { db.readOnly { c -> c.queryOne("select 1 as ok") { it.getInt("ok") } == 1 } } }
            val authCheck = async { probe { auth.healthCheck() } }
            val realtimeCheck = async { probe { hub.isAcceptingConnections() } }
            val storageCheck = async { probe { storageProbe() } }
            val mediaCheck = async { probe { mediaProbe() } }
            val federationCheck = async {
                probe {
                    db.readOnly { c -> c.queryOne("select count(*) as c from mesh_servers") { it.getInt("c") } != null }
                }
            }
            linkedMapOf(
                "api" to true, // this handler is executing, so the API layer is serving requests
                "auth" to (withTimeoutOrNull(timeoutMs.toLong()) { authCheck.await() } ?: false),
                "db" to (withTimeoutOrNull(timeoutMs.toLong()) { dbCheck.await() } ?: false),
                "realtime" to (withTimeoutOrNull(timeoutMs.toLong()) { realtimeCheck.await() } ?: false),
                "storage" to (withTimeoutOrNull(timeoutMs.toLong()) { storageCheck.await() } ?: false),
                "media" to (withTimeoutOrNull(timeoutMs.toLong()) { mediaCheck.await() } ?: false),
                "federation" to (withTimeoutOrNull(timeoutMs.toLong()) { federationCheck.await() } ?: false),
            )
        }
        val (cpu, memory, disk) = resources()
        val active = hub.activeConnectionCount()
        val overloaded = cpu >= 900 || memory >= 920 || active >= config.meshMaxConnections.coerceAtLeast(1)
        // Media (LiveKit) is an optional service: a node that does not advertise the "media"
        // capability is still fully ONLINE for messaging even when no LiveKit is configured.
        val mediaAdvertised = "media" in config.meshCapabilities
        val allChecksOk = checks.all { (name, ok) -> ok || (name == "media" && !mediaAdvertised) }
        val rawStatus = when {
            config.meshMaintenance -> "MAINTENANCE"
            !allChecksOk -> "DEGRADED"
            overloaded -> "OVERLOADED"
            else -> "ONLINE"
        }
        val report = HealthReport(
            serverId = serverId,
            status = publishedStatus,
            checks = checks,
            cpuPermille = cpu,
            memoryPermille = memory,
            diskPermille = disk,
            activeConnections = active,
            maxConnections = config.meshMaxConnections.coerceAtLeast(1),
            queueDepth = 0, // Federation delivery queue is introduced in Stage 2; no fabricated numbers.
            deliveryLagMs = 0,
            updatedAt = now.toString(),
        )
        return RawHealth(report, rawStatus)
    }

    private suspend fun probe(block: suspend () -> Boolean): Boolean = try {
        withContext(Dispatchers.IO) { block() }
    } catch (e: Exception) {
        log.debug("Mesh health probe failed: {}", e.message)
        false
    }

    private suspend fun storageProbe(): Boolean {
        val probeBytes = "convert-mesh-health-probe".toByteArray()
        val stored = storage.upload(UUID(0, 0), "mesh-healthcheck.txt", "text/plain", probeBytes)
        return try {
            val downloaded = storage.download(stored.bucket, stored.path)
            downloaded != null && downloaded.contentEquals(probeBytes)
        } finally {
            runCatching { storage.delete(stored.bucket, stored.path) }
        }
    }

    private fun resources(): Triple<Int, Int, Int> {
        val os = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean
        val cpu = os?.systemCpuLoad?.takeIf { it >= 0.0 }?.let { (it * 1000).toInt().coerceIn(0, 1000) } ?: 0
        // Runtime heap utilization is used instead of host "free" memory: on macOS the latter excludes
        // reclaimable cache and would mark an idle node as ~99% full.
        val runtime = Runtime.getRuntime()
        val maxMem = runtime.maxMemory().coerceAtLeast(1L)
        val usedMem = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        val memory = ((usedMem.toDouble() / maxMem) * 1000).toInt().coerceIn(0, 1000)
        val storageFile = File(config.localStorageDir.toString())
        val probeRoot = generateSequence(storageFile) { it.parentFile }.firstOrNull { it.exists() } ?: File(".")
        val totalDisk = probeRoot.totalSpace
        val disk = if (totalDisk > 0) (((totalDisk - probeRoot.usableSpace).toDouble() / totalDisk) * 1000).toInt().coerceIn(0, 1000) else 0
        return Triple(cpu, memory, disk)
    }

    companion object {
        fun defaultMediaUrl(livekitUrl: String): String {
            val base = livekitUrl.trim().trimEnd('/')
            return when {
                base.startsWith("wss://") -> "https://" + base.removePrefix("wss://")
                base.startsWith("ws://") -> "http://" + base.removePrefix("ws://")
                else -> base
            } + "/"
        }

        suspend fun defaultMediaProbe(livekitUrl: String, timeoutSeconds: Long): Boolean {
            if (livekitUrl.isBlank()) return false
            // A tiny blocking probe on the IO dispatcher avoids creating a fresh Ktor/CIO thread
            // pool on every mesh/node health evaluation (important on memory-constrained nodes).
            val timeoutMs = (timeoutSeconds.coerceAtLeast(1) * 1000).toInt()
            val connection = runCatching {
                (java.net.URL(defaultMediaUrl(livekitUrl)).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                }
            }.getOrNull() ?: return false
            return try {
                val code = connection.responseCode
                code in 200..399
            } catch (e: Exception) {
                false
            } finally {
                runCatching { connection.disconnect() }
            }
        }
    }
}
