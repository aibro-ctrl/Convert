// Deterministic server selection shared by the Web client. Must match the Kotlin implementation in
// shared/src/commonMain/kotlin/chat/convert/shared/mesh/ServerSelectionEngine.kt and the shared
// conformance scenarios in protocol/fixtures/selection-scenarios.json.
import { MESH_PROTOCOL_VERSION, MESH_STATUSES, MeshHealthReport, MeshServerRecord } from './protocol';

export interface MeshCandidate {
  record: MeshServerRecord;
  health: MeshHealthReport | null;
  latencyMs: number | null;
  healthAgeMs: number;
  /** Set by the connection manager when its own probe failed or the server is cooling down. */
  statusOverride?: string | null;
}

export interface MeshSelectionConfig {
  /** Null means no geographic/region preference: measured latency and load decide. */
  preferredRegion?: string | null;
  regionPenaltyMs?: number;
  maxLatencyMs?: number;
  maxHealthAgeMs?: number;
  allowDegraded?: boolean;
  degradedPenaltyMs?: number;
  loadPenaltyWeightMs?: number;
  connectionPenaltyWeightMs?: number;
  queuePenaltyPerMessageMs?: number;
  maxQueuePenaltyMs?: number;
  hysteresisImprovementMs?: number;
  minConnectionDurationMs?: number;
  requiredCapabilities?: string[];
  /** When set (manual server choice), only this verified server id is eligible. */
  manualServerId?: string | null;
}

export const DEFAULT_SELECTION_CONFIG: Required<MeshSelectionConfig> = {
  preferredRegion: null,
  regionPenaltyMs: 150,
  maxLatencyMs: 2000,
  maxHealthAgeMs: 120_000,
  allowDegraded: false,
  degradedPenaltyMs: 800,
  loadPenaltyWeightMs: 120,
  connectionPenaltyWeightMs: 80,
  queuePenaltyPerMessageMs: 2,
  maxQueuePenaltyMs: 200,
  hysteresisImprovementMs: 150,
  minConnectionDurationMs: 60_000,
  requiredCapabilities: ['messaging'],
  manualServerId: null,
};

export const SelectionReasons = {
  BEST_SCORE: 'BEST_SCORE',
  KEEP_CURRENT: 'KEEP_CURRENT',
  HYSTERESIS_MIN_DURATION: 'HYSTERESIS_MIN_DURATION',
  HYSTERESIS_IMPROVEMENT: 'HYSTERESIS_IMPROVEMENT',
  CURRENT_UNHEALTHY: 'CURRENT_UNHEALTHY',
  BETTER_SCORE: 'BETTER_SCORE',
} as const;

export const ExclusionReasons = {
  STATUS_OFFLINE: 'STATUS_OFFLINE',
  STATUS_OVERLOADED: 'STATUS_OVERLOADED',
  STATUS_MAINTENANCE: 'STATUS_MAINTENANCE',
  STATUS_DEGRADED: 'STATUS_DEGRADED',
  STATUS_UNVERIFIED: 'STATUS_UNVERIFIED',
  NO_LATENCY: 'NO_LATENCY',
  LATENCY_TOO_HIGH: 'LATENCY_TOO_HIGH',
  HEALTH_STALE: 'HEALTH_STALE',
  PROTOCOL_UNSUPPORTED: 'PROTOCOL_UNSUPPORTED',
  MISSING_CAPABILITY: 'MISSING_CAPABILITY',
  MANUAL_SERVER_MISMATCH: 'MANUAL_SERVER_MISMATCH',
} as const;

export interface MeshScoredCandidate {
  serverId: string;
  region: string;
  latencyMs: number | null;
  status: string;
  score: number | null;
  eligible: boolean;
  exclusionReason?: string | null;
}

export interface MeshSelectionDecision {
  selectedServerId: string;
  currentServerId: string | null;
  switched: boolean;
  reason: string;
  selectedScore: number;
  ranked: MeshScoredCandidate[];
  excluded: MeshScoredCandidate[];
}

export class ServerSelectionEngine {
  private readonly config: Required<MeshSelectionConfig>;

  constructor(config: MeshSelectionConfig = {}) {
    this.config = { ...DEFAULT_SELECTION_CONFIG, ...config };
  }

  effectiveStatus(candidate: MeshCandidate): string {
    return candidate.statusOverride ?? candidate.health?.status ?? 'UNVERIFIED';
  }

