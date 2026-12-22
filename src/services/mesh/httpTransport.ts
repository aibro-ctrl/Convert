// Real HTTP adapter for MeshGatewayTransport (Web). It talks only to documented Convert backend
// endpoints: /api/v1/mesh/{directory,health}, /api/v1/auth/{me,refresh}, /api/v1/sync and
// /api/v1/conversations/{id}/messages. Discovery and probes are unauthenticated; session
// restoration, sync and sends carry the existing bearer token and never create a new account.
import { MeshDirectoryResponse, MeshHealthReport, MeshServerRecord } from './protocol';
import { DeliveryAck } from './queue';
import { MeshGatewayTransport, MeshProbeResult, MeshSyncResult } from './connection';
import { QueuedOutgoingMessage } from './queue';

export class MeshHttpError extends Error {
  constructor(message: string, readonly status: number, readonly code?: string) {
    super(message);
    this.name = 'MeshHttpError';
  }
}

export interface HttpMeshTransportOptions {
  fetchImpl?: typeof fetch;
  getAccessToken?: () => string | null;
  getRefreshToken?: () => string | null;
  /** Stable id of the account's home server; requests are relayed through `/gateway/{id}` on remote nodes. */
  getHomeServerId?: () => string | null;
  onTokensRefreshed?: (tokens: { accessToken: string; refreshToken: string | null }) => void;
  timeoutMs?: number;
  /** Optional override for message delivery (attachments, encrypted payload envelopes, etc.). */
  sendMessage?: (record: MeshServerRecord, message: QueuedOutgoingMessage) => Promise<DeliveryAck>;
}

export function meshApiRoot(baseUrl: string): string {
  const trimmed = baseUrl.trim().replace(/\/+$/, '');
  return trimmed.endsWith('/api/v1') ? trimmed : `${trimmed}/api/v1`;
}

function errorMessage(payload: any, status: number): { message: string; code?: string } {
  if (payload && typeof payload === 'object') {
    return { message: String(payload.error ?? payload.message ?? `HTTP ${status}`), code: payload.code != null ? String(payload.code) : undefined };
  }
  return { message: `HTTP ${status}` };
}

export class HttpMeshTransport implements MeshGatewayTransport {
  private readonly fetchImpl: typeof fetch;
  private readonly getAccessToken: () => string | null;
  private readonly getRefreshToken: () => string | null;
  private readonly getHomeServerId: () => string | null;
  private readonly onTokensRefreshed?: (tokens: { accessToken: string; refreshToken: string | null }) => void;
  private readonly timeoutMs: number;
  private readonly sendMessage?: (record: MeshServerRecord, message: QueuedOutgoingMessage) => Promise<DeliveryAck>;
  private refreshInFlight: Promise<string | null> | null = null;

  constructor(options: HttpMeshTransportOptions = {}) {
    this.fetchImpl = options.fetchImpl ?? ((input, init) => fetch(input, init));
    this.getAccessToken = options.getAccessToken ?? (() => null);
    this.getRefreshToken = options.getRefreshToken ?? (() => null);
    this.getHomeServerId = options.getHomeServerId ?? (() => null);
    this.onTokensRefreshed = options.onTokensRefreshed;
    this.timeoutMs = options.timeoutMs ?? 5000;
    this.sendMessage = options.sendMessage;
  }

