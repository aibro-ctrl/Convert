# API Convert 2.0

Базовый URL: `https://chat.example.com/api/v1` (локально `http://localhost:8080/api/v1`).
Формат: JSON (кроме загрузки файлов — `multipart/form-data`). Ошибки: `{"error":"...","code":"..."}`.

## Аутентификация

Все защищённые запросы: `Authorization: Bearer <access_token>` (JWT Supabase Auth). Токен проверяется через GoTrue, профиль загружается из `profiles`. Время жизни access token — 1 час; `refreshToken` меняется через `/auth/refresh` (автоматически в клиентах).

| Метод | Путь | Описание |
|---|---|---|
| POST | `/auth/register` | `{email,password,username,displayName?}`. Пароль 8–128, username `[A-Za-z0-9_.-]{3,32}`. Первый профиль в пустой БД получает роль `admin` (serialized advisory lock). Если подтверждение email включено, `accessToken=""`, `emailConfirmationRequired=true`. |
| POST | `/auth/login` | `{identifier,password}` → `{user,accessToken,refreshToken,expiresIn}`. `identifier` — email или имя пользователя (username резолвится в email на сервере, клиенту email не раскрывается); поле `email` по-прежнему принимается для совместимости. Неверные данные — 401 `INVALID_CREDENTIALS`/400 с понятным текстом. |
| GET | `/auth/check-username?username=` | `{available,valid}` — доступность имени при регистрации (формат `[A-Za-z0-9_.-]{3,32}`). Rate limit группы `auth`. |
| POST | `/auth/refresh` | `{refreshToken}` или `{refresh_token}` → новая пара токенов |
| POST | `/auth/logout` | Отзывает сессию GoTrue, помечает offline |
| GET | `/auth/me` | Текущий профиль `{user}` (email включён) |
| POST | `/auth/activity` | Обновляет `last_seen_at` |
| POST | `/auth/recover` | `{email}` — инициирует письмо сброса (всегда 200) |
| POST | `/auth/reset-password` | `{accessToken,newPassword}` — токен из recovery-ссылки |
| POST | `/auth/change-password` | `{currentPassword,newPassword}` |
| POST | `/auth/change-email` | `{newEmail,password}` |

## Пользователи, друзья, блокировки

| Метод | Путь | Описание |
|---|---|---|
| GET | `/users/search?q=` | Поиск по username/displayName, до 30, без email, исключает заблокированных |
| GET | `/users/{id}` | Публичный профиль; email только для себя/администратора |
| PATCH | `/users/me` | `{displayName?,statusText?,avatarUrl?,privacyLastSeen?,privacyReadReceipts?,privacyProfile?,settings?}` |
| POST | `/users/me/avatar` | multipart `file` (JPEG/PNG/GIF/WebP ≤ 5 МБ); сохраняется `media://bucket/path` |
| GET | `/users/me/blocked` | Список заблокированных |
| POST/DELETE | `/users/{id}/block` | Блокировка / разблокировка (удаляет дружбу) |
| GET | `/users/friends` | `{friends:[User]}` |
| DELETE | `/users/friends/{id}` | Удалить из друзей |
| GET | `/friends/requests` | Входящие заявки `{requests:[User]}` |
| POST | `/friends/requests/{id}` | Отправить заявку (встречная принимается автоматически) |
| POST | `/friends/requests/{id}/accept` / `reject` | Решение по заявке |
| GET | `/devices` | Устройства текущего пользователя `{devices:[{id,platform,deviceName,hasPushToken,lastSeenAt,createdAt}]}` |
| POST | `/devices` | `{platform:"android"|"windows"|"web",deviceName?,pushToken?}` |
| DELETE | `/devices/{id}` | Удалить своё устройство (и его push-токен); чужие устройства недоступны |
| POST | `/achievements/progress` | `{achievementId,increment}` — только для себя, whitelist ID |
| POST | `/achievements/unlock` | `{achievementId}` → `{achievement,newUnlock}` |
| GET | `/achievements/stats` | Реальная статистика сообщений |
| POST | `/achievements/activity` | Обновить streak |
| GET | `/achievements/me` | `{userId,achievements,lastUpdated}` |

## Чаты

