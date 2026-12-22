# Convert 2.0 — кроссплатформенный мессенджер

Convert — мессенджер с личными и групповыми чатами, файлами, реакциями, опросами, уведомлениями, достижениями, модерацией, аудио- и видеозвонками через self-hosted LiveKit. Клиенты: Web, Android, Windows/macOS Desktop. Сервер: Kotlin/Ktor, PostgreSQL (Supabase), LiveKit.

## Шифрование

Полное сквозное шифрование переписок не реализовано и не заявлено. Трафик защищён TLS, доступ к данным ограничен проверками backend, RLS и приватным Storage. Старое шифрование 1.x с общим ключом отключено для новых сообщений; старые сообщения расшифровываются только для чтения. Подробности: [SECURITY.md](SECURITY.md).

Реализован серверный каталог ключей E2EE (`/api/v1/e2ee/*`): публичные ключи устройств, signed/one-time prekeys, история смены identity key, отзыв устройств и непрозрачный зашифрованный бэкап. Приватные ключи пользователей на сервер не попадают. Шифрование сообщений, вложений и медиа на клиентах не завершено.

## Convert Mesh

Реализовано ядро федеративной сети:

- идентичность узла Ed25519, подписанные записи серверов и health-отчёты;
- эндпоинты `/api/v1/mesh/{node,health,directory,register}`;
- репликация каталога между узлами, health-пробы, статусы `ONLINE`, `DEGRADED`, `OVERLOADED`, `OFFLINE`, `MAINTENANCE`, `UNVERIFIED`;
- журнал событий и `GET /api/v1/sync?cursor=...` для восстановления пропущенных событий;
- gateway-прокси `/api/v1/gateway/{homeServerId}/...` (HTTP и WebSocket): аккаунт принадлежит домашнему серверу, региональный узел пересылает запросы к нему и не хранит сессию;
- федеративные конверты `/api/v1/federation/v1/*`: Ed25519-подписи, канонический JSON, идемпотентный inbox, durable outbox с повторными попытками;
- разрешение адресов `username@serverId` через подписанные межузловые запросы (`/api/v1/users/resolve`);
- trust anchors (`MESH_TRUST_ANCHORS`) и allow-list (`MESH_ALLOWLIST`) для закрытых федераций;
- выбор сервера по задержке, здоровью и нагрузке, гистерезис, failover, очередь исходящих сообщений;
- Web-runtime, Compose-runtime (Android/Desktop), экран «Настройки → Сервер и сеть».

Контракт: [protocol/MESH_PROTOCOL.md](protocol/MESH_PROTOCOL.md). Маршрутизация сообщений между пользователями разных узлов, медиа-релей через gateway и E2EE переписок не завершены.

## Компоненты

| Компонент | Путь | Технологии |
|---|---|---|
| Web-клиент | `src/` | React 18, Vite, TypeScript, LiveKit Web SDK |
| Backend | `backend/` | Kotlin, Ktor 3, JDBC/HikariCP, Flyway, Supabase Auth/Storage |
| Общая логика | `shared/` | Kotlin Multiplatform (Android + JVM), Ktor Client, WebSocket, SQLDelight, mesh-движки, Ed25519 |
| Android | `composeApp/` (android) | Jetpack Compose, Koin, EncryptedSharedPreferences, Media3, FCM (опционально), WebView LiveKit |
| Desktop | `composeApp/` (desktop) | Compose Multiplatform, Koin, SQLDelight, системный трей, WebView LiveKit |
| База данных | `supabase/migrations/` | PostgreSQL 15+, RLS, внешние ключи, индексы |
| Развёртывание | `deployment/` | Docker Compose (Supabase self-hosted, LiveKit, Caddy), `install.sh` |
| Документация | `*.md`, `protocol/` | архитектура, установка, API, безопасность, тестирование |

## Быстрый старт

Требования: JDK 21, Node.js 22+, Android SDK для Android, Docker для полного стека.

