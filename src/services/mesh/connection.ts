// Client-side gateway connection manager (TypeScript mirror of MeshConnectionManager.kt).
import {
  MESH_PROTOCOL_VERSION,
  MeshDirectoryEntry,
  MeshDirectoryResponse,
  MeshHealthReport,
  MeshPinnedServerStore,
  MeshServerRecord,
  InMemoryMeshPinnedServerStore,
  ServerIdentityVerifier,
} from './protocol';
import {
  MeshCandidate,
  MeshSelectionConfig,
  MeshSelectionDecision,
  SelectionReasons,
  ServerSelectionEngine,
} from './selection';
import { DeliveryAck, OfflineMessageQueue, QueuedOutgoingMessage, ServerHealthTracker } from './queue';

export interface MeshProbeResult {
  success: boolean;
  health?: MeshHealthReport | null;
  latencyMs?: number | null;
  error?: string | null;
}

export interface MeshSyncResult {
  cursor?: string | null;
  events?: string[];
}

/** Network port; the production implementation talks to mesh endpoints, tests supply scripted fakes. */
export interface MeshGatewayTransport {
  fetchDirectory(directoryBaseUrl: string): Promise<MeshDirectoryResponse>;
  probe(record: MeshServerRecord): Promise<MeshProbeResult>;
  /** Restores the authenticated session on `record`; must never create a new account. */
  authenticate(record: MeshServerRecord): Promise<boolean>;
  sync(record: MeshServerRecord, cursor: string | null): Promise<MeshSyncResult>;
  send(record: MeshServerRecord, message: QueuedOutgoingMessage): Promise<DeliveryAck>;
}

export type MeshConnectionStatus =
  | 'IDLE'
  | 'DISCOVERING'
  | 'SELECTING'
  | 'VERIFYING'
  | 'CONNECTING'
  | 'CONNECTED'
  | 'RECONNECTING'
  | 'SWITCHING'
  | 'OFFLINE'
  | 'AUTH_REQUIRED'
  | 'SERVER_UNAVAILABLE';

export const MeshEventTypes = {
  CONNECTED: 'connected',
  SERVER_SWITCHED: 'server_switched',
  FAILOVER: 'failover',
  SERVER_FAILED: 'server_failed',
  AUTH_FAILED: 'auth_failed',
  SYNC_FAILED: 'sync_failed',
  SYNCED: 'synced',
  QUEUE_FLUSHED: 'queue_flushed',
  NO_SERVER: 'no_server',
  DIRECTORY_FAILED: 'directory_failed',
} as const;

export interface MeshConnectionEvent {
  type: string;
  serverId: string | null;
  fromServerId: string | null;
  reason: string | null;
  message: string | null;
  atMs: number;
}

export interface MeshConnectResult {
  connected: boolean;
  record: MeshServerRecord | null;
  previousServerId: string | null;
  switched: boolean;
  status: MeshConnectionStatus;
  reason: string | null;
  candidatesConsidered: number;
}

export interface MeshConnectionManagerOptions {
  directoryUrls: string[];
  transport: MeshGatewayTransport;
  queue: OfflineMessageQueue;
  selectionConfig?: MeshSelectionConfig;
  pins?: MeshPinnedServerStore;
  failureThreshold?: number;
  recoveryThreshold?: number;
  failureCooldownMs?: number;
  maxRecordAgeMs?: number;
}

export class MeshConnectionManager {
  private readonly directoryUrls: string[];
  private readonly transport: MeshGatewayTransport;
  private readonly queue: OfflineMessageQueue;
  private readonly selectionConfig: MeshSelectionConfig;
  private readonly verifier: ServerIdentityVerifier;
  private readonly selector: ServerSelectionEngine;
  private readonly degradedFallbackSelector: ServerSelectionEngine;
  private readonly healthTracker: ServerHealthTracker;
  private readonly failureCooldownMs: number;
  private readonly maxRecordAgeMs: number;

