import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it, vi } from 'vitest';
import {
  InMemoryMeshPinnedServerStore,
  MeshCandidate,
  MeshDirectoryEntry,
  MeshDirectoryResponse,
  MeshHealthReport,
  MeshServerRecord,
  ServerIdentityVerifier,
  ServerSelectionEngine,
  verifyRecordSignature,
} from '../index';

const fixture = (name: string) => JSON.parse(readFileSync(resolve(process.cwd(), 'protocol/fixtures', name), 'utf8'));
const validDirectory = (): MeshDirectoryResponse => fixture('valid-directory.json');

describe('Convert Mesh protocol conformance (shared fixtures)', () => {
  it('verifies every record and health signature from the independent fixture generator', async () => {
    const directory = validDirectory();
    expect(directory.entries).toHaveLength(4);
    const pins = new InMemoryMeshPinnedServerStore();
    const verifier = new ServerIdentityVerifier(pins);
    for (const entry of directory.entries) {
      expect(await verifier.verifyEntry(entry), entry.record.serverId).toEqual({ ok: true, code: 'OK' });
      expect(await verifier.verifyRecord(entry.record)).toEqual({ ok: true, code: 'OK' });
      expect(await verifier.verifyHealth(entry.record, entry.health!)).toEqual({ ok: true, code: 'OK' });
      expect(await verifyRecordSignature(entry.record)).toBe(true);
    }
    expect(Object.keys(pins.snapshot()).sort()).toEqual(directory.entries.map((e) => e.record.serverId).sort());
  });

  it('verifies signatures on plain HTTP origins where crypto.subtle is unavailable', async () => {
    const realCrypto = globalThis.crypto;
    vi.stubGlobal('crypto', { getRandomValues: (arr: Uint8Array) => realCrypto.getRandomValues(arr) });
    try {
      const directory = validDirectory();
      for (const entry of directory.entries) {
        expect(await verifyRecordSignature(entry.record), entry.record.serverId).toBe(true);
      }
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it('rejects tampered records and tampered health reports, and never pins an invalid record', async () => {
    const directory = fixture('tampered-directory.json') as MeshDirectoryResponse;
    const pins = new InMemoryMeshPinnedServerStore();
    const verifier = new ServerIdentityVerifier(pins);
    const results: Record<string, string> = {};
    for (const entry of directory.entries) results[entry.record.serverId] = (await verifier.verifyEntry(entry)).code;
    expect(results).toEqual({
      'srv-eu': 'INVALID_HEALTH_SIGNATURE',
      'srv-us': 'INVALID_RECORD_SIGNATURE',
      'srv-apac': 'OK',
      'srv-media-only': 'OK',
    });
    expect(pins.fingerprintOf('srv-us')).toBeNull();
    expect(pins.fingerprintOf('srv-eu')).not.toBeNull();
  });

  it('rejects a validly signed key change for an already pinned server id', async () => {
    const directory = validDirectory();
    const original = directory.entries.find((e) => e.record.serverId === 'srv-us')!;
    const pins = new InMemoryMeshPinnedServerStore({ 'srv-us': original.record.fingerprint });
    const verifier = new ServerIdentityVerifier(pins);
    expect(await verifier.verifyEntry(original)).toEqual({ ok: true, code: 'OK' });

    const impostor = fixture('key-change-record.json') as { record: MeshServerRecord; health: MeshHealthReport };
    expect(await verifyRecordSignature(impostor.record)).toBe(true);
    expect(impostor.record.serverId).toBe('srv-us');
    const result = await verifier.verifyEntry({ record: impostor.record, health: impostor.health, source: 'peer', observedStatus: 'ONLINE' });
    expect(result).toEqual({ ok: false, code: 'SERVER_IDENTITY_CHANGED' });
    expect(pins.fingerprintOf('srv-us')).toBe(original.record.fingerprint);
    // A fresh client seeing the impostor first pins it (trust on first use); trust anchors are documented.
    const fresh = new InMemoryMeshPinnedServerStore();
    const freshVerifier = new ServerIdentityVerifier(fresh);
    expect((await freshVerifier.verifyEntry({ record: impostor.record, health: impostor.health, source: 'peer', observedStatus: 'ONLINE' })).ok).toBe(true);
    expect((await freshVerifier.verifyEntry(original)).code).toBe('SERVER_IDENTITY_CHANGED');
  });

  it('rejects malformed cryptographic fields', async () => {
    const record = validDirectory().entries[0].record;
    const health = validDirectory().entries[0].health!;
    expect(await verifyRecordSignature({ ...record, signature: 'not-base64!' })).toBe(false);
    expect(await verifyRecordSignature({ ...record, signature: btoa('short') })).toBe(false);
    expect(await verifyRecordSignature({ ...record, fingerprint: 'sha256:' + '0'.repeat(64) })).toBe(false);
    expect(await verifyRecordSignature({ ...record, protocolVersion: 2 })).toBe(false);
    expect(await verifyRecordSignature({ ...record, baseUrl: 'ftp://evil.example' })).toBe(false);
    expect(await verifyRecordSignature({ ...record, name: 'Evil' })).toBe(false);
    const verifier = new ServerIdentityVerifier(new InMemoryMeshPinnedServerStore());
    expect((await verifier.verifyHealth(record, { ...health, serverId: 'srv-us' })).code).toBe('HEALTH_SERVER_MISMATCH');
    expect((await verifier.verifyHealth(record, { ...health, cpuPermille: 0 })).code).toBe('INVALID_HEALTH_SIGNATURE');
  });

  it('selection engine matches every shared scenario identically to Kotlin', () => {
    const directory = validDirectory();
    const selection = fixture('selection-scenarios.json');
    const entries = new Map(directory.entries.map((e) => [e.record.serverId, e] as const));
    for (const scenario of selection.scenarios) {
      const engine = new ServerSelectionEngine({ preferredRegion: scenario.preferredRegion });
      const candidates: MeshCandidate[] = scenario.candidates.map((spec: any) => {
        const entry = entries.get(spec.serverId)!;
        expect(entry, spec.serverId).toBeDefined();
        const health: MeshHealthReport = spec.load ? { ...entry.health!, ...spec.load } : entry.health!;
        return {
          record: entry.record,
          health,
          latencyMs: spec.latencyMs,
          healthAgeMs: spec.healthAgeMs,
          statusOverride: spec.status === 'ONLINE' ? null : spec.status,
        };
      });
      const decision = engine.select(candidates, selection.nowMs, scenario.currentServerId, scenario.connectedSinceMs);
      if (scenario.expectedSelected === null) {
        expect(decision, scenario.name).toBeNull();
        continue;
      }
      expect(decision, scenario.name).not.toBeNull();
      expect(decision!.selectedServerId, scenario.name).toBe(scenario.expectedSelected);
      expect(decision!.reason, scenario.name).toBe(scenario.expectedReason);
      expect(decision!.switched, scenario.name).toBe(scenario.expectedSwitched);
    }
  });

  it('allows degraded servers only when explicitly enabled and penalizes them', () => {
    const entries = new Map(validDirectory().entries.map((e) => [e.record.serverId, e] as const));
    const us = entries.get('srv-us')!;
    const eu = entries.get('srv-eu')!;
    const degraded: MeshCandidate = { record: us.record, health: us.health, latencyMs: 10, healthAgeMs: 1000, statusOverride: 'DEGRADED' };
    const online: MeshCandidate = { record: eu.record, health: eu.health, latencyMs: 900, healthAgeMs: 1000 };
    const now = 1_800_000_000_000;
    expect(new ServerSelectionEngine().select([degraded, online], now)?.selectedServerId).toBe('srv-eu');
    expect(new ServerSelectionEngine({ allowDegraded: true, degradedPenaltyMs: 100 }).select([degraded, online], now)?.selectedServerId).toBe('srv-us');
    expect(new ServerSelectionEngine().select([degraded], now)).toBeNull();
  });

  it('manual server choice restricts eligibility without bypassing health or identity checks', () => {
    const entries = new Map(validDirectory().entries.map((e) => [e.record.serverId, e] as const));
    const now = 1_800_000_000_000;
    const make = (id: string, latencyMs: number, statusOverride: string | null = null): MeshCandidate => {
      const entry = entries.get(id)!;
      return { record: entry.record, health: entry.health, latencyMs, healthAgeMs: 1000, statusOverride };
    };
    const manual = new ServerSelectionEngine({ manualServerId: 'srv-eu' });
    const chosen = manual.select([make('srv-us', 10), make('srv-eu', 300), make('srv-apac', 20)], now);
    expect(chosen?.selectedServerId).toBe('srv-eu');
    expect(chosen?.excluded.find((c) => c.serverId === 'srv-us')?.exclusionReason).toBe('MANUAL_SERVER_MISMATCH');
    expect(chosen?.excluded.find((c) => c.serverId === 'srv-apac')?.exclusionReason).toBe('MANUAL_SERVER_MISMATCH');
    // A manually selected server that is offline does not silently fall back to another server.
    expect(manual.select([make('srv-us', 10), make('srv-eu', 30, 'OFFLINE')], now)).toBeNull();
    // Auto selection (manualServerId null) is unaffected.
    expect(new ServerSelectionEngine().select([make('srv-us', 10), make('srv-eu', 30)], now)?.selectedServerId).toBe('srv-us');
  });

  it('builds entries with the expected helper shape', () => {
    const entry: MeshDirectoryEntry = validDirectory().entries[0];
    expect(entry.record.serverId).toBe('srv-eu');
  });
});