Типы: `direct`, `group`, `public`, `private`. В объекте `Conversation`: `id,type,name,description,avatarUrl,createdBy,createdAt,updatedAt,lastMessageAt,lastMessage,unreadCount,mentionsCount,members[],memberIds[],pinnedMessageId,pinnedMessageIds[],isFavorites,isMuted,isPinned,isArchived,pinnedAt,archivedAt,draft,lastReadAt,lastReadMessageId,otherUser,joined`. Закреплённые чаты идут первыми (`order by isPinned desc, pinnedAt desc, lastMessageAt desc`).

| Метод | Путь | Описание |
|---|---|---|
| GET | `/conversations?type=` | Чаты пользователя + публичные комнаты (`joined=false`), до 200 |
| POST | `/conversations` | `{type, name?, description?, memberId?, memberIds?}`. `direct` — `memberId`; `group` — `name` + участники; `public` — только admin |
| POST | `/conversations/favorites` | Получить/создать личное «Избранное» |
| GET | `/conversations/{id}` | Чат (членство обязательно) |
| PATCH | `/conversations/{id}` | `{name?,description?,avatarUrl?}` — owner/admin/moderator |
| DELETE | `/conversations/{id}` | Direct — скрыть у себя; иначе owner/admin, public — admin/moderator |
| DELETE | `/conversations/{id}/messages` | Очистить историю (owner/admin/moderator) |
| POST | `/conversations/{id}/join` | Только `public`; для private/group/direct — 403 |
| POST | `/conversations/{id}/leave` | Выход; владелец передаёт роль или чат удаляется |
| POST | `/conversations/{id}/members` | `{userIds:[...]}` — owner/admin/moderator |
| DELETE | `/conversations/{id}/members/{userId}` | Удалить участника (не owner) |
| PATCH | `/conversations/{id}/members/{userId}` | `{role:"admin"|"moderator"|"member"}` |
| POST | `/conversations/{id}/read` | `{messageId?}` — отмечает прочитанным до сообщения, возвращает `unreadCount` |
| POST | `/conversations/{id}/mute` | `{muted:boolean}` |
| PATCH | `/conversations/{id}/preferences` | `{pinned?,archived?,draft?}` — личные настройки чата для вызывающего: закрепление, архив, черновик (до 4000 символов). Закрепление снимает архив и наоборот; `draft:""` очищает черновик. Другие участники этих полей не видят. Возвращает `{conversation}`. |
| GET | `/conversations/{id}/pins` | Закреплённые сообщения |
| POST | `/conversations/{id}/pin` | `{messageId}` — глобальные admin/moderator/vip или роли чата |
| DELETE | `/conversations/{id}/pin[/{messageId}]` | Открепить одно/все |

## Сообщения, реакции, опросы

`Message`: `id,conversationId,senderId,senderUsername,senderDisplayName,senderAvatarUrl,content,type,replyToId,replyToPreview,forwardedFromId,forwarded,mentions[],reactions{emoji:[userId]},attachments[],poll,readBy[],createdAt,editedAt,clientId,deleted`.

| Метод | Путь | Описание |
|---|---|---|
| GET | `/conversations/{id}/messages?limit=50&before=<messageId>` | Keyset-пагинация, `limit` 1..100, ответ `{messages,hasMore,nextBefore}` |
| POST | `/conversations/{id}/messages` | `{clientId,content,type?,replyToId?,attachmentIds?,metadata?}`. `clientId` обязателен; повтор возвращает существующее сообщение. Типы: `text,audio,video,voice,image,file,poll` |
| PATCH | `/messages/{id}` | `{content}` — только автор, не в муте |
| DELETE | `/messages/{id}` | Автор, глобальный admin/moderator или owner/admin/moderator чата |
| POST | `/messages/{id}/reactions` | `{emoji}` (1..32 символа), идемпотентно |
| DELETE | `/messages/{id}/reactions/{emoji}` | Снять реакцию |
| POST | `/messages/{id}/forward` | `{conversationIds:[...]}` до 20 чатов; копирует вложения и опрос |
| GET | `/conversations/{id}/messages/search?q=` | Поиск (q ≥ 2), проверка членства |
| POST | `/conversations/{id}/polls` | `{question,options[2..10],anonymous}` — возвращает сообщение |
| GET | `/polls/{messageId}` | Результаты; для анонимных `voters=[]`, `createdBy=null` |
| POST | `/polls/{messageId}/vote` | `{optionIndex}`; один голос; для анонимных `user_id` не сохраняется |

`POST /conversations/{id}/messages` с `type:"poll"` также принимает JSON `{question,options,anonymous}` в `content` (совместимость со старым Web-адаптером).

