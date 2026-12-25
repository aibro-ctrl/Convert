# Federation Client Protocol v1

> **Статус: реализовано ядро и федеративная доставка.** Идентичность узла Ed25519, подписанные записи директории/health, `/api/v1/mesh/*`, `/api/v1/sync`, gateway HTTP/WebSocket/LiveKit, федеративные конверты (включая личные чаты, группы, друзей, реакции, E2EE-бандлы) и разрешение `user@server` работают в backend и клиентах. Точные форматы — в `protocol/MESH_PROTOCOL.md`; код — `shared/.../mesh/`, `src/services/mesh/`, `backend/.../mesh/`, `backend/.../federation/`.

## Версионирование

- Поле `protocol_version: 1`; обратная совместимость в пределах major-версии (аддитивные поля), breaking changes — только с новым major.
- Возможности объявляются feature flags: `messaging`, `media`, `storage`, `federation`, `relay`, `e2ee_v1`, `push`.
- Неизвестные поля игнорируются; неизвестные обязательные возможности → сервер не выбирается.

## Общие модели

- `ServerRecord { server_id, name, base_url, region, public_key, fingerprint, software_version, protocol_version, capabilities[], services[], capacity{max_connections, load}, status, public_discovery, updated_at, signature }`.
- `HealthReport { status(ONLINE|DEGRADED|OVERLOADED|OFFLINE|MAINTENANCE|UNVERIFIED), checks{api, auth, db, realtime, federation, storage, media}, cpu, memory, disk, connections, queue_depth, latency_ms, updated_at }`.
- `GlobalUserRef = user_id + home_server_id`; отображаемое `username@home.example`.
- `ClientMessage { client_message_id (UUID), conversation_id, sender, ciphertext, attachment_refs[], created_at, protocol_version }`.
- `DeliveryReceipt { message_id, client_message_id, state, server_id, timestamp }`.

## Эндпоинты (реализованы)

- `GET /api/v1/mesh/node`, `GET /api/v1/mesh/health`, `GET /api/v1/mesh/directory`, `POST /api/v1/mesh/register`.
- `POST /api/v1/auth/*` — вход/регистрация с определением домашнего сервера, `home_server_id`.
- `GET/POST /api/v1/sync` — курсоры/события для восстановления после failover.
- `POST /api/v1/federation/v1/envelope` — межузловая доставка подписанных конвертов.
- `GET /api/v1/federation/v1/e2ee/users/{id}/bundles`, `GET /api/v1/federation/v1/users/search`, `GET /api/v1/users/resolve`.
- `/api/v1/gateway/{homeServerId}/...` (HTTP, WebSocket `/ws`, LiveKit `/livekit/...`).
- `POST /api/v1/calls/*` — сигналинг; E2EE-ключи через `/api/v1/calls/{id}/e2ee`, медиа — LiveKit.

## Семантика failover

1. Проверка идентичности альтернативного сервера (fingerprint/подписанная запись, для standby — `serverId` + `publicKey` + self-signature).
2. Ре-аутентификация без создания нового аккаунта; home server не меняется.
3. `sync(cursor)` → применение пропущенных событий; дедупликация по `client_message_id`/`message_id`.
4. Отправка очереди с идемпотентными ID; ack обновляет состояние доставки.
5. Hysteresis: не переключаться чаще `min_connection_seconds` и без выигрыша больше порога.

## Коды ошибок

`SERVER_UNTRUSTED`, `SERVER_UNHEALTHY`, `SERVER_UNSUPPORTED`, `AUTH_EXPIRED`, `SYNC_CURSOR_INVALID`, `RATE_LIMITED`, `FEDERATION_UNAVAILABLE`, `E2EE_NOT_SUPPORTED`. Клиент обязан трактовать их одинаково на всех платформах.

## Conformance-тесты

Общие JSON-фикстуры в `protocol/fixtures/` прогоняются в Kotlin shared и TypeScript (`conformance.test.ts`, `:shared:desktopTest`); расхождения считаются блокирующими.

## Ограничения

- Авто-failback после promotion standby не автоматизирован (есть плановый `scripts/hot-standby.sh recover`).
- Федеративная доставка опирается на доступность home server/standby и не является распределённым консенсусом.
- Независимый аудит E2EE и защита от key transparency не реализованы.
