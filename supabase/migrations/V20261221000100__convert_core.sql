-- Convert 2.0 core schema.
-- Target: PostgreSQL 15+ / Supabase (self-hosted or hosted).
-- The backend connects as the database owner and applies explicit authorization checks.
-- RLS policies below additionally protect direct PostgREST/Realtime access with a user JWT.

create extension if not exists pgcrypto;
create extension if not exists pg_trgm;

-- ---------------------------------------------------------------------------
-- Profiles
-- ---------------------------------------------------------------------------
create table if not exists public.profiles (
    id uuid primary key references auth.users(id) on delete cascade,
    email text not null,
    username text not null,
    display_name text,
    avatar_url text,
    status_text text,
    role text not null default 'user' check (role in ('admin', 'moderator', 'vip', 'user')),
    last_seen_at timestamptz not null default now(),
    banned_until timestamptz,
    muted_until timestamptz,
    ban_reason text,
    privacy_last_seen text not null default 'everyone' check (privacy_last_seen in ('everyone', 'contacts', 'nobody')),
    privacy_read_receipts boolean not null default true,
    privacy_profile text not null default 'everyone' check (privacy_profile in ('everyone', 'contacts')),
    settings jsonb not null default '{}'::jsonb,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    deleted_at timestamptz
);
create unique index if not exists profiles_username_lower_uidx on public.profiles (lower(username));
create unique index if not exists profiles_email_lower_uidx on public.profiles (lower(email));
create index if not exists profiles_username_trgm_idx on public.profiles using gin (lower(username) gin_trgm_ops);
create index if not exists profiles_display_name_trgm_idx on public.profiles using gin (lower(coalesce(display_name, '')) gin_trgm_ops);

-- ---------------------------------------------------------------------------
-- Devices and social graph
-- ---------------------------------------------------------------------------
create table if not exists public.user_devices (
    id uuid primary key default gen_random_uuid(),
    user_id uuid not null references public.profiles(id) on delete cascade,
    platform text not null check (platform in ('android', 'windows', 'web', 'unknown')),
    device_name text,
    push_token text,
    last_seen_at timestamptz not null default now(),
    created_at timestamptz not null default now(),
    unique (user_id, push_token)
);
create index if not exists user_devices_user_idx on public.user_devices (user_id);

create table if not exists public.friendships (
    requester_id uuid not null references public.profiles(id) on delete cascade,
    addressee_id uuid not null references public.profiles(id) on delete cascade,
    status text not null default 'pending' check (status in ('pending', 'accepted')),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    primary key (requester_id, addressee_id),
    check (requester_id <> addressee_id)
);
create index if not exists friendships_addressee_idx on public.friendships (addressee_id, status);

create table if not exists public.blocked_users (
    blocker_id uuid not null references public.profiles(id) on delete cascade,
    blocked_id uuid not null references public.profiles(id) on delete cascade,
    created_at timestamptz not null default now(),
    primary key (blocker_id, blocked_id),
    check (blocker_id <> blocked_id)
);
create index if not exists blocked_users_blocked_idx on public.blocked_users (blocked_id);

-- ---------------------------------------------------------------------------
-- Conversations
-- ---------------------------------------------------------------------------
create table if not exists public.conversations (
    id uuid primary key default gen_random_uuid(),
    type text not null check (type in ('direct', 'group', 'public', 'private')),
    name text,
    description text,
    avatar_url text,
    created_by uuid references public.profiles(id) on delete set null,
    direct_key text unique,
    is_system boolean not null default false,
    is_favorites boolean not null default false,
    pinned_message_id uuid,
    last_message_at timestamptz not null default now(),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    deleted_at timestamptz,
    check (type <> 'direct' or direct_key is not null),
    check (type <> 'group' or (name is not null and length(trim(name)) > 0))
);
create index if not exists conversations_last_message_idx on public.conversations (last_message_at desc);
create index if not exists conversations_type_idx on public.conversations (type) where deleted_at is null;

create table if not exists public.conversation_members (
    conversation_id uuid not null references public.conversations(id) on delete cascade,
    user_id uuid not null references public.profiles(id) on delete cascade,
    role text not null default 'member' check (role in ('owner', 'admin', 'moderator', 'member')),
    joined_at timestamptz not null default now(),
    left_at timestamptz,
    last_read_at timestamptz,
    last_read_message_id uuid,
    muted boolean not null default false,
    is_favorites boolean not null default false,
    primary key (conversation_id, user_id)
);
create index if not exists conversation_members_user_idx on public.conversation_members (user_id) where left_at is null;

