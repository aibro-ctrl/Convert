// Generates the shared Convert Mesh protocol fixtures consumed by backend, Kotlin shared and Web tests.
// Usage: node protocol/generate_fixtures.mjs
import { getPublicKeyAsync, signAsync } from '@noble/ed25519';
import { mkdirSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createHash } from 'node:crypto';
const sha256 = (bytes) => new Uint8Array(createHash('sha256').update(Buffer.from(bytes)).digest());

const here = dirname(fileURLToPath(import.meta.url));
const outDir = join(here, 'fixtures');
mkdirSync(outDir, { recursive: true });

const NOW_MS = 1800000000000; // 2027-01-15T08:00:00.000Z
const NOW_ISO = new Date(NOW_MS).toISOString();
const RECORD_ISO = new Date(NOW_MS - 2000).toISOString();
const HEALTH_ISO = new Date(NOW_MS - 1000).toISOString();
const b64 = (value) => Buffer.from(value).toString('base64url');
const hex = (bytes) => Buffer.from(bytes).toString('hex');

function recordPayload(r) {
  const caps = [...new Set(r.capabilities.map((c) => c.trim()).filter(Boolean))].sort();
  const svcs = [...new Set(r.services.map((s) => s.trim()).filter(Boolean))].sort();
  return [
    'convert-mesh-server-record-v1',
    'server_id=' + b64(r.serverId),
    'name=' + b64(r.name),
    'base_url=' + b64(r.baseUrl.trim().replace(/\/+$/, '')),
    'region=' + b64(r.region),
    'public_key=' + b64(r.publicKey),
    'software_version=' + b64(r.softwareVersion),
    'protocol_version=' + r.protocolVersion,
    'capabilities=' + caps.map(b64).join(','),
    'services=' + svcs.map(b64).join(','),
    'certificate_fingerprint=' + b64(r.certificateFingerprint),
    'public_discovery=' + r.publicDiscovery,
    'updated_at=' + b64(r.updatedAt),
  ].join('\n');
}

function healthPayload(h) {
  const checks = Object.keys(h.checks)
    .sort()
    .map((k) => b64(k) + '=' + b64(String(h.checks[k])))
    .join(',');
  return [
    'convert-mesh-health-v1',
    'server_id=' + b64(h.serverId),
    'status=' + h.status,
    'checks=' + checks,
    'cpu_permille=' + h.cpuPermille,
    'memory_permille=' + h.memoryPermille,
    'disk_permille=' + h.diskPermille,
    'active_connections=' + h.activeConnections,
    'max_connections=' + h.maxConnections,
    'queue_depth=' + h.queueDepth,
    'delivery_lag_ms=' + h.deliveryLagMs,
    'updated_at=' + b64(h.updatedAt),
  ].join('\n');
}

const allCaps = ['federation', 'media', 'messaging', 'relay', 'storage'];
const allServices = ['api', 'auth', 'federation', 'media', 'realtime', 'storage'];
const specs = [
  { serverId: 'srv-eu', name: 'Convert Europe', baseUrl: 'https://eu.mesh.example', region: 'europe', caps: allCaps },
  { serverId: 'srv-us', name: 'Convert North America', baseUrl: 'https://us.mesh.example', region: 'north-america', caps: allCaps },
  { serverId: 'srv-apac', name: 'Convert Asia Pacific', baseUrl: 'https://apac.mesh.example', region: 'asia-pacific', caps: allCaps },
  { serverId: 'srv-media-only', name: 'Convert Media Only', baseUrl: 'https://media.mesh.example', region: 'europe', caps: ['media', 'storage'] },
];

const entries = [];
for (const spec of specs) {
  const seed = sha256(new TextEncoder().encode('convert-mesh-fixture:' + spec.serverId));
  const publicKey = await getPublicKeyAsync(seed);
  const record = {
    serverId: spec.serverId,
    name: spec.name,
    baseUrl: spec.baseUrl,
    region: spec.region,
    publicKey: b64(publicKey),
    fingerprint: 'sha256:' + hex(sha256(publicKey)),
    softwareVersion: '2.1.0-mesh',
    protocolVersion: 1,
    capabilities: [...spec.caps].sort(),
    services: [...allServices],
    certificateFingerprint: '',
    publicDiscovery: true,
    updatedAt: RECORD_ISO,
  };
  record.signature = b64(await signAsync(new TextEncoder().encode(recordPayload(record)), seed));
  const health = {
    serverId: spec.serverId,
    status: 'ONLINE',
    checks: { api: true, auth: true, db: true, federation: true, media: true, realtime: true, storage: true },
    cpuPermille: 120,
    memoryPermille: 300,
    diskPermille: 450,
    activeConnections: 5,
    maxConnections: 200,
    queueDepth: 0,
    deliveryLagMs: 0,
    updatedAt: HEALTH_ISO,
  };
  health.signature = b64(await signAsync(new TextEncoder().encode(healthPayload(health)), seed));
  entries.push({
    record,
    health,
    source: 'peer',
    observedStatus: 'ONLINE',
    observedAt: HEALTH_ISO,
    lastSeenAt: HEALTH_ISO,
    latencyMs: 40,
    lastError: null,
  });
}

