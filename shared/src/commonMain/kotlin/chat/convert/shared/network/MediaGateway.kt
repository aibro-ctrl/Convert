package chat.convert.shared.network

import io.ktor.http.Url

/**
 * Rewrites historical media links that still point to the account's home node so they are loaded
 * through the currently selected regional gateway (`/api/v1/gateway/<homeId>/api/v1/media/...`).
 * Only signed `/api/v1/media/` links belonging to the home or gateway host are touched.
 */
fun rewriteMediaThroughGateway(
    url: String,
    baseUrl: String,
    gatewayHomeId: String?,
    homeBaseUrl: String?,
): String {
    val homeId = gatewayHomeId?.trim().orEmpty()
    if (homeId.isEmpty() || url.isBlank()) return url
    val trimmed = url.trim()
    if (!(trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("//"))) return url
    val parsed = runCatching { Url(if (trimmed.startsWith("//")) "https:$trimmed" else trimmed) }.getOrNull() ?: return url
    if (!parsed.encodedPath.startsWith("/api/v1/media/")) return url
    val host = parsed.host.lowercase()
    val homeHost = homeBaseUrl?.let { runCatching { Url(it).host }.getOrNull()?.lowercase() }
    val gatewayHost = runCatching { Url(baseUrl).host }.getOrNull()?.lowercase()
    val matchesHome = homeHost != null && host == homeHost
    val matchesGateway = gatewayHost != null && host == gatewayHost
    if (!matchesHome && !matchesGateway) return url
    val prefix = "/api/v1/gateway/$homeId"
    if (parsed.encodedPath.startsWith("$prefix/")) return url
    val query = if (parsed.encodedQuery.isNotEmpty()) "?" + parsed.encodedQuery else ""
    // Gateway route layout: /api/v1/gateway/<homeId>/<path-after-/api/v1>.
    val suffix = parsed.encodedPath.removePrefix("/api/v1")
    return baseUrl.trimEnd('/') + prefix + suffix + query
}

/** Global bridge so platform image/audio loaders can resolve gateway-relative media URLs. */
object MediaUrlResolver {
    @Volatile private var resolver: ((String) -> String)? = null

    fun install(resolver: ((String) -> String)?) {
        this.resolver = resolver
    }

    fun resolve(url: String?): String? {
        if (url.isNullOrBlank()) return url
        return resolver?.invoke(url) ?: url
    }
}
