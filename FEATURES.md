# Инвентаризация функций Convert

Легенда: **Сохранено** — перенесено в Convert 2.0; **Исправлено** — перенесено с исправлением; **Не перенесено** — отсутствует в 2.0 (причина указана).

> Редизайн интерфейса (см. [DESIGN_SYSTEM.md](DESIGN_SYSTEM.md)): на Web и в Compose добавлены тёмная/светлая/системная темы, единые токены, рейка навигации, фильтры чатов, закрепление, архив, черновики, контекстные меню, панель информации (медиа/файлы/ссылки/голосовые/участники), поиск людей и сообщений, настройки из 12 разделов, предпочитаемые устройства звонков, управление устройствами. Серверные поля: `isPinned`, `isArchived`, `draft`; endpoint'ы `PATCH /conversations/{id}/preferences`, `GET/DELETE /devices`. В Compose те же темы и настройки реализованы в `Theme.kt`/`App.kt`; часть разделов Web-настроек (язык, звук, системные уведомления браузера) в Compose отсутствует, так как платформенные аналоги отличаются.

## 1. Аутентификация и аккаунт

| Функция | Где в 1.x | Зависимости | Работала | Судьба в 2.0 |
|---|---|---|---|---|
| Регистрация email + пароль + username | `Login.tsx`, `Register.tsx`, `AuthContext`, `server/auth.tsx:signup` | GoTrue, KV | Да | Исправлено: `POST /api/v1/auth/register`, advisory-lock для первого администратора |
| Вход | `AuthContext.signin` | GoTrue | Да | Сохранено: `/auth/login` |
| Выход | `AuthContext.signout` | `/auth/signout` | Да | Сохранено: `/auth/logout` |
| Обновление JWT | `fetchAPI`, `AuthContext.refreshAuthToken` | refresh token | Да | Сохранено: `/auth/refresh` |
| Автопродление сессии | `AuthContext` | localStorage | Частично | Исправлено: refresh по 401, WebSocket-переподключение |
| Восстановление пароля | `Login.tsx:49`, `ResetPassword.tsx` | отсутствующие методы клиента | **Нет** | Исправлено: `/auth/recover`, `/auth/reset-password` через GoTrue |
| Подтверждение email | — | GoTrue | Нет | Поддерживается настройкой Supabase; экран статуса в клиентах |
| Смена пароля | `ProfileSettings` | `/profile/change-password` | Да | Сохранено: `/auth/change-password` |
| Смена email | `ProfileSettings` | `/profile/change-email` | Да | Сохранено: `/auth/change-email` |
| Профиль (имя, пол, возраст, интересы, приватность) | `ProfileSettings`, `UserProfile` | `/profile` | Да | Сохранено: `PATCH /users/me`, `privacy_*` |
| Аватар | `ProfileSettings`, `/profile/avatar` | Storage | Да | Сохранено: `POST /users/me/avatar`, приватный bucket + signed URL |
| Статус online/offline, последняя активность | `AuthContext`, `/heartbeat`, `/auth/activity` | polling | Да | Сохранено: `last_seen_at`, `/auth/activity`, WebSocket presence, настройка приватности |
| Поиск пользователей | `UserProfile`, `/users/search` | KV | Да, с утечкой email | Исправлено: без email для обычных пользователей |
| Блокировка пользователей | `UserProfile` (обработчики без UI), `/users/:id/block` | KV | API да, UI нет | Сохранено API + UI в новых клиентах |
| Друзья и заявки | `UserProfile`, `NotificationsPanel` | `/friend-requests`, `/users/:id/friend` | Да | Сохранено: `friendships`, `/friends/*` |
| Роли (user/vip/moderator/admin) | `UserProfile`, `/users/:id/role` | KV | Да | Сохранено: `PATCH /admin/users/:id/role` |
| Бан/разбан, мут/размут | `UserProfile`, `/users/:id/ban|mute` | KV, «Азкабан» | Да, с багами | Сохранено: `banned_until`, `muted_until`, проверки на сервере |
| Удаление пользователя | `DevPanel` (не подключён) | `/users/:id/permanent` | API да | Сохранено: `DELETE /admin/users/:id` только admin |
| Достижения (39 штук, включая игры и тамагочи) | `AchievementsPanel`, `achievementTracker`, `/achievements/*` | KV | Частично (stats — заглушка) | Сохранено и расширено: `user_achievements`, `user_activity_streaks`, серверный расчёт прогресса по сообщениям, играм, питомцу, боям и сериям; API `/achievements`, уведомления о новых |