-- ---------------------------------------------------------------------------
-- Messages, attachments, reactions, reads
-- ---------------------------------------------------------------------------
create table if not exists public.messages (
    id uuid primary key default gen_random_uuid(),
    conversation_id uuid not null references public.conversations(id) on delete cascade,
    sender_id uuid references public.profiles(id) on delete set null,
    client_id uuid,
    content text not null default '',
    type text not null default 'text' check (type in ('text', 'audio', 'video', 'voice', 'image', 'file', 'poll', 'system')),
    reply_to_id uuid references public.messages(id) on delete set null,
    forwarded_from_id uuid references public.messages(id) on delete set null,
    metadata jsonb not null default '{}'::jsonb,
    created_at timestamptz not null default now(),
    edited_at timestamptz,
    deleted_at timestamptz,
    deleted_by uuid references public.profiles(id) on delete set null
);
create unique index if not exists messages_sender_client_uidx on public.messages (sender_id, client_id) where client_id is not null;
create index if not exists messages_conversation_created_idx on public.messages (conversation_id, created_at desc) where deleted_at is null;
create index if not exists messages_sender_idx on public.messages (sender_id);
create index if not exists messages_content_trgm_idx on public.messages using gin (lower(content) gin_trgm_ops);

alter table public.conversations
    drop constraint if exists conversations_pinned_message_fk;
alter table public.conversations
    add constraint conversations_pinned_message_fk
    foreign key (pinned_message_id) references public.messages(id) on delete set null;

create table if not exists public.message_attachments (
    id uuid primary key default gen_random_uuid(),
    message_id uuid references public.messages(id) on delete cascade,
    uploader_id uuid not null references public.profiles(id) on delete cascade,
    bucket text not null default 'convert-media',
    object_path text not null,
    file_name text not null,
    content_type text not null,
    size_bytes bigint not null check (size_bytes >= 0),
    metadata jsonb not null default '{}'::jsonb,
    created_at timestamptz not null default now()
);
create index if not exists message_attachments_message_idx on public.message_attachments (message_id);
create index if not exists message_attachments_uploader_idx on public.message_attachments (uploader_id) where message_id is null;

create table if not exists public.message_reactions (
    message_id uuid not null references public.messages(id) on delete cascade,
    user_id uuid not null references public.profiles(id) on delete cascade,
    emoji text not null check (char_length(emoji) between 1 and 32),
    created_at timestamptz not null default now(),
    primary key (message_id, user_id, emoji)
);
create index if not exists message_reactions_message_idx on public.message_reactions (message_id);

create table if not exists public.message_reads (
    message_id uuid not null references public.messages(id) on delete cascade,
    user_id uuid not null references public.profiles(id) on delete cascade,
    read_at timestamptz not null default now(),
    primary key (message_id, user_id)
);

create table if not exists public.pinned_messages (
    conversation_id uuid not null references public.conversations(id) on delete cascade,
    message_id uuid not null references public.messages(id) on delete cascade,
    pinned_by uuid references public.profiles(id) on delete set null,
    pinned_at timestamptz not null default now(),
    primary key (conversation_id, message_id)
);

-- ---------------------------------------------------------------------------
-- Polls
-- ---------------------------------------------------------------------------
create table if not exists public.polls (
    message_id uuid primary key references public.messages(id) on delete cascade,
    question text not null,
    anonymous boolean not null default false,
    created_by uuid not null references public.profiles(id) on delete cascade,
    created_at timestamptz not null default now()
);
create table if not exists public.poll_options (
    id uuid primary key default gen_random_uuid(),
    poll_id uuid not null references public.polls(message_id) on delete cascade,
    option_index integer not null check (option_index >= 0),
    text text not null,
    unique (poll_id, option_index)
);
create table if not exists public.poll_votes (
    poll_id uuid not null references public.polls(message_id) on delete cascade,
    -- NULL for anonymous polls: the real voter is not retained anywhere.
    user_id uuid references public.profiles(id) on delete set null,
    voter_key text not null,
    option_id uuid not null references public.poll_options(id) on delete cascade,
    created_at timestamptz not null default now(),
    primary key (poll_id, voter_key)
);

