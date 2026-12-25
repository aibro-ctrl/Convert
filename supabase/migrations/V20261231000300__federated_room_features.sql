-- Native room helper modules for federated group projections, plus bot messages in federated chats.
alter table public.federated_conversations add column if not exists features jsonb not null default '{}'::jsonb;

-- Bot feature state is keyed by a conversation/projection id that may belong to a federated
-- conversation rather than a local conversations row, so those FK constraints are too strict.
alter table public.room_games drop constraint if exists room_games_conversation_id_fkey;
alter table public.room_game_scores drop constraint if exists room_game_scores_conversation_id_fkey;
alter table public.santa_participants drop constraint if exists santa_participants_conversation_id_fkey;
alter table public.room_captcha drop constraint if exists room_captcha_conversation_id_fkey;
alter table public.bot_birthday_greetings drop constraint if exists bot_birthday_greetings_conversation_id_fkey;
