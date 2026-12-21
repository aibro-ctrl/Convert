// Durable client-side outgoing queue (TypeScript mirror of OfflineMessageQueue.kt).

export type DeliveryState = 'PENDING' | 'SENDING' | 'SENT_HOME' | 'ROUTED' | 'DELIVERED' | 'READ' | 'FAILED' | 'EXPIRED';

const ACKNOWLEDGED: ReadonlySet<DeliveryState> = new Set(['SENT_HOME', 'ROUTED', 'DELIVERED', 'READ']);

export function isAcknowledged(state: DeliveryState): boolean {
  return ACKNOWLEDGED.has(state);
}

export function isTerminal(state: DeliveryState): boolean {
  return isAcknowledged(state) || state === 'EXPIRED';
}

export interface QueuedOutgoingMessage {
  clientMessageId: string;
  conversationId: string;
  /** Opaque payload. E2EE will place ciphertext here without changing queue semantics. */
  payload: string;
  createdAtMs: number;
  updatedAtMs: number;
  attempts: number;
  nextAttemptAtMs: number;
  state: DeliveryState;
  serverMessageId: string | null;
  lastError: string | null;
}

export interface DeliveryAck {
  clientMessageId: string;
  state: DeliveryState;
  serverMessageId?: string | null;
}

export interface OutgoingQueueStore {
  all(): QueuedOutgoingMessage[];
  find(clientMessageId: string): QueuedOutgoingMessage | undefined;
  save(message: QueuedOutgoingMessage): void;
}

export class InMemoryOutgoingQueueStore implements OutgoingQueueStore {
  private items = new Map<string, QueuedOutgoingMessage>();
  constructor(initial: QueuedOutgoingMessage[] = []) {
    for (const message of initial) this.items.set(message.clientMessageId, message);
  }
  all(): QueuedOutgoingMessage[] {
    return Array.from(this.items.values());
  }
  find(clientMessageId: string): QueuedOutgoingMessage | undefined {
    return this.items.get(clientMessageId);
  }
  save(message: QueuedOutgoingMessage): void {
    this.items.set(message.clientMessageId, message);
  }
}

/** JSON persistence adapter (browser localStorage/IndexedDB wrapper or test buffer). */
export class JsonOutgoingQueueStore implements OutgoingQueueStore {
  private items = new Map<string, QueuedOutgoingMessage>();
  constructor(initialJson: string | null | undefined, private readonly persist: (json: string) => void) {
    if (initialJson) {
      try {
        const parsed = JSON.parse(initialJson) as QueuedOutgoingMessage[];
        if (Array.isArray(parsed)) for (const message of parsed) this.items.set(message.clientMessageId, message);
      } catch {
        // Corrupted local queue must not crash the app; start empty and let the caller report it.
      }
    }
  }
  private flush(): void {
    this.persist(JSON.stringify(this.all()));
  }
  all(): QueuedOutgoingMessage[] {
    return Array.from(this.items.values());
  }
  find(clientMessageId: string): QueuedOutgoingMessage | undefined {
    return this.items.get(clientMessageId);
  }
  save(message: QueuedOutgoingMessage): void {
    this.items.set(message.clientMessageId, message);
    this.flush();
  }
}

export interface QueueFlushResult {
  attempted: number;
  acknowledged: number;
  retried: number;
  failed: number;
  skipped: number;
}

export interface OfflineMessageQueueOptions {
  maxAttempts?: number;
  baseBackoffMs?: number;
  maxBackoffMs?: number;
  jitter?: (attempt: number, delayMs: number) => number;
}

function randomId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') return crypto.randomUUID();
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0;
    const v = c === 'x' ? r : (r & 0x3) | 0x8;
    return v.toString(16);
  });
}

/**
 * Same guarantees as the Kotlin queue:
 *  - idempotent enqueue by clientMessageId;
 *  - retries reuse the same clientMessageId (server-side deduplication);
 *  - exponential backoff with deterministic jitter;
 *  - only explicit acknowledged states retire a message.
 */
export class OfflineMessageQueue {
  private readonly store: OutgoingQueueStore;
  private readonly maxAttempts: number;
  private readonly baseBackoffMs: number;
  private readonly maxBackoffMs: number;
  private readonly jitter: (attempt: number, delayMs: number) => number;
  private tail: Promise<void> = Promise.resolve();

  constructor(store: OutgoingQueueStore, options: OfflineMessageQueueOptions = {}) {
    this.store = store;
    this.maxAttempts = options.maxAttempts ?? 8;
    this.baseBackoffMs = options.baseBackoffMs ?? 500;
    this.maxBackoffMs = options.maxBackoffMs ?? 30_000;
    this.jitter = options.jitter ?? ((attempt, delay) => (attempt * 7919) % (Math.floor(delay / 4) + 1));
  }

  enqueue(conversationId: string, payload: string, nowMs: number, clientMessageId: string = randomId()): QueuedOutgoingMessage {
    const existing = this.store.find(clientMessageId);
    if (existing) return existing;
    const message: QueuedOutgoingMessage = {
      clientMessageId,
      conversationId,
      payload,
      createdAtMs: nowMs,
      updatedAtMs: nowMs,
      attempts: 0,
      nextAttemptAtMs: nowMs,
      state: 'PENDING',
      serverMessageId: null,
      lastError: null,
    };
    this.store.save(message);
    return message;
  }

