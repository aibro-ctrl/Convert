package chat.convert.backend.realtime

import chat.convert.backend.api.RealtimeEvent
import chat.convert.backend.db.appJson
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.Frame
import io.ktor.websocket.send
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class RealtimeHub {
    private class Connection(val session: DefaultWebSocketServerSession, val mutex: Mutex = Mutex())

    private val clients = ConcurrentHashMap<UUID, MutableSet<Connection>>()

    fun register(userId: UUID, session: DefaultWebSocketServerSession): Any {
        val connection = Connection(session)
        clients.computeIfAbsent(userId) { ConcurrentHashMap.newKeySet() }.add(connection)
        return connection
    }

    @Suppress("UNCHECKED_CAST")
    fun unregister(userId: UUID, handle: Any) {
        val connection = handle as? Connection ?: return
        clients[userId]?.remove(connection)
    }

    /** False only if the hub has been explicitly closed; used by mesh health. */
    @Volatile private var accepting = true
    fun isAcceptingConnections(): Boolean = accepting
    fun activeConnectionCount(): Int = clients.values.sumOf { it.size }
    fun close() { accepting = false }

    fun onlineUserIds(): Set<UUID> = clients.keys.toSet()

    fun isOnline(userId: UUID): Boolean = !clients[userId].isNullOrEmpty()

    suspend fun sendToUser(userId: UUID, event: RealtimeEvent) {
        val text = appJson.encodeToString(event)
        clients[userId]?.forEach { connection ->
            connection.mutex.withLock {
                runCatching { connection.session.send(Frame.Text(text)) }
            }
        }
    }

    suspend fun broadcast(userIds: Collection<UUID>, type: String, payload: JsonObject? = null, conversationId: String? = null) {
        val event = RealtimeEvent(type, payload, conversationId, Instant.now().toString())
        userIds.distinct().forEach { sendToUser(it, event) }
    }

    suspend fun broadcastAll(type: String, payload: JsonObject? = null) {
        val event = RealtimeEvent(type, payload, null, Instant.now().toString())
        clients.keys.forEach { sendToUser(it, event) }
    }
}
