package chat.convert.shared.mesh

import kotlin.math.roundToInt

data class MeshCandidate(
    val record: MeshServerRecord,
    val health: MeshHealthReport?,
    val latencyMs: Int?,
    val healthAgeMs: Long,
    /** Set by the connection manager when its own probe failed (e.g. OFFLINE). */
    val statusOverride: String? = null,
)

data class MeshSelectionConfig(
    /** Null means no geographic/region preference: actual latency and load decide. */
    val preferredRegion: String? = null,
    val regionPenaltyMs: Int = 150,
    val maxLatencyMs: Int = 2000,
    val maxHealthAgeMs: Long = 120_000,
    val allowDegraded: Boolean = false,
    val degradedPenaltyMs: Int = 800,
    val loadPenaltyWeightMs: Int = 120,
    val connectionPenaltyWeightMs: Int = 80,
    val queuePenaltyPerMessageMs: Int = 2,
    val maxQueuePenaltyMs: Int = 200,
    /** A challenger must be better by strictly more than this to replace a healthy current server. */
    val hysteresisImprovementMs: Int = 150,
    /** Minimum time a connection should live before a latency-driven switch is allowed. */
    val minConnectionDurationMs: Long = 60_000,
    val requiredCapabilities: List<String> = listOf("messaging"),
    /** When set (manual server choice), only this verified server id is eligible. */
    val manualServerId: String? = null,
)

data class MeshScoredCandidate(
    val serverId: String,
    val region: String,
    val latencyMs: Int?,
    val status: String,
    val score: Int?,
    val eligible: Boolean,
    val exclusionReason: String? = null,
)

data class MeshSelectionDecision(
    val selectedServerId: String,
    val currentServerId: String?,
    val switched: Boolean,
    val reason: String,
    val selectedScore: Int,
    val ranked: List<MeshScoredCandidate>,
    val excluded: List<MeshScoredCandidate>,
)

object MeshSelectionReasons {
    const val BEST_SCORE = "BEST_SCORE"
    const val KEEP_CURRENT = "KEEP_CURRENT"
    const val HYSTERESIS_MIN_DURATION = "HYSTERESIS_MIN_DURATION"
    const val HYSTERESIS_IMPROVEMENT = "HYSTERESIS_IMPROVEMENT"
    const val CURRENT_UNHEALTHY = "CURRENT_UNHEALTHY"
    const val BETTER_SCORE = "BETTER_SCORE"
}

object MeshExclusionReasons {
    const val STATUS_OFFLINE = "STATUS_OFFLINE"
    const val STATUS_OVERLOADED = "STATUS_OVERLOADED"
    const val STATUS_MAINTENANCE = "STATUS_MAINTENANCE"
    const val STATUS_DEGRADED = "STATUS_DEGRADED"
    const val STATUS_UNVERIFIED = "STATUS_UNVERIFIED"
    const val NO_LATENCY = "NO_LATENCY"
    const val LATENCY_TOO_HIGH = "LATENCY_TOO_HIGH"
    const val HEALTH_STALE = "HEALTH_STALE"
    const val PROTOCOL_UNSUPPORTED = "PROTOCOL_UNSUPPORTED"
    const val MISSING_CAPABILITY = "MISSING_CAPABILITY"
    const val MANUAL_SERVER_MISMATCH = "MANUAL_SERVER_MISMATCH"
}

/**
 * Deterministic, side-effect-free server selection shared by all Kotlin clients (Android, Desktop).
 * The TypeScript implementation in `src/services/mesh/selection.ts` must return identical results
 * for `protocol/fixtures/selection-scenarios.json`.
 *
 * Order of decisions:
 *  1. filter out anything that is not verified/healthy/compatible/fresh;
 *  2. score eligible candidates by measured latency + region penalty + load penalty;
 *  3. keep a healthy current server unless the challenger is better by more than the hysteresis
 *     threshold and the connection is older than the minimum duration; fail over immediately when
 *     the current server is no longer eligible.
 */
class ServerSelectionEngine(private val config: MeshSelectionConfig = MeshSelectionConfig()) {