-- ---------------------------------------------------------------------------
-- Notifications
-- ---------------------------------------------------------------------------
create table if not exists public.notifications (
    id uuid primary key default gen_random_uuid(),
    user_id uuid not null references public.profiles(id) on delete cascade,
    type text not null,
    actor_id uuid references public.profiles(id) on delete set null,
    conversation_id uuid references public.conversations(id) on delete cascade,
    message_id uuid references public.messages(id) on delete cascade,
    content text,
    action_data jsonb not null default '{}'::jsonb,
    read_at timestamptz,
    created_at timestamptz not null default now(),
    deleted_at timestamptz
);
create index if not exists notifications_user_created_idx on public.notifications (user_id, created_at desc) where deleted_at is null;

-- ---------------------------------------------------------------------------
-- Calls (LiveKit media, this table is the signaling/audit source of truth)
-- ---------------------------------------------------------------------------
create table if not exists public.call_sessions (
    id uuid primary key default gen_random_uuid(),
    conversation_id uuid not null references public.conversations(id) on delete cascade,
    started_by uuid not null references public.profiles(id) on delete cascade,
    room_name text not null unique,
    kind text not null default 'audio' check (kind in ('audio', 'video')),
    status text not null default 'ringing' check (status in ('ringing', 'active', 'ended')),
    started_at timestamptz not null default now(),
    answered_at timestamptz,
    ended_at timestamptz,
    ended_by uuid references public.profiles(id) on delete set null,
    ended_reason text
);
create unique index if not exists call_sessions_one_active_per_conversation_uidx
    on public.call_sessions (conversation_id) where status in ('ringing', 'active');
create index if not exists call_sessions_conversation_idx on public.call_sessions (conversation_id, started_at desc);

create table if not exists public.call_participants (
    call_id uuid not null references public.call_sessions(id) on delete cascade,
    user_id uuid not null references public.profiles(id) on delete cascade,
    state text not null default 'invited' check (state in ('invited', 'joined', 'declined', 'left', 'missed')),
    invited_at timestamptz not null default now(),
    joined_at timestamptz,
    left_at timestamptz,
    primary key (call_id, user_id)
);
create index if not exists call_participants_user_active_idx on public.call_participants (user_id, state);

-- ---------------------------------------------------------------------------
-- Achievements (preserved from Convert 1.x)
-- ---------------------------------------------------------------------------
create table if not exists public.user_achievements (
    user_id uuid not null references public.profiles(id) on delete cascade,
    achievement_id text not null,
    progress integer not null default 0 check (progress >= 0),
    unlocked_at timestamptz,
    primary key (user_id, achievement_id)
);
create table if not exists public.user_activity_streaks (
    user_id uuid primary key references public.profiles(id) on delete cascade,
    current_streak integer not null default 0,
    longest_streak integer not null default 0,
    last_activity_date date
);

-- ---------------------------------------------------------------------------
-- Authorization helpers (security definer avoids recursive RLS evaluation)
-- ---------------------------------------------------------------------------
create or replace function public.is_conversation_member(p_conversation uuid, p_user uuid)
returns boolean language sql stable security definer set search_path = public as $$
    select exists (
        select 1 from public.conversation_members
        where conversation_id = p_conversation and user_id = p_user and left_at is null
    );
$$;

create or replace function public.can_manage_conversation(p_conversation uuid, p_user uuid)
returns boolean language sql stable security definer set search_path = public as $$
    select exists (
        select 1 from public.conversation_members
        where conversation_id = p_conversation and user_id = p_user and left_at is null
          and role in ('owner', 'admin', 'moderator')
    );
$$;

create or replace function public.is_blocked_between(p_a uuid, p_b uuid)
returns boolean language sql stable security definer set search_path = public as $$
    select exists (
        select 1 from public.blocked_users
        where (blocker_id = p_a and blocked_id = p_b) or (blocker_id = p_b and blocked_id = p_a)
    );
$$;

