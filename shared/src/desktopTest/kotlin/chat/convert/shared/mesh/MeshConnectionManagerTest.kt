package chat.convert.shared.mesh

import chat.convert.shared.network.convertJson
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeMeshTransport(initialEntries: List<MeshDirectoryEntry>) : MeshGatewayTransport {
    var entries: List<MeshDirectoryEntry> = initialEntries
    var directoryOverride: List<MeshDirectoryEntry>? = null
    val latencies = mutableMapOf<String, Int>()
    val failingDirectoryUrls = mutableSetOf<String>()
    val failingProbes = mutableSetOf<String>()
    val failingAuth = mutableSetOf<String>()
    val failingSync = mutableSetOf<String>()
    val failingSend = mutableSetOf<String>()
    val acceptThenFailOnce = mutableSetOf<String>()
    val authenticateCalls = mutableListOf<String>()
    val syncCalls = mutableListOf<Pair<String, String?>>()
    val sent = mutableListOf<Pair<String, QueuedOutgoingMessage>>()
    val missedEvents = mutableMapOf<String, List<String>>()
    private val cursors = mutableMapOf<String, Int>()
    private var sequence = 0

    override suspend fun fetchDirectory(directoryBaseUrl: String): MeshDirectoryResponse {
        if (directoryBaseUrl in failingDirectoryUrls) throw IllegalStateException("directory unreachable")
        return MeshDirectoryResponse(protocolVersion = 1, issuedAt = "2027-01-15T08:00:00Z", entries = directoryOverride ?: entries)
    }

    override suspend fun probe(record: MeshServerRecord): MeshProbeResult {
        if (record.serverId in failingProbes) return MeshProbeResult(false, error = "connection refused")
        val health = entries.firstOrNull { it.record.serverId == record.serverId }?.health
        return MeshProbeResult(true, health, latencies.getOrPut(record.serverId) { 100 })
    }

    override suspend fun authenticate(record: MeshServerRecord): Boolean {
        authenticateCalls.add(record.serverId)
        return record.serverId !in failingAuth
    }

    override suspend fun sync(record: MeshServerRecord, cursor: String?): MeshSyncResult {
        syncCalls.add(record.serverId to cursor)
        if (record.serverId in failingSync) throw IllegalStateException("sync failed")
        val n = (cursors[record.serverId] ?: 0) + 1
        cursors[record.serverId] = n
        return MeshSyncResult(cursor = "cursor-${record.serverId}-$n", events = missedEvents.remove(record.serverId) ?: emptyList())
    }

    override suspend fun send(record: MeshServerRecord, message: QueuedOutgoingMessage): DeliveryAck {
        sent.add(record.serverId to message)
        if (record.serverId in failingSend) throw IllegalStateException("gateway unavailable")
        if (message.clientMessageId in acceptThenFailOnce) {
            acceptThenFailOnce.remove(message.clientMessageId)
            throw IllegalStateException("timeout after server accepted the message")
        }
        sequence++
        return DeliveryAck(message.clientMessageId, DeliveryState.DELIVERED, "server-msg-$sequence")
    }
}

class MeshConnectionManagerTest {

    private val now = 1_800_000_000_000L
    private val fixtureDir = File("../protocol/fixtures").let { if (it.exists()) it else File("protocol/fixtures") }
    private val directory: MeshDirectoryResponse = convertJson.decodeFromString(File(fixtureDir, "valid-directory.json").readText())
    private val entries = directory.entries

    private fun transport(): FakeMeshTransport = FakeMeshTransport(entries).apply {
        latencies["srv-eu"] = 90
        latencies["srv-us"] = 25
        latencies["srv-apac"] = 120
        latencies["srv-media-only"] = 5
    }

    private fun manager(
        transport: FakeMeshTransport,
        queue: OfflineMessageQueue,
        pins: InMemoryMeshPinnedServerStore = InMemoryMeshPinnedServerStore(),
    ): MeshConnectionManager = MeshConnectionManager(
        directoryUrls = listOf("https://directory.mesh.example"),
        transport = transport,
        queue = queue,
        selectionConfig = MeshSelectionConfig(hysteresisImprovementMs = 50, minConnectionDurationMs = 60_000),
        pins = pins,
        failureThreshold = 2,
        recoveryThreshold = 2,
        failureCooldownMs = 30_000,
    )

