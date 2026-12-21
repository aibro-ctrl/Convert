package chat.convert.shared.mesh

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Convert Mesh client protocol v1. This file is the Kotlin half of the cross-platform contract;
 * `src/services/mesh/protocol.ts` is the TypeScript mirror and both are exercised by the same
 * fixtures in `protocol/fixtures`.
 */
object MeshProtocol {
    const val VERSION = 1
    const val RECORD_DOMAIN = "convert-mesh-server-record-v1"
    const val HEALTH_DOMAIN = "convert-mesh-health-v1"

    val statuses: Set<String> = setOf("ONLINE", "DEGRADED", "OVERLOADED", "OFFLINE", "MAINTENANCE", "UNVERIFIED")

    @OptIn(ExperimentalEncodingApi::class)
    internal val base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_ORIGIN)

    @OptIn(ExperimentalEncodingApi::class)
    fun b64(bytes: ByteArray): String = base64.encode(bytes)

    fun b64(text: String): String = b64(text.encodeToByteArray())

    @OptIn(ExperimentalEncodingApi::class)
    fun unb64(value: String): ByteArray = base64.decode(value)

    fun unb64Text(value: String): String = unb64(value).decodeToString()

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { byte ->
        val v = byte.toInt() and 0xFF
        "0123456789abcdef"[v ushr 4].toString() + "0123456789abcdef"[v and 0x0F]
    }

    fun fingerprint(publicKeyRaw: ByteArray): String = "sha256:" + hex(MeshCrypto.sha256(publicKeyRaw))

    fun normalizeBaseUrl(url: String): String = url.trim().trimEnd('/')

    fun recordSigningPayload(record: MeshServerRecord): ByteArray {
        val caps = record.capabilities.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        val svcs = record.services.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        return listOf(
            RECORD_DOMAIN,
            "server_id=" + b64(record.serverId),
            "name=" + b64(record.name),
            "base_url=" + b64(normalizeBaseUrl(record.baseUrl)),
            "region=" + b64(record.region),
            "public_key=" + b64(record.publicKey),
            "software_version=" + b64(record.softwareVersion),
            "protocol_version=" + record.protocolVersion,
            "capabilities=" + caps.joinToString(",") { b64(it) },
            "services=" + svcs.joinToString(",") { b64(it) },
            "certificate_fingerprint=" + b64(record.certificateFingerprint),
            "public_discovery=" + record.publicDiscovery,
            "updated_at=" + b64(record.updatedAt),
        ).joinToString("\n").encodeToByteArray()
    }

    fun healthSigningPayload(report: MeshHealthReport): ByteArray {
        val checks = report.checks.toSortedMap().entries.joinToString(",") { (key, value) ->
            b64(key) + "=" + b64(value.toString())
        }
        return listOf(
            HEALTH_DOMAIN,
            "server_id=" + b64(report.serverId),
            "status=" + report.status,
            "checks=" + checks,
            "cpu_permille=" + report.cpuPermille,
            "memory_permille=" + report.memoryPermille,
            "disk_permille=" + report.diskPermille,
            "active_connections=" + report.activeConnections,
            "max_connections=" + report.maxConnections,
            "queue_depth=" + report.queueDepth,
            "delivery_lag_ms=" + report.deliveryLagMs,
            "updated_at=" + b64(report.updatedAt),
        ).joinToString("\n").encodeToByteArray()
    }
}

@Serializable
data class MeshServerRecord(
    @SerialName("serverId") val serverId: String,
    val name: String = "",
    val baseUrl: String = "",
    val region: String = "default",
    val publicKey: String = "",
    val fingerprint: String = "",
    val softwareVersion: String = "",
    val protocolVersion: Int = 1,
    val capabilities: List<String> = emptyList(),
    val services: List<String> = emptyList(),
    val certificateFingerprint: String = "",
    val publicDiscovery: Boolean = true,
    val updatedAt: String = "",
    val signature: String = "",
) {
    fun canonical(): MeshServerRecord = copy(
        baseUrl = MeshProtocol.normalizeBaseUrl(baseUrl),
        capabilities = capabilities.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted(),
        services = services.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted(),
    )

    /** Cryptographic verification only; pinning is enforced by [ServerIdentityVerifier]. */
    fun verifySignature(): Boolean {
        if (protocolVersion != MeshProtocol.VERSION) return false
        if (baseUrl.isBlank() || baseUrl != MeshProtocol.normalizeBaseUrl(baseUrl)) return false
        if (!baseUrl.startsWith("https://") && !baseUrl.startsWith("http://")) return false
        if (serverId.length !in 3..128) return false
        val key = runCatching { MeshProtocol.unb64(publicKey) }.getOrNull() ?: return false
        if (key.size != 32) return false
        if (fingerprint != MeshProtocol.fingerprint(key)) return false
        val sig = runCatching { MeshProtocol.unb64(signature) }.getOrNull() ?: return false
        if (sig.size != 64) return false
        return MeshCrypto.verifyEd25519(key, MeshProtocol.recordSigningPayload(this), sig)
    }
}

