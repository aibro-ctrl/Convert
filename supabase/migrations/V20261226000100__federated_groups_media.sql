-- Federated groups and media attachments in federated chats.
alter table federated_conversations add column if not exists conversation_type text not null default 'direct';
alter table federated_conversations add column if not exists group_name text;
alter table federated_conversations add column if not exists group_description text;
alter table federated_conversations add column if not exists group_avatar_url text;
alter table federated_conversations add column if not exists group_owner_id text;
alter table federated_conversations add column if not exists group_owner_address text;
alter table federated_conversations add column if not exists group_version integer not null default 1;
alter table federated_conversations add column if not exists members_json jsonb not null default '[]'::jsonb;

-- Direct chats are looked up by (owner, peer_address) in code; federated groups share owner with
-- multiple threads, so the old unique constraint must be removed.
alter table federated_conversations drop constraint if exists federated_conversations_owner_user_id_peer_address_key;
create index if not exists federated_conversations_owner_type_idx
    on federated_conversations (owner_user_id, conversation_type, last_message_at desc);

alter table federated_messages add column if not exists attachments jsonb not null default '[]'::jsonb;

-- Remote users seen in federated groups/direct chats: maps a remote user id to its home node
-- so E2EE prekey bundles and group fan-out can be routed across nodes.
create table if not exists federated_known_users (
    user_id uuid primary key,
    username text not null,
    display_name text,
    avatar_url text,
    home_server_id text not null,
    address text not null,
    updated_at timestamptz not null default now()
);
create index if not exists federated_known_users_server_idx on federated_known_users (home_server_id);
