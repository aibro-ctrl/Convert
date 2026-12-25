// Browser runtime that wires the platform-neutral mesh engines to the real backend and storage.
// One instance lives for the lifetime of the tab (see ConnectionProvider).
import { authStorage, getApiOrigin, getHomeServerId as readHomeServerId, setMeshFailureHandler, setRuntimeApiOrigin, setRuntimeGatewayHomeId, setRuntimeHomeOrigin } from '../../utils/api';
import {
  HttpMeshTransport,
  InMemoryMeshPinnedServerStore,
  JsonOutgoingQueueStore,
  MeshCandidate,
  MeshConnectionEvent,
  MeshConnectionManager,
  MeshConnectionStatus,
  MeshDirectoryEntry,
  MeshGatewayTransport,
  MeshHealthReport,
  MeshPinnedServerStore,
  MeshScoredCandidate,
  MeshServerRecord,
  OfflineMessageQueue,
} from './index';

const PREFS_KEY = 'convert_mesh_prefs_v1';
const PINS_KEY = 'convert_mesh_pins_v1';
const QUEUE_KEY = 'convert_mesh_queue_v1';

export interface MeshPreferences {
  autoSelection: boolean;
  preferredRegion: string | null;
  customDirectoryUrl: string | null;
  /** Verified server chosen manually while autoSelection is off. */
  manualServerId: string | null;
}

export const DEFAULT_MESH_PREFERENCES: MeshPreferences = {
  autoSelection: true,
  preferredRegion: null,
  customDirectoryUrl: null,
  manualServerId: null,
};

export interface MeshServerView {
  serverId: string;
  name: string;
  baseUrl: string;
  region: string;
  fingerprint: string;
  status: string;
  latencyMs: number | null;
  score: number | null;
  eligible: boolean;
  exclusionReason: string | null;
  capabilities: string[];
  softwareVersion: string;
}

export interface MeshRuntimeSnapshot {
  status: MeshConnectionStatus;
  ready: boolean;
  connected: boolean;
  gateway: MeshServerRecord | null;
  gatewayStatus: string | null;
  latencyMs: number | null;
  lastSyncAtMs: number | null;
  pendingMessages: number;
  servers: MeshServerView[];
  lastEvent: MeshConnectionEvent | null;
  prefs: MeshPreferences;
  directoryUrls: string[];
  homeServer: string | null;
  updatedAtMs: number;
}

function safeStorageGet(key: string): string | null {
  try {
    return localStorage.getItem(key);
  } catch {
    return null;
  }
}

function safeStorageSet(key: string, value: string): void {
  try {
    localStorage.setItem(key, value);
  } catch {
    // Private mode / quota: mesh preferences degrade to in-memory defaults without breaking chat.
  }
}

export function loadMeshPreferences(): MeshPreferences {
  try {
    const parsed = JSON.parse(safeStorageGet(PREFS_KEY) || 'null');
    if (!parsed || typeof parsed !== 'object') return { ...DEFAULT_MESH_PREFERENCES };
    return {
      autoSelection: parsed.autoSelection !== false,
      preferredRegion: typeof parsed.preferredRegion === 'string' && parsed.preferredRegion.trim() ? parsed.preferredRegion.trim() : null,
      customDirectoryUrl: typeof parsed.customDirectoryUrl === 'string' && parsed.customDirectoryUrl.trim() ? parsed.customDirectoryUrl.trim() : null,
      manualServerId: parsed.autoSelection === false && typeof parsed.manualServerId === 'string' && parsed.manualServerId.trim() ? parsed.manualServerId.trim() : null,
    };
  } catch {
    return { ...DEFAULT_MESH_PREFERENCES };
  }
}

export function saveMeshPreferences(prefs: MeshPreferences): void {
  safeStorageSet(PREFS_KEY, JSON.stringify(prefs));
}

function defaultDirectoryUrls(prefs: MeshPreferences): string[] {
  if (prefs.customDirectoryUrl) return [prefs.customDirectoryUrl];
  const env = import.meta.env as unknown as { VITE_MESH_DIRECTORY_URLS?: string };
  const configured = (env.VITE_MESH_DIRECTORY_URLS || '')
    .split(',')
    .map((value) => value.trim().replace(/\/+$/, ''))
    .filter(Boolean);
  if (configured.length > 0) return configured;
  const fallback = getApiOrigin() || (typeof window !== 'undefined' ? window.location.origin : '');
  return fallback ? [fallback.replace(/\/+$/, '')] : [];
}

