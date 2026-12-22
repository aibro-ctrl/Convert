-- Federation v1: signed, idempotent envelopes between Convert Mesh nodes with a durable outbox.
-- Envelopes carry opaque payloads; future E2EE message routing will place ciphertext here.
create table if not exists federation_outbox (
    id bigserial primary key,
    envelope_id text not null unique,
    destination_server_id text not null,
    envelope_json jsonb not null,
    attempts integer not null default 0,
    next_attempt_at timestamptz not null default now(),
    delivered_at timestamptz,
    last_error text,
    created_at timestamptz not null default now()
);
create index if not exists federation_outbox_pending_idx on federation_outbox (delivered_at, next_attempt_at);

create table if not exists federation_inbox (
    envelope_id text primary key,
    source_server_id text not null,
    destination_server_id text not null,
    kind text not null,
    envelope_json jsonb not null,
    created_at timestamptz not null,
    received_at timestamptz not null default now()
);
create index if not exists federation_inbox_source_idx on federation_inbox (source_server_id, received_at);
