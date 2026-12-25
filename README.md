# Convert 2.0 — кроссплатформенный мессенджер

Convert — мессенджер с личными и групповыми чатами, файлами, реакциями, опросами, уведомлениями, достижениями, модерацией, аудио- и видеозвонками через self-hosted LiveKit. Клиенты: Web, Android, Windows/macOS Desktop. Сервер: Kotlin/Ktor, PostgreSQL (Supabase), LiveKit.

## Шифрование

Сквозное шифрование реализовано в клиентах; независимый криптографический аудит не проводился. Трафик дополнительно защищён TLS, доступ к данным ограничен проверками backend, RLS и приватным Storage. Подробности: [SECURITY.md](SECURITY.md).

Реализован клиентский слой шифрования (неаудированная база, не Signal/MLS):
- каталог публичных ключей устройств `/api/v1/e2ee/*`: ECDSA P-256 identity key, signed prekey, one-time prekeys, история смены ключа, отзыв устройств, зашифрованный бэкап;
- сообщения: per-device конверты ECDH P-256 + HKDF-SHA256 + AES-256-GCM (Web, Compose; формат `convert.e2ee.v1`);
- вложения: случайный AES-256-GCM ключ на файл, шифротекст загружается в Storage, ключ передаётся внутри зашифрованного сообщения (Web и Compose; в Compose расшифрованный файл кладётся в приватный кэш приложения);
- звонки: случайный ключ комнаты оборачивается под устройства участников и передаётся через `/api/v1/calls/{id}/e2ee`; LiveKit E2EE Worker подключается через `ExternalE2EEKeyProvider` (Web и страница `/call` для Compose);
- личные и групповые чаты, включая федеративные, и вложения отправляются только в зашифрованном виде: если у части участников нет зарегистрированного E2EE-устройства, сообщение всё равно остаётся зашифрованным конвертом (без plaintext); отправка не выполняется только при сетевой невозможности зашифровать (совместимый режим без конверта оставлен для публичных каналов и опросов);
- одноразовые prekey расходуются сервером при выдаче бандла; клиент не переотправляет израсходованные ключи и пополняет их при остатке не более 5;
- Web-ключи устройств хранятся в IndexedDB (не в localStorage); старая запись localStorage мигрирует и удаляется.
- достижения: 39 штук, включая реальные достижения за игры помощника комнаты и тамагочи (серверный расчёт прогресса по очкам игр и питомцу);
- игры помощника комнаты по правилам бота: анаграммы, викторина, «Крокодил» (раунды, подсказки, таймауты, очки, лидеры);
- тамагочи: 10 видов, уход, болезни, кулдауны, отпуск, ежедневный бонус, уровни, бои 1-на-1 и рейтинговый бой, рейтинг; карточка питомца в профилях;
- гороскоп по дате рождения и Тайный Санта в комнатах; полное отключение помощника комнаты;
- нативные функции комнаты без команд: игры, тамагочи, дни рождения, капча, гороскоп и Тайный Санта включаются создателем или его помощниками в управлении комнатой;
- защита регистрации от ботов: одноразовая задача proof-of-work (`POST /api/v1/auth/register/challenge`, SHA-256 с ведущими нулями, сложность `REGISTER_POW_DIFFICULTY`), привязка к IP и сроку действия, ограничение частоты выдачи задач и попыток регистрации;
- регион сервера отображается из фактического значения `MESH_REGION` записи узла (без подмены регионом по умолчанию).

## Convert Mesh

Реализовано ядро федеративной сети:

