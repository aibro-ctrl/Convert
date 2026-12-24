# План миграции Convert 1.x → 2.0

## 1. Стратегия

1. **Резервная копия**: тег Git `backup/pre-modernization`, дамп БД и bucket’а Storage.
2. **Параллельная установка**: новый backend и клиенты разворачиваются рядом со старой версией; старые данные не перезаписываются.
3. **Импорт данных** из KV-таблицы `kv_store_b0f1e6d5` в реляционную схему по правилам ниже. Статус: ETL-скрипт `scripts/migrate-legacy.mjs` реализован и покрыт тестом на синтетической KV-таблице; на реальных данных 1.x он ещё не запускался. Перед запуском убедитесь, что старые пользователи `auth.users` уже присутствуют в целевой БД (пароли и сессии переносятся вместе с `auth.users`, ETL создаёт только `profiles` и прикладные таблицы). Запуск:

```bash
DATABASE_URL=postgres://... npm run migrate:legacy -- --dry-run
DATABASE_URL=postgres://... npm run migrate:legacy
```

При необходимости копирования медиа задайте `LEGACY_SUPABASE_URL`, `LEGACY_SERVICE_ROLE_KEY`, `TARGET_SUPABASE_URL`, `TARGET_SERVICE_ROLE_KEY` (bucket’ы по умолчанию `make-b0f1e6d5-uploads` → `convert-media`; переопределяются `LEGACY_STORAGE_BUCKET`/`TARGET_STORAGE_BUCKET`). Скрипт идемпотентен, выполняет импорт в одной транзакции, в `--dry-run` откатывает изменения и выводит отчёт с предупреждениями (конфликты username/email, пропущенные сиротские сообщения, неизвестные достижения, ошибки медиа).
4. **Переключение Web** на `/api/v1` без изменения UI.
5. **Проверка** сценариев из ТЗ, затем вывод старой Edge Function из эксплуатации.

Откат: остановить новый backend, вернуть DNS/старый compose-проект, восстановить дамп БД (см. [BACKUP.md](BACKUP.md)).

## 2. Порядок миграции данных

| Шаг | Источник KV | Назначение PostgreSQL | Правила |
|---|---|---|---|
| 1 | `user:{id}` | `profiles` | `status/last_activity` → `last_seen_at`; `ban_until → banned_until`; `mute_until|muted_until → muted_until`; `avatar|avatar_url → avatar_url`; `privacySettings → privacy_*` + `settings`; `deleted → deleted_at` |
| 2 | `username:{lower}` | — | Проверяется уникальность `lower(username)`; конфликты получают суффикс `_legacy_N` |
| 3 | `friendships` (из `user.friends[]`) | `friendships` | Только взаимные связи, `status='accepted'`; дубликаты схлопываются |
| 4 | `user.blocked_users[]` | `blocked_users` | Взаимные блокировки сохраняются как две строки |
| 5 | `room:{id}` type `public|private` | `conversations`, `conversation_members` | `created_by` → owner; остальные участники → member; `🔒 Азкабан` не переносится как чат (забаненные получают `banned_until`) |
| 6 | `room:{id}` type `dm` | `conversations type=direct` | Слияние с `dm:{min}:{max}`: приоритет у `dm:*`, чтобы не дублировать переписку |
| 7 | `dm:{id}` | `conversations type=direct` | `direct_key = least:greatest`; `dm_hidden` не учитывается |
| 8 | `message:{id}` | `messages`, `message_reactions`, `message_reads` | `id` сохраняется; `room_id` → `conversation_id`; `content` переносится как есть (legacy-шифртекст читается клиентом); `deleted` → `deleted_at`; `reactions` разворачиваются в строки |
| 9 | `room_messages:*`, `dm_messages:*` | — | Используются для восстановления порядка при равных timestamp; порядок обеспечивается `created_at`, при необходимости добавляется монотонный сдвиг в миллисекундах |
| 10 | `poll:{id}`, `poll_message:*` | `polls`, `poll_options`, `poll_votes` | `anonymous` сохраняется; для анонимных `poll_votes.user_id` заменяется на детерминированный UUID из `poll+user` (голос сохраняется, автор скрыт) |
| 11 | `notification:{...}` | `notifications` | Только неудалённые, последние 100 на пользователя; `dm_id` → `conversation_id` |
| 12 | `friend_request:{from}:{to}` | `friendships status=pending` | Только `pending`; встречные заявки → `accepted` |
| 13 | `achievements:{user}` | `user_achievements` | Неизвестные ID достижений пропускаются с логом |
| 14 | `activity_streak:{user}` | `user_activity_streaks` | Прямой перенос |
| 15 | Storage `make-b0f1e6d5-uploads/{userId}/...` | bucket `convert-media/{userId}/...` | Копирование объектов; ссылки в сообщениях (`/storage/v1/object/sign/...`) переписываются на новый домен через legacy-прокси |

