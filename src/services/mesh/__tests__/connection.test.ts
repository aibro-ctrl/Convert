import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  DeliveryAck,
  DeliveryState,
  InMemoryMeshPinnedServerStore,
  InMemoryOutgoingQueueStore,
  JsonOutgoingQueueStore,
  MeshConnectionManager,
  MeshDirectoryEntry,
  MeshDirectoryResponse,
  MeshEventTypes,
  MeshGatewayTransport,
  MeshProbeResult,
  MeshServerRecord,
  MeshSyncResult,
  OfflineMessageQueue,
  QueuedOutgoingMessage,
  ServerHealthTracker,
  ServerIdentityVerifier,
} from '../index';

const fixture = (name: string) => JSON.parse(readFileSync(resolve(process.cwd(), 'protocol/fixtures', name), 'utf8'));
const entries: MeshDirectoryEntry[] = fixture('valid-directory.json').entries;
const NOW = 1_800_000_000_000;

class FakeMeshTransport implements MeshGatewayTransport {
  entries: MeshDirectoryEntry[] = entries;
  directoryOverride: MeshDirectoryEntry[] | null = null;
  latencies: Record<string, number> = { 'srv-eu': 90, 'srv-us': 25, 'srv-apac': 120, 'srv-media-only': 5 };
  failingDirectoryUrls = new Set<string>();
  failingProbes = new Set<string>();
  failingAuth = new Set<string>();
  failingSync = new Set<string>();
  failingSend = new Set<string>();
  acceptThenFailOnce = new Set<string>();
  authenticateCalls: string[] = [];
  syncCalls: Array<{ serverId: string; cursor: string | null }> = [];
  sent: Array<{ serverId: string; clientMessageId: string; state: DeliveryState }> = [];
  missedEvents: Record<string, string[]> = {};
  private cursors: Record<string, number> = {};
  private sequence = 0;
  private seen: Array<{ serverId: string; clientMessageId: string; state: DeliveryState }> = [];

  async fetchDirectory(directoryBaseUrl: string): Promise<MeshDirectoryResponse> {
    if (this.failingDirectoryUrls.has(directoryBaseUrl)) throw new Error('directory unreachable');
    return { protocolVersion: 1, issuedAt: '2027-01-15T08:00:00Z', entries: this.directoryOverride ?? this.entries };
  }

  async probe(record: MeshServerRecord): Promise<MeshProbeResult> {
    if (this.failingProbes.has(record.serverId)) return { success: false, error: 'connection refused' };
    const health = this.entries.find((e) => e.record.serverId === record.serverId)?.health ?? null;
    return { success: true, health, latencyMs: this.latencies[record.serverId] ?? 100 };
  }

  async authenticate(record: MeshServerRecord): Promise<boolean> {
    this.authenticateCalls.push(record.serverId);
    return !this.failingAuth.has(record.serverId);
  }

  async sync(record: MeshServerRecord, cursor: string | null): Promise<MeshSyncResult> {
    this.syncCalls.push({ serverId: record.serverId, cursor });
    if (this.failingSync.has(record.serverId)) throw new Error('sync failed');
    const n = (this.cursors[record.serverId] ?? 0) + 1;
    this.cursors[record.serverId] = n;
    const events = this.missedEvents[record.serverId] ?? [];
    delete this.missedEvents[record.serverId];
    return { cursor: `cursor-${record.serverId}-${n}`, events };
  }

  async send(record: MeshServerRecord, message: QueuedOutgoingMessage): Promise<DeliveryAck> {
    const attempt = { serverId: record.serverId, clientMessageId: message.clientMessageId, state: message.state };
    this.seen.push(attempt);
    this.sent.push(attempt);
    if (this.failingSend.has(record.serverId)) throw new Error('gateway unavailable');
    if (this.acceptThenFailOnce.has(message.clientMessageId)) {
      this.acceptThenFailOnce.delete(message.clientMessageId);
      throw new Error('timeout after server accepted the message');
    }
    this.sequence += 1;
    return { clientMessageId: message.clientMessageId, state: 'DELIVERED', serverMessageId: `server-msg-${this.sequence}` };
  }
}

