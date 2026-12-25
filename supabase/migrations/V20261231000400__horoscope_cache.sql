create table if not exists public.horoscope_cache (
    sign text primary key,
    day text not null,
    fetched_day text not null,
    source_date text not null default '',
    general text not null default '',
    business text not null default '',
    love text not null default '',
    success jsonb not null default '[]'::jsonb,
    avoid jsonb not null default '[]'::jsonb,
    stale boolean not null default false,
    fetched_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);
