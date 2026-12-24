-- Cross-instance realtime bus: every backend replica inserts an event and notifies listeners
-- with pg_notify. Other replicas read the row and push it to their local WebSocket clients.
create table if not exists realtime_bus (
    id bigserial primary key,
    origin text not null,
    targets jsonb,
    event_json jsonb not null,
    created_at timestamptz not null default now()
);
create index if not exists realtime_bus_created_idx on realtime_bus (created_at);