  status: MeshConnectionStatus = 'IDLE';
  currentRecord: MeshServerRecord | null = null;
  connectedSinceMs: number | null = null;
  sessionRestored = false;
  syncCursor: string | null = null;
  lastSyncAtMs: number | null = null;
  pendingEvents: string[] = [];
  /** Last selection decision, including eligible ranking and exclusion reasons (for diagnostics/UI). */
  lastDecision: MeshSelectionDecision | null = null;

  private readonly directoryCache = new Map<string, MeshDirectoryEntry>();
  private readonly unhealthyUntilMs = new Map<string, number>();
  private readonly eventLog: MeshConnectionEvent[] = [];

  constructor(options: MeshConnectionManagerOptions) {
    this.directoryUrls = options.directoryUrls;
    this.transport = options.transport;
    this.queue = options.queue;
    this.selectionConfig = options.selectionConfig ?? {};
    this.verifier = new ServerIdentityVerifier(options.pins ?? new InMemoryMeshPinnedServerStore());
    this.selector = new ServerSelectionEngine(this.selectionConfig);
    // Fallback when no ONLINE node is eligible: a DEGRADED node can still serve messaging
    // (for example when its optional media/LiveKit service is not configured).
    this.degradedFallbackSelector = new ServerSelectionEngine({ ...this.selectionConfig, allowDegraded: true });
    this.healthTracker = new ServerHealthTracker(options.failureThreshold ?? 2, options.recoveryThreshold ?? 2);
    this.failureCooldownMs = options.failureCooldownMs ?? 30_000;
    this.maxRecordAgeMs = options.maxRecordAgeMs ?? 24 * 60 * 60 * 1000;
  }

  events(): MeshConnectionEvent[] {
    return [...this.eventLog];
  }

  /** Verified directory entries currently known to the client (safe to show in settings). */
  verifiedEntries(): MeshDirectoryEntry[] {
    return Array.from(this.directoryCache.values());
  }

  async connect(nowMs: number): Promise<MeshConnectResult> {
    return this.connectInternal(nowMs);
  }

  /** Marks the active gateway unhealthy for a cooldown, then selects and restores the best alternative. */
  async onCurrentServerFailed(nowMs: number): Promise<MeshConnectResult> {
    const failed = this.currentRecord;
    if (failed) {
      this.unhealthyUntilMs.set(failed.serverId, nowMs + this.failureCooldownMs);
      this.healthTracker.reportProbe(failed.serverId, false, nowMs);
      this.emit(MeshEventTypes.SERVER_FAILED, failed.serverId, null, null, 'Current gateway became unavailable', nowMs);
    }
    this.status = 'RECONNECTING';
    return this.connectInternal(nowMs);
  }

  private emit(type: string, serverId: string | null = null, fromServerId: string | null = null, reason: string | null = null, message: string | null = null, atMs = 0): void {
    this.eventLog.push({ type, serverId, fromServerId, reason, message, atMs });
  }