  find(clientMessageId: string): QueuedOutgoingMessage | undefined {
    return this.store.find(clientMessageId);
  }

  all(): QueuedOutgoingMessage[] {
    return this.store.all();
  }

  pendingCount(): number {
    return this.store.all().filter((m) => !isTerminal(m.state)).length;
  }

  retryFailed(nowMs: number): number {
    let count = 0;
    for (const message of this.store.all()) {
      if (message.state !== 'FAILED') continue;
      this.store.save({ ...message, state: 'PENDING', attempts: 0, nextAttemptAtMs: nowMs, updatedAtMs: nowMs, lastError: null });
      count += 1;
    }
    return count;
  }

  async flush(deliver: (message: QueuedOutgoingMessage) => Promise<DeliveryAck>, nowMs: number): Promise<QueueFlushResult> {
    let release!: () => void;
    const previous = this.tail;
    this.tail = new Promise<void>((resolve) => {
      release = resolve;
    });
    await previous;
    try {
      const result: QueueFlushResult = { attempted: 0, acknowledged: 0, retried: 0, failed: 0, skipped: 0 };
      // Snapshot: deliver() may cause new enqueues while flushing.
      for (const message of this.store.all()) {
        if (isTerminal(message.state)) continue;
        if (message.state === 'FAILED' || message.nextAttemptAtMs > nowMs) {
          result.skipped += 1;
          continue;
        }
        const attempt = message.attempts + 1;
        const sending: QueuedOutgoingMessage = { ...message, state: 'SENDING', attempts: attempt, updatedAtMs: nowMs };
        this.store.save(sending);
        result.attempted += 1;
        let ack: DeliveryAck | null = null;
        try {
          ack = await deliver(sending);
        } catch {
          ack = null;
        }
        if (!ack || ack.clientMessageId !== message.clientMessageId) {
          const after = this.scheduleRetryOrFail(
            sending,
            nowMs,
            ack == null ? 'Transport failure' : `Ack id mismatch: ${ack.clientMessageId}`,
          );
          if (after.state === 'FAILED') result.failed += 1;
          else result.retried += 1;
        } else if (isAcknowledged(ack.state)) {
          this.store.save({
            ...sending,
            state: ack.state,
            serverMessageId: ack.serverMessageId ?? sending.serverMessageId,
            lastError: null,
            nextAttemptAtMs: 0,
            updatedAtMs: nowMs,
          });
          result.acknowledged += 1;
        } else if (ack.state === 'EXPIRED') {
          this.store.save({ ...sending, state: 'EXPIRED', lastError: 'EXPIRED', updatedAtMs: nowMs });
          result.failed += 1;
        } else {
          const after = this.scheduleRetryOrFail(sending, nowMs, `Unexpected delivery state: ${ack.state}`);
          if (after.state === 'FAILED') result.failed += 1;
          else result.retried += 1;
        }
      }
      return result;
    } finally {
      release();
    }
  }

  private scheduleRetryOrFail(sending: QueuedOutgoingMessage, nowMs: number, error: string): QueuedOutgoingMessage {
    if (sending.attempts >= this.maxAttempts) {
      const failed: QueuedOutgoingMessage = { ...sending, state: 'FAILED', lastError: error, updatedAtMs: nowMs };
      this.store.save(failed);
      return failed;
    }
    const shift = Math.min(sending.attempts - 1, 20);
    const rawDelay = Math.min(this.maxBackoffMs, this.baseBackoffMs * 2 ** shift);
    const delay = Math.max(0, rawDelay + this.jitter(sending.attempts, rawDelay));
    const retry: QueuedOutgoingMessage = {
      ...sending,
      state: 'PENDING',
      nextAttemptAtMs: nowMs + delay,
      lastError: error,
      updatedAtMs: nowMs,
    };
    this.store.save(retry);
    return retry;
  }
}

interface HealthState {
  healthy: boolean | null;
  failures: number;
  successes: number;
}

/** Consecutive failure/recovery thresholds per server; a single failed probe does not mark it dead. */
export class ServerHealthTracker {
  private states = new Map<string, HealthState>();
  constructor(private readonly failureThreshold = 2, private readonly recoveryThreshold = 2) {}

  reportProbe(serverId: string, success: boolean, _nowMs: number): boolean {
    let state = this.states.get(serverId);
    if (!state) {
      state = { healthy: null, failures: 0, successes: 0 };
      this.states.set(serverId, state);
    }
    if (success) {
      state.failures = 0;
      state.successes += 1;
      if (state.healthy == null || state.healthy === true) {
        state.healthy = true;
        state.successes = 0;
      } else if (state.successes >= Math.max(1, this.recoveryThreshold)) {
        state.healthy = true;
        state.successes = 0;
      }
    } else {
      state.successes = 0;
      state.failures += 1;
      if (state.healthy == null || state.healthy === false) {
        state.healthy = false;
        state.failures = 0;
      } else if (state.failures >= Math.max(1, this.failureThreshold)) {
        state.healthy = false;
        state.failures = 0;
      }
    }
    return state.healthy === true;
  }

  isHealthy(serverId: string): boolean {
    return this.states.get(serverId)?.healthy === true;
  }
}