function makeManager(transport: FakeMeshTransport, queue: OfflineMessageQueue, pins = new InMemoryMeshPinnedServerStore()): MeshConnectionManager {
  return new MeshConnectionManager({
    directoryUrls: ['https://directory.mesh.example'],
    transport,
    queue,
    selectionConfig: { hysteresisImprovementMs: 50, minConnectionDurationMs: 60_000 },
    pins,
    failureThreshold: 2,
    recoveryThreshold: 2,
    failureCooldownMs: 30_000,
  });
}

describe('Web MeshConnectionManager', () => {
  it('discovers, verifies, selects the lowest latency healthy server and flushes the offline queue', async () => {
    const transport = new FakeMeshTransport();
    const pins = new InMemoryMeshPinnedServerStore();
    const queue = new OfflineMessageQueue(new InMemoryOutgoingQueueStore());
    const offline = queue.enqueue('conv-1', 'hello while offline', NOW);
    const manager = makeManager(transport, queue, pins);

    const result = await manager.connect(NOW);
    expect(result.connected).toBe(true);
    expect(result.record?.serverId).toBe('srv-us'); // media-only is faster but lacks "messaging"
    expect(result.switched).toBe(false);
    expect(manager.status).toBe('CONNECTED');
    expect(manager.sessionRestored).toBe(true);
    expect(manager.syncCursor).toBe('cursor-srv-us-1');
    expect(manager.lastSyncAtMs).toBe(NOW);
    expect(result.candidatesConsidered).toBe(4);
    expect(Object.keys(pins.snapshot()).sort()).toEqual(entries.map((e) => e.record.serverId).sort());
    expect(pins.fingerprintOf('srv-us')).toBe(entries.find((e) => e.record.serverId === 'srv-us')!.record.fingerprint);
    expect(transport.authenticateCalls).toEqual(['srv-us']);
    expect(transport.syncCalls).toEqual([{ serverId: 'srv-us', cursor: null }]);
    expect(queue.find(offline.clientMessageId)?.state).toBe('DELIVERED');
    expect(queue.pendingCount()).toBe(0);
    expect(transport.sent.map((s) => [s.serverId, s.clientMessageId])).toEqual([['srv-us', offline.clientMessageId]]);
  });

  it('fails over immediately, preserves session/cursor/unsent messages and recovers with hysteresis', async () => {
    const transport = new FakeMeshTransport();
    const queue = new OfflineMessageQueue(new InMemoryOutgoingQueueStore());
    const manager = makeManager(transport, queue);
    expect((await manager.connect(NOW)).connected).toBe(true);

    // Server accepted the message but the ack was lost: queue retries the SAME id later.
    const msg = queue.enqueue('conv-1', 'important', NOW + 1000, 'client-msg-1');
    transport.acceptThenFailOnce.add(msg.clientMessageId);
    expect((await manager.connect(NOW + 1000)).connected).toBe(true);
    expect(manager.currentRecord?.serverId).toBe('srv-us');
    expect(queue.find('client-msg-1')?.state).toBe('PENDING');
    expect(queue.find('client-msg-1')?.attempts).toBe(1);

    transport.failingSend.add('srv-us');
    transport.missedEvents['srv-eu'] = ['message:101', 'message:102'];
    const failover = await manager.onCurrentServerFailed(NOW + 5000);
    expect(failover.connected).toBe(true);
    expect(failover.record?.serverId).toBe('srv-eu');
    expect(failover.previousServerId).toBe('srv-us');
    expect(failover.switched).toBe(true);
    expect(manager.status).toBe('CONNECTED');
    expect(manager.sessionRestored).toBe(true);
    expect(manager.pendingEvents).toEqual(['message:101', 'message:102']);
    expect(manager.lastSyncAtMs).toBe(NOW + 5000);
    expect(transport.syncCalls.at(-1)).toEqual({ serverId: 'srv-eu', cursor: 'cursor-srv-us-1' });
    expect(manager.syncCursor).toBe('cursor-srv-eu-1');
    const delivered = queue.find('client-msg-1')!;
    expect(delivered.state).toBe('DELIVERED');
    expect(delivered.attempts).toBe(2);
    expect(delivered.serverMessageId).not.toBeNull();
    expect(queue.pendingCount()).toBe(0);
    expect(transport.sent.map((s) => s.serverId)).toEqual(['srv-us', 'srv-eu']);
    expect(manager.events().some((e) => e.type === MeshEventTypes.FAILOVER && e.serverId === 'srv-eu' && e.fromServerId === 'srv-us')).toBe(true);
    expect(transport.authenticateCalls).toEqual(['srv-us', 'srv-eu']); // no re-login / new account

    // Periodic refresh keeps the current gateway while the failed one cools down.
    const stay = await manager.connect(NOW + 6000);
    expect(stay.record?.serverId).toBe('srv-eu');
    expect(stay.switched).toBe(false);
    expect(stay.reason).toBe('KEEP_CURRENT');
    expect(transport.authenticateCalls).toHaveLength(2);

    // Cooldown expired: a failed probe counts as the second failure, then one success is not enough to recover.
    transport.failingProbes.add('srv-us');
    expect((await manager.connect(NOW + 40_000)).connected).toBe(true);
    expect(manager.currentRecord?.serverId).toBe('srv-eu');
    transport.failingProbes.delete('srv-us');
    const firstSuccess = await manager.connect(NOW + 41_000);
    expect(firstSuccess.record?.serverId).toBe('srv-eu');
    expect(firstSuccess.switched).toBe(false);

    // Second consecutive success marks the original server healthy again; it is much faster and the connection is old enough.
    const back = await manager.connect(NOW + 100_000);
    expect(back.record?.serverId).toBe('srv-us');
    expect(back.switched).toBe(true);
    expect(back.reason).toBe('BETTER_SCORE');
    expect(back.previousServerId).toBe('srv-eu');
    expect(manager.events().some((e) => e.type === MeshEventTypes.SERVER_SWITCHED && e.serverId === 'srv-us' && e.fromServerId === 'srv-eu')).toBe(true);
    expect(transport.syncCalls.at(-1)).toEqual({ serverId: 'srv-us', cursor: 'cursor-srv-eu-1' });
    expect(manager.syncCursor).toBe('cursor-srv-us-2');
  });

  it('falls back when session restoration fails and reports AUTH_REQUIRED when every gateway fails auth', async () => {
    const transport = new FakeMeshTransport();
    transport.failingAuth.add('srv-us');
    const queue = new OfflineMessageQueue(new InMemoryOutgoingQueueStore());
    const manager = makeManager(transport, queue);
    const fallback = await manager.connect(NOW);
    expect(fallback.connected).toBe(true);
    expect(fallback.record?.serverId).toBe('srv-eu');
    expect(transport.authenticateCalls).toEqual(['srv-us', 'srv-eu']);
    expect(manager.events().some((e) => e.type === MeshEventTypes.AUTH_FAILED && e.serverId === 'srv-us')).toBe(true);

    const allFail = new FakeMeshTransport();
    ['srv-us', 'srv-eu', 'srv-apac'].forEach((id) => allFail.failingAuth.add(id));
    const second = makeManager(allFail, queue);
    const failed = await second.connect(NOW);
    expect(failed.connected).toBe(false);
    expect(failed.status).toBe('AUTH_REQUIRED');
    expect(second.currentRecord).toBeNull();
    expect(second.sessionRestored).toBe(false);
  });

  it('directory outage yields OFFLINE while queued messages stay durable and are delivered once on recovery', async () => {
    const transport = new FakeMeshTransport();
    transport.failingDirectoryUrls.add('https://directory.mesh.example');
    const queue = new OfflineMessageQueue(new InMemoryOutgoingQueueStore());
    const pins = new InMemoryMeshPinnedServerStore();
    const manager = makeManager(transport, queue, pins);
    const pending = queue.enqueue('conv-1', 'do not lose me', NOW);

    const offline = await manager.connect(NOW);
    expect(offline.connected).toBe(false);
    expect(offline.status).toBe('OFFLINE');
    expect(offline.reason).toBe('NO_SERVERS');
    expect(transport.authenticateCalls).toEqual([]);
    expect(transport.sent).toEqual([]);
    expect(pins.snapshot()).toEqual({});
    expect(queue.find(pending.clientMessageId)?.state).toBe('PENDING');
    expect(queue.pendingCount()).toBe(1);

    transport.failingDirectoryUrls.clear();
    const online = await manager.connect(NOW + 1000);
    expect(online.connected).toBe(true);
    expect(queue.find(pending.clientMessageId)?.state).toBe('DELIVERED');
    expect(queue.pendingCount()).toBe(0);
    expect(transport.sent).toHaveLength(1);
  });

  it('ignores malicious directory entries and refuses to substitute a pinned key', async () => {
    const validUs = entries.find((e) => e.record.serverId === 'srv-us')!;
    const keyChange = fixture('key-change-record.json') as { record: MeshServerRecord; health: any };
    const tampered: MeshDirectoryEntry[] = fixture('tampered-directory.json').entries;
    const impostor: MeshDirectoryEntry = { record: keyChange.record, health: keyChange.health, source: 'peer', observedStatus: 'ONLINE' };
    const transport = new FakeMeshTransport();
    transport.directoryOverride = [impostor, ...entries, ...tampered];
    const pins = new InMemoryMeshPinnedServerStore({ 'srv-us': validUs.record.fingerprint });
    const manager = makeManager(transport, new OfflineMessageQueue(new InMemoryOutgoingQueueStore()), pins);
    const result = await manager.connect(NOW);
    expect(result.connected).toBe(true);
    expect(result.record?.serverId).toBe('srv-us');
    expect(pins.fingerprintOf('srv-us')).toBe(validUs.record.fingerprint);
    expect(result.record?.name).toBe('Convert North America');
    expect(result.record?.publicKey).toBe(validUs.record.publicKey);
    // Fresh client seeing the impostor first pins it (trust on first use); anchors are documented.
    const freshPins = new InMemoryMeshPinnedServerStore();
    const freshVerifier = new ServerIdentityVerifier(freshPins);
    expect((await freshVerifier.verifyEntry(impostor)).code).toBe('OK');
    expect((await freshVerifier.verifyEntry(validUs)).code).toBe('SERVER_IDENTITY_CHANGED');
  });
});