    @Test
    fun `first launch discovers verifies probes selects the lowest latency server and flushes the offline queue`() = runTest {
        val transport = transport()
        val pins = InMemoryMeshPinnedServerStore()
        val queue = OfflineMessageQueue(InMemoryOutgoingQueueStore())
        val offline = queue.enqueue("conv-1", "hello while offline", now)
        val manager = manager(transport, queue, pins)

        val result = manager.connect(now)

        assertTrue(result.connected)
        assertEquals("srv-us", result.record?.serverId)
        assertFalse(result.switched)
        assertEquals(MeshConnectionStatus.CONNECTED, manager.status)
        assertTrue(manager.sessionRestored)
        assertEquals("cursor-srv-us-1", manager.syncCursor)
        assertEquals(now, manager.lastSyncAtMs)
        assertEquals(4, result.candidatesConsidered) // 3 eligible + 1 incompatible, all verified before selection
        // Every verified server is pinned, including the incompatible one; selection still excludes it.
        assertEquals(entries.map { it.record.serverId }.toSet(), pins.snapshot().keys)
        assertEquals(entries.first { it.record.serverId == "srv-us" }.record.fingerprint, pins.fingerprintOf("srv-us"))
        // media-only has the lowest latency but lacks the messaging capability.
        assertEquals(listOf("srv-us"), transport.authenticateCalls)
        assertEquals(listOf<Pair<String, String?>>("srv-us" to null), transport.syncCalls)
        val delivered = assertNotNull(queue.find(offline.clientMessageId))
        assertEquals(DeliveryState.DELIVERED, delivered.state)
        assertEquals(0, queue.pendingCount())
        assertEquals(listOf("srv-us" to offline.clientMessageId), transport.sent.map { it.first to it.second.clientMessageId })
        assertTrue(manager.events().any { it.type == MeshEventTypes.CONNECTED && it.serverId == "srv-us" })
    }

    @Test
    fun `failover preserves session cursor and unsent messages then recovers the original server with hysteresis`() = runTest {
        val transport = transport()
        val queue = OfflineMessageQueue(InMemoryOutgoingQueueStore())
        val manager = manager(transport, queue)
        assertTrue(manager.connect(now).connected)
        assertEquals("srv-us", manager.currentRecord?.serverId)

        // The gateway accepts the first message but the response is lost; the queue must retry the same id.
        val msg = queue.enqueue("conv-1", "important", now + 1000, "client-msg-1")
        transport.acceptThenFailOnce.add(msg.clientMessageId)
        val firstFlush = manager.connect(now + 1000)
        assertTrue(firstFlush.connected)
        assertEquals("srv-us", manager.currentRecord?.serverId)
        assertEquals(DeliveryState.PENDING, queue.find(msg.clientMessageId)?.state)
        assertEquals(1, queue.find(msg.clientMessageId)?.attempts)

        // The active gateway goes down: immediate failover to the next best (EU), session restored without re-login.
        transport.failingSend.add("srv-us")
        transport.missedEvents["srv-eu"] = listOf("message:101", "message:102")
        val failover = manager.onCurrentServerFailed(now + 5000)

        assertTrue(failover.connected)
        assertEquals("srv-eu", failover.record?.serverId)
        assertEquals("srv-us", failover.previousServerId)
        assertTrue(failover.switched)
        assertEquals(MeshConnectionStatus.CONNECTED, manager.status)
        assertTrue(manager.sessionRestored)
        assertEquals(listOf("message:101", "message:102"), manager.pendingEvents)
        assertEquals(now + 5000, manager.lastSyncAtMs)
        // Sync used the cursor preserved from the failed gateway.
        assertEquals("srv-eu" to "cursor-srv-us-1", transport.syncCalls.last())
        assertEquals("cursor-srv-eu-1", manager.syncCursor)
        // The pending message was retried with the SAME client id and acknowledged on the new gateway.
        val delivered = assertNotNull(queue.find("client-msg-1"))
        assertEquals(DeliveryState.DELIVERED, delivered.state)
        assertEquals(2, delivered.attempts)
        assertNotNull(delivered.serverMessageId)
        assertEquals(0, queue.pendingCount())
        assertEquals(listOf("srv-us", "srv-eu"), transport.sent.map { it.first }) // no duplicate send on EU
        assertTrue(manager.events().any { it.type == MeshEventTypes.FAILOVER && it.serverId == "srv-eu" && it.fromServerId == "srv-us" })
        assertTrue(manager.events().any { it.type == MeshEventTypes.SYNCED && it.serverId == "srv-eu" })
        // Two authentication calls in total: initial connect and failover. No new account/login step.
        assertEquals(listOf("srv-us", "srv-eu"), transport.authenticateCalls)

        // While the failed gateway is cooling down, periodic refresh keeps the current gateway.
        val stay = manager.connect(now + 6000)
        assertTrue(stay.connected)
        assertEquals("srv-eu", stay.record?.serverId)
        assertFalse(stay.switched)
        assertEquals(MeshSelectionReasons.KEEP_CURRENT, stay.reason)
        assertEquals(2, transport.authenticateCalls.size)

        // After cooldown a failed probe counts toward the failure threshold; then a single success is not enough to recover.
        transport.failingProbes.add("srv-us")
        assertTrue(manager.connect(now + 40_000).connected)
        assertEquals("srv-eu", manager.currentRecord?.serverId)
        transport.failingProbes.remove("srv-us")
        val firstSuccess = manager.connect(now + 41_000)
        assertEquals("srv-eu", firstSuccess.record?.serverId)
        assertFalse(firstSuccess.switched)

        // Second consecutive success marks it healthy again. It is now much better and the connection is old enough.
        val back = manager.connect(now + 100_000)
        assertTrue(back.connected)
        assertEquals("srv-us", back.record?.serverId)
        assertTrue(back.switched)
        assertEquals(MeshSelectionReasons.BETTER_SCORE, back.reason)
        assertEquals("srv-eu", back.previousServerId)
        assertTrue(manager.events().any { it.type == MeshEventTypes.SERVER_SWITCHED && it.serverId == "srv-us" && it.fromServerId == "srv-eu" })
        assertEquals("srv-us" to "cursor-srv-eu-1", transport.syncCalls.last())
        assertEquals("cursor-srv-us-2", manager.syncCursor)
    }

