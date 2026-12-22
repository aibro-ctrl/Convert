import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const fixture = (name: string) => JSON.parse(readFileSync(resolve(process.cwd(), 'protocol/fixtures', name), 'utf8'));
const entries = fixture('valid-directory.json').entries;
// Realistic per-node response delays (ms); the runtime measures them around each health request.
const latency: Record<string, number> = { 'srv-eu': 140, 'srv-us': 25, 'srv-apac': 170, 'srv-media-only': 5 };

function json(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
}

describe('MeshRuntime (browser wiring)', () => {
  let memory: Map<string, string>;
  let directoryDown: boolean;

  beforeEach(() => {
    memory = new Map<string, string>();
    directoryDown = false;
    memory.set('access_token', 'token-1');
    memory.set('refresh_token', 'refresh-1');
    memory.set('user', JSON.stringify({ id: 'u1', username: 'alice', role: 'user' }));
    vi.stubGlobal('localStorage', {
      getItem: (key: string) => memory.get(key) ?? null,
      setItem: (key: string, value: string) => { memory.set(key, value); },
      removeItem: (key: string) => { memory.delete(key); },
      clear: () => { memory.clear(); },
      key: (index: number) => Array.from(memory.keys())[index] ?? null,
      get length() { return memory.size; },
    });
    vi.stubGlobal('fetch', vi.fn(async (input: any, init?: RequestInit) => {
      const url = String(input);
      const method = (init?.method || 'GET').toUpperCase();
      if (url.endsWith('/api/v1/mesh/directory')) return directoryDown ? json(503, { error: 'directory down' }) : json(200, fixture('valid-directory.json'));
      if (url.endsWith('/api/v1/mesh/health')) {
        const serverId = url.includes('eu.') ? 'srv-eu' : url.includes('us.') ? 'srv-us' : url.includes('apac.') ? 'srv-apac' : 'srv-media-only';
        const entry = entries.find((e: any) => e.record.serverId === serverId)!;
        await new Promise((resolveDelay) => setTimeout(resolveDelay, latency[serverId]));
        return json(200, entry.health);
      }
      if (url.endsWith('/api/v1/auth/me') || /\/api\/v1\/gateway\/[^/]+\/auth\/me$/.test(url)) {
        return (init?.headers as Record<string, string>)?.Authorization === 'Bearer token-1' ? json(200, { user: { id: 'u1' } }) : json(401, { error: 'expired' });
      }
      if (url.includes('/sync')) return json(200, { events: [], nextCursor: '10', hasMore: false });
      if (method === 'POST' && url.endsWith('/api/v1/conversations/conv-1/messages')) {
        expect((init?.headers as Record<string, string>)?.Authorization).toBe('Bearer token-1');
        const body = JSON.parse(String(init?.body));
        return json(201, { id: `msg-${body.clientId}` });
      }
      if (url.endsWith('/api/v1/health')) return json(200, { status: 'ok' });
      return json(404, { error: `unexpected ${url}` });
    }));
    vi.resetModules();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('discovers verified servers, connects to the fastest, persists public pins and supports manual selection/reset', async () => {
    const runtimeModule = await import('../runtime');
    const apiModule = await import('../../../utils/api');
    const runtime = new runtimeModule.MeshRuntime();

    const first = await runtime.connect();
    expect(first.connected).toBe(true);
    expect(first.gateway?.serverId).toBe('srv-us'); // media-only answers fastest but lacks "messaging"
    expect(first.ready).toBe(true);
    expect(first.servers.map((server) => server.serverId).slice(0, 4)).toEqual(['srv-us', 'srv-eu', 'srv-apac', 'srv-media-only']);
    expect(first.servers.find((server) => server.serverId === 'srv-media-only')?.eligible).toBe(false);
    expect(first.pendingMessages).toBe(0);
    expect(apiModule.getApiOrigin()).toBe('https://us.mesh.example');
    // Public fingerprints (not secrets) persist so key-change detection survives reloads.
    expect(memory.get('convert_mesh_pins_v1')).toContain('srv-us');

    // Manual selection still goes through identity verification and health checks.
    const manual = await runtime.updatePreferences({ autoSelection: false, manualServerId: 'srv-eu' });
    expect(manual.connected).toBe(true);
    expect(manual.gateway?.serverId).toBe('srv-eu');
    expect(manual.prefs.autoSelection).toBe(false);
    expect(apiModule.getApiOrigin()).toBe('https://eu.mesh.example');
    expect(JSON.parse(memory.get('convert_mesh_prefs_v1')!).manualServerId).toBe('srv-eu');

    // A manually chosen server that is not eligible must not silently fall back to another server.
    const unavailable = await runtime.updatePreferences({ manualServerId: 'srv-media-only' });
    expect(unavailable.connected).toBe(false);
    expect(unavailable.gateway).toBeNull();
    expect(unavailable.status).toBe('SERVER_UNAVAILABLE');

    // Reset returns to automatic selection (pins are intentionally kept).
    const reset = await runtime.resetPreferences();
    expect(reset.prefs.autoSelection).toBe(true);
    expect(reset.prefs.manualServerId).toBeNull();
    expect(reset.connected).toBe(true);
    expect(reset.gateway?.serverId).toBe('srv-us');
    expect(memory.get('convert_mesh_pins_v1')).toContain('srv-us');
  });

  it('routes API traffic through the selected gateway when the account home server is another node', async () => {
    memory.set('home_server_id', 'home-remote');
    const runtimeModule = await import('../runtime');
    const apiModule = await import('../../../utils/api');
    const runtime = new runtimeModule.MeshRuntime();
    const snapshot = await runtime.connect();
    expect(snapshot.connected).toBe(true);
    expect(snapshot.gateway?.serverId).toBe('srv-us');
    expect(apiModule.getApiOrigin()).toBe('https://us.mesh.example');
    const calls = (fetch as any).mock.calls.map((call: any[]) => String(call[0]));
    expect(calls).toContain('https://us.mesh.example/api/v1/gateway/home-remote/auth/me');
    expect(calls.some((url: string) => url.startsWith('https://us.mesh.example/api/v1/gateway/home-remote/sync'))).toBe(true);
    expect(calls).not.toContain('https://us.mesh.example/api/v1/auth/me');
  });

  it('keeps queued outgoing messages across a directory outage and delivers them once on recovery', async () => {
    const runtimeModule = await import('../runtime');
    const runtime = new runtimeModule.MeshRuntime();
    directoryDown = true;

    const offline = await runtime.connect();
    expect(offline.connected).toBe(false);
    expect(offline.status).toBe('OFFLINE');
    expect(offline.servers).toEqual([]);
    expect(offline.lastEvent?.type).toBe('no_server');

    const queued = runtimeModule.meshOutgoingQueue.enqueue('conv-1', 'hello from offline', Date.now(), 'client-runtime-1');
    expect(runtime.snapshot().pendingMessages).toBe(1);
    expect(runtimeModule.meshOutgoingQueue.find(queued.clientMessageId)?.state).toBe('PENDING');

    directoryDown = false;
    const online = await runtime.connect(Date.now() + 1000);
    expect(online.connected).toBe(true);
    expect(online.pendingMessages).toBe(0);
    expect(runtimeModule.meshOutgoingQueue.find('client-runtime-1')?.state).toBe('SENT_HOME');
    expect(runtimeModule.meshOutgoingQueue.find('client-runtime-1')?.serverMessageId).toBe('msg-client-runtime-1');
  });
});
