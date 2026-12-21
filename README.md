# Convert 2.0 — кроссплатформенный мессенджер

Convert — мессенджер с текстовыми и групповыми чатами, файлами, реакциями, опросами, уведомлениями, достижениями, модерацией и аудио-/видеозвонками через self-hosted LiveKit. Версия 2.0 объединяет Web, Android и Windows вокруг одного backend на Kotlin/Ktor и PostgreSQL (Supabase).

> **Честно о шифровании:** сквозное шифрование (E2EE) в Convert 2.0 **не реализовано и не заявлено**. Трафик защищён TLS, доступ к данным — проверками backend, RLS и приватным Storage. Старое «шифрование» 1.x с общим захардкоженным ключом отключено для новых сообщений; старые сообщения расшифровываются только для чтения. Подробности — [SECURITY.md](SECURITY.md).

## Интерфейс

**Convert Messenger** использует единую дизайн-систему на Web, Android и Windows: фиолетово-синий градиент и знак «C», светлая и тёмная темы (плюс автоматическая по системе), фото-аватары, пузыри сообщений с галочками отправки/прочтения, управление чатами свайпами (закрепить, архив, без звука, прочитано, удалить), панель информации о чате, черновики, поиск людей и сообщений, настройки из 12 разделов и отдельный современный экран входа/регистрации. Полное описание токенов и компонентов — [DESIGN_SYSTEM.md](DESIGN_SYSTEM.md).

## Что входит в проект

| Компонент | Путь | Технологии |
|---|---|---|
| Web-клиент | `src/` | React 18, Vite, TypeScript, LiveKit Web SDK (вендорен), Inter |
| Backend | `backend/` | Kotlin, Ktor 3, JDBC/HikariCP, Flyway, Supabase Auth/Storage |
| Общая логика | `shared/` | Kotlin Multiplatform (Android + JVM), Ktor Client, WebSocket, SQLDelight |
| Android | `composeApp/` (target android) | Jetpack Compose, Koin, EncryptedSharedPreferences, FCM (опционально), WebView LiveKit |
| Windows | `composeApp/` (target desktop) | Compose Multiplatform Desktop, Koin, SQLDelight, системный трей, WebView LiveKit |
| База данных | `supabase/migrations/` | PostgreSQL 15+, RLS, внешние ключи, индексы |
| Развёртывание | `deployment/` | Docker Compose (Supabase self-hosted + LiveKit + Caddy), один `install.sh` |
| Документация | `*.md` | Аудит, архитектура, установка, API, безопасность, тестирование |

## Быстрый старт для разработки

Требования: JDK 21, Node.js 22+, Android SDK (для Android), Docker (для полного стека).

```bash
# 1. Web: зависимости, проверка типов, тесты, сборка
npm ci
npm run typecheck
npm test
npm run build

# 2. Backend + общая логика: тесты (embedded PostgreSQL, RLS, звонки, идемпотентность)
./gradlew :backend:test :shared:desktopTest

# 3. Локальный backend без Docker (встроенный PostgreSQL + тестовая авторизация)
./gradlew :backend:devServer
# API: http://localhost:8080/api/v1/health

# 4. Web в режиме разработки (проксирует запросы на http://localhost:8080)
VITE_API_URL=http://localhost:8080 npm run dev

# 5. Android debug APK
./gradlew :composeApp:assembleDebug
adb install -r composeApp/build/outputs/apk/debug/composeApp-debug.apk

# 6. Windows-приложение (на Windows)
gradlew.bat :composeApp:packageMsi :composeApp:packageExe
```

Для физического телефона в локальной сети укажите адрес компьютера на экране входа («Адрес сервера») или соберите APK с `CONVERT_API_URL=http://<LAN-IP>:8080`.

## Установка на VPS одной командой

```bash
git clone https://github.com/aibro-ctrl/Convert.git /opt/convert
cd /opt/convert/deployment
chmod +x *.sh
sudo ./install.sh
```

Скрипт проверит сервер, установит Docker, сгенерирует секреты, развернёт Supabase (PostgreSQL, Auth, REST, Realtime, Storage, Studio), backend, LiveKit с TURN, Caddy с автоматическим HTTPS, создаст администратора, настроит firewall, резервное копирование и cron-обновление TURN-сертификата. Повторный запуск безопасен и не удаляет данные.

