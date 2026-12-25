# Реестр ошибок и уязвимостей

Формат: `ID · серьёзность · статус · описание · доказательство · исправление`.

Статусы: **Исправлено** — код изменён и покрыт проверкой/тестом; **Частично** — основная часть исправлена, остались перечисленные ограничения; **В работе** — не завершено, отражено в PROGRESS.md; **Принято** — осознанное ограничение, задокументировано.

Примечание по частичным пунктам: BUG-26 — переключение камеры в записи кружков переведено на `applyConstraints` без остановки MediaRecorder, требуется проверка на реальном мобильном браузере; SEC-16 — Android использует EncryptedSharedPreferences, Web — IndexedDB/localStorage. BUG-11, BUG-12, BUG-20 и BUG-30 закрыты в Web-клиенте.

## Критические (безопасность и целостность данных)

| ID | Серьёзность | Статус | Проблема | Доказательство | Исправление |
|---|---|---|---|---|---|
| SEC-01 | Critical | Исправлено | Endpoint удаления пользователя без авторизации | `src/supabase/functions/server/index.tsx:354-395` | Legacy Edge Function не развёртывается; удаление только `DELETE /api/v1/admin/users/{id}` с ролью admin |
| SEC-02 | Critical | Исправлено | Список пользователей без авторизации | `index.tsx:321-351` | Удалён; административный список в `/api/v1/admin/users` |
| SEC-03 | Critical | Исправлено | Поиск по сообщениям без авторизации | `index.tsx:1465-1476` | `GET /api/v1/conversations/{id}/messages/search` проверяет членство |
| SEC-04 | Critical | Исправлено | Чтение опроса и голосование без авторизации/членства | `index.tsx:1545-1601`, `messages.tsx:792-838` | Проверка членства и бана, один голос, анонимность скрывает `user_id` |
| SEC-05 | Critical | Исправлено | Вход в приватную комнату/DM без приглашения | `rooms.tsx:212-216` | `join` разрешён только для `public`; закрытые чаты — через `conversation_members` |
| SEC-06 | Critical | Исправлено | Утечка email/полей профиля через поиск и `GET /users/:id` | `index.tsx:398-433` | Публичный DTO без email; email только самому пользователю и admin |
| SEC-07 | Critical | Исправлено | Фиктивное E2EE: общий захардкоженный ключ | `src/utils/sessionCrypto.ts:19-48` | Новые сообщения не шифруются псевдо-E2EE; legacy-сообщения читаются одноразово; документация не заявляет E2EE |
| SEC-08 | Critical | Исправлено | Секреты (URL, anon JWT) в исходниках | `src/utils/supabase/info.tsx:18-22` | Удалены fallback-значения; конфигурация только через env |
| SEC-09 | High | Исправлено | RLS отсутствует, service_role — единственный барьер | `kv_store.tsx` | Нормализованная схема + RLS-политики + column-level grants |
| SEC-10 | High | Исправлено | Пароль в `localStorage['temp_password']` | `AuthContext.tsx:197-198,239-240` | Удалено |
| SEC-11 | High | Исправлено | Достижения: запись любому пользователю без auth | `server/achievements.tsx` | Только `sub` из JWT, whitelist достижений, серверный расчёт прогресса |
| SEC-12 | High | Исправлено | Подмена/отсутствие проверки членства при реакциях, mark-read | `messages.tsx:385-469`, `index.tsx:1479-1517` | Все операции проверяют членство и бан |
| SEC-13 | High | Исправлено | CORS `*`, логи с JWT, возврат внутренних ошибок | `index.tsx:42-54, 94, 202` | CORS по allowlist, редактирование логов, обобщённые 5xx |
| SEC-14 | High | Исправлено | IDOR при `PATCH`/`DELETE` сообщений и чатов | `index.tsx:1405-1464` | Проверка автора/роли и членства в сервисном слое |
| SEC-15 | High | Исправлено | Загрузка файлов без MIME allowlist, публичные URL | `storage.tsx` | Allowlist MIME, 50 МБ, приватный bucket, signed URL, имя объекта генерируется сервером |
| SEC-16 | Medium | Частично | JWT/refresh в localStorage | `AuthContext.tsx` | Web по-прежнему использует localStorage (задокументированный риск XSS); Android — EncryptedSharedPreferences/DataStore, Desktop — файл с правами пользователя; для HTML-страницы backend отдаёт строгий Content-Security-Policy (script-src 'self', object-src 'none', base-uri/form-action 'self') |
| SEC-17 | Medium | Исправлено | rate limiting отсутствует | — | Ktor RateLimit plugin: auth 10/мин, upload 30/мин, API 300/мин на IP/пользователя |
| SEC-18 | Medium | Код готов, не проверено | Push-уведомления Android требуют FCM-ключей владельца | — | Код интеграции готов, включается при наличии `google-services.json` |