/** Fingerprints are public data; persisting them keeps key-change detection across browser restarts. */
class LocalStoragePinnedServerStore implements MeshPinnedServerStore {
  private readonly pins: Map<string, string>;

  constructor() {
    this.pins = new Map();
    try {
      const parsed = JSON.parse(safeStorageGet(PINS_KEY) || '{}');
      if (parsed && typeof parsed === 'object') {
        for (const [serverId, fingerprint] of Object.entries(parsed)) {
          if (typeof fingerprint === 'string') this.pins.set(serverId, fingerprint);
        }
      }
    } catch {
      // Ignore corrupted pin storage; the next verified directory response re-pins servers.
    }
  }

  fingerprintOf(serverId: string): string | null {
    return this.pins.get(serverId) ?? null;
  }

  pin(serverId: string, fingerprint: string): void {
    this.pins.set(serverId, fingerprint);
    safeStorageSet(PINS_KEY, JSON.stringify(Object.fromEntries(this.pins)));
  }

  snapshot(): Record<string, string> {
    return Object.fromEntries(this.pins);
  }
}

const queueStore = new JsonOutgoingQueueStore(safeStorageGet(QUEUE_KEY), (json) => safeStorageSet(QUEUE_KEY, json));

/** Shared durable outgoing queue; UI code can enqueue while offline and it will flush on (re)connect. */
export const meshOutgoingQueue = new OfflineMessageQueue(queueStore);

function toServerView(candidate: MeshScoredCandidate, entries: Map<string, MeshDirectoryEntry>): MeshServerView {
  const entry = entries.get(candidate.serverId);
  return {
    serverId: candidate.serverId,
    name: entry?.record.name || candidate.serverId,
    baseUrl: entry?.record.baseUrl || '',
    region: candidate.region,
    fingerprint: entry?.record.fingerprint || '',
    status: candidate.status,
    latencyMs: candidate.latencyMs,
    score: candidate.score,
    eligible: candidate.eligible,
    exclusionReason: candidate.exclusionReason ?? null,
    capabilities: entry?.record.capabilities ?? [],
    softwareVersion: entry?.record.softwareVersion ?? '',
  };
}

export class MeshRuntime {
  private manager!: MeshConnectionManager;
  private transport!: MeshGatewayTransport;
  private prefs: MeshPreferences = loadMeshPreferences();
  private readonly pins = new LocalStoragePinnedServerStore();
  private listener: ((snapshot: MeshRuntimeSnapshot) => void) | null = null;
  private timer: ReturnType<typeof setInterval> | null = null;
  private connecting: Promise<MeshRuntimeSnapshot> | null = null;
  private lastConnectedGatewayId: string | null = null;
  private initialized = false;

  constructor() {
    this.rebuildManager();
  }

  private rebuildManager(): void {
    this.transport = new HttpMeshTransport({
      getAccessToken: () => authStorage.get('access_token'),
      getRefreshToken: () => authStorage.get('refresh_token'),
      getHomeServerId: () => readHomeServerId(),
      onTokensRefreshed: ({ accessToken, refreshToken }) => {
        authStorage.set('access_token', accessToken);
        if (refreshToken) authStorage.set('refresh_token', refreshToken);
      },
    });
    this.manager = new MeshConnectionManager({
      directoryUrls: defaultDirectoryUrls(this.prefs),
      transport: this.transport,
      queue: meshOutgoingQueue,
      pins: this.pins,
      selectionConfig: {
        preferredRegion: this.prefs.preferredRegion,
        // Automatic selection still measures real latency; manual region only adds a proximity penalty.
        allowDegraded: false,
        manualServerId: this.prefs.autoSelection ? null : this.prefs.manualServerId,
      },
    });
    this.initialized = false;
  }

  setListener(listener: ((snapshot: MeshRuntimeSnapshot) => void) | null): void {
    this.listener = listener;
  }

  start(): void {
    if (this.timer) return;
    setMeshFailureHandler(async () => {
      const before = this.manager.currentRecord?.serverId ?? null;
      const snapshot = await this.failover();
      const after = snapshot.gateway?.serverId ?? null;
      return snapshot.connected && after != null && after !== before;
    });
    void this.connect();
    this.timer = setInterval(() => {
      void this.connect();
    }, 20_000);
  }

  stop(): void {
    if (this.timer) clearInterval(this.timer);
    this.timer = null;
    setMeshFailureHandler(null);
  }

