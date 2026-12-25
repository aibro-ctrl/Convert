package chat.convert.backend.mesh

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.serialization.json.jsonObject

/**
 * Resolves explicitly configured hot-standby replicas for a home server.
 *
 * The target URL is only accepted after its `/api/v1/mesh/node` response presents the exact same
 * server id, public key fingerprint and a valid self-signature as the verified home record. This
 * allows a standby to serve the same home server identity without injecting unsigned routing data
 * into the federation directory.
 */
class MeshFailoverResolver(
    private val mesh: MeshService,
    private val targets: Map<String, String>,
) {
    private data class Cached(val baseUrl: String, val atMs: Long)

    private val cacheTtlMs = 45_000L
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Cached>()
    private fun cacheKey(home: ServerRecord): String = home.serverId + "|" + home.fingerprint.lowercase()
    private val log = org.slf4j.LoggerFactory.getLogger("MeshFailover")

    fun configured(serverId: String): String? = targets[serverId]?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }

    suspend fun resolve(home: ServerRecord, client: HttpClient): String? {
        val configured = configured(home.serverId) ?: return null
        val key = cacheKey(home)
        val cached = cache[key]
        if (cached != null && cached.baseUrl == configured && System.currentTimeMillis() - cached.atMs < cacheTtlMs) return cached.baseUrl
        return try {
            val response = client.get("$configured/api/v1/mesh/node")
            if (!response.status.isSuccess()) return null
            val parsed = runCatching {
                meshJson.parseToJsonElement(response.bodyAsText()).jsonObject["record"]?.let {
                    meshJson.decodeFromJsonElement(ServerRecord.serializer(), it)
                }
            }.getOrNull() ?: return null
            val valid = parsed.serverId == home.serverId &&
                parsed.fingerprint.equals(home.fingerprint, ignoreCase = true) &&
                parsed.publicKey == home.publicKey &&
                parsed.verify() &&
                mesh.isTrusted(parsed)
            if (!valid) {
                log.warn("Rejected standby target for {}: identity mismatch", home.serverId)
                cache.remove(key)
                return null
            }
            cache[key] = Cached(configured, System.currentTimeMillis())
            configured
        } catch (e: Exception) {
            log.debug("Standby target for {} is not reachable yet: {}", home.serverId, e.message)
            cache.remove(key)
            null
        }
    }

    /**
     * Proactively verifies configured standby targets so the first request after a home failure
     * does not pay for the standby identity check while the user is waiting.
     */
    suspend fun warm(client: HttpClient) {
        for (homeId in targets.keys) {
            val record = mesh.store.get(homeId)?.record ?: continue
            if (!record.verify() || !mesh.isTrusted(record)) continue
            resolve(record, client)
        }
    }

    fun invalidate(serverId: String) {
        cache.keys.removeIf { it.startsWith("$serverId|") }
    }
}