const directory = { protocolVersion: 1, issuedAt: NOW_ISO, entries };
writeFileSync(join(outDir, 'valid-directory.json'), JSON.stringify(directory, null, 2) + '\n');

const tampered = JSON.parse(JSON.stringify(directory));
tampered.entries.find((e) => e.record.serverId === 'srv-us').record.name = 'Convert US (tampered)';
tampered.entries.find((e) => e.record.serverId === 'srv-eu').health.status = 'OVERLOADED';
writeFileSync(join(outDir, 'tampered-directory.json'), JSON.stringify(tampered, null, 2) + '\n');

// A correctly signed record that claims srv-us but uses a different Ed25519 key (srv-apac seed).
// Used to prove that a malicious directory cannot substitute keys for an already pinned server id.
{
  const seed = sha256(new TextEncoder().encode('convert-mesh-fixture:srv-apac'));
  const publicKey = await getPublicKeyAsync(seed);
  const rec = {
    serverId: 'srv-us',
    name: 'Impostor US',
    baseUrl: 'https://us.mesh.example',
    region: 'north-america',
    publicKey: b64(publicKey),
    fingerprint: 'sha256:' + hex(sha256(publicKey)),
    softwareVersion: '2.1.0-mesh',
    protocolVersion: 1,
    capabilities: [...allCaps].sort(),
    services: [...allServices],
    certificateFingerprint: '',
    publicDiscovery: true,
    updatedAt: RECORD_ISO,
  };
  rec.signature = b64(await signAsync(new TextEncoder().encode(recordPayload(rec)), seed));
  const h = {
    serverId: 'srv-us',
    status: 'ONLINE',
    checks: { api: true, auth: true, db: true, federation: true, media: true, realtime: true, storage: true },
    cpuPermille: 1, memoryPermille: 1, diskPermille: 1, activeConnections: 0, maxConnections: 200, queueDepth: 0, deliveryLagMs: 0,
    updatedAt: HEALTH_ISO,
  };
  h.signature = b64(await signAsync(new TextEncoder().encode(healthPayload(h)), seed));
  writeFileSync(join(outDir, 'key-change-record.json'), JSON.stringify({ record: rec, health: h }, null, 2) + '\n');
}

const candidate = (serverId, latencyMs, extra = {}) => ({
  serverId,
  latencyMs,
  status: 'ONLINE',
  healthAgeMs: 1000,
  ...extra,
});
const highLoad = { cpuPermille: 900, memoryPermille: 900, diskPermille: 900, activeConnections: 195, maxConnections: 200, queueDepth: 100 };
const lowLoad = { cpuPermille: 60, memoryPermille: 90, diskPermille: 90, activeConnections: 1, maxConnections: 200, queueDepth: 0 };

