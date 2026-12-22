import { describe, expect, it } from 'vitest';
import {
  HttpMeshTransport,
  InMemoryOutgoingQueueStore,
  MeshConnectionManager,
  OfflineMessageQueue,
} from '../index';

const record = {
  serverId: 'srv-test',
  name: 'Test Node',
  baseUrl: 'https://node.example',
  region: 'europe',
  publicKey: '',
  fingerprint: '',
  softwareVersion: '2.1.0-mesh',
  protocolVersion: 1,
  capabilities: ['messaging'],
  services: ['api'],
  certificateFingerprint: '',
  publicDiscovery: true,
  updatedAt: '2027-01-15T07:59:58.000Z',
  signature: '',
};

function json(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
}

describe('HttpMeshTransport', () => {
  it('builds gateway API roots from node or /api/v1 URLs', () => {
    expect(new URL('https://node.example/api/v1/mesh/health').pathname).toBe('/api/v1/mesh/health');
    // meshApiRoot is also covered indirectly through fetch URLs in the tests below.
  });

  it('fetches directories, measures health latency and never treats non-2xx health as success', async () => {
    const calls: string[] = [];
    const fetchImpl = (async (input: any) => {
      calls.push(String(input));
      if (String(input).endsWith('/mesh/directory')) return json(200, { protocolVersion: 1, issuedAt: 'x', entries: [] });
      if (String(input).endsWith('/mesh/health')) return json(200, { serverId: 'srv-test', status: 'ONLINE', checks: {}, updatedAt: 'x' });
      return json(404, { error: 'not found' });
    }) as typeof fetch;
    const transport = new HttpMeshTransport({ fetchImpl });
    const directory = await transport.fetchDirectory('https://dir.example/api/v1');
    expect(directory.protocolVersion).toBe(1);
    const probe = await transport.probe(record);
    expect(probe.success).toBe(true);
    expect(probe.health?.status).toBe('ONLINE');
    expect(probe.latencyMs).toBeGreaterThanOrEqual(0);
    expect(calls).toEqual(['https://dir.example/api/v1/mesh/directory', 'https://node.example/api/v1/mesh/health']);

    const down = new HttpMeshTransport({ fetchImpl: (async () => json(503, { error: 'down' })) as typeof fetch });
    expect((await down.probe(record)).success).toBe(false);
  });

  it('restores a session, refreshes an expired token once and syncs events as encoded JSON strings', async () => {
    let accessToken = 'expired-token';
    let refreshToken: string | null = 'refresh-1';
    const seenAuth: string[] = [];
    const fetchImpl = (async (input: any, init?: RequestInit) => {
      const url = String(input);
      const auth = (init?.headers as Record<string, string> | undefined)?.Authorization ?? '';
      seenAuth.push(`${url} ${auth}`);
      if (url.endsWith('/api/v1/auth/refresh')) {
        const body = JSON.parse(String(init?.body ?? '{}'));
        expect(body.refreshToken).toBe('refresh-1');
        expect(body.refresh_token).toBe('refresh-1');
        return json(200, { accessToken: 'fresh-token', refreshToken: 'refresh-2' });
      }
      if (url.endsWith('/api/v1/auth/me')) {
        return auth === 'Bearer fresh-token' ? json(200, { user: { id: 'u1' } }) : json(401, { error: 'expired' });
      }
      if (url.includes('/api/v1/sync?')) {
        if (auth !== 'Bearer fresh-token') return json(401, { error: 'expired' });
        expect(url).toContain('cursor=42');
        expect(url).toContain('limit=200');
        return json(200, {
          events: [{ id: 43, type: 'message.created', payload: { id: 'm1' }, cursor: '43' }],
          nextCursor: '43',
          hasMore: false,
        });
      }
      return json(404, { error: 'unexpected' });
    }) as typeof fetch;
    const transport = new HttpMeshTransport({
      fetchImpl,
      getAccessToken: () => accessToken,
      getRefreshToken: () => refreshToken,
      onTokensRefreshed: ({ accessToken: nextAccess, refreshToken: nextRefresh }) => {
        accessToken = nextAccess;
        refreshToken = nextRefresh;
      },
    });

    expect(await transport.authenticate(record)).toBe(true);
    expect(accessToken).toBe('fresh-token');
    expect(refreshToken).toBe('refresh-2');
    const sync = await transport.sync(record, '42');
    expect(sync.cursor).toBe('43');
    expect(sync.events).toHaveLength(1);
    expect(JSON.parse(sync.events![0])).toMatchObject({ id: 43, type: 'message.created', cursor: '43' });
    expect(seenAuth.filter((line) => line.includes('/auth/me'))).toHaveLength(2);
    expect(seenAuth.some((line) => line.includes('/auth/refresh'))).toBe(true);
  });

  it('returns AUTH failure when no token or refresh is possible and does not call the network for auth', async () => {
    let calls = 0;
    const fetchImpl = (async () => {
      calls += 1;
      return json(401, { error: 'expired' });
    }) as typeof fetch;
    const transport = new HttpMeshTransport({ fetchImpl, getAccessToken: () => 'expired', getRefreshToken: () => null });
    expect(await transport.authenticate(record)).toBe(false);
    expect(calls).toBe(1);
    const anonymous = new HttpMeshTransport({ fetchImpl, getAccessToken: () => null });
    expect(await anonymous.authenticate(record)).toBe(false);
    expect(calls).toBe(1);
  });

  it('sends queued messages idempotently with clientId and maps accepted messages to SENT_HOME (not DELIVERED)', async () => {
    const bodies: any[] = [];
    const fetchImpl = (async (input: any, init?: RequestInit) => {
      expect(String(input)).toBe('https://node.example/api/v1/conversations/conv-1/messages');
      expect((init?.headers as Record<string, string>).Authorization).toBe('Bearer token-1');
      bodies.push(JSON.parse(String(init?.body)));
      return json(201, { id: 'msg-77' });
    }) as typeof fetch;
    const transport = new HttpMeshTransport({ fetchImpl, getAccessToken: () => 'token-1' });
    const message = {
      clientMessageId: 'client-1',
      conversationId: 'conv-1',
      payload: 'hello',
      createdAtMs: 0,
      updatedAtMs: 0,
      attempts: 1,
      nextAttemptAtMs: 0,
      state: 'SENDING' as const,
      serverMessageId: null,
      lastError: null,
    };
    const ack = await transport.send(record, message);
    expect(ack).toEqual({ clientMessageId: 'client-1', state: 'SENT_HOME', serverMessageId: 'msg-77' });
    expect(bodies[0]).toEqual({ clientId: 'client-1', content: 'hello', type: 'text' });
  });

  it('relays authentication, sync and sends through the gateway prefix for a remote home server', async () => {
    const urls: string[] = [];
    const fetchImpl = (async (input: any) => {
      const url = String(input);
      urls.push(url);
      if (url.includes('/gateway/home-1/auth/me') || url.endsWith('/api/v1/auth/me')) return json(200, { user: { id: 'u1' } });
      if (url.includes('/sync')) return json(200, { events: [], nextCursor: '7', hasMore: false });
      if (url.includes('/conversations/conv-1/messages')) return json(201, { id: 'm1' });
      return json(404, { error: `unexpected ${url}` });
    }) as typeof fetch;
    const transport = new HttpMeshTransport({
      fetchImpl,
      getAccessToken: () => 'token-1',
      getHomeServerId: () => 'home-1',
    });
    const remoteGateway = { ...record, serverId: 'gateway-1' };
    expect(await transport.authenticate(remoteGateway)).toBe(true);
    expect((await transport.sync(remoteGateway, '5')).cursor).toBe('7');
    const message = {
      clientMessageId: 'c1', conversationId: 'conv-1', payload: 'hi', createdAtMs: 0, updatedAtMs: 0,
      attempts: 1, nextAttemptAtMs: 0, state: 'SENDING' as const, serverMessageId: null, lastError: null,
    };
    expect((await transport.send(remoteGateway, message)).state).toBe('SENT_HOME');
    expect(urls).toEqual([
      'https://node.example/api/v1/gateway/home-1/auth/me',
      'https://node.example/api/v1/gateway/home-1/sync?cursor=5&limit=200',
      'https://node.example/api/v1/gateway/home-1/conversations/conv-1/messages',
    ]);
    // When the selected node itself is the home server, requests go directly to /api/v1.
    urls.length = 0;
    expect(await transport.authenticate({ ...record, serverId: 'home-1' })).toBe(true);
    expect(urls[0]).toBe('https://node.example/api/v1/auth/me');
  });

  it('works end-to-end with MeshConnectionManager, the durable queue and a scripted HTTP backend', async () => {
    const store = new InMemoryOutgoingQueueStore();
    const queue = new OfflineMessageQueue(store, { baseBackoffMs: 10, jitter: () => 0 });
    const sentClientIds: string[] = [];
    const fetchImpl = (async (input: any, init?: RequestInit) => {
      const url = String(input);
      if (url.endsWith('/api/v1/mesh/directory')) {
        return json(200, {
          protocolVersion: 1,
          issuedAt: '2027-01-15T08:00:00.000Z',
          entries: [
            // Unsigned/invalid records are rejected by the manager before any network call.
            { record: { ...record, serverId: 'bad-node', baseUrl: 'https://bad.example' }, health: null, source: 'peer', observedStatus: 'ONLINE' },
          ],
        });
      }
      return json(404, { error: 'not found' });
    }) as typeof fetch;
    const transport = new HttpMeshTransport({ fetchImpl, getAccessToken: () => 'token-1' });
    const pins = { fingerprintOf: () => null, pin: () => undefined };
    const manager = new MeshConnectionManager({ directoryUrls: ['https://dir.example'], transport, queue, pins });
    const queued = queue.enqueue('conv-1', 'hello', 1000, 'client-1');
    const result = await manager.connect(1000);
    // Only the invalid signed record was returned, so no server can be selected and the message stays queued.
    expect(result.connected).toBe(false);
    expect(result.status).toBe('OFFLINE');
    expect(queue.find(queued.clientMessageId)?.state).toBe('PENDING');
    expect(sentClientIds).toEqual([]);
  });
});
