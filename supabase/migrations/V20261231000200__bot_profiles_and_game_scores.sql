-- Distinguish bot profiles from humans and keep per-game/difficulty leaderboards.
alter table public.profiles add column if not exists is_bot boolean not null default false;
update public.profiles set is_bot = true
 where username = 'convert_bot' or coalesce((settings->>'isBot')::boolean, false) = true;

alter table public.room_game_scores add column if not exists kind text not null default 'all';
alter table public.room_game_scores add column if not exists difficulty text not null default 'all';
alter table public.room_game_scores drop constraint if exists room_game_scores_pkey;
alter table public.room_game_scores add constraint room_game_scores_pkey primary key (conversation_id, kind, difficulty, user_id);
