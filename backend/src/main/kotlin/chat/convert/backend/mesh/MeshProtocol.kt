package chat.convert.backend.mesh

import chat.convert.backend.db.appJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Convert Mesh wire protocol v1 (server side).
 *
 * Signatures are Ed25519 over an explicit, line-based, domain-separated payload. Every variable
 * field is base64url (unpadded, UTF-8) so the payload is unambiguous and trivial to reproduce in
 * Kotlin, TypeScript and any future platform. See protocol/MESH_PROTOCOL.md.
 */
object MeshProtocol {
    const val VERSION = 1
    const val SOFTWARE_VERSION = "2.1.0-mesh"
    const val RECORD_DOMAIN = "convert-mesh-server-record-v1"
    const val HEALTH_DOMAIN = "convert-mesh-health-v1"

    val statuses = setOf("ONLINE", "DEGRADED", "OVERLOADED", "OFFLINE", "MAINTENANCE", "UNVERIFIED")
    val requiredHealthChecks = setOf("api", "auth", "db", "realtime", "storage", "media", "federation")

    private val b64e: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val b64d: Base64.Decoder = Base64.getUrlDecoder()

    fun b64(bytes: ByteArray): String = b64e.encodeToString(bytes)
    fun b64(text: String): String = b64(text.toByteArray(Charsets.UTF_8))
    fun unb64(value: String): ByteArray = b64d.decode(value)
    fun unb64Text(value: String): String = String(unb64(value), Charsets.UTF_8)

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun fingerprint(publicKeyRaw: ByteArray): String = "sha256:" + hex(MeshCrypto.sha256(publicKeyRaw))

    fun normalizeBaseUrl(url: String): String = url.trim().trimEnd('/')
}

@Serializable
data class ServerRecord(
    val serverId: String,
    val name: String,
    val baseUrl: String,
    val region: String,
    val publicKey: String,
    val fingerprint: String,
    val softwareVersion: String = MeshProtocol.SOFTWARE_VERSION,
    val protocolVersion: Int = MeshProtocol.VERSION,
    val capabilities: List<String> = emptyList(),
    val services: List<String> = emptyList(),
    val certificateFingerprint: String = "",
    val publicDiscovery: Boolean = true,
    val updatedAt: String,
    val signature: String = "",
) {
    /** Payload exactly as defined by protocol v1; list order is normalized before signing. */
    fun signingPayload(): ByteArray {
        val caps = capabilities.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        val svcs = services.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        val lines = listOf(
            MeshProtocol.RECORD_DOMAIN,
            "server_id=" + MeshProtocol.b64(serverId),
            "name=" + MeshProtocol.b64(name),
            "base_url=" + MeshProtocol.b64(MeshProtocol.normalizeBaseUrl(baseUrl)),
            "region=" + MeshProtocol.b64(region),
            "public_key=" + MeshProtocol.b64(publicKey),
            "software_version=" + MeshProtocol.b64(softwareVersion),
            "protocol_version=" + protocolVersion,
            "capabilities=" + caps.joinToString(",") { MeshProtocol.b64(it) },
            "services=" + svcs.joinToString(",") { MeshProtocol.b64(it) },
            "certificate_fingerprint=" + MeshProtocol.b64(certificateFingerprint),
            "public_discovery=" + publicDiscovery,
            "updated_at=" + MeshProtocol.b64(updatedAt),
        )
        return lines.joinToString("\n").toByteArray(Charsets.UTF_8)
    }

    fun canonical(): ServerRecord = copy(
        baseUrl = MeshProtocol.normalizeBaseUrl(baseUrl),
        capabilities = capabilities.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted(),
        services = services.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted(),
    )

    fun verify(): Boolean {
        if (protocolVersion != MeshProtocol.VERSION) return false
        if (baseUrl != MeshProtocol.normalizeBaseUrl(baseUrl) || baseUrl.isBlank()) return false
        if (!baseUrl.startsWith("https://") && !baseUrl.startsWith("http://")) return false
        if (recordIdPattern.matches(serverId).not()) return false
        val key = runCatching { MeshProtocol.unb64(publicKey) }.getOrNull() ?: return false
        if (key.size != 32) return false
        if (fingerprint != MeshProtocol.fingerprint(key)) return false
        val sig = runCatching { MeshProtocol.unb64(signature) }.getOrNull() ?: return false
        if (sig.size != 64) return false
        return MeshCrypto.verify(key, signingPayload(), sig)
    }

    companion object {
        private val recordIdPattern = Regex("^[A-Za-z0-9._:-]{3,128}$")
        fun newId(configured: String? = null): String {
            val id = configured?.trim().takeUnless { it.isNullOrEmpty() } ?: java.util.UUID.randomUUID().toString()
            require(recordIdPattern.matches(id)) { "Invalid mesh server id: must match [A-Za-z0-9._:-]{3,128}" }
            return id
        }
    }
}