  snapshot(): MeshRuntimeSnapshot {
    const decision = this.manager.lastDecision;
    const entries = new Map(this.manager.verifiedEntries().map((entry) => [entry.record.serverId, entry] as const));
    const servers: MeshServerView[] = decision
      ? [
          ...decision.ranked.map((candidate) => toServerView(candidate, entries)),
          ...decision.excluded.map((candidate) => toServerView(candidate, entries)),
        ]
      : [];
    const gateway = this.manager.currentRecord;
    const own = gateway ? decision?.ranked.find((candidate) => candidate.serverId === gateway.serverId) : undefined;
    const env = import.meta.env as unknown as { VITE_MESH_HOME_SERVER?: string };
    const events = this.manager.events();
    return {
      status: this.manager.status,
      ready: this.initialized,
      connected: this.manager.status === 'CONNECTED' && gateway != null,
      gateway,
      gatewayStatus: own?.status ?? null,
      latencyMs: own?.latencyMs ?? null,
      lastSyncAtMs: this.manager.lastSyncAtMs,
      pendingMessages: meshOutgoingQueue.pendingCount(),
      servers,
      lastEvent: events.length > 0 ? events[events.length - 1] : null,
      prefs: { ...this.prefs },
      directoryUrls: defaultDirectoryUrls(this.prefs),
      homeServer: readHomeServerId() || env.VITE_MESH_HOME_SERVER?.trim() || null,
      updatedAtMs: Date.now(),
    };
  }

  private notify(): void {
    this.initialized = true;
    this.listener?.(this.snapshot());
  }

  /** Runs one discovery/probe/selection/restore cycle. Concurrent callers share the same cycle. */
  async connect(nowMs: number = Date.now()): Promise<MeshRuntimeSnapshot> {
    if (this.connecting) return this.connecting;
    const cycle = this.runCycle(() => this.manager.connect(nowMs));
    this.connecting = cycle;
    try {
      return await cycle;
    } finally {
      if (this.connecting === cycle) this.connecting = null;
    }
  }

  /** Called when the active gateway stops responding (socket/network failure detected by the UI). */
  async failover(nowMs: number = Date.now()): Promise<MeshRuntimeSnapshot> {
    if (this.connecting) return this.connecting;
    const cycle = this.runCycle(() => this.manager.onCurrentServerFailed(nowMs));
    this.connecting = cycle;
    try {
      return await cycle;
    } finally {
      if (this.connecting === cycle) this.connecting = null;
    }
  }

  private async runCycle(operation: () => Promise<unknown>): Promise<MeshRuntimeSnapshot> {
    try {
      await operation();
      if (this.manager.status === 'CONNECTED' && this.manager.currentRecord) {
        const record = this.manager.currentRecord;
        const home = readHomeServerId();
        setRuntimeApiOrigin(record.baseUrl);
        // Remote gateway mode: only when the selected node is not the home server. The gateway relays
        // requests to the home server, which keeps authenticating the original bearer session.
        setRuntimeGatewayHomeId(home && home !== record.serverId ? home : null);
        const homeEntry = home ? this.manager.verifiedEntries().find((entry) => entry.record.serverId === home) : null;
        setRuntimeHomeOrigin(homeEntry?.record.baseUrl || null);
        this.lastConnectedGatewayId = record.serverId;
      }
    } catch {
      // The manager normally converts network failures into statuses; this is a last-resort guard.
    } finally {
      this.notify();
    }
    return this.snapshot();
  }

  updatePreferences(patch: Partial<MeshPreferences>): Promise<MeshRuntimeSnapshot> {
    this.prefs = { ...this.prefs, ...patch };
    this.prefs.preferredRegion = this.prefs.preferredRegion?.trim() || null;
    this.prefs.customDirectoryUrl = this.prefs.customDirectoryUrl?.trim().replace(/\/+$/, '') || null;
    if (this.prefs.autoSelection) this.prefs.manualServerId = null;
    saveMeshPreferences(this.prefs);
    this.rebuildManager();
    return this.connect();
  }

  resetPreferences(): Promise<MeshRuntimeSnapshot> {
    this.prefs = { ...DEFAULT_MESH_PREFERENCES };
    saveMeshPreferences(this.prefs);
    // Trust pins are intentionally preserved: resetting routing preferences must not silently forget
    // a server's identity and accept a key change.
    this.rebuildManager();
    return this.connect();
  }
}

export const meshRuntime = new MeshRuntime();
