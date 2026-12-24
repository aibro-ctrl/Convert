package chat.convert.backend

import chat.convert.backend.api.RealtimeEvent
import chat.convert.backend.db.Db
import chat.convert.backend.db.exec
import chat.convert.backend.realtime.RealtimeBus
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RealtimeBusTest {
    @Test
    fun `event published on one replica reaches another replica through PostgreSQL notifications`() = runBlocking {
        EmbeddedPostgres.builder().start().use { pg ->
            val config = AppConfig(
                databaseUrl = pg.getJdbcUrl("postgres", "postgres"),
                databaseUser = "postgres",
                databasePassword = "",
                migrateOnStart = false,
            )
            val db = Db.connect(config, migrate = false)
            db.tx { c ->
                c.exec("""create table if not exists realtime_bus (
                    id bigserial primary key, origin text not null, targets jsonb, event_json jsonb not null,
                    created_at timestamptz not null default now())""")
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val ownReceived = CompletableDeferred<RealtimeEvent>()
            val remoteReceived = CompletableDeferred<Pair<List<UUID>?, RealtimeEvent>>()
            val busA = RealtimeBus(db, "replica-a")
            val busB = RealtimeBus(db, "replica-b")
            busA.start(scope) { _, event -> ownReceived.complete(event) }
            busB.start(scope) { targets, event -> remoteReceived.complete(targets to event) }
            try {
                delay(500)
                val userId = UUID.randomUUID()
                val payload = buildJsonObject { put("hello", "cluster") }
                busA.publish(listOf(userId), RealtimeEvent("message.created", payload, "conv-1", "2026-12-24T00:00:00Z"))
                val (targets, event) = withTimeout(5000) { remoteReceived.await() }
                assertEquals(listOf(userId), targets)
                assertEquals("message.created", event.type)
                assertEquals("cluster", event.payload?.get("hello")?.toString()?.trim('"'))
                assertEquals("conv-1", event.conversationId)
                delay(300)
                assertEquals(false, ownReceived.isCompleted, "the publishing replica must not receive its own bus copy")

                // Null targets means broadcast to every local session on peer replicas.
                val broadcast = CompletableDeferred<Pair<List<UUID>?, RealtimeEvent>>()
                val busC = RealtimeBus(db, "replica-c")
                busC.start(scope) { targets, event -> broadcast.complete(targets to event) }
                delay(400)
                busA.publish(null, RealtimeEvent("presence", buildJsonObject { put("online", true) }, null, "2026-12-24T00:00:01Z"))
                val (allTargets, presence) = withTimeout(5000) { broadcast.await() }
                assertNull(allTargets)
                assertEquals("presence", presence.type)
            } finally {
                scope.cancel()
                db.close()
            }
        }
    }
}