## Функциональные ошибки

| ID | Серьёзность | Статус | Проблема | Доказательство | Исправление |
|---|---|---|---|---|---|
| BUG-01 | Critical | Исправлено | Entrypoint Edge Function — hello-world | `supabase/functions/make-server-b0f1e6d5/index.ts` | Backend заменён на Ktor-сервис, развёртывается Docker Compose |
| BUG-02 | High | Исправлено | Восстановление пароля вызывает несуществующие методы | `Login.tsx:49`, `ResetPassword.tsx:71` | `authAPI.recover/resetPassword`, новые экраны через API |
| BUG-03 | High | Исправлено | `toast.warning` и `toast(...)` как функция падают | `Login.tsx:107`, `Register.tsx:91`, `NotificationsPanel.tsx:60` | `toast` сделан вызываемым, добавлен `warning`, action/duration |
| BUG-04 | High | Исправлено | Удаление DM вызывает `roomsAPI.delete` | `DirectMessagesList.tsx:195`, `UserProfile.tsx:477` | Исправлено на `dmAPI.delete` (адаптер к `/conversations`) |
| BUG-05 | High | Исправлено | `SelectItem value=""` ломает настройки профиля | `ProfileSettings.tsx:185` | Значение `none` + маппинг |
| BUG-06 | High | Исправлено | Кнопка «Написать» у друга ничего не делает | `App.tsx:440-445` | Передан `onOpenDM` |
| BUG-07 | Medium | Исправлено | Переход из уведомления открывает «Профиль» вместо «Друзья» | `App.tsx:97` | `setActiveTab('friends')` |
| BUG-08 | High | Исправлено | Непрочитанные комнаты не сбрасываются | `ChatRoom.tsx:496-497` | `markAsRead` при открытии и при новых сообщениях |
| BUG-09 | Medium | Исправлено | Уведомления не помечаются прочитанными | `NotificationsPanel.tsx` | `markAsRead`/`markAllRead` |
| BUG-10 | High | Исправлено | Поиск не находит текст (шифртекст) | `ChatRoom.tsx:825-830` | Серверный поиск по plaintext + клиентская фильтрация |
| BUG-11 | Medium | Исправлено | Превью ответа/DM показывает шифртекст | `MessageBubble.tsx`, `App.tsx` | Превью ответа, список чатов и in-app уведомления расшифровывают E2EE-конверт локально |
| BUG-12 | Medium | Исправлено | Пересылка ломает опросы, недоступна для DM | `ForwardMessagesDialog.tsx` | Опросы пересылаются открытым JSON без повторного шифрования; диалог показывает все доступные чаты, включая ЛС |
| BUG-13 | Medium | Исправлено | Анонимный опрос не анонимен | `MessageInput.tsx:405-407` | `anonymous` передаётся, результаты не содержат авторов |
| BUG-14 | High | Исправлено | Переименование комнаты и удаление участника — заглушки | `RoomManagement.tsx:64-75,129-139` | `PATCH /conversations/{id}`, `DELETE /conversations/{id}/members/{userId}` |
| BUG-15 | Medium | Исправлено | Блокировка/удаление пользователя недоступны в UI | `UserProfile.tsx:435-487` | Диалоги и кнопки добавлены |
| BUG-16 | Medium | Исправлено | Навигация из уведомления — TODO | `App.tsx`, `ChatRoom.tsx`, `NotificationsList.tsx`, `UserProfile.tsx` | Открытие чата из уведомления с прокруткой и подсветкой сообщения (`focusMessageId`, догрузка старых страниц при необходимости); клавиатурная навигация по подсказкам @username |
| BUG-17 | Medium | Исправлено | Муты не истекают (`mute_until` vs `muted_until`) | `auth.tsx:552`, `messages.tsx:12` | Единое поле `muted_until`, проверка на сервере |
| BUG-18 | High | Исправлено | Удаление комнат/DM и `clear-data` не работают | `kv_store.tsx:107-113`, `rooms.tsx:487-516` | Реляционные FK/ON DELETE, транзакции |
| BUG-19 | High | Исправлено | Две несовместимые системы DM | `rooms.tsx`, `direct_messages.tsx` | Единые `conversations type=direct`, `direct_key` |
| BUG-20 | Medium | Исправлено | `limit` не ограничен, массивы сообщений растут бесконечно | `ChatRoom.tsx`, `api.ts` | Keyset-пагинация, `limit` 1..100, кнопка «Загрузить более ранние сообщения» с сохранением позиции скролла |
| BUG-21 | Medium | Исправлено | Гонки при обновлении счётчиков и уведомлений | `messages.tsx:321-325`, `notifications.tsx:57-62` | Атомарные SQL-операции, транзакции |
| BUG-22 | Medium | Исправлено | Первый пользователь принудительно получал admin, гонка | `auth.tsx:132-155` | `pg_advisory_xact_lock`, email/username из запроса, роль admin только первому (сейчас bootstrap задаётся окружением) |
| BUG-23 | Medium | Исправлено | `getByPrefix` теряет ключи; `crypto.randomUUID` не существует | `kv_store.tsx:107`, `index.tsx:2065` | KV-код не используется в 2.0 |
| BUG-24 | Medium | Исправлено | Ошибка загрузки DM показывает пустой экран | `DirectMessagesList.tsx:209-211` | Сообщение об ошибке и кнопка повтора |
| BUG-25 | Low | Исправлено | `lang="en"`, заголовок «Convert» | `index.html` | `lang="ru"`, «Конверт — мессенджер» |
| BUG-26 | Medium | Частично | `switchCamera` ломает запись видео-кружка | `MessageInput.tsx` | Камера переключается на активной дорожке без остановки MediaRecorder: exact facingMode → ideal facingMode → deviceId следующей камеры, с проверкой фактически применённых настроек; нужна проверка на реальном мобильном браузере |
| BUG-27 | Medium | В работе | Нет подтверждения email в self-hosted по умолчанию | — | Включается `ENABLE_EMAIL_AUTOCONFIRM`/SMTP владельца; описано в INSTALL.md |
| BUG-28 | Low | Исправлено | `setLoading(true)` на каждом тике достижений | `AchievementsPanel.tsx:62` | Тихий polling |
| BUG-29 | Medium | Исправлено | Медиа-URL могут попадать в plaintext в обход «шифрования» | `messageEncryption.ts:55-58` | Псевдо-шифрование отключено для новых сообщений |
| BUG-30 | Medium | Исправлено | `setInterval`/websocket не освобождаются при размонтировании | разные компоненты | Централизованный Realtime-клиент с reconnect/cleanup; интервалы очищаются в эффектах; WebSocket используется как основной канал, polling — резерв |
| BUG-31 | Medium | Исправлено | Плашка «Новые сообщения» не исчезает после прочтения, скролл постоянно возвращает к ней | `ChatRoom.tsx` | Разделитель инициализируется один раз на комнату (`findUnreadBoundary`), не пересоздаётся на polling-обновлениях; скрывается при достижении конца/прокрутке, новые сообщения внизу сразу отмечаются прочитанными |

## Архитектурные ограничения (приняты осознанно)

| ID | Статус | Ограничение | Компенсация |
|---|---|---|---|
| LIM-01 | Частично | Независимый криптоаудит E2EE не проводился | E2EE реализовано в клиентах (X25519/Ed25519-подобные конверты, резервные копии ключей, шифрование вложений); в SECURITY.md честно указано, что независимый аудит не выполнялся |
| LIM-02 | Исправлено | Realtime-хаб Ktor работает в одном экземпляре | Добавлен `RealtimeBus` на PostgreSQL LISTEN/NOTIFY (`realtime_bus`): события реплицируются между экземплярами backend с общей БД; `/sync` остаётся durable-резервом |
| LIM-03 | Принято | TURN в docker-compose требует публичного IP и открытых портов | `install.sh` запрашивает IP и генерирует `turnserver.conf`; при отсутствии — предупреждение |
| LIM-04 | Принято | FCM/APNs требуют учётных данных владельца | Интеграция подготовлена, ключи не выдумываются |
| LIM-05 | Принято | Установщик Windows EXE/MSI собирается на Windows | GitHub Actions workflow `release.yml` собирает `jpackage`-артефакты |