  private async connectInternal(nowMs: number): Promise<MeshConnectResult> {
    this.status = 'DISCOVERING';

    const entries = new Map<string, MeshDirectoryEntry>(this.directoryCache);
    let directoryOk = false;
    for (const url of Array.from(new Set(this.directoryUrls))) {
      let response: MeshDirectoryResponse;
      try {
        response = await this.transport.fetchDirectory(url);
      } catch (error) {
        this.emit(MeshEventTypes.DIRECTORY_FAILED, null, null, null, error instanceof Error ? error.message : 'Directory request failed', nowMs);
        continue;
      }
      if (response.protocolVersion !== MESH_PROTOCOL_VERSION) continue;
      directoryOk = true;
      for (const entry of response.entries) {
        const verification = await this.verifier.verifyEntry(entry);
        if (!verification.ok) continue;
        if (this.timestampAgeMs(entry.record.updatedAt, nowMs) > this.maxRecordAgeMs) continue;
        entries.set(entry.record.serverId, entry);
      }
    }
    this.directoryCache.clear();
    for (const [id, entry] of entries) this.directoryCache.set(id, entry);

    if (entries.size === 0) {
      this.status = 'OFFLINE';
      this.clearCurrent();
      this.emit(MeshEventTypes.NO_SERVER, null, null, null, 'No verified servers discovered', nowMs);
      return { connected: false, record: null, previousServerId: null, switched: false, status: this.status, reason: 'NO_SERVERS', candidatesConsidered: 0 };
    }

    this.status = 'SELECTING';
    const candidates = await Promise.all(Array.from(entries.values()).map((entry) => this.probeEntry(entry, nowMs)));
    const byId = new Map(candidates.map((c) => [c.record.serverId, c] as const));
    const blocked = new Set<string>();
    let authFailures = 0;
    let syncFailures = 0;

    // eslint-disable-next-line no-constant-condition
    while (true) {
      const usable = candidates.filter((c) => !blocked.has(c.record.serverId));
      const decision = this.selector.select(usable, nowMs, this.currentRecord?.serverId ?? null, this.connectedSinceMs)
        ?? this.degradedFallbackSelector.select(usable, nowMs, this.currentRecord?.serverId ?? null, this.connectedSinceMs);
      this.lastDecision = decision;
      if (!decision) {
        const previous = this.currentRecord;
        const previousFailed = previous != null && nowMs < (this.unhealthyUntilMs.get(previous.serverId) ?? Number.MIN_SAFE_INTEGER);
        let nextStatus: MeshConnectionStatus;
        if (previousFailed && authFailures === 0 && syncFailures === 0) nextStatus = 'SERVER_UNAVAILABLE';
        else if (authFailures > 0 && authFailures >= blocked.size) nextStatus = 'AUTH_REQUIRED';
        else if (!directoryOk && previous == null) nextStatus = 'OFFLINE';
        else nextStatus = 'SERVER_UNAVAILABLE';
        this.status = nextStatus;
        if (previous) this.clearCurrent();
        this.emit(MeshEventTypes.NO_SERVER, null, previous?.serverId ?? null, nextStatus, 'No healthy eligible gateway', nowMs);
        return {
          connected: false,
          record: null,
          previousServerId: previous?.serverId ?? null,
          switched: previous != null,
          status: nextStatus,
          reason: nextStatus,
          candidatesConsidered: candidates.length,
        };
      }

      const chosenId = decision.selectedServerId;
      const chosen = byId.get(chosenId)!;

      if (this.currentRecord?.serverId === chosenId && !decision.switched) {
        this.status = 'CONNECTED';
        await this.flushQueue(chosen.record, nowMs);
        return { connected: true, record: chosen.record, previousServerId: chosenId, switched: false, status: this.status, reason: decision.reason, candidatesConsidered: candidates.length };
      }

      const previous = this.currentRecord;
      this.status = previous == null ? 'CONNECTING' : 'SWITCHING';
      this.emit('verifying', chosenId, previous?.serverId ?? null, decision.reason, null, nowMs);

      let authenticated = false;
      try {
        authenticated = await this.transport.authenticate(chosen.record);
      } catch {
        authenticated = false;
      }
      if (!authenticated) {
        blocked.add(chosenId);
        authFailures += 1;
        this.emit(MeshEventTypes.AUTH_FAILED, chosenId, previous?.serverId ?? null, decision.reason, 'Session restoration failed', nowMs);
        continue;
      }

      this.status = 'RECONNECTING';
      let sync: MeshSyncResult | null = null;
      try {
        sync = await this.transport.sync(chosen.record, this.syncCursor);
      } catch {
        sync = null;
      }
      if (!sync) {
        blocked.add(chosenId);
        syncFailures += 1;
        this.emit(MeshEventTypes.SYNC_FAILED, chosenId, previous?.serverId ?? null, decision.reason, 'Event synchronization failed', nowMs);
        continue;
      }

      const failedOver = previous != null && previous.serverId !== chosenId && nowMs < (this.unhealthyUntilMs.get(previous.serverId) ?? Number.MIN_SAFE_INTEGER);
      this.currentRecord = chosen.record;
      this.connectedSinceMs = nowMs;
      this.sessionRestored = true;
      this.syncCursor = sync.cursor ?? this.syncCursor;
      this.lastSyncAtMs = nowMs;
      this.pendingEvents = sync.events ?? [];
      this.unhealthyUntilMs.delete(chosenId);
      this.status = 'CONNECTED';
      if (this.pendingEvents.length > 0) this.emit(MeshEventTypes.SYNCED, chosenId, previous?.serverId ?? null, null, `${this.pendingEvents.length} event(s) applied`, nowMs);
      this.emit(
        previous == null ? MeshEventTypes.CONNECTED : failedOver ? MeshEventTypes.FAILOVER : MeshEventTypes.SERVER_SWITCHED,
        chosenId,
        previous?.serverId ?? null,
        decision.reason,
        null,
        nowMs,
      );
      await this.flushQueue(chosen.record, nowMs);
      return {
        connected: true,
        record: chosen.record,
        previousServerId: previous?.serverId ?? null,
        switched: previous != null && previous.serverId !== chosenId,
        status: this.status,
        reason: decision.reason,
        candidatesConsidered: candidates.length,
      };
    }
  }

