-- Convert Mesh Stage 1: per-node directory of self-signed server records and observed health.
-- Every node keeps its own copy; nodes replicate records to each other through /api/v1/mesh/register
-- and /api/v1/mesh/directory. No private keys or private infrastructure details are stored here.
create table if not exists mesh_servers (
    server_id text primary key,
    fingerprint text not null,
    record_json jsonb not null,
    health_json jsonb,
    source text not null default 'peer',
    first_seen_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    last_seen_at timestamptz,
    observed_status text not null default 'UNVERIFIED',
    observed_at timestamptz,
    latency_ms integer,
    consecutive_failures integer not null default 0,
    consecutive_successes integer not null default 0,
    last_error text
);

create index if not exists mesh_servers_observed_status_idx on mesh_servers (observed_status);