  select(
    candidates: MeshCandidate[],
    nowMs: number,
    currentServerId: string | null = null,
    connectedSinceMs: number | null = null,
  ): MeshSelectionDecision | null {
    const ranked: MeshScoredCandidate[] = [];
    const excluded: MeshScoredCandidate[] = [];
    const cfg = this.config;

    for (const candidate of candidates) {
      const record = candidate.record;
      const status = this.effectiveStatus(candidate);
      const base: MeshScoredCandidate = {
        serverId: record.serverId,
        region: record.region,
        latencyMs: candidate.latencyMs,
        status,
        score: null,
        eligible: false,
      };
      let exclusion: string | null = null;
      if (cfg.manualServerId != null && record.serverId !== cfg.manualServerId) exclusion = ExclusionReasons.MANUAL_SERVER_MISMATCH;
      else if (record.protocolVersion !== MESH_PROTOCOL_VERSION) exclusion = ExclusionReasons.PROTOCOL_UNSUPPORTED;
      else if (cfg.requiredCapabilities.some((c) => !record.capabilities.includes(c))) exclusion = ExclusionReasons.MISSING_CAPABILITY;
      else if (status === 'OFFLINE') exclusion = ExclusionReasons.STATUS_OFFLINE;
      else if (status === 'OVERLOADED') exclusion = ExclusionReasons.STATUS_OVERLOADED;
      else if (status === 'MAINTENANCE') exclusion = ExclusionReasons.STATUS_MAINTENANCE;
      else if (status === 'DEGRADED' && !cfg.allowDegraded) exclusion = ExclusionReasons.STATUS_DEGRADED;
      else if (status === 'UNVERIFIED' || !(MESH_STATUSES as readonly string[]).includes(status)) exclusion = ExclusionReasons.STATUS_UNVERIFIED;
      else if (candidate.health == null) exclusion = ExclusionReasons.STATUS_UNVERIFIED;
      else if (candidate.healthAgeMs > cfg.maxHealthAgeMs) exclusion = ExclusionReasons.HEALTH_STALE;
      else if (candidate.latencyMs == null || candidate.latencyMs < 0) exclusion = ExclusionReasons.NO_LATENCY;
      else if (candidate.latencyMs > cfg.maxLatencyMs) exclusion = ExclusionReasons.LATENCY_TOO_HIGH;

      if (exclusion != null) {
        excluded.push({ ...base, exclusionReason: exclusion });
        continue;
      }
      const health = candidate.health!;
      const latency = candidate.latencyMs!;
      const regionPenalty = cfg.preferredRegion != null && record.region.toLowerCase() !== cfg.preferredRegion.toLowerCase() ? cfg.regionPenaltyMs : 0;
      const degradedPenalty = status === 'DEGRADED' ? cfg.degradedPenaltyMs : 0;
      const loadPenalty = this.loadPenalty(health);
      const score = latency + regionPenalty + degradedPenalty + loadPenalty;
      ranked.push({ ...base, score, eligible: true });
    }

    if (ranked.length === 0) return null;
    ranked.sort((a, b) => {
      const scoreDiff = (a.score ?? Number.MAX_SAFE_INTEGER) - (b.score ?? Number.MAX_SAFE_INTEGER);
      if (scoreDiff !== 0) return scoreDiff;
      const rankDiff = this.tieBreakRank(a.region) - this.tieBreakRank(b.region);
      if (rankDiff !== 0) return rankDiff;
      return a.serverId < b.serverId ? -1 : a.serverId > b.serverId ? 1 : 0;
    });
    excluded.sort((a, b) => (a.serverId < b.serverId ? -1 : a.serverId > b.serverId ? 1 : 0));

    const decide = (selected: MeshScoredCandidate, switched: boolean, reason: string): MeshSelectionDecision => ({
      selectedServerId: selected.serverId,
      currentServerId,
      switched,
      reason,
      selectedScore: selected.score ?? 0,
      ranked: [...ranked],
      excluded: [...excluded],
    });

    const best = ranked[0];
    const current = currentServerId == null ? undefined : ranked.find((c) => c.serverId === currentServerId);
    if (!current) return decide(best, currentServerId != null, currentServerId != null ? SelectionReasons.CURRENT_UNHEALTHY : SelectionReasons.BEST_SCORE);
    if (best.serverId === current.serverId) return decide(current, false, SelectionReasons.KEEP_CURRENT);
    if (connectedSinceMs != null && nowMs - connectedSinceMs < cfg.minConnectionDurationMs) {
      return decide(current, false, SelectionReasons.HYSTERESIS_MIN_DURATION);
    }
    if ((best.score ?? 0) + cfg.hysteresisImprovementMs >= (current.score ?? 0)) {
      return decide(current, false, SelectionReasons.HYSTERESIS_IMPROVEMENT);
    }
    return decide(best, true, SelectionReasons.BETTER_SCORE);
  }

  private loadPenalty(health: MeshHealthReport): number {
    const cfg = this.config;
    const clamp = (v: number) => Math.min(1000, Math.max(0, v));
    const resourcePenalty = Math.round((((clamp(health.cpuPermille) + clamp(health.memoryPermille) + clamp(health.diskPermille)) / 3) / 1000) * cfg.loadPenaltyWeightMs);
    const connectionRatio = Math.min(1.5, Math.max(0, health.activeConnections / Math.max(1, health.maxConnections)));
    const connectionPenalty = Math.round(connectionRatio * cfg.connectionPenaltyWeightMs);
    const queuePenalty = Math.min(Math.max(0, health.queueDepth) * cfg.queuePenaltyPerMessageMs, cfg.maxQueuePenaltyMs);
    return resourcePenalty + connectionPenalty + queuePenalty;
  }

  private tieBreakRank(region: string): number {
    const preferred = this.config.preferredRegion;
    return preferred != null && region.toLowerCase() === preferred.toLowerCase() ? 0 : 1;
  }
}
