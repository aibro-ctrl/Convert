package chat.convert.backend.mesh

import chat.convert.backend.db.Db
import chat.convert.backend.db.exec
import chat.convert.backend.db.query
import chat.convert.backend.db.queryOne
import chat.convert.backend.db.strOrNull
import kotlinx.serialization.encodeToString
import java.sql.ResultSet
import java.time.Instant

enum class MeshUpsertResult { CREATED, UPDATED, REJECTED_KEY_CHANGE }

interface MeshDirectoryStore {
    fun upsert(entry: MeshDirectoryEntry): MeshUpsertResult
    fun get(serverId: String): MeshDirectoryEntry?
    fun list(): List<MeshDirectoryEntry>
    fun updateObservation(
        serverId: String,
        success: Boolean,
        reportedStatus: String?,
        latencyMs: Int?,
        error: String?,
        failureThreshold: Int,
        recoveryThreshold: Int,
        now: Instant,
    ): MeshDirectoryEntry?
}

/**
 * PostgreSQL-backed directory copy. Pinned fingerprints are write-once: an attempt to re-register an
 * existing server id with a different public key is rejected and never overwrites the stored record.
 */
class PgMeshDirectoryStore(private val db: Db) : MeshDirectoryStore {

    override fun upsert(entry: MeshDirectoryEntry): MeshUpsertResult = db.tx { c ->
        val record = entry.record.canonical()
        val existingFingerprint = c.queryOne("select fingerprint from mesh_servers where server_id = ?", record.serverId) { it.getString("fingerprint") }
        if (existingFingerprint == null) {
            c.exec(
                """insert into mesh_servers
                   (server_id, fingerprint, record_json, health_json, source, first_seen_at, updated_at, last_seen_at,
                    observed_status, observed_at, latency_ms, consecutive_failures, consecutive_successes, last_error)
                   values (?, ?, ?::jsonb, ?::jsonb, ?, now(), now(), ?::timestamptz, ?, ?::timestamptz, ?, 0, 0, ?)""",
                record.serverId, record.fingerprint, meshJson.encodeToString(record),
                entry.health?.let { meshJson.encodeToString(it) }, entry.source,
                entry.lastSeenAt, entry.observedStatus, entry.observedAt, entry.latencyMs, entry.lastError,
            )
            MeshUpsertResult.CREATED
        } else if (existingFingerprint != record.fingerprint) {
            MeshUpsertResult.REJECTED_KEY_CHANGE
        } else {
            c.exec(
                """update mesh_servers set record_json = ?::jsonb, health_json = coalesce(?::jsonb, health_json),
                       source = ?, updated_at = now(), last_seen_at = coalesce(?::timestamptz, last_seen_at),
                       observed_status = ?, observed_at = ?::timestamptz, latency_ms = coalesce(?, latency_ms), last_error = ?
                   where server_id = ?""",
                meshJson.encodeToString(record), entry.health?.let { meshJson.encodeToString(it) },
                entry.source, entry.lastSeenAt, entry.observedStatus, entry.observedAt, entry.latencyMs, entry.lastError, record.serverId,
            )
            MeshUpsertResult.UPDATED
        }
    }

    override fun get(serverId: String): MeshDirectoryEntry? = db.readOnly { c ->
        c.queryOne("select * from mesh_servers where server_id = ?", serverId) { it.toEntry() }
    }

    override fun list(): List<MeshDirectoryEntry> = db.readOnly { c ->
        c.query("select * from mesh_servers order by server_id") { it.toEntry() }
    }

    override fun updateObservation(
        serverId: String,
        success: Boolean,
        reportedStatus: String?,
        latencyMs: Int?,
        error: String?,
        failureThreshold: Int,
        recoveryThreshold: Int,
        now: Instant,
    ): MeshDirectoryEntry? = db.tx { c ->
        val row = c.queryOne("select observed_status, consecutive_failures, consecutive_successes from mesh_servers where server_id = ?", serverId) {
            Triple(it.getString("observed_status"), it.getInt("consecutive_failures"), it.getInt("consecutive_successes"))
        } ?: return@tx null
        val (current, failures, successes) = row
        val reported = reportedStatus?.takeIf { it in MeshProtocol.statuses && it != "UNVERIFIED" } ?: "ONLINE"
        var nextStatus = current
        var nextFailures = 0
        var nextSuccesses = 0
        if (success) {
            nextSuccesses = successes + 1
            nextStatus = when (current) {
                "OFFLINE" -> if (nextSuccesses >= recoveryThreshold.coerceAtLeast(1)) reported else current
                // A confirmed failure below the threshold may be reported as degraded/overloaded by the node.
                "DEGRADED", "OVERLOADED", "ONLINE", "MAINTENANCE" -> reported
                else -> reported // UNVERIFIED -> first verified probe confirms identity and health
            }
            c.exec(
                """update mesh_servers set observed_status = ?, observed_at = ?, latency_ms = ?, last_seen_at = ?,
                       consecutive_failures = 0, consecutive_successes = ?, last_error = null where server_id = ?""",
                nextStatus, now, latencyMs, now, nextSuccesses, serverId,
            )
        } else {
            nextFailures = failures + 1
            if (current != "UNVERIFIED" && nextFailures >= failureThreshold.coerceAtLeast(1)) nextStatus = "OFFLINE"
            c.exec(
                """update mesh_servers set observed_status = ?, observed_at = ?, latency_ms = null,
                       consecutive_failures = ?, consecutive_successes = 0, last_error = ? where server_id = ?""",
                nextStatus, now, nextFailures, error?.take(300), serverId,
            )
        }
        c.queryOne("select * from mesh_servers where server_id = ?", serverId) { it.toEntry() }
    }

    private fun ResultSet.toEntry(): MeshDirectoryEntry {
        val record = meshJson.decodeFromString<ServerRecord>(getString("record_json"))
        val health = getString("health_json")?.let { meshJson.decodeFromString<HealthReport>(it) }
        return MeshDirectoryEntry(
            record = record,
            health = health,
            source = getString("source"),
            observedStatus = getString("observed_status"),
            observedAt = getTimestamp("observed_at")?.toInstant()?.toString(),
            lastSeenAt = getTimestamp("last_seen_at")?.toInstant()?.toString(),
            latencyMs = getInt("latency_ms").takeUnless { wasNull() },
            lastError = strOrNull("last_error"),
        )
    }
}