## 2. Чаты

| Функция | Где | Работала | Судьба |
|---|---|---|---|
| Публичные и приватные комнаты | `RoomList`, `rooms.tsx` | Да, join без проверки | Исправлено: `conversations.type`, вступление в public, приватные — только по приглашению |
| Групповые чаты | `RoomList` (private) | Да | Сохранено и расширено: участники, роли owner/admin/moderator/member |
| Личные сообщения | `DirectMessagesList`, `DirectMessageChat`, `direct_messages.tsx` | Да, две системы | Исправлено: единые `conversations type=direct`, адаптер `/dm/*` сохранён |
| Создание группы | `RoomList` | Да | Сохранено: `POST /conversations` с `memberIds` |
| Управление участниками | `RoomManagement` | Добавление — да; удаление — заглушка | Исправлено: добавить/удалить/сменить роль |
| Переименование комнаты | `RoomManagement` | **Заглушка** | Исправлено: `PATCH /conversations/:id` |
| Удаление комнаты | `RoomList`, `ChatRoom` | Да, но каскад не работал | Исправлено: мягкое удаление + каскад в БД |
| Выход из комнаты | `ChatRoom` | Да | Сохранено: `POST /conversations/:id/leave` |
| Избранное | `MessageBubble`, `roomsAPI.getOrCreateFavorites` | Да | Сохранено: `is_favorites` |
| «Азкабан» для забаненных | `RoomList`, `ChatRoom`, `auth.tsx` | Да, с дублями | Заменено: забаненный не может писать в обычные чаты; отдельная комната не создаётся |
| Непрочитанные/упоминания/реакции | `App.tsx`, `rooms.tsx` | Да, не сбрасывались | Исправлено: `last_read_at`, `message_reads`, серверные счётчики |
| Индикатор набора текста | — | Нет | Новое: WebSocket `typing` |
| Поиск по переписке | `ChatRoom` | Нет для шифрованного текста | Исправлено: `GET /conversations/:id/messages/search`, trigram-индекс |
| Синхронизация между устройствами | — | Нет | Новое: общий backend + WebSocket + идемпотентные `client_id` |

## 3. Сообщения

| Функция | Где | Работала | Судьба |
|---|---|---|---|
| Текст | `MessageInput`, `messages.tsx` | Да | Сохранено |
| Ответы (reply) | `MessageBubble`, `ChatRoom` | Да, превью показывало шифртекст | Исправлено: `reply_to_id`, развёрнутое превью |
| Редактирование | `MessageBubble` | Да | Сохранено: автор, `edited_at` |
| Удаление | `MessageBubble` | Да, каскад не работал | Исправлено: автор или модератор, мягкое удаление |
| Пересылка | `ForwardMessagesDialog` | Только комнаты, опросы ломались | Сохранено и расширено: `POST /messages/:id/forward`, любые чаты и несколько получателей |
| Реакции | `MessageBubble`, `/messages/:id/react` | Да, без проверки членства | Исправлено: `message_reactions`, проверка членства |
| Закрепление | `ChatRoom`, `RoomManagement` | Да | Сохранено: `pinned_messages`, `pinned_message_id` |
| Опросы | `PollMessage`, `MessageInput`, `messages.tsx` | Да, «анонимные» не анонимны | Сохранено: `polls/poll_options/poll_votes`; анонимность скрывает авторов от клиентов |
| Упоминания `@username`, `@admin`, `@moder` | `MessageInput`, `messages.tsx` | Да | Сохранено: серверный парсинг, уведомления |
| Реакции/просмотры/статусы прочтения | `/mark-read` | Частично | Исправлено: `POST /conversations/:id/read`, `message_reads` |
| Шифрование сообщений | `sessionCrypto.ts` | Обфускация с общим ключом | Новые приватные и групповые сообщения (включая федеративные) шифруются per-device конвертами `convert.e2ee.v1`; без plaintext-fallback, вложения AES-256-GCM; старые сообщения читаются legacy-ключом; независимый криптоаудит не проводился |

## 4. Медиа и файлы