## 3. Совместимость API

| Старый вызов (`src/utils/api.ts`) | Новый backend |
|---|---|
| `POST /auth/signup` | `POST /api/v1/auth/register` |
| `POST /auth/signin` | `POST /api/v1/auth/login` |
| `GET /auth/me` | `GET /api/v1/auth/me` |
| `POST /auth/refresh` | `POST /api/v1/auth/refresh` |
| `GET /rooms` | `GET /api/v1/conversations` |
| `POST /messages` | `POST /api/v1/conversations/{id}/messages` |
| `GET /messages/{roomId}` | `GET /api/v1/conversations/{id}/messages` |
| `POST /dm/create` | `POST /api/v1/conversations` `{type:"direct", memberId}` |
| `GET /dm/list` | `GET /api/v1/conversations?type=direct` |
| `POST /storage/upload` | `POST /api/v1/files` |
| `GET /notifications` | `GET /api/v1/notifications` |
| `/achievements/*` | `/api/v1/achievements/*` |

Адаптер `src/utils/api.ts` сохраняет имена методов и форму ответов, поэтому компоненты UI не переписываются.

## 4. Изменения поведения, согласованные с требованиями безопасности

- «Азкабан» как отдельная комната не переносится: бан — это ограничение аккаунта, а не чат.
- Псевдо-E2EE отключено для новых сообщений; старые расшифровываются ключом версии 1 только на чтение.
- Удалённые пользователи и сообщения остаются в БД с `deleted_at` для аудита и восстанавливаются администратором.
- Пароли, JWT и сервисные ключи не выводятся в логи.

## 5. Чек-лист миграции

- [ ] Сделать дамп `kv_store_b0f1e6d5` и скопировать bucket.
- [ ] Развернуть 2.0 на новом поддомене (`install.sh`).
- [ ] Реализовать и запустить ETL `scripts/migrate-legacy.mjs` (после реализации; см. PROGRESS.md) и проверить отчёт (количество users/rooms/messages).
- [ ] Проверить вход старым пользователем, историю личных и групповых чатов, реакции, опросы.
- [ ] Переключить Web на новый API, проверить все вкладки.
- [ ] Проверить звонки Android ↔ Web ↔ Windows.
- [ ] Включить бэкапы и проверить восстановление на тестовом стенде.
- [ ] Переключить DNS, отключить старую Edge Function.
- [ ] Удалить legacy-данные не раньше чем через 30 дней.

## 6. Риски

| Риск | Митигация |
|---|---|
| Конфликт username/email | Суффикс `_legacy_N`, лог конфликтов, ручное разрешение администратором |
| Потеря порядка сообщений | Сортировка по `created_at`, корректировка равных меток |
| Старые зашифрованные сообщения | Поддержка чтения формата `v1`; новые сообщения — plaintext |
| Ссылки на старые файлы | Проксирование `/storage/v1/object/sign/...` на старый Storage до завершения копирования |
| Двойные DM | Слияние по паре участников, приоритет `dm:*` |
