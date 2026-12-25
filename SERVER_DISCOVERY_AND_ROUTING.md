# Global Server Discovery, Health Monitoring, Geo-Routing & Failover

> **Статус: реализовано.** Идентичность узла Ed25519, подписанные записи/health, `/api/v1/mesh/*`, репликация и мониторинг пиров, `ServerSelectionEngine`, `OfflineMessageQueue`, `ConnectionManager` (Kotlin + TS), `/sync`, HTTP/WebSocket/LiveKit gateway, trust anchors/allow-list, федеративная доставка, hot-standby с синхронной репликацией и auto-promote. Ниже — целевая модель и что именно из неё не закрыто.

## 1. Global Server Directory

Запись узла: `server_id`, имя, публичный ключ и fingerprint, endpoint(ы), регион (`MESH_REGION`), версии, возможности, сервисы, статус (`ONLINE`, `DEGRADED`, `OVERLOADED`, `OFFLINE`, `MAINTENANCE`, `UNVERIFIED`), ёмкость/нагрузка. Записи подписаны ключом узла; клиент проверяет подпись и закреплённый fingerprint.

## 2. Health Monitoring

Проверяются API, БД, realtime, федерация, storage, медиасервис, CPU/RAM/диск, число соединений, очередь, задержка. HTTP 200 сам по себе не считается здоровьем. Статусы и метрики видны в `GET /api/v1/mesh/health` и админ-панели «Узел и федерация».

## 3. Автоматический выбор сервера

1. Получить доверенную директорию (адрес сборки `CONVERT_API_URL`/`CONVERT_DIRECTORY_URLS`, локальный адрес, UDP-broadcast `47811`). 2. Отфильтровать offline/degraded/overloaded/несовместимые. 3. Измерить реальную задержку. 4. Оценить ёмкость, регион, сервисы, здоровье. 5. Выбрать оптимальный. 6. Проверить идентичность (пиннинг). 7. Подключиться и аутентифицироваться. 8. Сохранить предпочтительный endpoint.

Скоринг: штраф за latency/load/деградацию, бонус за предпочитаемый регион, hysteresis и минимальное время удержания соединения.

## 4. Mobile Priority

Android реагирует на смену сети/выход из фона, переподключает realtime и инициирует failover при обрыве. Push (FCM/APNs) — только opaque wake-up; без ключей владельца push отключён, доставка от него не зависит. Opaque wake-up и батарейный профиль на iOS не проверялись.

## 5. Failover и целостность сообщений

Детект сбоя → пометка endpoint unhealthy → выбор альтернативы → проверка идентичности → повтор запроса/переподключение realtime → синхронизация пропущенных событий по курсорам. Клиентская очередь durable (IndexedDB/SQLDelight), уникальные `client_message_id`, идемпотентная доставка, retry с backoff, дедупликация. Web повторяет запрос при сетевой ошибке/`502/503/504`; Compose делает то же для REST/загрузки/realtime.

Hot-standby: PostgreSQL streaming replica с тем же `server_id`/ключом, `MESH_FAILOVER_TARGETS`, gateway fallback при сетевой ошибке и `502/503/504`, синхронная репликация, self-fencing guard и auto-promote timers, плановый `scripts/hot-standby.sh recover`.

## 6. Home Server и региональные серверы

Идентичность пользователя (`user@home.example`) принадлежит home server; региональный gateway ускоряет подключение и маршрутизацию, но не создаёт аккаунт, не подменяет home server и не расшифровывает контент. Gateway проксирует HTTP, WebSocket и LiveKit signaling; после failover медиа-ссылки переписываются на активный gateway.

## 7. Гео-маршрутизация

Регион берётся из фактического `MESH_REGION` записи узла (без подмены регионом по умолчанию). Комбинируются latency, health, capacity, регион и совместимость сервисов.

## 8. Безопасность

Подписанные записи директории, пиннинг ключей, проверка self-signature standby, trust anchors/allow-list, идемпотентный inbox и replay protection федеративных конвертов. Маршрутизация не меняет E2EE-ключи; gateway/relay не получают приватные ключи.

## 9. Клиентская архитектура

`ServerDirectoryClient`, `ServerSelectionEngine`, `ConnectionManager`, `MeshRuntime`, `OfflineMessageQueue`, `RealtimeConnectionManager`, `ConvertApi`, `MediaUrlResolver`; экран «Настройки → Сервер и сеть». Контракт — `protocol/MESH_PROTOCOL.md`, клиентский протокол — `FEDERATION_CLIENT_PROTOCOL.md`.

## 10. Тестирование

Покрыто автотестами: репликация директории и health, выбор сервера/гистерезис, очередь, failover после сетевой ошибки и `503`, conformance Kotlin/TS, HTTP-транспорт, gateway HTTP/WebSocket/LiveKit, федеративные конверты и дедупликация, проверка идентичности standby. Проверено вживую на VPS1/VPS2: gateway failover, self-fence, auto-promote, `recover`, zero-downtime deploy (183/183 health-запросов 200).

Не покрыто автоматизацией: смена Wi-Fi↔LTE на физическом устройстве, IPv6-сценарии, батарейный профиль iOS, приёмочные испытания на Windows-службе и Lima-установщике macOS, авто-failback (есть плановый `recover`).
