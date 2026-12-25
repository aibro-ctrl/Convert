# База данных Convert 2.0

СУБД: PostgreSQL 15+ (в составе Supabase self-hosted `supabase/postgres:17.x`, либо managed Supabase).
Миграции: `supabase/migrations/V*.sql` (от `V20261221000100__convert_core.sql` до `V20261231000600__pet_care_count.sql`), применяются Flyway при старте backend (таблица истории `convert_schema_history`) и совместимы с Supabase CLI.

## Таблицы

| Таблица | Назначение | Ключи и ограничения |
|---|---|---|
| `profiles` | Публичный профиль, роль, бан/мут, приватность, настройки | PK `id` → `auth.users(id) ON DELETE CASCADE`; уникальные `lower(username)`, `lower(email)`; CHECK роли и приватности |
| `user_devices` | Устройства и push-токены | PK `id`; UNIQUE `(user_id, push_token)`; FK на `profiles` |
| `friendships` | Заявки и дружба | PK `(requester_id, addressee_id)`; CHECK `requester <> addressee`; `status IN (pending, accepted)` |
| `blocked_users` | Блокировки | PK `(blocker_id, blocked_id)`; CHECK не себя |
| `conversations` | Чаты всех типов (`direct/group/public/private`) | PK `id`; UNIQUE `direct_key`; CHECK: direct требует `direct_key`, group требует `name`; FK `created_by`, `pinned_message_id` |
| `conversation_members` | Участники, роли, read-state, mute, личные настройки чата | PK `(conversation_id, user_id)`; `role IN (owner,admin,moderator,member)`; `left_at` — мягкий выход; `pinned_at`, `archived_at`, `draft` — персональные для каждого участника (миграция `V20261222000100__conversation_member_prefs.sql`) |
| `messages` | Сообщения | PK `id`; UNIQUE `(sender_id, client_id) WHERE client_id IS NOT NULL`; FK `conversation_id`, `sender_id`, `reply_to_id`, `forwarded_from_id`; CHECK типа |
| `message_attachments` | Метаданные файлов | PK `id`; FK `message_id` (NULL до привязки), `uploader_id`; CHECK `size_bytes >= 0` |
| `message_reactions` | Реакции | PK `(message_id, user_id, emoji)`; CHECK длина emoji 1..32 |
| `message_reads` | Прочтения сообщений | PK `(message_id, user_id)` |
| `pinned_messages` | История закреплений | PK `(conversation_id, message_id)` |
| `polls` | Опросы (1:1 к сообщению) | PK/FK `message_id → messages ON DELETE CASCADE` |
| `poll_options` | Варианты | PK `id`; UNIQUE `(poll_id, option_index)` |
| `poll_votes` | Голоса | PK `(poll_id, voter_key)`; `user_id` **NULL для анонимных**; `voter_key` — id пользователя или необратимый UUID-хеш |
| `notifications` | Уведомления | PK `id`; FK на пользователя, автора, чат, сообщение; `read_at`, `deleted_at` |
| `call_sessions` | Звонки (сигнализация и аудит) | PK `id`; UNIQUE `room_name`; частичный UNIQUE `(conversation_id) WHERE status IN ('ringing','active')` — один активный звонок на чат |
| `call_participants` | Участники звонка | PK `(call_id, user_id)`; `state IN (invited,joined,declined,left,missed)` |
| `user_achievements` | Достижения | PK `(user_id, achievement_id)`; `progress >= 0` |
| `user_activity_streaks` | Серии активности | PK `user_id` |

## Индексы

- `messages_conversation_created_idx (conversation_id, created_at DESC) WHERE deleted_at IS NULL` — выборка страницы и last message.
- `messages_content_trgm_idx` (GIN `lower(content) gin_trgm_ops`) — поиск `ILIKE`.
- `profiles_*_trgm_idx` — поиск пользователей.
- `conversation_members_user_idx (user_id) WHERE left_at IS NULL` — список чатов.
- `notifications_user_created_idx (user_id, created_at DESC) WHERE deleted_at IS NULL`.
- `call_sessions_one_active_per_conversation_uidx`, `call_participants_user_active_idx`.
- Частичный уникальный индекс `messages_sender_client_uidx` — идемпотентность отправки.
- `conversation_members_pinned_idx (user_id, pinned_at DESC) WHERE pinned_at IS NOT NULL AND left_at IS NULL` и `conversation_members_archived_idx (user_id, archived_at) WHERE archived_at IS NOT NULL AND left_at IS NULL` — выборки закреплённых и архивных чатов.
- `user_devices_user_seen_idx (user_id, last_seen_at DESC)` — список устройств пользователя.

## RLS и права

RLS включён на всех таблицах. Функции `is_conversation_member`, `can_manage_conversation`, `is_blocked_between` объявлены `SECURITY DEFINER` и не вызывают рекурсию политик.