## Файлы

| Метод | Путь | Описание |
|---|---|---|
| POST | `/files` | multipart `file` ≤ 50 МБ. Allowlist MIME (изображения без SVG, видео, аудио, PDF, txt, zip, doc/docx/xlsx/pptx, octet-stream). Ответ: `{id,url,path,fileName,contentType,sizeBytes,attachment}` |
| GET | `/files/{id}` | Метаданные и свежий signed URL; доступно загрузившему или участнику чата с вложением |
| GET | `/api/v1/media/{bucket}/{path}?expires=&signature=` | Проксирование файла по HMAC-подписи (TTL 6 часов), без пользовательского JWT |

## Уведомления

| Метод | Путь | Описание |
|---|---|---|
| GET | `/notifications` | Последние 100 + `unread` |
| POST | `/notifications/{id}/read` | Отметить одно |
| POST | `/notifications/read-all` | Отметить все |
| DELETE | `/notifications/{id}` | Скрыть |

Типы: `mention`, `friend_request`, `friend_accepted`, `room_invite`, `incoming_call`.

## Звонки (LiveKit)

| Метод | Путь | Описание |
|---|---|---|
| POST | `/conversations/{id}/calls` | `{kind:"audio"|"video"}` → `{call,token}` (инициатор сразу получает LiveKit JWT). Если звонок уже идёт — подключение к нему участника |
| GET | `/calls/incoming` | Входящие звонки (`status=ringing`, участник `invited`) |
| GET | `/calls/{id}` | Состояние звонка (членство в чате) |
| POST | `/calls/{id}/accept` | Принять → `{call,token}` |
| POST | `/calls/{id}/decline` | Отклонить; если никто не присоединился — звонок завершается |
| POST | `/calls/{id}/leave` | Выйти; если не осталось участников — завершить |
| POST | `/calls/{id}/end` | Завершить звонок |
| POST | `/calls/{id}/token` | Получить/обновить токен для активного звонка |
| GET | `/calls/history?conversationId=` | Последние 30 звонков чата |

LiveKit JWT: HS256, `iss=LIVEKIT_API_KEY`, `sub=userId`, `video={roomJoin:true, room:<roomName>, canPublish:true, canSubscribe:true, canPublishData:true}`, TTL 900 секунд. Комната генерируется сервером и не может быть выбрана клиентом.

## Realtime WebSocket

`wss://chat.example.com/api/v1/ws`

1. Клиент открывает соединение и первым текстовым кадром отправляет `{"type":"auth","token":"<access_token>"}` (не в URL — токен не попадает в логи). В течение 10 секунд иначе соединение закрывается.
2. Сервер отвечает `{"type":"hello","payload":{"userId":"...","online":[...]}}`.
3. Клиент может отправлять `{"type":"ping"}`, `{"type":"typing","conversationId":"...","typing":true}`, `{"type":"presence"}`. Typing проверяется на членство.
4. Сервер рассылает события `{type,payload,conversationId,createdAt}`:

| Событие | Payload |
|---|---|
| `message.created`, `message.updated` | полный `Message` |
| `message.deleted` | `{id,conversationId}` |
| `message.reaction` | `{messageId,conversationId,emoji,userId,added}` |
| `message.read` | `{conversationId,userId,messageId?}` |
| `messages.cleared` | `{conversationId?,count}` |
| `conversation.created`, `conversation.updated` | полный `Conversation` |
| `conversation.deleted`, `conversation.left`, `conversation.member_removed` | идентификаторы |
| `call.incoming`, `call.accepted`, `call.declined`, `call.updated`, `call.ended`, `call.participant_left` | `Call` |
| `typing` | `{conversationId,userId,typing}` |
| `presence` | `{userId,online}` |
| `notification.created`, `friend.accepted`, `friend.rejected`, `user.updated` | уведомление/пользователь |

При разрыве WebSocket клиенты переподключаются с backoff 1→3→8→20 с и перечитывают состояние через REST (polling-резерв).

## Административные операции

Только роль `admin` (иначе 403):

