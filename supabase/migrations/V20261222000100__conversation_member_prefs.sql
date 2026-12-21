-- Per-user conversation preferences used by the redesigned clients:
-- pinned chats, archive, drafts and notification level.
alter table public.conversation_members
    add column if not exists pinned_at timestamptz,
    add column if not exists archived_at timestamptz,
    add column if not exists draft text;

create index if not exists conversation_members_pinned_idx
    on public.conversation_members (user_id, pinned_at desc) where pinned_at is not null and left_at is null;

create index if not exists conversation_members_archived_idx
    on public.conversation_members (user_id, archived_at) where archived_at is not null and left_at is null;

-- Devices/sessions list is queried by user with most recent first.
create index if not exists user_devices_user_seen_idx on public.user_devices (user_id, last_seen_at desc);
