package chat.convert.shared.mesh

import chat.convert.shared.network.convertJson
import chat.convert.shared.network.randomUuid
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlin.math.min

/** Delivery states from the Federation Client Protocol. Only states acknowledged by a server ack are terminal here. */
enum class DeliveryState {
    PENDING, SENDING, SENT_HOME, ROUTED, DELIVERED, READ, FAILED, EXPIRED;

    val acknowledged: Boolean get() = this == SENT_HOME || this == ROUTED || this == DELIVERED || this == READ
    val terminal: Boolean get() = acknowledged || this == EXPIRED
}

@Serializable
data class QueuedOutgoingMessage(
    val clientMessageId: String,
    val conversationId: String,
    /** Opaque payload. In Stage 1 it is the message body; E2EE will put ciphertext here without changing the queue. */
    val payload: String,
    val createdAtMs: Long,
    val updatedAtMs: Long = createdAtMs,
    val attempts: Int = 0,
    val nextAttemptAtMs: Long = createdAtMs,
    val state: DeliveryState = DeliveryState.PENDING,
    val serverMessageId: String? = null,
    val lastError: String? = null,
)

@Serializable
data class DeliveryAck(
    val clientMessageId: String,
    val state: DeliveryState,
    val serverMessageId: String? = null,
)

fun interface OutgoingDelivery {
    suspend fun send(message: QueuedOutgoingMessage): DeliveryAck
}

interface OutgoingQueueStore {
    fun all(): List<QueuedOutgoingMessage>
    fun find(clientMessageId: String): QueuedOutgoingMessage?
    fun save(message: QueuedOutgoingMessage)
}

class InMemoryOutgoingQueueStore(initial: List<QueuedOutgoingMessage> = emptyList()) : OutgoingQueueStore {
    private val items = LinkedHashMap<String, QueuedOutgoingMessage>().apply { initial.forEach { put(it.clientMessageId, it) } }
    override fun all(): List<QueuedOutgoingMessage> = items.values.toList()
    override fun find(clientMessageId: String): QueuedOutgoingMessage? = items[clientMessageId]
    override fun save(message: QueuedOutgoingMessage) { items[message.clientMessageId] = message }
}

/** Durable JSON store; the host platform supplies the read/write callbacks (file, localStorage, IndexedDB adapter). */
class JsonOutgoingQueueStore(initialJson: String? = null, private val persist: (String) -> Unit) : OutgoingQueueStore {
    private val items = LinkedHashMap<String, QueuedOutgoingMessage>()

    init {
        if (!initialJson.isNullOrBlank()) {
            runCatching { convertJson.decodeFromString<List<QueuedOutgoingMessage>>(initialJson) }
                .getOrDefault(emptyList())
                .forEach { items[it.clientMessageId] = it }
        }
    }

    private fun flush() = persist(convertJson.encodeToString(items.values.toList()))
    override fun all(): List<QueuedOutgoingMessage> = items.values.toList()
    override fun find(clientMessageId: String): QueuedOutgoingMessage? = items[clientMessageId]
    override fun save(message: QueuedOutgoingMessage) {
        items[message.clientMessageId] = message
        flush()
    }
}

data class QueueFlushResult(
    val attempted: Int = 0,
    val acknowledged: Int = 0,
    val retried: Int = 0,
    val failed: Int = 0,
    val skipped: Int = 0,
)

/**
 * Durable client-side outgoing queue. Guarantees:
 *  - one entry per clientMessageId (re-enqueue is a no-op, so UI retries cannot duplicate a message);
 *  - an in-flight message is retried with the SAME clientMessageId after a timeout/crash, relying on
 *    server-side idempotency to collapse duplicates;
 *  - exponential backoff with deterministic jitter (replace the jitter lambda with a random source in UI);
 *  - a message leaves the retry loop only after an acknowledged server state (SENT_HOME/ROUTED/DELIVERED/READ).
 */
