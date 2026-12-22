# Federation Client Protocol v1 (черновик контракта)

> **Статус: Stage 1 + федеративные конверты + разрешение `user@server` реализованы; доставка сообщений в чаты и медиа-релей — проект.** Точные форматы подписей, JSON-модели, эндпоинты и алгоритм выбора описаны в `protocol/MESH_PROTOCOL.md`. Код: `shared/.../mesh/` (Kotlin) и `src/services/mesh/` (TypeScript), общие conformance-фикстуры `protocol/fixtures/`. Сетевой `/sync`-эндпоинт, федеративная доставка и E2EE ещё не реализованы; приведённые ниже поля — целевой контракт.

## Версионирование

- Заголовок/поле `protocol_version: 1`; обратная совместимость в пределах major-версии (аддитивные поля), breaking changes — только с новым major и периодом поддержки.
- Возможности объявляются списком строк (feature flags): `messaging`, `media`, `storage`, `federation`, `relay`, `e2ee_v1`, `push`.
- Неизвестные поля игнорируются; неизвестные обязательные возможности → сервер не выбирается.

## Общие модели

- `ServerRecord { server_id, name, base_url, region, public_key, fingerprint, software_version, protocol_version, capabilities[], services[], capacity{max_connections, load}, status, public_discovery, updated_at, signature }`.
- `HealthReport { status(ONLINE|DEGRADED|OVERLOADED|OFFLINE|MAINTENANCE|UNVERIFIED), checks{api, auth, db, realtime, federation, storage, media}, cpu, memory, disk, connections, queue_depth, latency_ms, updated_at }`.
- `GlobalUserRef = user_id + home_server_id`; отображаемое `username@home.example`.
- `ClientMessage { client_message_id (UUID), conversation_id, sender, ciphertext, attachment_refs[], created_at, protocol_version }`.
- `DeliveryReceipt { message_id, client_message_id, state, server_id, timestamp }`.

## Эндпоинты (проект)

- `GET /api/v1/mesh/node`, `GET /api/v1/mesh/health`, `GET /api/v1/mesh/directory`.
- `POST /api/v1/auth/*` — как сейчас, плюс привязка к `home_server_id`.
- `GET/POST /api/v1/sync` — курсоры/события для восстановления после failover.
- `POST /api/v1/federation/v1/envelope` — межузловая доставка (подписанные конверты).
- `POST /api/v1/calls/*` — сигналинг; медиа — через LiveKit, E2EE-ключи — внутри E2EE-канала, не через SFU.

## Семантика failover

1. Проверка идентичности альтернативного сервера (fingerprint pinned/подписанная запись).
2. Ре-аутентификация без создания нового аккаунта; home server не меняется.
3. `sync(cursor)` → применение пропущенных событий; дедупликация по `client_message_id`/`message_id`.
4. Отправка очереди с идемпотентными ID; ack обновляет состояние доставки.
5. Hysteresis: не переключаться чаще `min_connection_seconds` и без выигрыша больше порога.

## Коды ошибок

`SERVER_UNTRUSTED`, `SERVER_UNHEALTHY`, `SERVER_UNSUPPORTED`, `AUTH_EXPIRED`, `SYNC_CURSOR_INVALID`, `RATE_LIMITED`, `FEDERATION_UNAVAILABLE`, `E2EE_NOT_SUPPORTED`. Клиент обязан трактовать их одинаково на всех платформах.

## Conformance-тесты

Общий набор JSON-фикстур (записи директории, health, события синхронизации, ошибочные ответы) прогоняется в Kotlin shared и TS; результаты должны совпадать. Тесты ещё не созданы.