    fun select(
        candidates: List<MeshCandidate>,
        nowMs: Long,
        currentServerId: String? = null,
        connectedSinceMs: Long? = null,
    ): MeshSelectionDecision? {
        val ranked = ArrayList<MeshScoredCandidate>()
        val excluded = ArrayList<MeshScoredCandidate>()
        val eligibleRaw = ArrayList<Pair<MeshScoredCandidate, Int>>() // scored candidate to tie-break rank

        for (candidate in candidates) {
            val record = candidate.record
            val status = effectiveStatus(candidate)
            val base = MeshScoredCandidate(
                serverId = record.serverId,
                region = record.region,
                latencyMs = candidate.latencyMs,
                status = status,
                score = null,
                eligible = false,
            )
            val exclusion = when {
                config.manualServerId != null && record.serverId != config.manualServerId -> MeshExclusionReasons.MANUAL_SERVER_MISMATCH
                record.protocolVersion != MeshProtocol.VERSION -> MeshExclusionReasons.PROTOCOL_UNSUPPORTED
                config.requiredCapabilities.any { it !in record.capabilities } -> MeshExclusionReasons.MISSING_CAPABILITY
                status == "OFFLINE" -> MeshExclusionReasons.STATUS_OFFLINE
                status == "OVERLOADED" -> MeshExclusionReasons.STATUS_OVERLOADED
                status == "MAINTENANCE" -> MeshExclusionReasons.STATUS_MAINTENANCE
                status == "DEGRADED" && !config.allowDegraded -> MeshExclusionReasons.STATUS_DEGRADED
                status == "UNVERIFIED" || status !in MeshProtocol.statuses -> MeshExclusionReasons.STATUS_UNVERIFIED
                candidate.health == null -> MeshExclusionReasons.STATUS_UNVERIFIED
                candidate.healthAgeMs > config.maxHealthAgeMs -> MeshExclusionReasons.HEALTH_STALE
                candidate.latencyMs == null -> MeshExclusionReasons.NO_LATENCY
                candidate.latencyMs < 0 -> MeshExclusionReasons.NO_LATENCY
                candidate.latencyMs > config.maxLatencyMs -> MeshExclusionReasons.LATENCY_TOO_HIGH
                else -> null
            }
            if (exclusion != null) {
                excluded.add(base.copy(exclusionReason = exclusion))
                continue
            }
            val health = candidate.health!!
            val latency = candidate.latencyMs!!
            val regionPenalty = if (config.preferredRegion != null && !record.region.equals(config.preferredRegion, ignoreCase = true)) config.regionPenaltyMs else 0
            val degradedPenalty = if (status == "DEGRADED") config.degradedPenaltyMs else 0
            val loadPenalty = loadPenalty(health)
            val score = latency + regionPenalty + degradedPenalty + loadPenalty
            val scored = base.copy(score = score, eligible = true)
            eligibleRaw.add(scored to tieBreakRank(record.region))
            ranked.add(scored)
        }

        if (ranked.isEmpty()) return null
        ranked.sortWith(compareBy<MeshScoredCandidate> { it.score ?: Int.MAX_VALUE }.thenBy { candidate -> tieBreakRank(candidate.region) }.thenBy { it.serverId })
        excluded.sortWith(compareBy<MeshScoredCandidate> { it.serverId })

        fun decision(selected: MeshScoredCandidate, current: MeshScoredCandidate?, switched: Boolean, reason: String): MeshSelectionDecision =
            MeshSelectionDecision(
                selectedServerId = selected.serverId,
                currentServerId = currentServerId,
                switched = switched,
                reason = reason,
                selectedScore = selected.score ?: 0,
                ranked = ranked.toList(),
                excluded = excluded.toList(),
            )

        val best = ranked.first()
        val current = ranked.firstOrNull { it.serverId == currentServerId }
        if (current == null) {
            return decision(best, null, currentServerId != null, if (currentServerId != null) MeshSelectionReasons.CURRENT_UNHEALTHY else MeshSelectionReasons.BEST_SCORE)
        }
        if (best.serverId == current.serverId) {
            return decision(current, current, false, MeshSelectionReasons.KEEP_CURRENT)
        }
        if (connectedSinceMs != null && nowMs - connectedSinceMs < config.minConnectionDurationMs) {
            return decision(current, current, false, MeshSelectionReasons.HYSTERESIS_MIN_DURATION)
        }
        if ((best.score ?: 0) + config.hysteresisImprovementMs >= (current.score ?: 0)) {
            return decision(current, current, false, MeshSelectionReasons.HYSTERESIS_IMPROVEMENT)
        }
        return decision(best, current, true, MeshSelectionReasons.BETTER_SCORE)
    }

    fun effectiveStatus(candidate: MeshCandidate): String = candidate.statusOverride ?: candidate.health?.status ?: "UNVERIFIED"

    private fun loadPenalty(health: MeshHealthReport): Int {
        val cpu = health.cpuPermille.coerceIn(0, 1000)
        val memory = health.memoryPermille.coerceIn(0, 1000)
        val disk = health.diskPermille.coerceIn(0, 1000)
        val resourcePenalty = (((cpu + memory + disk) / 3.0) / 1000.0 * config.loadPenaltyWeightMs).roundToInt()
        val connectionRatio = (health.activeConnections.toDouble() / health.maxConnections.coerceAtLeast(1).toDouble()).coerceIn(0.0, 1.5)
        val connectionPenalty = (connectionRatio * config.connectionPenaltyWeightMs).roundToInt()
        val queuePenalty = minOf(health.queueDepth.coerceAtLeast(0) * config.queuePenaltyPerMessageMs, config.maxQueuePenaltyMs.toLong()).toInt()
        return resourcePenalty + connectionPenalty + queuePenalty
    }

    private fun tieBreakRank(region: String): Int =
        if (config.preferredRegion != null && region.equals(config.preferredRegion, ignoreCase = true)) 0 else 1
}