class OfflineMessageQueue(
    private val store: OutgoingQueueStore,
    private val maxAttempts: Int = 8,
    private val baseBackoffMs: Long = 500,
    private val maxBackoffMs: Long = 30_000,
    private val jitter: (attempt: Int, delayMs: Long) -> Long = { attempt, delay -> (attempt.toLong() * 7919L) % (delay / 4 + 1) },
) {
    private val mutex = Mutex()

    suspend fun enqueue(
        conversationId: String,
        payload: String,
        nowMs: Long,
        clientMessageId: String = randomUuid(),
    ): QueuedOutgoingMessage = mutex.withLock {
        store.find(clientMessageId)?.let { return@withLock it }
        val message = QueuedOutgoingMessage(
            clientMessageId = clientMessageId,
            conversationId = conversationId,
            payload = payload,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
            nextAttemptAtMs = nowMs,
        )
        store.save(message)
        message
    }

    fun find(clientMessageId: String): QueuedOutgoingMessage? = store.find(clientMessageId)

    fun all(): List<QueuedOutgoingMessage> = store.all()

    /** Messages that still need a server acknowledgement (including FAILED ones awaiting manual retry). */
    fun pendingCount(): Int = store.all().count { !it.state.terminal }

    fun retryFailed(nowMs: Long): Int {
        var count = 0
        store.all().filter { it.state == DeliveryState.FAILED }.forEach { failed ->
            store.save(failed.copy(state = DeliveryState.PENDING, attempts = 0, nextAttemptAtMs = nowMs, updatedAtMs = nowMs, lastError = null))
            count++
        }
        return count
    }

    suspend fun flush(deliver: OutgoingDelivery, nowMs: Long): QueueFlushResult = mutex.withLock {
        var attempted = 0
        var acknowledged = 0
        var retried = 0
        var failed = 0
        var skipped = 0
        for (message in store.all()) {
            if (message.state.terminal) continue
            // SENDING after a crash/timeout is retried with the same id; FAILED requires retryFailed().
            if (message.state == DeliveryState.FAILED || message.nextAttemptAtMs > nowMs) {
                skipped++
                continue
            }
            val attempt = message.attempts + 1
            val sending = message.copy(state = DeliveryState.SENDING, attempts = attempt, updatedAtMs = nowMs)
            store.save(sending)
            attempted++
            val ack: DeliveryAck? = try {
                deliver.send(sending)
            } catch (e: Exception) {
                null
            }
            when {
                ack == null || ack.clientMessageId != message.clientMessageId -> {
                    val after = scheduleRetryOrFail(sending, nowMs, ackError(ack, message))
                    if (after.state == DeliveryState.FAILED) failed++ else retried++
                }
                ack.state.acknowledged -> {
                    store.save(sending.copy(state = ack.state, serverMessageId = ack.serverMessageId ?: sending.serverMessageId, lastError = null, nextAttemptAtMs = 0, updatedAtMs = nowMs))
                    acknowledged++
                }
                ack.state == DeliveryState.EXPIRED -> {
                    store.save(sending.copy(state = DeliveryState.EXPIRED, lastError = "EXPIRED", updatedAtMs = nowMs))
                    failed++
                }
                else -> {
                    val after = scheduleRetryOrFail(sending, nowMs, "Unexpected delivery state: ${ack.state}")
                    if (after.state == DeliveryState.FAILED) failed++ else retried++
                }
            }
        }
        QueueFlushResult(attempted, acknowledged, retried, failed, skipped)
    }

    private fun ackError(ack: DeliveryAck?, message: QueuedOutgoingMessage): String = when {
        ack == null -> "Transport failure"
        ack.clientMessageId != message.clientMessageId -> "Ack id mismatch: ${ack.clientMessageId}"
        else -> "Delivery not acknowledged"
    }

    private fun scheduleRetryOrFail(sending: QueuedOutgoingMessage, nowMs: Long, error: String): QueuedOutgoingMessage {
        if (sending.attempts >= maxAttempts) {
            val failed = sending.copy(state = DeliveryState.FAILED, lastError = error, updatedAtMs = nowMs)
            store.save(failed)
            return failed
        }
        val rawDelay = min(maxBackoffMs, baseBackoffMs shl min(sending.attempts - 1, 20).coerceAtMost(20))
        val delay = (rawDelay + jitter(sending.attempts, rawDelay)).coerceAtLeast(0)
        val retry = sending.copy(state = DeliveryState.PENDING, nextAttemptAtMs = nowMs + delay, lastError = error, updatedAtMs = nowMs)
        store.save(retry)
        return retry
    }
}

/** Monitors consecutive probe failures/successes per server so a single failed probe does not mark it dead. */
class ServerHealthTracker(private val failureThreshold: Int = 2, private val recoveryThreshold: Int = 2) {
    private data class State(var healthy: Boolean? = null, var failures: Int = 0, var successes: Int = 0)
    private val states = mutableMapOf<String, State>()

    fun reportProbe(serverId: String, success: Boolean, nowMs: Long): Boolean {
        val state = states.getOrPut(serverId) { State() }
        if (success) {
            state.failures = 0
            state.successes++
            if (state.healthy == null || state.healthy == true) {
                state.healthy = true
                state.successes = 0
            } else if (state.successes >= recoveryThreshold.coerceAtLeast(1)) {
                state.healthy = true
                state.successes = 0
            }
        } else {
            state.successes = 0
            state.failures++
            if (state.healthy == null || state.healthy == false) {
                state.healthy = false
                state.failures = 0
            } else if (state.failures >= failureThreshold.coerceAtLeast(1)) {
                state.healthy = false
                state.failures = 0
            }
        }
        return state.healthy == true
    }

    fun isHealthy(serverId: String): Boolean = states[serverId]?.healthy == true
}
