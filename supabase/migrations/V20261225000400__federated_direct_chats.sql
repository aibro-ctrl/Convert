-- Federated direct chats: ordinary direct conversations between users whose home servers differ.
-- Each node stores its own local view (owner_user_id) of a shared federated thread_id; messages are
-- delivered as signed federation envelopes and deduplicated by (thread_id, owner_user_id, client_id).
create table if not exists federated_conversations (
    id uuid primary key default gen_random_uuid(),
    thread_id uuid not null,
    owner_user_id uuid not null references profiles(id) on delete cascade,
    peer_server_id text not null,
    peer_user_id text,
    peer_username text not null,
    peer_display_name text,
    peer_avatar_url text,
    peer_address text not null,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    last_message_at timestamptz not null default now(),
    last_read_at timestamptz,
    deleted_at timestamptz,
    unique (owner_user_id, peer_address),
    unique (thread_id, owner_user_id)
);
create index if not exists federated_conversations_owner_idx on federated_conversations (owner_user_id, last_message_at desc);
create index if not exists federated_conversations_thread_idx on federated_conversations (thread_id, peer_server_id);

create table if not exists federated_messages (
    id uuid primary key,
    thread_id uuid not null,
    owner_user_id uuid not null,
    client_id uuid,
    sender_id text not null,
    sender_username text,
    sender_display_name text,
    sender_avatar_url text,
    content text not null,
    type text not null default 'text' check (type in ('text','audio','video','video_note','voice','image','file')),
    reply_to_id uuid,
    metadata jsonb not null default '{}'::jsonb,
    created_at timestamptz not null default now(),
    edited_at timestamptz,
    deleted_at timestamptz,
    unique (thread_id, owner_user_id, client_id),
    foreign key (thread_id, owner_user_id) references federated_conversations (thread_id, owner_user_id) on delete cascade
);
create index if not exists federated_messages_thread_idx on federated_messages (thread_id, owner_user_id, created_at desc);