describe('Web OfflineMessageQueue', () => {
  it('enqueues idempotently and never resends acknowledged messages', async () => {
    const queue = new OfflineMessageQueue(new InMemoryOutgoingQueueStore(), { baseBackoffMs: 100, jitter: () => 0 });
    const first = queue.enqueue('conv', 'payload', 0, 'client-1');
    expect(queue.enqueue('conv', 'payload', 5, 'client-1')).toEqual(first);
    expect(queue.all()).toHaveLength(1);
    let calls = 0;
    const result = await queue.flush(async (m) => {
      calls += 1;
      expect(m.clientMessageId).toBe('client-1');
      return { clientMessageId: m.clientMessageId, state: 'DELIVERED', serverMessageId: 'server-1' };
    }, 0);
    expect(result).toEqual({ attempted: 1, acknowledged: 1, retried: 0, failed: 0, skipped: 0 });
    expect(queue.pendingCount()).toBe(0);
    expect(queue.find('client-1')?.state).toBe('DELIVERED');
    expect(queue.find('client-1')?.serverMessageId).toBe('server-1');
    expect((await queue.flush(async () => ({ clientMessageId: 'client-1', state: 'DELIVERED' }), 10_000)).attempted).toBe(0);
    expect(calls).toBe(1);
    expect(queue.enqueue('conv', 'payload', 20_000, 'client-1').state).toBe('DELIVERED');
  });

  it('retries a timed-out accepted message with the same id and exponential backoff', async () => {
    const queue = new OfflineMessageQueue(new InMemoryOutgoingQueueStore(), { baseBackoffMs: 100, jitter: () => 0 });
    queue.enqueue('conv', 'payload', 0, 'client-1');
    let calls = 0;
    const deliver = async (m: QueuedOutgoingMessage) => {
      calls += 1;
      expect(m.clientMessageId).toBe('client-1');
      if (calls === 1) throw new Error('timeout after accept');
      return { clientMessageId: m.clientMessageId, state: 'ROUTED' as const, serverMessageId: 'server-9' };
    };
    const failed = await queue.flush(deliver, 0);
    expect(failed.retried).toBe(1);
    expect(queue.find('client-1')).toMatchObject({ state: 'PENDING', attempts: 1, nextAttemptAtMs: 100 });
    expect(queue.pendingCount()).toBe(1);
    expect((await queue.flush(deliver, 99)).skipped).toBe(1);
    expect(calls).toBe(1);
    expect((await queue.flush(deliver, 100)).acknowledged).toBe(1);
    expect(calls).toBe(2);
    expect(queue.find('client-1')).toMatchObject({ state: 'ROUTED', serverMessageId: 'server-9' });
    expect(queue.pendingCount()).toBe(0);
  });

  it('ignores acks for another client id and moves exhausted messages to FAILED until retried', async () => {
    const queue = new OfflineMessageQueue(new InMemoryOutgoingQueueStore(), { maxAttempts: 3, baseBackoffMs: 100, jitter: () => 0 });
    queue.enqueue('conv', 'payload', 0, 'client-1');
    let calls = 0;
    const deliver = async (m: QueuedOutgoingMessage) => {
      calls += 1;
      if (calls === 1) return { clientMessageId: 'someone-else', state: 'DELIVERED' as const };
      throw new Error('down');
    };
    expect((await queue.flush(deliver, 0)).retried).toBe(1);
    expect(queue.find('client-1')).toMatchObject({ attempts: 1, nextAttemptAtMs: 100 });
    expect((await queue.flush(deliver, 100)).retried).toBe(1);
    expect(queue.find('client-1')).toMatchObject({ attempts: 2, nextAttemptAtMs: 300 });
    const failed = await queue.flush(deliver, 300);
    expect(failed.failed).toBe(1);
    expect(queue.find('client-1')?.state).toBe('FAILED');
    expect(queue.pendingCount()).toBe(1);
    expect((await queue.flush(deliver, 10_000)).skipped).toBe(1);
    expect(queue.retryFailed(20_000)).toBe(1);
    const ok = await queue.flush(async (m) => ({ clientMessageId: m.clientMessageId, state: 'DELIVERED', serverMessageId: 'srv' }), 20_000);
    expect(ok.acknowledged).toBe(1);
    expect(queue.pendingCount()).toBe(0);
  });

  it('survives a process restart through the JSON store', async () => {
    let persisted: string | null = null;
    const first = new OfflineMessageQueue(new JsonOutgoingQueueStore(persisted, (json) => { persisted = json; }), { baseBackoffMs: 100, jitter: () => 0 });
    first.enqueue('conv', 'persisted payload', 0, 'client-restart');
    await first.flush(async () => { throw new Error('offline'); }, 0);
    expect(persisted).not.toBeNull();
    expect(persisted!).toContain('client-restart');

    const second = new OfflineMessageQueue(new JsonOutgoingQueueStore(persisted, (json) => { persisted = json; }), { baseBackoffMs: 100, jitter: () => 0 });
    expect(second.find('client-restart')).toMatchObject({ state: 'PENDING', attempts: 1, nextAttemptAtMs: 100, payload: 'persisted payload' });
    const ok = await second.flush(async (m) => ({ clientMessageId: m.clientMessageId, state: 'DELIVERED', serverMessageId: 'srv' }), 100);
    expect(ok.acknowledged).toBe(1);
    expect(second.find('client-restart')?.state).toBe('DELIVERED');
  });

  it('health tracker applies failure and recovery thresholds', () => {
    const tracker = new ServerHealthTracker(2, 2);
    expect(tracker.isHealthy('a')).toBe(false);
    expect(tracker.reportProbe('a', true, 0)).toBe(true);
    expect(tracker.reportProbe('a', false, 1)).toBe(true);
    expect(tracker.isHealthy('a')).toBe(true);
    expect(tracker.reportProbe('a', false, 2)).toBe(false);
    expect(tracker.isHealthy('a')).toBe(false);
    expect(tracker.reportProbe('a', true, 3)).toBe(false);
    expect(tracker.reportProbe('a', true, 4)).toBe(true);
    expect(tracker.isHealthy('a')).toBe(true);
  });
});
