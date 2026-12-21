package chat.convert.backend.repo

import chat.convert.backend.db.Db
import chat.convert.backend.db.appJson
import chat.convert.backend.db.exec
import chat.convert.backend.db.instant
import chat.convert.backend.db.query
import chat.convert.backend.db.queryOne
import chat.convert.backend.db.strOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

@Serializable
data class SyncEventDto(
    val id: Long,
    val type: String,
    val payload: JsonObject? = null,
    val conversationId: String? = null,
    val createdAt: String,
    val cursor: String,
)

@Serializable
data class SyncResponse(
    val protocolVersion: Int = 1,
    val events: List<SyncEventDto> = emptyList(),
    val nextCursor: String,
    val hasMore: Boolean = false,
)

/**
 * Per-user event log used by `GET /api/v1/sync?cursor=...`. Events are appended for durable
 * realtime event types (messages, conversations, calls, friendships) and replayed in id order.
 * A cursor is the last seen event id as a decimal string; `null` means "start from now" and returns
 * the current head without backlog (initial login already loads state through REST endpoints).
 */
class SyncRepository(private val db: Db, private val retentionDays: Int = 30) {
    private val lastPruneMs = AtomicLong(0)

    fun append(userIds: Collection<UUID>, type: String, payload: JsonObject?, conversationId: String?): Int {
        val ids = userIds.distinct()
        if (ids.isEmpty()) return 0
        pruneOccasionally()
        val conversationUuid = conversationId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val payloadText = payload?.toString()
        return db.tx { c ->
            ids.forEach { userId ->
                c.exec(
                    "insert into sync_events (user_id, type, payload, conversation_id) values (?, ?, ?::jsonb, ?)",
                    userId, type, payloadText, conversationUuid,
                )
            }
            ids.size
        }
    }

    fun page(userId: UUID, afterCursor: Long?, limit: Int): SyncResponse {
        val safeLimit = limit.coerceIn(1, 500)
        if (afterCursor == null) {
            val head = db.readOnly { c -> c.queryOne("select coalesce(max(id), 0) as head from sync_events where user_id = ?", userId) { it.getLong("head") } ?: 0L }
            return SyncResponse(nextCursor = head.toString())
        }
        val rows = db.readOnly { c ->
            c.query(
                "select id, type, payload, conversation_id, created_at from sync_events where user_id = ? and id > ? order by id asc limit ?",
                userId, afterCursor, safeLimit + 1,
            ) { rs ->
                SyncEventDto(
                    id = rs.getLong("id"),
                    type = rs.getString("type"),
                    payload = rs.strOrNull("payload")?.let { runCatching { appJson.parseToJsonElement(it) as? JsonObject }.getOrNull() },
                    conversationId = rs.getString("conversation_id"),
                    createdAt = rs.instant("created_at").toString(),
                    cursor = rs.getLong("id").toString(),
                )
            }
        }
        val hasMore = rows.size > safeLimit
        val page = if (hasMore) rows.take(safeLimit) else rows
        val nextCursor = page.lastOrNull()?.cursor ?: afterCursor.toString()
        return SyncResponse(events = page, nextCursor = nextCursor, hasMore = hasMore)
    }

    /** Test/maintenance helper: number of stored events for a user. */
    fun count(userId: UUID): Long = db.readOnly { c ->
        c.queryOne("select count(*) as c from sync_events where user_id = ?", userId) { it.getLong("c") } ?: 0L
    }

    private fun pruneOccasionally() {
        val now = System.currentTimeMillis()
        val last = lastPruneMs.get()
        if (now - last < 3_600_000L) return
        if (!lastPruneMs.compareAndSet(last, now)) return
        runCatching {
            db.tx { c -> c.exec("delete from sync_events where created_at < now() - make_interval(days => ?)", retentionDays) }
        }
    }
}