const scenarios = [
  {
    name: 'lowest latency wins without region preference; incompatible server is excluded',
    preferredRegion: null,
    currentServerId: null,
    connectedSinceMs: null,
    candidates: [candidate('srv-eu', 60), candidate('srv-us', 25), candidate('srv-apac', 120), candidate('srv-media-only', 5)],
    expectedSelected: 'srv-us',
    expectedReason: 'BEST_SCORE',
    expectedSwitched: false,
  },
  {
    name: 'preferred region applies a proximity penalty before switching continents',
    preferredRegion: 'europe',
    currentServerId: null,
    connectedSinceMs: null,
    candidates: [candidate('srv-eu', 70), candidate('srv-us', 30), candidate('srv-apac', 120)],
    expectedSelected: 'srv-eu',
    expectedReason: 'BEST_SCORE',
    expectedSwitched: false,
  },
  {
    name: 'offline server is excluded',
    preferredRegion: null,
    currentServerId: null,
    connectedSinceMs: null,
    candidates: [candidate('srv-eu', 80), candidate('srv-us', 30, { status: 'OFFLINE' })],
    expectedSelected: 'srv-eu',
    expectedReason: 'BEST_SCORE',
    expectedSwitched: false,
  },
  {
    name: 'overloaded server is excluded',
    preferredRegion: null,
    currentServerId: null,
    connectedSinceMs: null,
    candidates: [candidate('srv-eu', 80), candidate('srv-us', 10, { status: 'OVERLOADED' })],
    expectedSelected: 'srv-eu',
    expectedReason: 'BEST_SCORE',
    expectedSwitched: false,
  },
  {
    name: 'unverified server is excluded',
    preferredRegion: null,
    currentServerId: null,
    connectedSinceMs: null,
    candidates: [candidate('srv-eu', 80), candidate('srv-us', 10, { status: 'UNVERIFIED' })],
    expectedSelected: 'srv-eu',
    expectedReason: 'BEST_SCORE',
    expectedSwitched: false,
  },
  {
    name: 'maintenance server is excluded',
    preferredRegion: null,
    currentServerId: null,
    connectedSinceMs: null,
    candidates: [candidate('srv-eu', 80), candidate('srv-us', 10, { status: 'MAINTENANCE' })],
    expectedSelected: 'srv-eu',
    expectedReason: 'BEST_SCORE',
    expectedSwitched: false,
  },
  {
    name: 'stale health report is excluded',
    preferredRegion: null,
    currentServerId: null,
    connectedSinceMs: null,
    candidates: [candidate('srv-eu', 80), candidate('srv-us', 10, { healthAgeMs: 300000 })],
    expectedSelected: 'srv-eu',
    expectedReason: 'BEST_SCORE',
    expectedSwitched: false,
  },
  {
    name: 'server above latency budget is excluded',
    preferredRegion: null,
    currentServerId: null,
    connectedSinceMs: null,
    candidates: [candidate('srv-eu', 500), candidate('srv-us', 400), candidate('srv-apac', 2500)],
    expectedSelected: 'srv-us',
    expectedReason: 'BEST_SCORE',
    expectedSwitched: false,
  },
  {
    name: 'degraded server is excluded by default',
    preferredRegion: null,
    currentServerId: null,
    connectedSinceMs: null,
    candidates: [candidate('srv-eu', 80), candidate('srv-us', 10, { status: 'DEGRADED' })],
    expectedSelected: 'srv-eu',
    expectedReason: 'BEST_SCORE',
    expectedSwitched: false,
  },
  {
    name: 'load penalty makes a slightly slower but idle server preferable',
    preferredRegion: null,
    currentServerId: null,
    connectedSinceMs: null,
    candidates: [candidate('srv-eu', 20, { load: highLoad }), candidate('srv-us', 60, { load: lowLoad })],
    expectedSelected: 'srv-us',
    expectedReason: 'BEST_SCORE',
    expectedSwitched: false,
  },
  {
    name: 'hysteresis keeps current server when improvement is below threshold',
    preferredRegion: null,
    currentServerId: 'srv-us',
    connectedSinceMs: NOW_MS - 120000,
    candidates: [candidate('srv-eu', 50), candidate('srv-us', 190)],
    expectedSelected: 'srv-us',
    expectedReason: 'HYSTERESIS_IMPROVEMENT',
    expectedSwitched: false,
  },
  {
    name: 'switches when improvement exceeds threshold and connection is old enough',
    preferredRegion: null,
    currentServerId: 'srv-us',
    connectedSinceMs: NOW_MS - 120000,
    candidates: [candidate('srv-eu', 20), candidate('srv-us', 250)],
    expectedSelected: 'srv-eu',
    expectedReason: 'BETTER_SCORE',
    expectedSwitched: true,
  },
  {
    name: 'minimum connection duration blocks latency-driven switch',
    preferredRegion: null,
    currentServerId: 'srv-us',
    connectedSinceMs: NOW_MS - 10000,
    candidates: [candidate('srv-eu', 10), candidate('srv-us', 300)],
    expectedSelected: 'srv-us',
    expectedReason: 'HYSTERESIS_MIN_DURATION',
    expectedSwitched: false,
  },
  {
    name: 'immediate failover when current server is no longer eligible',
    preferredRegion: null,
    currentServerId: 'srv-us',
    connectedSinceMs: NOW_MS - 1000,
    candidates: [candidate('srv-eu', 80), candidate('srv-us', 30, { status: 'OFFLINE' })],
    expectedSelected: 'srv-eu',
    expectedReason: 'CURRENT_UNHEALTHY',
    expectedSwitched: true,
  },
  {
    name: 'deterministic tie-break by server id',
    preferredRegion: null,
    currentServerId: null,
    connectedSinceMs: null,
    candidates: [candidate('srv-us', 60), candidate('srv-eu', 60), candidate('srv-apac', 100)],
    expectedSelected: 'srv-eu',
    expectedReason: 'BEST_SCORE',
    expectedSwitched: false,
  },
  {
    name: 'preferred region wins a tie between equally close servers',
    preferredRegion: 'europe',
    currentServerId: null,
    connectedSinceMs: null,
    candidates: [candidate('srv-apac', 60), candidate('srv-eu', 60)],
    expectedSelected: 'srv-eu',
    expectedReason: 'BEST_SCORE',
    expectedSwitched: false,
  },
  {
    name: 'no suitable server yields no selection',
    preferredRegion: 'europe',
    currentServerId: 'srv-us',
    connectedSinceMs: NOW_MS - 120000,
    candidates: [
      candidate('srv-eu', 30, { status: 'OFFLINE' }),
      candidate('srv-us', 30, { status: 'OVERLOADED' }),
      candidate('srv-apac', 30, { status: 'MAINTENANCE' }),
      candidate('srv-media-only', 30),
    ],
    expectedSelected: null,
    expectedReason: null,
    expectedSwitched: false,
  },
];

const selectionFixture = { nowMs: NOW_MS, candidatesFromDirectory: 'valid-directory.json', scenarios };
writeFileSync(join(outDir, 'selection-scenarios.json'), JSON.stringify(selectionFixture, null, 2) + '\n');
console.log('fixtures written to', outDir);
