-- Federated friend relationships between accounts owned by different mesh nodes.
-- Local accounts keep using the existing `friendships` table; rows here represent the remote side.
create table if not exists federated_friendships (
    id uuid primary key default gen_random_uuid(),
    owner_user_id uuid not null references profiles(id) on delete cascade,
    friend_user_id uuid not null,
    friend_server_id text not null,
    friend_username text not null,
    friend_display_name text,
    friend_avatar_url text,
    friend_address text not null,
    direction text not null check (direction in ('incoming', 'outgoing')),
    status text not null check (status in ('pending', 'accepted')),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique (owner_user_id, friend_user_id, friend_server_id)
);

create index if not exists federated_friendships_owner_idx
    on federated_friendships (owner_user_id, status);