  private async rawFetch(url: string, init: RequestInit = {}): Promise<Response> {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), this.timeoutMs);
    try {
      return await this.fetchImpl(url, { ...init, signal: controller.signal, cache: 'no-store' });
    } finally {
      clearTimeout(timer);
    }
  }

  private async parse<T>(response: Response): Promise<T> {
    const text = await response.text();
    let payload: any = null;
    if (text) {
      try {
        payload = JSON.parse(text);
      } catch {
        payload = text;
      }
    }
    if (!response.ok) {
      const { message, code } = errorMessage(payload, response.status);
      throw new MeshHttpError(message, response.status, code);
    }
    return payload as T;
  }

  /** Gateway proxy path when the selected node is not the account's home server. */
  private pathFor(record: MeshServerRecord, path: string): string {
    const home = this.getHomeServerId()?.trim();
    return home && home !== record.serverId ? `/gateway/${encodeURIComponent(home)}${path}` : path;
  }

  private authHeaders(): Record<string, string> {
    const token = this.getAccessToken();
    return token ? { Authorization: `Bearer ${token}` } : {};
  }

  private async refreshToken(record: MeshServerRecord): Promise<string | null> {
    if (this.refreshInFlight) return this.refreshInFlight;
    const refresh = this.getRefreshToken();
    if (!refresh) return null;
    this.refreshInFlight = (async () => {
      try {
        const post = (path: string) => this.rawFetch(`${meshApiRoot(record.baseUrl)}${path}`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ refreshToken: refresh, refresh_token: refresh }),
        });
        const routed = this.pathFor(record, '/auth/refresh');
        let response = await post(routed);
        if (response.status === 404 && routed !== '/auth/refresh') response = await post('/auth/refresh');
        if (!response.ok) return null;
        const data = await response.json();
        if (!data?.accessToken) return null;
        this.onTokensRefreshed?.({ accessToken: data.accessToken, refreshToken: data.refreshToken ?? null });
        return data.accessToken as string;
      } catch {
        return null;
      } finally {
        this.refreshInFlight = null;
      }
    })();
    return this.refreshInFlight;
  }

  /** Authorized request against a specific gateway; on 401 refreshes the session once and retries. */
  private async authorizedFetch(record: MeshServerRecord, path: string, init: RequestInit = {}): Promise<Response> {
    const base = meshApiRoot(record.baseUrl);
    const build = (token: string | null): RequestInit => ({
      ...init,
      headers: {
        ...(init.body != null ? { 'Content-Type': 'application/json' } : {}),
        ...(init.headers as Record<string, string> | undefined),
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
      },
    });
    const routed = this.pathFor(record, path);
    let token = this.getAccessToken();
    let response = await this.rawFetch(`${base}${routed}`, build(token));
    // Stale home-server id: a 404 through /gateway/{home} must fall back to the selected node directly.
    if (response.status === 404 && routed !== path) {
      response = await this.rawFetch(`${base}${path}`, build(token));
    }
    if (response.status === 401) {
      token = await this.refreshToken(record);
      if (token) response = await this.rawFetch(`${base}${path}`, build(token));
    }
    return response;
  }

  async fetchDirectory(directoryBaseUrl: string): Promise<MeshDirectoryResponse> {
    const response = await this.rawFetch(`${meshApiRoot(directoryBaseUrl)}/mesh/directory`, { method: 'GET' });
    return this.parse<MeshDirectoryResponse>(response);
  }

  async probe(record: MeshServerRecord): Promise<MeshProbeResult> {
    const started = Date.now();
    try {
      const response = await this.rawFetch(`${meshApiRoot(record.baseUrl)}/mesh/health`, { method: 'GET' });
      const latencyMs = Math.max(0, Date.now() - started);
      if (!response.ok) return { success: false, error: `HTTP ${response.status}` };
      const health = await response.json() as MeshHealthReport;
      return { success: true, health, latencyMs };
    } catch (error) {
      return { success: false, error: error instanceof Error ? error.message : 'probe failed' };
    }
  }

  /** Restores the existing session on this gateway by validating the bearer token (refresh once if needed). */
  async authenticate(record: MeshServerRecord): Promise<boolean> {
    if (!this.getAccessToken()) return false;
    try {
      const response = await this.authorizedFetch(record, '/auth/me', { method: 'GET' });
      return response.ok;
    } catch {
      return false;
    }
  }

  /**
   * Pulls missed events after `cursor`. Backend events are JSON objects; the engine port transports
   * them as JSON-encoded strings so the platform-neutral manager does not depend on backend DTOs.
   */
  async sync(record: MeshServerRecord, cursor: string | null): Promise<MeshSyncResult> {
    const query = cursor != null ? `?cursor=${encodeURIComponent(cursor)}&limit=200` : '?limit=200';
    const response = await this.authorizedFetch(record, `/sync${query}`, { method: 'GET' });
    const data = await this.parse<{ events?: unknown[]; nextCursor?: string | number }>(response);
    return {
      cursor: data.nextCursor != null ? String(data.nextCursor) : cursor,
      events: (data.events ?? []).map((event) => JSON.stringify(event)),
    };
  }

  async send(record: MeshServerRecord, message: QueuedOutgoingMessage): Promise<DeliveryAck> {
    if (this.sendMessage) return this.sendMessage(record, message);
    if (!message.conversationId) throw new Error('conversationId is required to send a queued message');
    const response = await this.authorizedFetch(record, `/conversations/${encodeURIComponent(message.conversationId)}/messages`, {
      method: 'POST',
      body: JSON.stringify({ clientId: message.clientMessageId, content: message.payload, type: 'text' }),
    });
    const created = await this.parse<{ id?: string }>(response);
    // The backend has accepted the message under its home server. Do not claim DELIVERED here.
    return { clientMessageId: message.clientMessageId, state: 'SENT_HOME', serverMessageId: created?.id ?? null };
  }
}