| Таблица | SELECT | INSERT | UPDATE | DELETE |
|---|---|---|---|---|
| `profiles` | все authenticated (только публичные колонки) | только свой id | только свой id | нет |
| `conversations` | участник или `public` | `created_by = auth.uid()` | owner/admin/moderator | нет (мягкое удаление через backend) |
| `conversation_members` | участник чата | сам в `public` | сам (read/mute/pin/archive/draft) или менеджер | сам или менеджер |
| `messages` | участник, не удалённые | `sender_id = auth.uid()` и участник | автор или менеджер | автор или менеджер |
| `message_attachments` | загрузивший или участник чата сообщения | `uploader_id = auth.uid()` | загрузивший | нет |
| `message_reactions` | участник чата сообщения | сам и участник | нет | только свою |
| `message_reads` | участник чата | сам и участник | только свою | нет |
| `pinned_messages` | участник | участник | участник | участник |
| `polls`, `poll_options`, `poll_votes` | участник чата | только `poll_votes` самим участником | только свой голос | нет |
| `notifications` | только свои | сервер (service) | только свои | только свои (через backend — мягко) |
| `call_sessions` | участник чата | сервер (service) | сервер | нет |
| `call_participants` | сам или участник чата | сервер | только свою строку | нет |
| `user_devices`, `blocked_users` | только свои | только свои | только свои | только свои |
| `friendships` | участник связи | `requester = auth.uid()` | участник | участник |
| `user_achievements`, `user_activity_streaks` | только свои | только свои | только свои | только свои |

Колоночные привилегии `profiles`: `authenticated` может читать только `id, username, display_name, avatar_url, status_text, role, last_seen_at, privacy_last_seen, privacy_profile, created_at, updated_at`; изменять — `username, display_name, avatar_url, status_text, privacy_*, settings, updated_at`. Поля `email`, `banned_until`, `muted_until`, `ban_reason` недоступны для прямого чтения/записи через PostgREST (их читает/меняет только backend).

Storage: bucket `convert-media` (private, 50 МБ). Политики `storage.objects` разрешают authenticated чтение/запись/удаление только объектов, где первый сегмент пути равен `auth.uid()`. Приложение получает файлы только через backend-прокси с HMAC-подписанными URL.

## Транзакции и целостность

- Отправка сообщения, создание опроса, привязка вложений, обновление `last_message_at` и read-state выполняются в одной транзакции.
- Повторная отправка с тем же `(sender_id, client_id)` возвращает существующее сообщение (`ON CONFLICT ... DO NOTHING` + выборка).
- Первый администратор создаётся под `pg_advisory_xact_lock`, исключая гонку двух регистраций.
- Голос в анонимном опросе хранится с `user_id = NULL` и `voter_key = UUIDv5("convert-anon-poll:<messageId>:<userId>")`. Повторное голосование блокируется уникальным ключом; восстановить автора по БД невозможно без перебора user id (хеш без соли от известного id); это сознательный компромисс для предотвращения накрутки.
- Мягкие удаления: `conversations.deleted_at`, `messages.deleted_at/deleted_by`, `notifications.deleted_at`, `profiles.deleted_at`. Физическое удаление профиля администратором удаляет его из GoTrue, а профиль переименовывается и помечается удалённым (FK сохраняют историю).
- `PRAGMA foreign_keys` не применяется (PostgreSQL), все FK проверяются СУБД.

## Миграция 1.x → 2.0

Старая таблица `kv_store_b0f1e6d5` не используется новым backend. Порядок переноса данных и соответствие ключей описаны в [MIGRATION.md](MIGRATION.md). Для миграции нужен отдельный ETL-скрипт (см. PROGRESS.md): он не запускается автоматически, чтобы не перезаписать данные при повторной установке.

## Проверка RLS

```sql
-- от имени authenticated с JWT конкретного пользователя
set local role authenticated;
select set_config('request.jwt.claim.sub', '<user-uuid>', true);
select count(*) from conversations; -- только чаты, где пользователь участник, плюс public
select count(*) from messages;      -- только сообщения доступных чатов
select email from profiles;         -- ERROR: permission denied
```

Эти проверки автоматизированы в `backend/src/test/kotlin/.../BackendIntegrationTest.kt` (embedded PostgreSQL, роли `authenticated`/`anon`, `auth.uid()`).


## Дополнительные таблицы 2.0 (миграции 24–31 декабря)

| Таблица / поле | Назначение |
|---|---|
| `e2ee_device_keys`, `e2ee_key_history`, `e2ee_backups` (миграция `V20261225000100`) | Каталог публичных ключей устройств, история смены, зашифрованный бэкап |
| `federated_conversations`, `federated_members_json`/`features`, `federated_messages` | Федеративные личные чаты и группы, модули комнаты и сообщения |
| `federation_inbox`, `federation_outbox`, `federation_envelopes` | Идемпотентная доставка конвертов, durable outbox и дедупликация |
| `realtime_bus` | PostgreSQL LISTEN/NOTIFY для realtime между экземплярами backend |
| `conversations.features`, `profiles.is_bot` | Модули помощника комнаты и флаг бот-профиля |
| `room_games`, `room_game_scores` | Активные игровые раунды и очки по `(conversation_id, kind, difficulty, user_id)` |
| `user_pets`, `pet_battles` | Питомцы (включая `care_count` из `V20261231000600`), бои и рейтинг |
| `horoscope_cache` | Суточный кэш гороскопа по знаку |
| `santa_participants`, `room_captcha`, `bot_birthday_greetings` | Тайный Санта, капча комнаты, поздравления с ДНР |
| `call_e2ee_keys` | Обёрнутые под устройства ключи E2EE звонков |
| `federated_friendships`, `federated_message_reactions` | Федеративные друзья и реакции |