    @Test
    fun `auth failure on the best server falls back to another and all-auth-failure requires attention`() = runTest {
        val transport = transport()
        val queue = OfflineMessageQueue(InMemoryOutgoingQueueStore())
        val pins = InMemoryMeshPinnedServerStore()
        transport.failingAuth.add("srv-us")
        val manager = manager(transport, queue, pins)

        val fallback = manager.connect(now)
        assertTrue(fallback.connected)
        assertEquals("srv-eu", fallback.record?.serverId)
        assertEquals(listOf("srv-us", "srv-eu"), transport.authenticateCalls)
        assertTrue(manager.events().any { it.type == MeshEventTypes.AUTH_FAILED && it.serverId == "srv-us" })

        val allFail = transport().apply {
            latencies.putAll(transport.latencies)
            failingAuth.addAll(listOf("srv-us", "srv-eu", "srv-apac"))
        }
        val second = manager(allFail, queue, pins)
        val failed = second.connect(now)
        assertFalse(failed.connected)
        assertEquals(MeshConnectionStatus.AUTH_REQUIRED, failed.status)
        assertNull(second.currentRecord)
        assertFalse(second.sessionRestored)
    }

    @Test
    fun `directory outage yields offline while unsent messages stay queued without an account change`() = runTest {
        val transport = transport().apply { failingDirectoryUrls.add("https://directory.mesh.example") }
        val queue = OfflineMessageQueue(InMemoryOutgoingQueueStore())
        val pins = InMemoryMeshPinnedServerStore()
        val manager = manager(transport, queue, pins)
        val pending = queue.enqueue("conv-1", "do not lose me", now)

        val result = manager.connect(now)

        assertFalse(result.connected)
        assertEquals(MeshConnectionStatus.OFFLINE, result.status)
        assertEquals("NO_SERVERS", result.reason)
        assertTrue(transport.authenticateCalls.isEmpty())
        assertTrue(transport.sent.isEmpty())
        assertTrue(pins.snapshot().isEmpty())
        assertEquals(DeliveryState.PENDING, queue.find(pending.clientMessageId)?.state)
        assertEquals(1, queue.pendingCount())

        // When the directory returns, the same queued message is delivered exactly once.
        transport.failingDirectoryUrls.clear()
        val online = manager.connect(now + 1000)
        assertTrue(online.connected)
        assertEquals(DeliveryState.DELIVERED, queue.find(pending.clientMessageId)?.state)
        assertEquals(0, queue.pendingCount())
        assertEquals(1, transport.sent.size)
    }

