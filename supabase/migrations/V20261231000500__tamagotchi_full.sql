-- Full tamagotchi state ported from the original bot (care cooldowns, illness, vacation, battles, rating).
alter table public.user_pets
    add column if not exists clean integer not null default 80,
    add column if not exists alive boolean not null default true,
    add column if not exists sick_kind text,
    add column if not exists cooldowns jsonb not null default '{}'::jsonb,
    add column if not exists last_tick_at timestamptz not null default now(),
    add column if not exists battles_won integer not null default 0,
    add column if not exists battles_losses integer not null default 0,
    add column if not exists last_battle_at timestamptz,
    add column if not exists vacation_until timestamptz,
    add column if not exists daily_day integer not null default 0,
    add column if not exists daily_streak integer not null default 0,
    add column if not exists daily_total integer not null default 0,
    add column if not exists updated_at timestamptz not null default now();

create table if not exists public.pet_battles (
    id uuid primary key default gen_random_uuid(),
    challenger_id uuid not null references public.profiles(id) on delete cascade,
    opponent_id uuid not null references public.profiles(id) on delete cascade,
    winner_id uuid references public.profiles(id) on delete set null,
    created_at timestamptz not null default now()
);
create index if not exists pet_battles_challenger_idx on public.pet_battles(challenger_id, created_at desc);