private fun MeshProtocol.b64(value: String): String = b64(value)

@Serializable
data class HealthReport(
    val serverId: String,
    val status: String,
    val checks: Map<String, Boolean> = emptyMap(),
    val cpuPermille: Int = 0,
    val memoryPermille: Int = 0,
    val diskPermille: Int = 0,
    val activeConnections: Int = 0,
    val maxConnections: Int = 200,
    val queueDepth: Long = 0,
    val deliveryLagMs: Long = 0,
    val updatedAt: String,
    val signature: String = "",
) {
    fun signingPayload(): ByteArray {
        val checks = checks.toSortedMap().entries.joinToString(",") { (k, v) ->
            MeshProtocol.b64(k) + "=" + MeshProtocol.b64(v.toString())
        }
        val lines = listOf(
            MeshProtocol.HEALTH_DOMAIN,
            "server_id=" + MeshProtocol.b64(serverId),
            "status=" + status,
            "checks=" + checks,
            "cpu_permille=" + cpuPermille,
            "memory_permille=" + memoryPermille,
            "disk_permille=" + diskPermille,
            "active_connections=" + activeConnections,
            "max_connections=" + maxConnections,
            "queue_depth=" + queueDepth,
            "delivery_lag_ms=" + deliveryLagMs,
            "updated_at=" + MeshProtocol.b64(updatedAt),
        )
        return lines.joinToString("\n").toByteArray(Charsets.UTF_8)
    }

    fun verify(record: ServerRecord): Boolean {
        if (serverId != record.serverId) return false
        if (status !in MeshProtocol.statuses) return false
        val key = runCatching { MeshProtocol.unb64(record.publicKey) }.getOrNull() ?: return false
        val sig = runCatching { MeshProtocol.unb64(signature) }.getOrNull() ?: return false
        if (sig.size != 64) return false
        return MeshCrypto.verify(key, signingPayload(), sig)
    }
}

@Serializable
data class MeshDirectoryEntry(
    val record: ServerRecord,
    val health: HealthReport? = null,
    val source: String = "peer",
    val observedStatus: String = "UNVERIFIED",
    val observedAt: String? = null,
    val lastSeenAt: String? = null,
    val latencyMs: Int? = null,
    val lastError: String? = null,
)

@Serializable
data class MeshDirectoryResponse(
    val protocolVersion: Int = MeshProtocol.VERSION,
    val issuedAt: String,
    val entries: List<MeshDirectoryEntry> = emptyList(),
)

@Serializable
data class MeshNodeResponse(
    val protocolVersion: Int = MeshProtocol.VERSION,
    val record: ServerRecord,
    val health: HealthReport,
)

@Serializable
data class MeshRegistration(
    val protocolVersion: Int = MeshProtocol.VERSION,
    val record: ServerRecord,
    val health: HealthReport,
)

@Serializable
data class MeshRegistrationResponse(
    val accepted: Boolean,
    val serverId: String? = null,
    val code: String? = null,
    val message: String? = null,
)

/** Minimal Ed25519 + SHA-256 helpers on JDK 21. Raw keys are 32 bytes, signatures 64 bytes. */
object MeshCrypto {
    private val X509_PREFIX = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
    )
    private val PKCS8_PREFIX = byteArrayOf(
        0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x04, 0x22, 0x04, 0x20,
    )

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    /** Returns (private seed, raw public key), both 32 bytes. */
    fun generate(): Pair<ByteArray, ByteArray> {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val priv = pair.private.encoded
        val pub = pair.public.encoded
        require(priv.size == PKCS8_PREFIX.size + 32) { "Unexpected Ed25519 private key encoding" }
        require(pub.size == X509_PREFIX.size + 32) { "Unexpected Ed25519 public key encoding" }
        return priv.copyOfRange(PKCS8_PREFIX.size, priv.size) to pub.copyOfRange(X509_PREFIX.size, pub.size)
    }

    fun sign(privateSeed: ByteArray, message: ByteArray): ByteArray {
        require(privateSeed.size == 32) { "Ed25519 seed must be 32 bytes" }
        val key: PrivateKey = KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(PKCS8_PREFIX + privateSeed))
        return Signature.getInstance("Ed25519").run {
            initSign(key)
            update(message)
            sign()
        }
    }

    fun verify(publicKeyRaw: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKeyRaw.size != 32 || signature.size != 64) return false
        return runCatching {
            val key: PublicKey = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(X509_PREFIX + publicKeyRaw))
            Signature.getInstance("Ed25519").run {
                initVerify(key)
                update(message)
                verify(signature)
            }
        }.getOrDefault(false)
    }
}

val meshJson: Json = appJson