| Метод | Путь | Описание |
|---|---|---|
| GET | `/admin/users` | До 500 профилей с email |
| PATCH | `/admin/users/{id}/role` | `{role}`; нельзя менять свою роль и снять последнего admin |
| POST | `/admin/users/{id}/ban` | `{hours?,reason?}`; `hours=null` — бессрочно; нельзя банить admin; модератор не может банить moderator/vip |
| POST | `/admin/users/{id}/unban` | Снять бан |
| POST | `/admin/users/{id}/mute` | `{hours?}` 1..720, по умолчанию 24 |
| POST | `/admin/users/{id}/unmute` | Снять мут |
| DELETE | `/admin/users/{id}` | Деактивация профиля и удаление из GoTrue; нельзя удалить себя/последнего admin |
| POST | `/admin/maintenance/clear-messages` | `{confirm:true,conversationId?}` — мягко удаляет сообщения |

## Служебные

- `GET /health` и `GET /api/v1/health` → `{status:"ok",version:"2.0.0",timestamp}`.
- `GET /call` — страница звонка для WebView Android/Windows; `GET /call/livekit-client.esm.mjs` — вендоренный LiveKit Web SDK.

## Коды ошибок

`400` валидация/некорректный запрос, `401` нет/просрочен токен (`NO_TOKEN`, `INVALID_TOKEN`, `REFRESH_FAILED`), `403` нет прав (`FORBIDDEN`, `BANNED`, `MUTED`, `SIGNED_URL_INVALID`), `404` не найдено, `409` конфликт (`ALREADY_EXISTS`, `DUPLICATE`, `CALL_ACTIVE`, `CALL_ENDED`), `410` звонок/сообщение завершено, `413` файл слишком большой, `415` недопустимый MIME, `429` rate limit, `500/502` внутренние/внешние ошибки (без деталей).

- Медиа-URL (`/api/v1/media/{bucket}/{path}`) подписываются с округлением `expires` до часовой границы, поэтому одна и та же аватарка/вложение не меняет URL при каждом опросе списка (устранено «мигание» аватаров).

## Медиа и вложения (редизайн v2.1)

- Тип сообщения `video_note` — видеосообщение-«кружок» (до 60 секунд), отображается круглым плеером; миграция `V20261223000100__video_note.sql` расширяет `messages_type_check`.
- Подписанные ссылки на медиа стабильны в пределах часа (см. `MediaUrlSigner.url`), что устраняет перезагрузку аватаров при polling.
- Голосовые (`voice`), кружки (`video_note`) и файлы (`file` / markdown `📎 [имя](url)`) в превью списка чатов, цитатах ответов, уведомлениях и панели информации показываются словами, а не ссылками.


## Помощник комнаты, игры, тамагочи и обновления

| Метод | Путь | Описание |
|---|---|---|
| GET/POST | `/bot/profile` | Настройки помощника: дата рождения, поздравления (`birthdayGreetings`) |
| GET | `/bot/horoscope?sign=` | Гороскоп по знаку или дате рождения (суточный кэш) |
| GET/POST | `/bot/game`, `/conversations/{id}/bot/game/start` | Состояние игры / запуск раунда `{kind, difficulty}` |
| POST | `/conversations/{id}/bot/game/action` | `{action:"guess"|"stop", text?}` — ответы, лидеры, стоп |
| POST | `/conversations/{id}/bot/horoscope` | Отправить гороскоп в чат |
| POST | `/conversations/{id}/bot/pet`, `/pet/rating`, `/pet/battle` | Карточка питомца, рейтинг, бой в чат |
| GET/POST | `/bot/pet`, `/bot/pet/adopt`, `/bot/pet/action`, `/bot/pet/rename` | Питомец: получить, завести, действие ухода, переименовать |
| POST | `/bot/pet/battle`, `/bot/pet/ranked` | Бой 1-на-1 / рейтинговый бой |
| GET | `/bot/pet/leaderboard` | Рейтинг питомцев |
| GET/POST | `/conversations/{id}/bot/santa` | Состояние и действия Тайного Санты (`join`/`leave`/`draw`) |
| PATCH | `/conversations/{id}/features` | Переключатели модулей комнаты (включая федеративные группы), мастер-флаг `assistant` |
| GET | `/app/updates` | Манифест обновлений приложений (`desktop/android/web version/url`) |

Достижения: `GET /achievements/me`, `GET /achievements/users/{id}`, `POST /achievements/progress`, `POST /achievements/unlock`, `GET /achievements/stats`, `POST /achievements/activity`. Сервер пересчитывает прогресс, включая игры (`room_game_scores`), тамагочи (`user_pets`, `pet_battles`), сообщения, серии и социальные действия.
