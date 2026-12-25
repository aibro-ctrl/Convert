# Архитектура Convert 2.0

## 1. Цели и принципы

- Единый backend и единые данные для Web, Android и Windows.
- Kotlin Multiplatform для моделей, DTO, валидации, сетевого слоя и realtime.
- Сохранение проверенного Web-UI; транспортный слой заменяется адаптером.
- Безопасность по умолчанию: явные проверки на сервере + RLS для прямого доступа.
- Самостоятельное развёртывание на VPS одной командой.
- Честные заявления о шифровании: клиентское E2EE `convert.e2ee.v1` для личных/групповых чатов, вложений и ключей звонков (Web/Compose), без независимого аудита; публичные каналы и опросы защищены TLS, RLS и приватным Storage.
- Convert Mesh: федерация, gateway HTTP/WebSocket/LiveKit, выбор сервера и hot-standby с синхронной репликацией PostgreSQL.
- Нативные функции комнаты: помощник (игры, тамагочи, гороскоп, дни рождения, капча, Тайный Санта), достижения, обновления приложений.

## 2. Компоненты

```
┌────────────────────┐   ┌────────────────────┐   ┌────────────────────┐
│  Web (React/Vite)  │   │ Android (Compose)  │   │ Windows (Compose)  │
│  src/              │   │ composeApp android │   │ composeApp desktop │
└─────────┬──────────┘   └─────────┬──────────┘   └─────────┬──────────┘
          │  REST /api/v1, WebSocket /api/v1/ws, LiveKit Web SDK / TLS
          └────────────────────────┼──────────────────────────┘
                                   ▼
                    ┌──────────────────────────────┐
                    │  Caddy (HTTPS, Let's Encrypt)│
                    │  api.DOMAIN, livekit.DOMAIN  │
                    └───────┬──────────────┬───────┘
                            │              │
              ┌─────────────▼────┐   ┌─────▼────────────┐
              │ backend (Ktor)   │   │ LiveKit Server   │
              │ /api/v1, /health │   │ WebRTC SFU       │
              │ /ws, /call       │   │ TURN/TLS/UDP     │
              └───┬────┬────┬────┘   └──────────────────┘
                  │    │    │
     ┌────────────▼┐ ┌─▼───┐ └────────────┐
     │ PostgreSQL  │ │Auth │ │Storage      │
     │ + RLS       │ │GoTrue│ │Supabase    │
     └─────────────┘ └─────┘ └────────────┘
              Supabase stack (Docker Compose)
```

### 2.1 Backend (`backend/`, Kotlin/JVM + Ktor)

- REST `/api/v1/*` + `/health`.
- Проверка JWT через Supabase Auth (`/auth/v1/user`) с кэшем; сервисный ключ используется только backend.
- PostgreSQL через HikariCP и Flyway-миграции из `supabase/migrations`.
- Явные проверки членства, ролей, блокировок, банов и мутов в сервисном слое.
- WebSocket-хаб `/api/v1/ws`: события сообщений, чатов, уведомлений, звонков и `typing`. Один экземпляр; для нескольких реплик предусмотрен переход на PostgreSQL LISTEN/NOTIFY (интерфейс `EventBus`).
- Выдача LiveKit JWT (HS256, `roomJoin`, `canPublish`, `canSubscribe`, TTL 15 минут) после проверки членства и активного звонка.
- Загрузка файлов: потоково в Supabase Storage REST API (service key) либо в локальный каталог в dev-режиме. Имя объекта генерирует сервер.
- Rate limiting: Ktor `RateLimit` по IP/пользователю.
- Административные операции только для роли `admin`.

### 2.2 База данных (`supabase/migrations/`)

Основные таблицы: `profiles`, `user_devices`, `friendships`, `blocked_users`, `conversations`, `conversation_members`, `messages`, `message_attachments`, `message_reactions`, `message_reads`, `pinned_messages`, `polls`, `poll_options`, `poll_votes`, `notifications`, `call_sessions`, `call_participants`, `user_achievements`, `user_activity_streaks`.

Ключевые решения:

- Единая сущность `conversations` для `direct`, `group`, `public`, `private`.
- `messages.client_id` + уникальный индекс `(sender_id, client_id)` обеспечивают идемпотентную повторную отправку.
- Keyset-пагинация по `(created_at, id)`.
- RLS включён на всех таблицах. Функции `is_conversation_member`, `can_manage_conversation`, `is_blocked_between` — `security definer`.
- Колоночные привилегии для `profiles`: `email`, `role`, `banned_until`, `muted_until` недоступны для записи клиентом через PostgREST.
- Приватный bucket `convert-media`; политики Storage разрешают пользователю только его префикс `userId/...`.
- Полная схема и индексы — [DATABASE.md](DATABASE.md).

### 2.3 Общая Kotlin Multiplatform-логика (`shared/`)

- `commonMain`: `@Serializable` модели, DTO, валидаторы, `ConvertApi` (Ktor), `RealtimeClient`, `SessionStore` (ожидания), расчёт непрочитанных, форматирование.
- `androidMain`: OkHttp engine, Android `Settings`/шифрованное хранилище.
- `desktopMain`: OkHttp/CIO engine, файловое хранилище.
- Бизнес-логика не зависит от Compose; UI использует репозитории.

