package chat.convert.shared.storage

import kotlinx.serialization.Serializable

@Serializable
data class StoredSession(
    val baseUrl: String = "",
    val accessToken: String = "",
    val refreshToken: String? = null,
    val userId: String? = null,
    val username: String? = null,
    /** Stable id of the server that owns the account; gateways only proxy requests to it. */
    val homeServerId: String? = null,
)

interface SessionStore {
    fun load(): StoredSession?
    fun save(session: StoredSession)
    fun clear()
}

class InMemorySessionStore(initial: StoredSession? = null) : SessionStore {
    private var session: StoredSession? = initial
    override fun load(): StoredSession? = session
    override fun save(session: StoredSession) { this.session = session }
    override fun clear() { session = null }
}
