// Convert Mesh client protocol v1 (TypeScript mirror of shared/.../mesh/MeshProtocol.kt).
// Both implementations are verified against the same fixtures in protocol/fixtures.
// Only public-key signature verification lives here; private keys never reach the client bundle.
import { verifyAsync, etc as ed25519Etc } from '@noble/ed25519';
import { sha256 as fallbackSha256, sha512 as fallbackSha512 } from '@noble/hashes/sha2.js';

// noble/ed25519 defaults to crypto.subtle for SHA-512, which browsers disable on plain HTTP
// origins. Use the pure-JS implementation so directory signatures still verify there.
ed25519Etc.sha512Async = async (...messages: Uint8Array[]) => {
  const total = messages.reduce((sum, part) => sum + part.length, 0);
  const joined = new Uint8Array(total);
  let offset = 0;
  for (const part of messages) { joined.set(part, offset); offset += part.length; }
  return fallbackSha512(joined);
};

export const MESH_PROTOCOL_VERSION = 1;
export const RECORD_DOMAIN = 'convert-mesh-server-record-v1';
export const HEALTH_DOMAIN = 'convert-mesh-health-v1';

export const MESH_STATUSES = ['ONLINE', 'DEGRADED', 'OVERLOADED', 'OFFLINE', 'MAINTENANCE', 'UNVERIFIED'] as const;
export type MeshStatus = (typeof MESH_STATUSES)[number];

export type MeshCapability = 'messaging' | 'media' | 'storage' | 'federation' | 'relay' | 'e2ee_v1' | 'push' | string;

export interface MeshServerRecord {
  serverId: string;
  name: string;
  baseUrl: string;
  region: string;
  publicKey: string;
  fingerprint: string;
  softwareVersion: string;
  protocolVersion: number;
  capabilities: string[];
  services: string[];
  certificateFingerprint: string;
  publicDiscovery: boolean;
  updatedAt: string;
  signature: string;
}

export interface MeshHealthReport {
  serverId: string;
  status: MeshStatus;
  checks: Record<string, boolean>;
  cpuPermille: number;
  memoryPermille: number;
  diskPermille: number;
  activeConnections: number;
  maxConnections: number;
  queueDepth: number;
  deliveryLagMs: number;
  updatedAt: string;
  signature: string;
}

export interface MeshDirectoryEntry {
  record: MeshServerRecord;
  health: MeshHealthReport | null;
  source: string;
  observedStatus: MeshStatus | string;
  observedAt?: string | null;
  lastSeenAt?: string | null;
  latencyMs?: number | null;
  lastError?: string | null;
}

export interface MeshDirectoryResponse {
  protocolVersion: number;
  issuedAt: string;
  entries: MeshDirectoryEntry[];
}

export interface MeshRegistration {
  protocolVersion: number;
  record: MeshServerRecord;
  health: MeshHealthReport;
}

export interface MeshVerification {
  ok: boolean;
  code: string;
}

const encoder = new TextEncoder();
const decoder = new TextDecoder();

export function utf8(text: string): Uint8Array {
  return encoder.encode(text);
}

export function bytesToB64Url(bytes: Uint8Array): string {
  let binary = '';
  for (let i = 0; i < bytes.length; i += 1) binary += String.fromCharCode(bytes[i]);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

export function b64(text: string): string {
  return bytesToB64Url(encoder.encode(text));
}

export function unb64(value: string): Uint8Array {
  const normalized = value.replace(/-/g, '+').replace(/_/g, '/');
  const padded = normalized + '='.repeat((4 - (normalized.length % 4)) % 4);
  const binary = atob(padded);
  const out = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) out[i] = binary.charCodeAt(i);
  return out;
}

export function unb64Text(value: string): string {
  return decoder.decode(unb64(value));
}

export function hex(bytes: Uint8Array): string {
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
}

export async function sha256(bytes: Uint8Array): Promise<Uint8Array> {
  if (typeof globalThis.crypto !== 'undefined' && globalThis.crypto.subtle) {
    const digest = await crypto.subtle.digest('SHA-256', bytes as unknown as BufferSource);
    return new Uint8Array(digest);
  }
  return fallbackSha256(bytes);
}

export async function fingerprint(publicKeyRaw: Uint8Array): Promise<string> {
  return 'sha256:' + hex(await sha256(publicKeyRaw));
}

export function normalizeBaseUrl(url: string): string {
  return url.trim().replace(/\/+$/, '');
}

export function canonicalRecord(record: MeshServerRecord): MeshServerRecord {
  return {
    ...record,
    baseUrl: normalizeBaseUrl(record.baseUrl),
    capabilities: [...new Set(record.capabilities.map((c) => c.trim()).filter(Boolean))].sort(),
    services: [...new Set(record.services.map((s) => s.trim()).filter(Boolean))].sort(),
  };
}