  private async probeEntry(entry: MeshDirectoryEntry, nowMs: number): Promise<MeshCandidate> {
    const record = entry.record;
    const unavailable: MeshCandidate = { record, health: entry.health, latencyMs: null, healthAgeMs: Number.MAX_SAFE_INTEGER, statusOverride: 'OFFLINE' };
    let result: MeshProbeResult;
    try {
      result = await this.transport.probe(record);
    } catch (error) {
      result = { success: false, error: error instanceof Error ? error.message : 'probe failed' };
    }
    if (!result.success || !result.health || result.latencyMs == null) {
      this.healthTracker.reportProbe(record.serverId, false, nowMs);
      return unavailable;
    }
    const healthCheck = await this.verifier.verifyHealth(record, result.health);
    if (!healthCheck.ok) {
      this.healthTracker.reportProbe(record.serverId, false, nowMs);
      return unavailable;
    }
    const healthy = this.healthTracker.reportProbe(record.serverId, true, nowMs);
    const age = this.timestampAgeMs(result.health.updatedAt, nowMs);
    const coolingDown = nowMs < (this.unhealthyUntilMs.get(record.serverId) ?? Number.MIN_SAFE_INTEGER);
    if (coolingDown || !healthy) {
      return { record, health: result.health, latencyMs: result.latencyMs, healthAgeMs: age, statusOverride: 'OFFLINE' };
    }
    this.unhealthyUntilMs.delete(record.serverId);
    return { record, health: result.health, latencyMs: result.latencyMs, healthAgeMs: age };
  }

  private async flushQueue(record: MeshServerRecord, nowMs: number): Promise<void> {
    const flush = await this.queue.flush((message) => this.transport.send(record, message), nowMs);
    if (flush.attempted > 0) {
      this.emit(MeshEventTypes.QUEUE_FLUSHED, record.serverId, null, null, `acknowledged=${flush.acknowledged}, retried=${flush.retried}, failed=${flush.failed}`, nowMs);
    }
  }

  private clearCurrent(): void {
    this.currentRecord = null;
    this.connectedSinceMs = null;
  }

  private timestampAgeMs(value: string, nowMs: number): number {
    const parsed = Date.parse(value);
    if (Number.isNaN(parsed)) return Number.MAX_SAFE_INTEGER;
    return Math.max(0, nowMs - parsed);
  }
}

export { SelectionReasons };
