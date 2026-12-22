-- Client-encrypted call media keys relayed between call participants. The server stores only opaque
-- per-device envelopes (recipient user/device id + ciphertext) and never sees the room media key.
create table if not exists call_e2ee_envelopes (
    call_id uuid not null references call_sessions(id) on delete cascade,
    recipient_user_id uuid not null references profiles(id) on delete cascade,
    device_id integer not null check (device_id between 1 and 1000000),
    envelope_json jsonb not null,
    created_at timestamptz not null default now(),
    primary key (call_id, recipient_user_id, device_id)
);
create index if not exists call_e2ee_envelopes_call_idx on call_e2ee_envelopes (call_id, recipient_user_id);
