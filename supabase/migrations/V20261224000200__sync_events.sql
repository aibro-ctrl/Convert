-- Durable per-user sync log for cursor-based event recovery after reconnect or gateway failover.
-- Payloads are stored exactly as delivered over WebSocket. Ephemeral events (typing, presence)
-- are never written here. Rows older than the retention window are pruned opportunistically.
create table if not exists sync_events (
    id bigserial primary key,
    user_id uuid not null references profiles(id) on delete cascade,
    type text not null,
    payload jsonb,
    conversation_id uuid,
    created_at timestamptz not null default now()
);

create index if not exists sync_events_user_id_id_idx on sync_events (user_id, id);
create index if not exists sync_events_created_at_idx on sync_events (created_at);