- идентичность узла Ed25519, подписанные записи серверов и health-отчёты;
- эндпоинты `/api/v1/mesh/{node,health,directory,register}`;
- репликация каталога между узлами, health-пробы, статусы `ONLINE`, `DEGRADED`, `OVERLOADED`, `OFFLINE`, `MAINTENANCE`, `UNVERIFIED`;
- журнал событий и `GET /api/v1/sync?cursor=...` для восстановления пропущенных событий;
- gateway-прокси `/api/v1/gateway/{homeServerId}/...` (HTTP и WebSocket): аккаунт принадлежит домашнему серверу, региональный узел пересылает запросы к нему и не хранит сессию;
- федеративные конверты `/api/v1/federation/v1/*`: Ed25519-подписи, канонический JSON, идемпотентный inbox, durable outbox с повторными попытками;
- обычные личные чаты между пользователями разных узлов: `POST /api/v1/conversations/federated` по адресу `username@serverId`, зеркальные диалоги и доставка сообщений конвертами `direct.init`/`direct.message` с дедупликацией по `clientId`;
- автоматический выбор сервера: клиент параллельно опрашивает каталоги (адрес сборки `CONVERT_API_URL` / `CONVERT_DIRECTORY_URLS`, локальный адрес для отладки) и UDP-broadcast обнаружение в локальной сети (порт `47811`, ответ содержит ближайший доступный узел), измеряет задержку и выбирает лучший сервер без ручного ввода адреса;
- единый поиск по логину: `GET /api/v1/users/search?q=` ищет локально и параллельно на всех доверенных узлах через подписанный запрос `/api/v1/federation/v1/users/search`; результат содержит имя сервера и федеративный адрес, из него создаётся обычный или федеративный диалог; `localOnly=true` ограничивает поиск текущим узлом;
- единый аккаунт на все узлы: вход по email или имени пользователя с любого доверенного сервера; узел находит домашний сервер аккаунта подписанным запросом `/api/v1/federation/v1/accounts/lookup`, проверяет пароль и TOTP на домашнем сервере и возвращает сессию с его `homeServerId`; повторная регистрация того же email или имени на другом узле отклоняется с кодом `ACCOUNT_EXISTS_OTHER_SERVER`;
- федеративные друзья: заявки между пользователями разных узлов передаются подписанными конвертами `friend.request`/`friend.accept`/`friend.reject`/`friend.remove`, списки друзей и входящих заявок объединяют локальные и удалённые записи;
- перенос ключей E2EE между устройствами: приватные ключи устройств объединяются в резервную копию `/api/v1/e2ee/backup`, зашифрованную AES-256-GCM ключом PBKDF2-SHA256 от пароля входа; резервная копия хранится на сервере только в зашифрованном виде, а новое устройство после входа по паролю расшифровывает историю, отправленную с прежних устройств;
- медиа-релей LiveKit через gateway: `/api/v1/gateway/{homeServerId}/livekit/{path...}` (HTTP и WebSocket signaling) с подписанным определением адреса медиасервера;
- разрешение адресов `username@serverId` через подписанные межузловые запросы (`/api/v1/users/resolve`);
- trust anchors (`MESH_TRUST_ANCHORS`) и allow-list (`MESH_ALLOWLIST`) для закрытых федераций;
- выбор сервера по задержке, здоровью и нагрузке, гистерезис, failover, очередь исходящих сообщений;
- Web-runtime, Compose-runtime (Android/Desktop), экран «Настройки → Сервер и сеть».

Контракт: [protocol/MESH_PROTOCOL.md](protocol/MESH_PROTOCOL.md). Федеративные личные чаты и группы поддерживают текст и медиа-вложения; сквозное шифрование работает через границу узлов: клиент получает публичные prekey-бандлы собеседника (включая участников федеративных групп) через подписанный запрос `/api/v1/federation/v1/e2ee/users/{id}/bundles` и отправляет между узлами только per-device конверты `convert.e2ee.v1`. Федеративные группы синхронизируют состав и метаданные конвертами `group.init`/`group.update`, сообщения рассылаются конвертами `group.message`; добавление и удаление участников в любое время поддерживается. Вложения передаются как зашифрованные файлы с метаданными в конверте сообщения. Доставка федеративных конвертов выполняется параллельно с немедленным запуском outbox. Web и Compose подключены к WebSocket для мгновенного получения событий; отправка в Web отображается оптимистично, не дожидаясь шифрования и ответа сервера. Несколько экземпляров backend с общей PostgreSQL реплицируют realtime-события через `RealtimeBus` (таблица `realtime_bus` + `LISTEN/NOTIFY`), поэтому WebSocket-сессия может быть обслужена любым экземпляром.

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

Обновление узла без простоя (blue-green слоты за HAProxy и постоянный PostgreSQL):
`./scripts/deploy-zero-downtime.sh <host> <public-port>`.

## Функциональность

