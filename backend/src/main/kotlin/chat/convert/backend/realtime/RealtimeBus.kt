package chat.convert.backend.realtime

import chat.convert.backend.api.RealtimeEvent
import chat.convert.backend.db.Db
import chat.convert.backend.db.appJson
import chat.convert.backend.db.exec
import chat.convert.backend.db.queryOne
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.postgresql.PGConnection
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Horizontal realtime fan-out through PostgreSQL LISTEN/NOTIFY.
 *
 * Every replica owns only its local WebSocket sessions. A hub publishes an event by inserting it
 * into `realtime_bus` and calling `pg_notify`; all replicas receive the notification id, load the
 * row once and deliver it to their local sessions. `origin` prevents a replica from delivering
 * the same event twice (it already delivered it locally when publishing).
 */
class RealtimeBus(
    private val db: Db,
    val instanceId: String = UUID.randomUUID().toString(),
) {
    private val log = LoggerFactory.getLogger("RealtimeBus")

    suspend fun publish(targets: Collection<UUID>?, event: RealtimeEvent) {
        withContext(Dispatchers.IO) {
            runCatching {
                db.tx { c ->
                    val targetsJson = if (targets == null) null else JsonArray(targets.map { JsonPrimitive(it.toString()) })
                    val id = c.queryOne(
                        "insert into realtime_bus (origin, targets, event_json) values (?, ?::jsonb, ?::jsonb) returning id",
                        instanceId, targetsJson, appJson.encodeToString(event),
                    ) { it.getLong("id") } ?: return@tx
                    c.queryOne("select pg_notify('convert_realtime', ?)", id.toString()) { true }
                }
            }.onFailure { log.warn("Realtime bus publish failed: {}", it.message) }
        }
    }

    /** Starts the LISTEN loop; [onRemoteEvent] receives (targets|null for all, event) for other replicas. */
    fun start(scope: CoroutineScope, onRemoteEvent: suspend (List<UUID>?, RealtimeEvent) -> Unit): Job = scope.launch(Dispatchers.IO) {
        var lastCleanup = 0L
        while (isActive) {
            var connection: java.sql.Connection? = null
            try {
                connection = db.openConnection()
                connection.createStatement().use { it.execute("LISTEN convert_realtime") }
                val pg = connection.unwrap(PGConnection::class.java)
                while (isActive) {
                    val notifications = pg.getNotifications(500)
                    if (notifications != null) {
                        for (notification in notifications) {
                            val id = notification.parameter?.trim()?.toLongOrNull() ?: continue
                            val row = db.readOnly { c ->
                                c.queryOne(
                                    "select origin, targets::text as targets, event_json::text as event_json from realtime_bus where id = ?",
                                    id,
                                ) { Triple(it.getString("origin"), it.getString("targets"), it.getString("event_json")) }
                            } ?: continue
                            if (row.first == instanceId) continue
                            val event = runCatching { appJson.decodeFromString(RealtimeEvent.serializer(), row.third) }.getOrNull() ?: continue
                            val targets = row.second?.let { raw ->
                                runCatching { appJson.parseToJsonElement(raw).jsonArray.mapNotNull { runCatching { UUID.fromString(it.jsonPrimitive.content) }.getOrNull() } }.getOrNull()
                            }
                            // Row may be malformed; JsonNull means broadcast to every local user.
                            val targetIds = if (row.second == null || row.second == "null") null else targets
                            runCatching { onRemoteEvent(targetIds, event) }.onFailure { log.debug("Realtime bus dispatch failed: {}", it.message) }
                        }
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastCleanup > 60_000) {
                        lastCleanup = now
                        runCatching { db.tx { c -> c.exec("delete from realtime_bus where created_at < now() - interval '1 hour'") } }
                    }
                }
            } catch (e: Exception) {
                if (isActive) log.debug("Realtime bus listener reconnecting: {}", e.message)
                runCatching { connection?.close() }
                delay(1000)
            } finally {
                runCatching { connection?.close() }
            }
        }
    }
}