### 2.4 Android (`composeApp/`, target `android`)

- Jetpack Compose (Material 3), Coroutines/Flow, Ktor, Koin, DataStore, Room/SQLDelight-кэш.
- Экраны: вход/регистрация, чаты, переписка, профиль, звонки.
- Уведомления: FCM (если передан `google-services.json`) + foreground-сервис звонка; без ключей FCM работает локальное уведомление при активном приложении.
- Разрешения: `POST_NOTIFICATIONS`, `RECORD_AUDIO`, `CAMERA`, `INTERNET`.
- LiveKit Android SDK для звонков.

### 2.5 Windows (`composeApp/`, target `desktop`)

- Compose Multiplatform Desktop (JVM 17+), Koin, Ktor, SQLDelight/локальный кэш.
- Системный трей (AWT `SystemTray`), уведомления, автозапуск через реестр `HKCU\...\Run` по настройке.
- Закрытие окна сворачивает в трей (настройка), выход — из меню трея.
- Установщик EXE/MSI (`jpackage`) собирается в GitHub Actions на `windows-latest`.
- Звонки: встроенный WebView с общей страницей `/call` (LiveKit Web SDK), выбор устройств доступен в интерфейсе звонка.
- Проверка обновлений: сравнение версии с последним GitHub Release и открытие страницы загрузки.

### 2.6 Web (`src/`)

- UI и визуальный стиль сохранены.
- `src/utils/api.ts` — адаптер, транслирующий старые методы (`roomsAPI`, `dmAPI`, `messagesAPI`, …) в `/api/v1`.
- `src/contexts/RealtimeContext.tsx` — WebSocket-подписка; polling остаётся резервом.
- `src/components/Call/CallProvider.tsx` — входящие/исходящие звонки, LiveKit Web SDK, устройства, демонстрация экрана.
- Псевдо-E2EE отключено для новых сообщений; legacy-сообщения расшифровываются только для отображения.

### 2.7 Звонки

1. Инициатор: `POST /api/v1/conversations/{id}/calls` → запись `call_sessions`, участники `invited`, событие `call.incoming` участникам.
2. Получатель: `GET /api/v1/calls/incoming`, `POST /api/v1/calls/{id}/accept`, затем `POST /api/v1/calls/{id}/token`.
3. Оба подключаются к LiveKit по `wss://livekit.DOMAIN` с краткоживущим JWT.
4. LiveKit передаёт медиа через SFU; TURN (coturn) включён в конфигурацию LiveKit для NAT.
5. Завершение/отклонение: `POST /api/v1/calls/{id}/end|decline`, ресурсы клиентов освобождаются в `finally`.
6. Групповые звонки: все участники чата получают приглашение; подключение по мере готовности.

Безопасность звонков: токен подписывается только backend, содержит конкретную комнату и личность, TTL 15 минут; имя комнаты генерируется сервером; приглашение нельзя подделать, так как оно существует только в БД и рассылается авторизованным участникам.

## 3. Синхронизация и конфликты

- Источник истины — PostgreSQL.
- Отправка сообщения идемпотентна по `clientId` (UUID клиента). Повторная отправка после обрыва возвращает существующее сообщение.
- `created_at` назначает сервер; клиентские часы не используются для порядка.
- Прочтение: `POST /conversations/{id}/read {messageId}` обновляет `last_read_*`, вставляет `message_reads`, broadcast `message.read`.
- Realtime-события содержат полный DTO; при пропуске или разрыве клиент перечитывает страницу сообщений и список чатов.
- WebSocket: heartbeat ping/pong, экспоненциальный backoff переподключения 1→30 с.
- Несколько устройств: все получают события по `user_id`; прочтение на одном устройстве отражается на остальных.

## 4. Развёртывание

`deployment/docker-compose.yml`:

- `caddy` (80/443, автоматический TLS);
- `backend` (собранный образ или сборка на сервере);
- `livekit` + `coturn`;
- Supabase: `db`, `auth` (GoTrue), `rest`, `realtime`, `storage`, `imgproxy`, `kong`, `studio` (по профилю), `meta`, `functions` (не обязателен);
- `backup` (cron-контейнер или host timer).

Скрипты: `install.sh`, `update.sh`, `backup.sh`, `restore.sh`, `status.sh`, `logs.sh`, `uninstall.sh`. Секреты генерируются в `deployment/.env` с правами `600` и никогда не печатаются.

## 5. Ограничения текущей реализации

- E2EE `convert.e2ee.v1` реализовано для личных/групповых чатов, вложений и ключей звонков (Web/Compose), независимый аудит не проводился.
- Realtime-события реплицируются между экземплярами backend через PostgreSQL LISTEN/NOTIFY (`RealtimeBus`).
- Push Android требует FCM-проект владельца.
- Групповые звонки ограничены тарифом/ресурсами LiveKit; лимит участников задаётся в `livekit.yaml`.
- Звонки дополнительно проверены вживую на VPS1 (LiveKit/TURN, Android↔Web); Windows-клиент проверен сборкой/компиляцией.