- **Аккаунты:** регистрация, вход по email или username, выход, refresh JWT, восстановление пароля (нужен SMTP), смена пароля и email, профиль, аватар, статус, приватность, поиск, друзья и заявки, блокировка, роли, бан, мут, удаление пользователя администратором; двухфакторная аутентификация TOTP (Google Authenticator и совместимые приложения) с подтверждением при входе; вход по QR-коду в Web/Desktop с подтверждением из мобильного приложения (сканирование QR или вставка ссылки).
- **Чаты:** личные, групповые, публичные и приватные; участники и роли; переименование; закреплённые сообщения; избранное; непрочитанные и упоминания; поиск; индикатор набора; статусы прочтения; синхронизация через WebSocket и polling.
- **Сообщения:** текст, ответы, редактирование, удаление, пересылка, реакции, опросы, вложения, голосовые сообщения, видеосообщения (кружки).
- **Файлы:** до 50 МБ, allowlist MIME, приватный bucket `convert-media`, подписанные URL, проксирование через backend, Range-запросы.
- **Уведомления:** WebSocket-события, локальные и системные уведомления Android и Desktop, отключение чата, опциональный FCM (нужен `google-services.json`).
- **Помощник комнаты:** игры, тамагочи, гороскоп, дни рождения, капча, Тайный Санта; меню у скрепки, сообщения в чат, мастер-переключатель.
- **Обновления приложений:** манифест `/api/v1/app/updates`, Web-баннер по `/version.json`, диалог обновления в Compose; zero-downtime деплой сервера.
- **Звонки:** аудио и видео 1:1 и групповые через LiveKit; микрофон и камера, переключение камер, выбор устройств в настройках, принять/отклонить/завершить, входящий вызов, переподключение; TURN (UDP + TLS) в составе LiveKit.
- **Уведомления:** единая система: тосты Web в стиле Convert (иконки, прогресс, закрытие), входящие сообщения через типизированное событие без legacy-моста, Compose-уведомления в едином стиле, системный Android-канал с фирменной иконкой.
- **Настройки:** двухпанельный интерфейс в стиле Telegram (Web и Compose): профиль и поиск слева, список разделов с иконками, отдельная панель раздела с кнопкой «Назад»; горизонтальный скролл разделов убран.
- **Друзья:** заявка отправляется через поиск, получатель видит уведомление и подтверждает или отклоняет её; после подтверждения пользователь появляется в списке друзей, отправитель получает уведомление; поддерживаются удаление из друзей и блокировка.
- **Администрирование:** защищённые admin-endpoint’ы, очистка сообщений, модерация, защищённый суперадминистратор из окружения, панель «Узел и федерация» (директория, доверие, очередь федерации, синхронизация).
- **Convert Mesh:** discovery, health, выбор сервера, failover, `/sync`, gateway-прокси (HTTP/WebSocket), федеративные конверты, разрешение `user@server`, trust anchors/allow-list, hot-standby с синхронной репликацией и автоматическим failover, настройки «Сервер и сеть» в Web и Compose.

## Push-уведомления

FCM HTTP v1 и APNs HTTP/2 включаются переменными окружения; без ключей владельца приложение собирается и работает, push просто отключён.

- FCM: `FCM_SERVICE_ACCOUNT_JSON` (или `FCM_SERVICE_ACCOUNT_FILE`) и `FCM_PROJECT_ID`.
- APNs: `APNS_KEY_ID`, `APNS_TEAM_ID`, `APNS_PRIVATE_KEY` (или `APNS_PRIVATE_KEY_FILE`), `APNS_BUNDLE_ID`, `APNS_USE_SANDBOX=true|false`.
- Android-клиент получает FCM-токен (без `google-services.json` токена нет) и регистрирует его через `POST /api/v1/devices`; APNs-токены определяются по формату.

## Установка серверного узла

- Linux/VPS: `deployment/install.sh` или `installer/linux/install.sh`.
- Windows: служба `ConvertMeshNode` через WinSW — `installer/windows/install-node-service.ps1`, `update-node-service.ps1`, `uninstall-node-service.ps1` (нужны JDK 21, WinSW и подготовленный `backend/installDist`).
- Удалённый VPS из Windows: `ConvertServerInstaller.exe` (исходник `installer/windows/ConvertServerInstaller`, сборка в workflow `Windows server installer` или вручную в `Windows pre-release`).
- macOS: `installer/macos/install.sh` создаёт Linux-ВМ через Lima (Docker внутри ВМ) и копирует туда репозиторий.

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

Не реализовано: независимый аудит E2EE и замена схемы `convert.e2ee.v1` на Signal/MLS; safety number/key transparency; потоковое шифрование вложений и докачка; запуск ETL данных 1.x на реальной базе заказчика (скрипт `scripts/migrate-legacy.mjs` реализован и покрыт тестом на синтетической KV-таблице); подпись Windows-установщиков сертификатом; приёмочная проверка Windows-службы, Windows-установщиков и Lima-установщика macOS на целевых ОС; авто-failback hot-standby (есть плановый `recover`); push без ключей владельца. Полный список: [BUGS.md](BUGS.md) и [PROGRESS.md](PROGRESS.md).