```bash
# Web: зависимости, типы, тесты, сборка
npm ci
npm run typecheck
npm test
npm run build

# Backend и общая логика
./gradlew :backend:test :shared:desktopTest

# Локальный backend без Docker (embedded PostgreSQL, тестовая авторизация)
./gradlew :backend:devServer
# API: http://localhost:8080/api/v1/health

# Web в режиме разработки
VITE_API_URL=http://localhost:8080 npm run dev

# Android debug APK
./gradlew :composeApp:assembleDebug
adb install -r composeApp/build/outputs/apk/debug/composeApp-debug.apk

# Desktop-установщики (на Windows)
gradlew.bat :composeApp:packageMsi :composeApp:packageExe :composeApp:createDistributable
```

Физический телефон в локальной сети: укажите адрес компьютера на экране входа или соберите APK с `CONVERT_API_URL=http://<LAN-IP>:8080`.

Локальный backend: `MESH_ENABLED=true` по умолчанию, идентичность узла хранится в `var/mesh/node-identity.json`. Суперадминистратор задаётся переменной окружения `SUPERADMIN_USERNAME`; значение в репозиторий не записывается.

## Установка на VPS

```bash
git clone https://github.com/aibro-ctrl/Convert.git /opt/convert
cd /opt/convert/deployment
chmod +x *.sh
sudo ./install.sh
```

Скрипт проверяет сервер, устанавливает Docker, генерирует секреты, разворачивает Supabase (PostgreSQL, Auth, REST, Realtime, Storage, Studio), backend как узел Convert Mesh, LiveKit с TURN, Caddy с HTTPS, создаёт администратора, настраивает firewall, резервное копирование и cron-обновление TURN-сертификата. Идентичность узла Ed25519 хранится в томе `convert_mesh_data` и сохраняется при пересоздании контейнера; повторный запуск сохраняет данные. Обёртка: `installer/linux/install.sh`.

Домены (A-записи на IP сервера): `chat.example.com`, `livekit.chat.example.com`, `turn.chat.example.com`, `supabase.chat.example.com`. API доступен на домене Web (`https://DOMAIN/api/v1`). Инструкция: [INSTALL.md](INSTALL.md).

Управление сервером:

```bash
sudo ./status.sh          # состояние сервисов и health-check
sudo ./logs.sh backend    # логи
sudo ./backup.sh          # резервная копия PostgreSQL, Storage, .env
sudo ./restore.sh         # восстановление из последней копии
sudo ./update.sh          # обновление без потери данных
sudo ./uninstall.sh       # удаление контейнеров, данные сохраняются
```

## Функциональность

- **Аккаунты:** регистрация, вход по email или username, выход, refresh JWT, восстановление пароля (нужен SMTP), смена пароля и email, профиль, аватар, статус, приватность, поиск, друзья и заявки, блокировка, роли, бан, мут, удаление пользователя администратором.
- **Чаты:** личные, групповые, публичные и приватные; участники и роли; переименование; закреплённые сообщения; избранное; непрочитанные и упоминания; поиск; индикатор набора; статусы прочтения; синхронизация через WebSocket и polling.
- **Сообщения:** текст, ответы, редактирование, удаление, пересылка, реакции, опросы, вложения, голосовые сообщения, видеосообщения (кружки).
- **Файлы:** до 50 МБ, allowlist MIME, приватный bucket `convert-media`, подписанные URL, проксирование через backend, Range-запросы.
- **Уведомления:** WebSocket-события, локальные и системные уведомления Android и Desktop, отключение чата, опциональный FCM (нужен `google-services.json`).
- **Звонки:** аудио и видео 1:1 и групповые через LiveKit; микрофон и камера, переключение камер, выбор устройств в настройках, принять/отклонить/завершить, входящий вызов, переподключение; TURN (UDP + TLS) в составе LiveKit.
- **Администрирование:** защищённые admin-endpoint’ы, очистка сообщений, модерация, защищённый суперадминистратор из окружения, панель «Узел и федерация» (директория, доверие, очередь федерации, синхронизация).
- **Convert Mesh:** discovery, health, выбор сервера, failover, `/sync`, gateway-прокси (HTTP/WebSocket), федеративные конверты, разрешение `user@server`, trust anchors/allow-list, настройки «Сервер и сеть» в Web и Compose.