    @Test
    fun `malicious directory entries are ignored and a pinned key cannot be substituted`() = runTest {
        val validUs = entries.first { it.record.serverId == "srv-us" }
        val keyChange = convertJson.decodeFromString<KeyChangeFixture>(File(fixtureDir, "key-change-record.json").readText())
        val tampered = convertJson.decodeFromString<MeshDirectoryResponse>(File(fixtureDir, "tampered-directory.json").readText()).entries
        val impostor = MeshDirectoryEntry(keyChange.record, keyChange.health)
        val transport = transport()
        val pins = InMemoryMeshPinnedServerStore(mapOf("srv-us" to validUs.record.fingerprint))
        // Malicious directory: impostor for srv-us comes first, then valid entries and tampered fields.
        transport.directoryOverride = listOf(impostor) + entries + tampered
        val queue = OfflineMessageQueue(InMemoryOutgoingQueueStore())
        val manager = manager(transport, queue, pins)

        val result = manager.connect(now)

        assertTrue(result.connected)
        assertEquals("srv-us", result.record?.serverId)
        // The pinned key is untouched and the selected record is the legitimate one, not the impostor.
        assertEquals(validUs.record.fingerprint, pins.fingerprintOf("srv-us"))
        assertEquals("Convert North America", result.record?.name)
        assertEquals(validUs.record.publicKey, result.record?.publicKey)
        // A fresh client seeing the impostor first pins it (TOFU) and then rejects the legitimate key; this
        // demonstrates why directory snapshots must be obtained from a trusted bootstrap (documented).
        val freshPins = InMemoryMeshPinnedServerStore()
        val freshVerifier = ServerIdentityVerifier(freshPins)
        assertEquals("OK", freshVerifier.verifyEntry(impostor).code)
        assertEquals("SERVER_IDENTITY_CHANGED", freshVerifier.verifyEntry(validUs).code)
    }
}

class OfflineMessageQueueTest {

    @Test
    fun `enqueue is idempotent and acknowledged messages are never resent`() = runTest {
        val store = InMemoryOutgoingQueueStore()
        val queue = OfflineMessageQueue(store, baseBackoffMs = 100, jitter = { _, _ -> 0 })
        val first = queue.enqueue("conv", "payload", 0, "client-1")
        val duplicate = queue.enqueue("conv", "payload", 5, "client-1")
        assertEquals(first, duplicate)
        assertEquals(1, queue.all().size)

        var calls = 0
        val delivery = OutgoingDelivery { message ->
            calls++
            assertEquals("client-1", message.clientMessageId)
            DeliveryAck(message.clientMessageId, DeliveryState.DELIVERED, "server-1")
        }
        val result = queue.flush(delivery, 0)
        assertEquals(1, result.acknowledged)
        assertEquals(0, queue.pendingCount())
        assertEquals(DeliveryState.DELIVERED, queue.find("client-1")?.state)
        assertEquals("server-1", queue.find("client-1")?.serverMessageId)

        val again = queue.flush(delivery, 10_000)
        assertEquals(0, again.attempted)
        assertEquals(1, calls)
        // Re-enqueue after delivery still returns the delivered entry (no second send).
        assertEquals(DeliveryState.DELIVERED, queue.enqueue("conv", "payload", 20_000, "client-1").state)
    }