revoke all on function public.is_conversation_member(uuid, uuid) from public;
revoke all on function public.can_manage_conversation(uuid, uuid) from public;
revoke all on function public.is_blocked_between(uuid, uuid) from public;
grant execute on function public.is_conversation_member(uuid, uuid) to authenticated;
grant execute on function public.can_manage_conversation(uuid, uuid) to authenticated;
grant execute on function public.is_blocked_between(uuid, uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- Row Level Security
-- ---------------------------------------------------------------------------
alter table public.profiles enable row level security;
alter table public.user_devices enable row level security;
alter table public.friendships enable row level security;
alter table public.blocked_users enable row level security;
alter table public.conversations enable row level security;
alter table public.conversation_members enable row level security;
alter table public.messages enable row level security;
alter table public.message_attachments enable row level security;
alter table public.message_reactions enable row level security;
alter table public.message_reads enable row level security;
alter table public.pinned_messages enable row level security;
alter table public.polls enable row level security;
alter table public.poll_options enable row level security;
alter table public.poll_votes enable row level security;
alter table public.notifications enable row level security;
alter table public.call_sessions enable row level security;
alter table public.call_participants enable row level security;
alter table public.user_achievements enable row level security;
alter table public.user_activity_streaks enable row level security;

-- Profiles: everyone authenticated can see public columns, but only the owner can change the row.
drop policy if exists profiles_select on public.profiles;
create policy profiles_select on public.profiles for select to authenticated using (deleted_at is null);
drop policy if exists profiles_update_own on public.profiles;
create policy profiles_update_own on public.profiles for update to authenticated using (id = auth.uid()) with check (id = auth.uid());
drop policy if exists profiles_insert_own on public.profiles;
create policy profiles_insert_own on public.profiles for insert to authenticated with check (id = auth.uid());

-- Column-level privileges: email, role and moderation fields are never writable directly by clients.
revoke select, insert, update, delete on public.profiles from anon, authenticated;
grant select (id, username, display_name, avatar_url, status_text, role, last_seen_at, privacy_last_seen, privacy_profile, created_at, updated_at)
    on public.profiles to authenticated;
grant insert (id, username, display_name, avatar_url, status_text, created_at, updated_at) on public.profiles to authenticated;
grant update (username, display_name, avatar_url, status_text, privacy_last_seen, privacy_read_receipts, privacy_profile, settings, updated_at)
    on public.profiles to authenticated;

drop policy if exists devices_own on public.user_devices;
create policy devices_own on public.user_devices for all to authenticated using (user_id = auth.uid()) with check (user_id = auth.uid());

drop policy if exists friendships_participants on public.friendships;
create policy friendships_participants on public.friendships for select to authenticated
    using (requester_id = auth.uid() or addressee_id = auth.uid());
drop policy if exists friendships_insert_own on public.friendships;
create policy friendships_insert_own on public.friendships for insert to authenticated with check (requester_id = auth.uid());
drop policy if exists friendships_update_addressee on public.friendships;
create policy friendships_update_addressee on public.friendships for update to authenticated
    using (requester_id = auth.uid() or addressee_id = auth.uid())
    with check (requester_id = auth.uid() or addressee_id = auth.uid());
drop policy if exists friendships_delete_own on public.friendships;
create policy friendships_delete_own on public.friendships for delete to authenticated
    using (requester_id = auth.uid() or addressee_id = auth.uid());

drop policy if exists blocks_own on public.blocked_users;
create policy blocks_own on public.blocked_users for all to authenticated using (blocker_id = auth.uid()) with check (blocker_id = auth.uid());

drop policy if exists conversations_member_select on public.conversations;
create policy conversations_member_select on public.conversations for select to authenticated
    using (public.is_conversation_member(id, auth.uid()) or (type = 'public' and deleted_at is null));
drop policy if exists conversations_insert_own on public.conversations;
create policy conversations_insert_own on public.conversations for insert to authenticated with check (created_by = auth.uid());
drop policy if exists conversations_admin_update on public.conversations;
create policy conversations_admin_update on public.conversations for update to authenticated
    using (public.can_manage_conversation(id, auth.uid())) with check (public.can_manage_conversation(id, auth.uid()));

drop policy if exists conversation_members_select on public.conversation_members;
create policy conversation_members_select on public.conversation_members for select to authenticated
    using (public.is_conversation_member(conversation_id, auth.uid()));
drop policy if exists conversation_members_join on public.conversation_members;
create policy conversation_members_join on public.conversation_members for insert to authenticated
    with check (
        user_id = auth.uid()
        and exists (select 1 from public.conversations c where c.id = conversation_id and c.type = 'public' and c.deleted_at is null)
    );
drop policy if exists conversation_members_update_own on public.conversation_members;
create policy conversation_members_update_own on public.conversation_members for update to authenticated
    using (user_id = auth.uid() or public.can_manage_conversation(conversation_id, auth.uid()))
    with check (user_id = auth.uid() or public.can_manage_conversation(conversation_id, auth.uid()));
drop policy if exists conversation_members_leave on public.conversation_members;
create policy conversation_members_leave on public.conversation_members for delete to authenticated
    using (user_id = auth.uid() or public.can_manage_conversation(conversation_id, auth.uid()));

drop policy if exists messages_member_select on public.messages;
create policy messages_member_select on public.messages for select to authenticated
    using (deleted_at is null and public.is_conversation_member(conversation_id, auth.uid()));
drop policy if exists messages_member_insert on public.messages;
create policy messages_member_insert on public.messages for insert to authenticated
    with check (sender_id = auth.uid() and public.is_conversation_member(conversation_id, auth.uid()));
drop policy if exists messages_author_update on public.messages;
create policy messages_author_update on public.messages for update to authenticated
    using ((sender_id = auth.uid() or public.can_manage_conversation(conversation_id, auth.uid())))
    with check (sender_id = auth.uid() or public.can_manage_conversation(conversation_id, auth.uid()));
drop policy if exists messages_author_delete on public.messages;
create policy messages_author_delete on public.messages for delete to authenticated
    using (sender_id = auth.uid() or public.can_manage_conversation(conversation_id, auth.uid()));

drop policy if exists attachments_select on public.message_attachments;
create policy attachments_select on public.message_attachments for select to authenticated using (
    uploader_id = auth.uid()
    or exists (
        select 1 from public.messages m
        where m.id = message_id and public.is_conversation_member(m.conversation_id, auth.uid())
    )
);
drop policy if exists attachments_insert on public.message_attachments;
create policy attachments_insert on public.message_attachments for insert to authenticated with check (uploader_id = auth.uid());
drop policy if exists attachments_update on public.message_attachments;
create policy attachments_update on public.message_attachments for update to authenticated using (uploader_id = auth.uid()) with check (uploader_id = auth.uid());

drop policy if exists reactions_member on public.message_reactions;
create policy reactions_member on public.message_reactions for select to authenticated using (
    exists (select 1 from public.messages m where m.id = message_id and public.is_conversation_member(m.conversation_id, auth.uid()))
);
drop policy if exists reactions_insert_own on public.message_reactions;
create policy reactions_insert_own on public.message_reactions for insert to authenticated with check (
    user_id = auth.uid() and exists (select 1 from public.messages m where m.id = message_id and public.is_conversation_member(m.conversation_id, auth.uid()))
);
drop policy if exists reactions_delete_own on public.message_reactions;
create policy reactions_delete_own on public.message_reactions for delete to authenticated using (user_id = auth.uid());

drop policy if exists reads_member on public.message_reads;
create policy reads_member on public.message_reads for select to authenticated using (
    exists (select 1 from public.messages m where m.id = message_id and public.is_conversation_member(m.conversation_id, auth.uid()))
);
drop policy if exists reads_own on public.message_reads;
create policy reads_own on public.message_reads for insert to authenticated with check (
    user_id = auth.uid() and exists (select 1 from public.messages m where m.id = message_id and public.is_conversation_member(m.conversation_id, auth.uid()))
);
drop policy if exists reads_update_own on public.message_reads;
create policy reads_update_own on public.message_reads for update to authenticated using (user_id = auth.uid()) with check (user_id = auth.uid());

drop policy if exists pins_member on public.pinned_messages;
create policy pins_member on public.pinned_messages for select to authenticated using (public.is_conversation_member(conversation_id, auth.uid()));
drop policy if exists pins_manage on public.pinned_messages;
create policy pins_manage on public.pinned_messages for all to authenticated
    using (public.is_conversation_member(conversation_id, auth.uid()))
    with check (public.is_conversation_member(conversation_id, auth.uid()));

drop policy if exists polls_member on public.polls;
create policy polls_member on public.polls for select to authenticated using (
    exists (select 1 from public.messages m where m.id = message_id and public.is_conversation_member(m.conversation_id, auth.uid()))
);
drop policy if exists poll_options_member on public.poll_options;
create policy poll_options_member on public.poll_options for select to authenticated using (
    exists (
        select 1 from public.polls p join public.messages m on m.id = p.message_id
        where p.message_id = poll_id and public.is_conversation_member(m.conversation_id, auth.uid())
    )
);
drop policy if exists poll_votes_member on public.poll_votes;
create policy poll_votes_member on public.poll_votes for select to authenticated using (
    exists (
        select 1 from public.polls p join public.messages m on m.id = p.message_id
        where p.message_id = poll_id and public.is_conversation_member(m.conversation_id, auth.uid())
    )
);
drop policy if exists poll_votes_own on public.poll_votes;
create policy poll_votes_own on public.poll_votes for insert to authenticated with check (
    user_id = auth.uid() and exists (
        select 1 from public.polls p join public.messages m on m.id = p.message_id
        where p.message_id = poll_id and public.is_conversation_member(m.conversation_id, auth.uid())
    )
);
drop policy if exists poll_votes_update_own on public.poll_votes;
create policy poll_votes_update_own on public.poll_votes for update to authenticated using (user_id = auth.uid()) with check (user_id = auth.uid());

drop policy if exists notifications_own on public.notifications;
create policy notifications_own on public.notifications for all to authenticated
    using (user_id = auth.uid()) with check (user_id = auth.uid());

drop policy if exists calls_member_select on public.call_sessions;
create policy calls_member_select on public.call_sessions for select to authenticated
    using (public.is_conversation_member(conversation_id, auth.uid()));

drop policy if exists call_participants_involved on public.call_participants;
create policy call_participants_involved on public.call_participants for select to authenticated using (
    user_id = auth.uid() or exists (
        select 1 from public.call_sessions c where c.id = call_id and public.is_conversation_member(c.conversation_id, auth.uid())
    )
);
drop policy if exists call_participants_update_own on public.call_participants;
create policy call_participants_update_own on public.call_participants for update to authenticated
    using (user_id = auth.uid()) with check (user_id = auth.uid());

drop policy if exists achievements_own on public.user_achievements;
create policy achievements_own on public.user_achievements for all to authenticated
    using (user_id = auth.uid()) with check (user_id = auth.uid());
drop policy if exists streaks_own on public.user_activity_streaks;
create policy streaks_own on public.user_activity_streaks for all to authenticated
    using (user_id = auth.uid()) with check (user_id = auth.uid());

-- ---------------------------------------------------------------------------
-- Table privileges for PostgREST/Realtime. RLS above still restricts every row.
-- profiles keeps column-level grants defined earlier (email/role are not readable/writable directly).
-- ---------------------------------------------------------------------------
grant usage on schema public to authenticated;
grant select, insert, update, delete on
    public.user_devices,
    public.friendships,
    public.blocked_users,
    public.conversations,
    public.conversation_members,
    public.messages,
    public.message_attachments,
    public.message_reactions,
    public.message_reads,
    public.pinned_messages,
    public.polls,
    public.poll_options,
    public.poll_votes,
    public.notifications,
    public.call_sessions,
    public.call_participants,
    public.user_achievements,
    public.user_activity_streaks
    to authenticated;

-- ---------------------------------------------------------------------------
-- Storage bucket metadata + object policies (only when Supabase storage exists)
-- ---------------------------------------------------------------------------
do $$
begin
    if to_regclass('storage.buckets') is not null then
        insert into storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
        values (
            'convert-media', 'convert-media', false, 52428800,
            array['image/*', 'video/*', 'audio/*', 'application/pdf', 'text/plain',
                  'application/msword', 'application/vnd.openxmlformats-officedocument.*',
                  'application/zip', 'application/x-7z-compressed', 'application/octet-stream']
        )
        on conflict (id) do update
            set public = false, file_size_limit = excluded.file_size_limit, allowed_mime_types = excluded.allowed_mime_types;
    end if;

    if to_regclass('storage.objects') is not null then
        execute 'alter table storage.objects enable row level security';
        execute 'drop policy if exists convert_media_read on storage.objects';
        execute $p$create policy convert_media_read on storage.objects for select to authenticated
            using (bucket_id = 'convert-media' and (storage.foldername(name))[1] = auth.uid()::text)$p$;
        execute 'drop policy if exists convert_media_insert on storage.objects';
        execute $p$create policy convert_media_insert on storage.objects for insert to authenticated
            with check (bucket_id = 'convert-media' and (storage.foldername(name))[1] = auth.uid()::text)$p$;
        execute 'drop policy if exists convert_media_delete on storage.objects';
        execute $p$create policy convert_media_delete on storage.objects for delete to authenticated
            using (bucket_id = 'convert-media' and (storage.foldername(name))[1] = auth.uid()::text)$p$;
    end if;
end $$;