Домены (A-записи на IP сервера): `chat.example.com`, `api.chat.example.com` (или используйте один домен для Web/API), `livekit.chat.example.com`, `turn.chat.example.com`, `supabase.chat.example.com`. По умолчанию API доступен на том же домене, что и Web (`https://DOMAIN/api/v1`), а `api.DOMAIN` создаётся как дополнительный. Полная инструкция — [INSTALL.md](INSTALL.md).

Управление сервером:

```bash
sudo ./status.sh          # состояние сервисов и health-check
sudo ./logs.sh backend    # логи
sudo ./backup.sh          # резервная копия PostgreSQL + Storage + .env
sudo ./restore.sh         # восстановление из последней копии
sudo ./update.sh          # обновление кода/образов без потери данных
sudo ./uninstall.sh       # удаление контейнеров (данные сохраняются)
```

## Реализованная функциональность

- **Аккаунты:** регистрация, вход, выход, refresh JWT, восстановление пароля (нужен SMTP), смена пароля/email, профиль, аватар, статус, приватность последней активности, поиск, друзья и заявки, блокировка, роли, бан/мут, удаление пользователя администратором.
- **Чаты:** личные, групповые, публичные и приватные; участники и роли; переименование; закреплённые сообщения; избранное; непрочитанные и упоминания; поиск; индикатор набора; статусы прочтения; синхронизация через WebSocket + polling-резерв.
- **Сообщения:** текст, ответы, редактирование, удаление, пересылка, реакции, опросы (включая анонимные без хранения автора голоса), вложения.
- **Файлы:** до 50 МБ, allowlist MIME, приватный bucket `convert-media`, короткоживущие подписанные URL, проксирование через backend.
- **Уведомления:** WebSocket-события + локальные/системные уведомления Android и Windows, настройка отключения чата, опциональный FCM (требует `google-services.json` владельца).
- **Звонки:** аудио/видео 1:1 и групповые через LiveKit; микрофон/камера, переключение камер, выбор устройств, принять/отклонить/завершить, входящий вызов, переподключение, освобождение ресурсов; TURN (UDP + TLS) встроен в LiveKit.
- **Совместимость:** Web-интерфейс и визуальный стиль сохранены; адаптер `src/utils/api.ts` переводит его на `/api/v1`.
- **Администрирование:** защищённые admin-endpoint’ы, очистка сообщений, модерация.

## Документация

- [AUDIT.md](AUDIT.md) — аудит исходного проекта 1.x.
- [FEATURES.md](FEATURES.md) — инвентаризация функций и их судьба.
- [BUGS.md](BUGS.md) — реестр ошибок и уязвимостей.
- [ARCHITECTURE.md](ARCHITECTURE.md) — архитектура 2.0.
- [MIGRATION.md](MIGRATION.md) — миграция данных и API.
- [INSTALL.md](INSTALL.md) — установка backend, Android, Windows, Web.
- [UPDATE.md](UPDATE.md) — обновление сервера и клиентов.
- [BACKUP.md](BACKUP.md) — резервное копирование и восстановление.
- [API.md](API.md) — REST и WebSocket API.
- [DATABASE.md](DATABASE.md) — схема БД, RLS, индексы.
- [SECURITY.md](SECURITY.md) — модель угроз и ограничения.
- [DEVELOPMENT.md](DEVELOPMENT.md) — структура и правила разработки.
- [TESTING.md](TESTING.md) — тесты и чек-лист межплатформенной проверки.
- [PROGRESS.md](PROGRESS.md) — состояние работ по фазам.

## Статус и ограничения

Проверено в среде разработки: сборка и тесты backend (включая RLS и полный API-сценарий), тесты общей Kotlin-логики, `tsc`, 9 тестов Web-адаптера, production-сборка Web, сборка Android APK и установка на физический телефон (Samsung, Android 15). Windows-установщик и Docker-образы собираются в GitHub Actions на соответствующих ОС; полный стек Supabase + LiveKit требует VPS с публичным IP и реальных устройств для проверки звонков через NAT. См. [PROGRESS.md](PROGRESS.md) и [TESTING.md](TESTING.md).

Не реализовано намеренно или требует владельца: E2EE; FCM/APNs push без ключей владельца; настоящее сквозное тестирование звонков без развёрнутого LiveKit и TURN; горизонтальное масштабирование realtime-хаба (одна реплика backend).