export function recordSigningPayload(record: MeshServerRecord): Uint8Array {
  const caps = [...new Set(record.capabilities.map((c) => c.trim()).filter(Boolean))].sort();
  const svcs = [...new Set(record.services.map((s) => s.trim()).filter(Boolean))].sort();
  const lines = [
    RECORD_DOMAIN,
    'server_id=' + b64(record.serverId),
    'name=' + b64(record.name),
    'base_url=' + b64(normalizeBaseUrl(record.baseUrl)),
    'region=' + b64(record.region),
    'public_key=' + b64(record.publicKey),
    'software_version=' + b64(record.softwareVersion),
    'protocol_version=' + record.protocolVersion,
    'capabilities=' + caps.map(b64).join(','),
    'services=' + svcs.map(b64).join(','),
    'certificate_fingerprint=' + b64(record.certificateFingerprint),
    'public_discovery=' + record.publicDiscovery,
    'updated_at=' + b64(record.updatedAt),
  ];
  return utf8(lines.join('\n'));
}

export function healthSigningPayload(report: MeshHealthReport): Uint8Array {
  const checks = Object.keys(report.checks)
    .sort()
    .map((key) => b64(key) + '=' + b64(String(report.checks[key])))
    .join(',');
  const lines = [
    HEALTH_DOMAIN,
    'server_id=' + b64(report.serverId),
    'status=' + report.status,
    'checks=' + checks,
    'cpu_permille=' + report.cpuPermille,
    'memory_permille=' + report.memoryPermille,
    'disk_permille=' + report.diskPermille,
    'active_connections=' + report.activeConnections,
    'max_connections=' + report.maxConnections,
    'queue_depth=' + report.queueDepth,
    'delivery_lag_ms=' + report.deliveryLagMs,
    'updated_at=' + b64(report.updatedAt),
  ];
  return utf8(lines.join('\n'));
}

function safeUnb64(value: string): Uint8Array | null {
  try {
    return unb64(value);
  } catch {
    return null;
  }
}

/** Cryptographic verification only; pinning is enforced by ServerIdentityVerifier. */
export async function verifyRecordSignature(record: MeshServerRecord): Promise<boolean> {
  try {
    if (record.protocolVersion !== MESH_PROTOCOL_VERSION) return false;
    if (!record.baseUrl || record.baseUrl !== normalizeBaseUrl(record.baseUrl)) return false;
    if (!record.baseUrl.startsWith('https://') && !record.baseUrl.startsWith('http://')) return false;
    if (record.serverId.length < 3 || record.serverId.length > 128) return false;
    const key = safeUnb64(record.publicKey);
    if (!key || key.length !== 32) return false;
    if (record.fingerprint !== await fingerprint(key)) return false;
    const sig = safeUnb64(record.signature);
    if (!sig || sig.length !== 64) return false;
    return await verifyAsync(sig, recordSigningPayload(record), key);
  } catch {
    return false;
  }
}

export async function verifyHealthSignature(report: MeshHealthReport, record: MeshServerRecord): Promise<boolean> {
  try {
    if (report.serverId !== record.serverId) return false;
    if (!MESH_STATUSES.includes(report.status as MeshStatus)) return false;
    const key = safeUnb64(record.publicKey);
    if (!key || key.length !== 32) return false;
    const sig = safeUnb64(report.signature);
    if (!sig || sig.length !== 64) return false;
    return await verifyAsync(sig, healthSigningPayload(report), key);
  } catch {
    return false;
  }
}

export interface MeshPinnedServerStore {
  fingerprintOf(serverId: string): string | null | undefined;
  pin(serverId: string, fingerprint: string): void;
}

export class InMemoryMeshPinnedServerStore implements MeshPinnedServerStore {
  private pins: Map<string, string>;
  constructor(initial: Record<string, string> = {}) {
    this.pins = new Map(Object.entries(initial));
  }
  fingerprintOf(serverId: string): string | null {
    return this.pins.get(serverId) ?? null;
  }
  pin(serverId: string, fingerprint: string): void {
    this.pins.set(serverId, fingerprint);
  }
  snapshot(): Record<string, string> {
    return Object.fromEntries(this.pins);
  }
}

const OK: MeshVerification = { ok: true, code: 'OK' };
const failed = (code: string): MeshVerification => ({ ok: false, code });

/** Trust-on-first-use pinning with hard rejection of any later key change for the same server id. */
export class ServerIdentityVerifier {
  constructor(private readonly pins: MeshPinnedServerStore) {}

  async verifyRecord(record: MeshServerRecord): Promise<MeshVerification> {
    if (!(await verifyRecordSignature(record))) return failed('INVALID_RECORD_SIGNATURE');
    const pinned = this.pins.fingerprintOf(record.serverId);
    if (pinned == null) {
      this.pins.pin(record.serverId, record.fingerprint);
      return OK;
    }
    if (pinned !== record.fingerprint) return failed('SERVER_IDENTITY_CHANGED');
    return OK;
  }

  async verifyHealth(record: MeshServerRecord, health: MeshHealthReport): Promise<MeshVerification> {
    if (health.serverId !== record.serverId) return failed('HEALTH_SERVER_MISMATCH');
    if (!(await verifyHealthSignature(health, record))) return failed('INVALID_HEALTH_SIGNATURE');
    return OK;
  }

  async verifyEntry(entry: MeshDirectoryEntry): Promise<MeshVerification> {
    const recordCheck = await this.verifyRecord(entry.record);
    if (!recordCheck.ok) return recordCheck;
    if (entry.health) {
      const healthCheck = await this.verifyHealth(entry.record, entry.health);
      if (!healthCheck.ok) return healthCheck;
    }
    return OK;
  }
}