@Serializable
data class MeshHealthReport(
    val serverId: String = "",
    val status: String = "UNVERIFIED",
    val checks: Map<String, Boolean> = emptyMap(),
    val cpuPermille: Int = 0,
    val memoryPermille: Int = 0,
    val diskPermille: Int = 0,
    val activeConnections: Int = 0,
    val maxConnections: Int = 1,
    val queueDepth: Long = 0,
    val deliveryLagMs: Long = 0,
    val updatedAt: String = "",
    val signature: String = "",
) {
    fun verifyFor(record: MeshServerRecord): Boolean {
        if (serverId != record.serverId) return false
        if (status !in MeshProtocol.statuses) return false
        val key = runCatching { MeshProtocol.unb64(record.publicKey) }.getOrNull() ?: return false
        val sig = runCatching { MeshProtocol.unb64(signature) }.getOrNull() ?: return false
        if (sig.size != 64) return false
        return MeshCrypto.verifyEd25519(key, MeshProtocol.healthSigningPayload(this), sig)
    }
}

@Serializable
data class MeshDirectoryEntry(
    val record: MeshServerRecord,
    val health: MeshHealthReport? = null,
    val source: String = "peer",
    val observedStatus: String = "UNVERIFIED",
    val observedAt: String? = null,
    val lastSeenAt: String? = null,
    val latencyMs: Int? = null,
    val lastError: String? = null,
)

@Serializable
data class MeshDirectoryResponse(
    val protocolVersion: Int = 1,
    val issuedAt: String = "",
    val entries: List<MeshDirectoryEntry> = emptyList(),
)

@Serializable
data class MeshNodeResponse(
    val protocolVersion: Int = 1,
    val record: MeshServerRecord,
    val health: MeshHealthReport,
)

@Serializable
data class MeshRegistration(
    val protocolVersion: Int = 1,
    val record: MeshServerRecord,
    val health: MeshHealthReport,
)

@Serializable
data class MeshRegistrationResponse(
    val accepted: Boolean = false,
    val serverId: String? = null,
    val code: String? = null,
    val message: String? = null,
)

/** Client-side trusted-key store: TOFU on first sight, hard rejection on any later key change. */
interface MeshPinnedServerStore {
    fun fingerprintOf(serverId: String): String?
    fun pin(serverId: String, fingerprint: String)
}

class InMemoryMeshPinnedServerStore(initial: Map<String, String> = emptyMap()) : MeshPinnedServerStore {
    private val pins = initial.toMutableMap()
    override fun fingerprintOf(serverId: String): String? = pins[serverId]
    override fun pin(serverId: String, fingerprint: String) { pins[serverId] = fingerprint }
    fun snapshot(): Map<String, String> = pins.toMap()
}

data class MeshVerification(val ok: Boolean, val code: String) {
    companion object {
        val OK = MeshVerification(true, "OK")
        fun failed(code: String) = MeshVerification(false, code)
    }
}

class ServerIdentityVerifier(private val pins: MeshPinnedServerStore) {

    fun verifyRecord(record: MeshServerRecord): MeshVerification {
        if (!record.verifySignature()) return MeshVerification.failed("INVALID_RECORD_SIGNATURE")
        val pinned = pins.fingerprintOf(record.serverId)
        if (pinned == null) {
            pins.pin(record.serverId, record.fingerprint)
            return MeshVerification.OK
        }
        if (pinned != record.fingerprint) return MeshVerification.failed("SERVER_IDENTITY_CHANGED")
        return MeshVerification.OK
    }

    fun verifyHealth(record: MeshServerRecord, health: MeshHealthReport): MeshVerification {
        if (health.serverId != record.serverId) return MeshVerification.failed("HEALTH_SERVER_MISMATCH")
        if (!health.verifyFor(record)) return MeshVerification.failed("INVALID_HEALTH_SIGNATURE")
        return MeshVerification.OK
    }

    /** Verifies the record signature, pinned identity and (when present) the signed health report. */
    fun verifyEntry(entry: MeshDirectoryEntry): MeshVerification {
        val recordCheck = verifyRecord(entry.record)
        if (!recordCheck.ok) return recordCheck
        val health = entry.health
        if (health != null) {
            val healthCheck = verifyHealth(entry.record, health)
            if (!healthCheck.ok) return healthCheck
        }
        return MeshVerification.OK
    }
}
