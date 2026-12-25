-- Native room modules (formerly Telegram bot features) and user bot profile/pet state.
alter table public.conversations add column if not exists features jsonb not null default '{}'::jsonb;

create table if not exists public.bot_birthday_greetings (
    user_id uuid not null references public.profiles(id) on delete cascade,
    conversation_id uuid not null references public.conversations(id) on delete cascade,
    greeted_on date not null default current_date,
    primary key (user_id, conversation_id, greeted_on)
);

create table if not exists public.user_pets (
    user_id uuid primary key references public.profiles(id) on delete cascade,
    species text not null default 'cat',
    name text not null,
    hunger integer not null default 70,
    happiness integer not null default 70,
    energy integer not null default 70,
    health integer not null default 100,
    level integer not null default 1,
    xp integer not null default 0,
    coins integer not null default 20,
    last_action_at timestamptz not null default now(),
    created_at timestamptz not null default now()
);

create table if not exists public.room_games (
    conversation_id uuid primary key references public.conversations(id) on delete cascade,
    kind text not null,
    prompt text not null,
    answer text not null,
    data jsonb not null default '{}'::jsonb,
    started_by uuid not null references public.profiles(id) on delete cascade,
    started_at timestamptz not null default now()
);

create table if not exists public.room_game_scores (
    conversation_id uuid not null references public.conversations(id) on delete cascade,
    user_id uuid not null references public.profiles(id) on delete cascade,
    points integer not null default 0,
    primary key (conversation_id, user_id)
);

create table if not exists public.santa_participants (
    conversation_id uuid not null references public.conversations(id) on delete cascade,
    user_id uuid not null references public.profiles(id) on delete cascade,
    wish text not null default '',
    assigned_to uuid references public.profiles(id) on delete set null,
    updated_at timestamptz not null default now(),
    primary key (conversation_id, user_id)
);

create table if not exists public.room_captcha (
    conversation_id uuid not null references public.conversations(id) on delete cascade,
    user_id uuid not null references public.profiles(id) on delete cascade,
    challenge text not null,
    answer text not null,
    solved_at timestamptz,
    created_at timestamptz not null default now(),
    primary key (conversation_id, user_id)
);