## Windows-сборка

Установщик MSI/EXE собирается в GitHub Actions на `windows-latest`. В упакованный runtime входят все модули JDK; приложение запускается как GUI-процесс без консольного окна. Ошибки запуска записываются в `%USERPROFILE%\.convert\startup-error.log`. Портативная сборка: задача `:composeApp:createDistributable`, архив `Convert-2.0.0-windows-portable.zip`. Рабочий процесс `Windows pre-release` запускается вручную (`workflow_dispatch`).

## Документация

- [protocol/MESH_PROTOCOL.md](protocol/MESH_PROTOCOL.md) — протокол Convert Mesh, эндпоинты, gateway-прокси, выбор сервера, очередь.
- [UNIVERSAL_INSTALLATION.md](UNIVERSAL_INSTALLATION.md) — архитектура Convert Mesh и матрица готовности.
- [E2EE_ARCHITECTURE.md](E2EE_ARCHITECTURE.md), [KEY_MANAGEMENT.md](KEY_MANAGEMENT.md), [SECURE_MEDIA.md](SECURE_MEDIA.md) — проектирование E2EE и текущее состояние.
- [FEDERATION_SETUP.md](FEDERATION_SETUP.md), [FEDERATION_CLIENT_PROTOCOL.md](FEDERATION_CLIENT_PROTOCOL.md) — федерация и клиентский протокол.
- [SERVER_DISCOVERY_AND_ROUTING.md](SERVER_DISCOVERY_AND_ROUTING.md), [FRONTEND_FEDERATION_REDESIGN.md](FRONTEND_FEDERATION_REDESIGN.md) — discovery, маршрутизация, клиентские экраны.
- [SERVER_ADMINISTRATION.md](SERVER_ADMINISTRATION.md), [WINDOWS_NODE.md](WINDOWS_NODE.md), [WINDOWS_VPS_INSTALLER.md](WINDOWS_VPS_INSTALLER.md), [LINUX_INSTALLER.md](LINUX_INSTALLER.md), [MACOS_INSTALLER.md](MACOS_INSTALLER.md) — планы установщиков и администрирования.
- [AUDIT.md](AUDIT.md), [FEATURES.md](FEATURES.md), [BUGS.md](BUGS.md), [ARCHITECTURE.md](ARCHITECTURE.md), [MIGRATION.md](MIGRATION.md) — аудит и история 2.0.
- [INSTALL.md](INSTALL.md), [UPDATE.md](UPDATE.md), [BACKUP.md](BACKUP.md), [API.md](API.md), [DATABASE.md](DATABASE.md), [SECURITY.md](SECURITY.md) — эксплуатация и API.
- [DEVELOPMENT.md](DEVELOPMENT.md), [TESTING.md](TESTING.md), [PROGRESS.md](PROGRESS.md) — разработка, тесты, состояние работ.

## Статус и ограничения

Проверено локально: тесты backend (API, RLS, звонки, `/sync`, mesh на трёх узлах, gateway-прокси HTTP/WebSocket, федеративные конверты и разрешение `user@server`, allow-list/trust anchors, каталог ключей E2EE), тесты общей Kotlin-логики (conformance, выбор сервера, failover, очередь, HTTP-транспорт), тесты Web (адаптер API, mesh, runtime), `tsc`, production-сборка Web, сборка Android APK, запуск Android на эмуляторе, desktop-сборка в упакованном runtime. Windows-установщики собираются в GitHub Actions.

Не реализовано: шифрование сообщений, вложений и звонков E2EE; доставка сообщений в чаты между пользователями разных узлов и медиа-релей через gateway; расширенный Windows-установщик с серверным узлом и `ConvertServerInstaller.exe`; установщик узла для macOS; FCM/APNs без ключей владельца; горизонтальное масштабирование realtime-хаба. Полный список: [PROGRESS.md](PROGRESS.md).