| Функция | Где | Работала | Судьба |
|---|---|---|---|
| Изображения, видео, аудио, документы | `MessageInput`, `/storage/upload` | Изображения/видео/аудио — да, документы ограничены | Сохранено и расширено: `POST /files`, до 50 МБ, MIME allowlist, приватный bucket |
| Голосовые сообщения | `MessageInput` | Да | Сохранено: тип `voice` |
| Видео-кружки | `MessageInput` | Да, переключение камеры ломало запись | Сохранено как `video_note`: мгновенная остановка записи, MIME webm/mp4, превью первого кадра, воспроизведение по клику, прогресс загрузки; переключение камеры проверено не на всех мобильных браузерах |
| Прогресс загрузки | `MessageInput` | Частично | Реализован реальный процент загрузки (XHR `upload.onprogress`) в Web и прогресс в Compose; отмена/докачка не реализованы |
| Предпросмотр | `MessageBubble`, `VideoPlayer`, `SimpleAudioPlayer` | Да | Сохранено, signed URL вместо публичного |
| Удаление файлов | `storage.tsx:deleteFile` | Только старый аватар | Сохранено: очистка при удалении вложения |

## 5. Уведомления

| Функция | Где | Работала | Судьба |
|---|---|---|---|
| Уведомления в приложении | `NotificationsPanel`, `NotificationToast` | Да, mark-as-read не вызывался | Исправлено: `notifications`, `POST /notifications/:id/read` |
| Заявки в друзья | `user_notifications`, `friend_request:*` | Да | Сохранено: `friendships`, уведомления |
| Упоминания | `messages.tsx` | Да | Сохранено |
| Push Android | — | Нет | Новое: FCM (требует `google-services.json` владельца) |
| Уведомления Windows | — | Нет | Новое: системный трей + нативные уведомления |
| Web Notifications | — | Нет | Новое: Notification API при разрешении |
| Настройки/отключение чата | — | Нет | Новое: `conversation_members.muted`, `settings.notifications` |
| Входящий звонок | — | Нет | Новое: WebSocket + локальные/системные уведомления |

## 6. Звонки (новое)

Аудио 1:1, видео 1:1, групповые звонки, mute, камера, переключение камеры Android, выбор устройств Windows/Web, принять/отклонить/завершить, восстановление соединения, обработка отсутствия разрешений, освобождение ресурсов. Реализация: LiveKit + TURN, токены выдаёт backend после проверки членства. Подробно — [ARCHITECTURE.md](ARCHITECTURE.md).

## 7. Администрирование и служебное

| Функция | Судьба |
|---|---|
| DevPanel со списком/удалением пользователей | Заменено защищёнными admin-endpoint’ами; неавторизованные `/auth/list-users` и `/auth/delete-user/:email` удалены |
| Health-check | Сохранено: `/health` и `/api/v1/health` |
| Очистка данных администратором | `POST /api/v1/admin/maintenance/clear-messages` с подтверждением и только admin |
| Кэш API | Сохранён в web, дополнен WebSocket-инвалидацией |
| Пять тем оформления | Сохранены без изменения визуального стиля |
| Быстрое исправление раскладки | Сохранено |


## 8. Помощник комнаты, игры, тамагочи и обновления (новое в 2.0)

| Функция | Статус | Примечания |
|---|---|---|
| Меню помощника у скрепки | Реализовано | Иконка робота; управление комнатой в `…`; полное отключение помощника мастер-переключателем |
| Игры (анаграммы, викторина, «Крокодил») | Реализовано | Правила из `/bot/games.py`: раунды, подсказки, таймауты, очки, лидеры, стоп; сообщения в чат |
| Тамагочи | Реализовано | Раздел «Настройки → Тамагочи»: уход, кулдауны, болезни, отпуск, бонус, уровни, бои, рейтинг; карточка питомца в профилях |
| Гороскоп | Реализовано | ignio/1001goroskop/mail.ru fallback, суточный кэш, блоки ✨/💰/❤️/🍀/🔢 |
| Дни рождения, капча, Тайный Санта | Реализовано | Поздравления в «Конфиденциальности», капча блокирует отправку, Санта без самовыбора |
| Рейтинг игр и питомцев в чате | Реализовано | Широкие центрированные блоки по абзацам |
| Достижения за игры/тамагочи | Реализовано | 11 новых достижений с серверным прогрессом и проверкой разблокировки |
| Обновления приложений | Реализовано | `/api/v1/app/updates`, Web `/version.json`, Compose-диалог; тихая установка Windows не реализована |
| Zero-downtime деплой | Реализовано | HAProxy-слоты, drain, атомарная замена web; проверено 183/183 запросов 200 |