    @Test
    fun `timeout after server acceptance is retried with the same client id and exponential backoff`() = runTest {
        val store = InMemoryOutgoingQueueStore()
        val queue = OfflineMessageQueue(store, baseBackoffMs = 100, jitter = { _, _ -> 0 })
        val message = queue.enqueue("conv", "payload", 0, "client-1")
        var calls = 0
        val delivery = OutgoingDelivery { m ->
            calls++
            assertEquals(message.clientMessageId, m.clientMessageId)
            if (calls == 1) throw IllegalStateException("timeout after accept")
            DeliveryAck(m.clientMessageId, DeliveryState.ROUTED, "server-9")
        }

        val failed = queue.flush(delivery, 0)
        assertEquals(1, failed.retried)
        val afterFailure = queue.find("client-1")!!
        assertEquals(DeliveryState.PENDING, afterFailure.state)
        assertEquals(1, afterFailure.attempts)
        assertEquals(100, afterFailure.nextAttemptAtMs)
        assertEquals(1, queue.pendingCount())

        // Before the backoff deadline the message is skipped.
        assertEquals(1, queue.flush(delivery, 99).skipped)
        assertEquals(1, calls)

        val ok = queue.flush(delivery, 100)
        assertEquals(1, ok.acknowledged)
        assertEquals(2, calls)
        val done = queue.find("client-1")!!
        assertEquals(DeliveryState.ROUTED, done.state)
        assertEquals("server-9", done.serverMessageId)
        assertEquals(0, queue.pendingCount())
    }

    @Test
    fun `ack for another client id is not trusted and max attempts moves the message to failed until retried`() = runTest {
        val store = InMemoryOutgoingQueueStore()
        val queue = OfflineMessageQueue(store, maxAttempts = 3, baseBackoffMs = 100, jitter = { _, _ -> 0 })
        queue.enqueue("conv", "payload", 0, "client-1")
        var calls = 0
        val mismatched = OutgoingDelivery { m ->
            calls++
            if (calls == 1) DeliveryAck("someone-else", DeliveryState.DELIVERED) else throw IllegalStateException("down")
        }
        assertEquals(1, queue.flush(mismatched, 0).retried)
        assertEquals(1, queue.find("client-1")!!.attempts)
        assertEquals(100, queue.find("client-1")!!.nextAttemptAtMs) // 100 * 2^0
        assertEquals(1, queue.flush(mismatched, 100).retried) // attempt 2 -> next 100 + 200 = 300 (base 100 << 1)
        assertEquals(300, queue.find("client-1")!!.nextAttemptAtMs)
        val failed = queue.flush(mismatched, 300) // attempt 3 reaches maxAttempts
        assertEquals(1, failed.failed)
        val dead = queue.find("client-1")!!
        assertEquals(DeliveryState.FAILED, dead.state)
        assertEquals(1, queue.pendingCount(), "failed messages still need attention and are not silently dropped")
        // FAILED is not auto-retried.
        assertEquals(1, queue.flush(mismatched, 10_000).skipped)
        // Explicit retry resets attempts and delivers.
        assertEquals(1, queue.retryFailed(20_000))
        val success = queue.flush({ m -> DeliveryAck(m.clientMessageId, DeliveryState.DELIVERED, "srv") }, 20_000)
        assertEquals(1, success.acknowledged)
        assertEquals(0, queue.pendingCount())
    }

    @Test
    fun `queue survives process restart through the JSON store`() = runTest {
        var persisted: String? = null
        val firstStore = JsonOutgoingQueueStore(persisted) { persisted = it }
        val firstQueue = OfflineMessageQueue(firstStore, baseBackoffMs = 100, jitter = { _, _ -> 0 })
        firstQueue.enqueue("conv", "persisted payload", 0, "client-restart")
        firstQueue.flush({ throw IllegalStateException("offline") }, 0)
        assertNotNull(persisted)
        assertTrue(persisted!!.contains("client-restart"))

        // New process: new store and queue read the persisted JSON; backoff and attempts are preserved.
        val secondQueue = OfflineMessageQueue(JsonOutgoingQueueStore(persisted) { persisted = it }, baseBackoffMs = 100, jitter = { _, _ -> 0 })
        val restored = secondQueue.find("client-restart")!!
        assertEquals(DeliveryState.PENDING, restored.state)
        assertEquals(1, restored.attempts)
        assertEquals(100, restored.nextAttemptAtMs)
        assertEquals("persisted payload", restored.payload)
        val result = secondQueue.flush({ m -> DeliveryAck(m.clientMessageId, DeliveryState.DELIVERED, "srv") }, 100)
        assertEquals(1, result.acknowledged)
        assertEquals(DeliveryState.DELIVERED, secondQueue.find("client-restart")?.state)
    }
}
