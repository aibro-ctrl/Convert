alter table public.user_pets add column if not exists care_count integer not null default 0;
