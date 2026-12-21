# Разработка Convert 2.0

## Требования

- JDK 21 (Android target компилируется в JVM 17 bytecode).
- Android SDK: platform `android-36`, build-tools `35.0.0`; `ANDROID_HOME` или `local.properties` с `sdk.dir`.
- Node.js 22+ и npm 10+.
- Docker + Compose (для полного стека и проверки compose).
- Для звонков: LiveKit (self-hosted или `docker compose`).

## Структура репозитория

```
backend/                 Ktor-сервис (Kotlin/JVM)
  src/main/kotlin/...    Application.kt, auth/, repo/, calls/, storage/, realtime/, api/
  src/test/kotlin/...    BackendIntegrationTest, FakeAuthGateway, DevServer
  Dockerfile
shared/                  Kotlin Multiplatform (android + desktop JVM)
  src/commonMain/...     model/, network/ (ConvertApi, RealtimeClient), storage/ (ChatCache), validation/
  src/commonMain/sqldelight/... Chat.sq
  src/androidMain, src/desktopMain — HTTP-движки и UUID actuals
composeApp/              Compose Multiplatform приложение
  src/commonMain/...     App.kt, AppController.kt, Platform.kt (expect), Theme.kt
  src/androidMain/...    MainActivity, Android actuals, FCM service
  src/desktopMain/...    Main.kt (tray), Desktop actuals
supabase/migrations/     SQL-миграции (PostgreSQL + RLS)
deployment/              install/update/backup/restore/status/logs/uninstall, compose, Caddy, LiveKit
src/                     React Web-клиент (UI 1.x сохранён)
  utils/api.ts           адаптер на /api/v1
  contexts/CallContext.tsx  звонки LiveKit (Web)
  vendor/livekit-client.mjs вендоренный LiveKit Web SDK 2.26.3
scripts/e2e-smoke.mjs    сквозной smoke-тест развёрнутого API
docs *.md                документация
```

## Команды

```bash
# Web
npm ci
npm run typecheck
npm test
npm run build
npm run dev                      # VITE_API_URL=http://localhost:8080

# Backend и shared
./gradlew :backend:test          # embedded PostgreSQL + RLS + полный API-сценарий
./gradlew :shared:desktopTest    # KMP-клиент, валидация, refresh 401
./gradlew :backend:devServer     # локальный backend (0.0.0.0:8080, встроенная БД, fake-auth)

# Android
./gradlew :composeApp:assembleDebug
CONVERT_API_URL=https://chat.example.com ./gradlew :composeApp:assembleDebug
adb install -r composeApp/build/outputs/apk/debug/composeApp-debug.apk

# Desktop (compile check и локальный дистрибутив работают на macOS/Linux/Windows)
./gradlew :composeApp:compileKotlinDesktop
./gradlew :composeApp:createDistributable   # .app/.deb и т.п. для текущей ОС в composeApp/build/compose/binaries
# Установщики — только на Windows:
.\gradlew.bat :composeApp:packageMsi :composeApp:packageExe

# Всё, что проверяет CI локально
./gradlew :backend:test :shared:desktopTest :composeApp:assembleDebug
```

На macOS/Linux при проблемах с сертификатами corporative proxy для npm: `NODE_TLS_REJECT_UNAUTHORIZED=0 npm ci` (не commit-ить это в CI). Для Gradle репозитории уже настроены на Google Maven Central mirror в `settings.gradle.kts`.

## Архитектурные правила

- **Backend — единственный источник истины.** Клиенты не обращаются к Postgres/Storage напрямую; service-role ключ не покидает backend.
- **Авторизация на сервере.** Любая новая ручка получает `Principal` через `auth(app)` и явно проверяет членство/роль. RLS обновляется в той же миграции.
- **Идемпотентность.** Клиент генерирует `clientId` (UUID) для каждого сообщения; сервер уникален по `(sender_id, client_id)`.
- **Время назначает сервер.** Клиентские часы не используются для порядка сообщений.
- **KMP.** Модели, DTO, валидация, сетевой слой и realtime — в `shared/commonMain`. Платформенные API (файлы, уведомления, WebView, хранилище) — через `expect/actual` в `composeApp`.
- **Web UI не переписывается.** Компоненты работают через прежние `roomsAPI/dmAPI/messagesAPI`; изменения транспорта — в `src/utils/api.ts`.
- **Секреты — только в окружении.** Никаких ключей/URL в исходниках и логах.

## Как добавить API-метод

1. Добавить миграцию (если меняется схема) в `supabase/migrations/V<timestamp>__<name>.sql`.
2. Реализовать SQL в соответствующем репозитории (`backend/.../repo`), транзакционно.
3. Добавить маршрут в `Application.kt`, вызвать `auth(app)` и проверки прав, при необходимости broadcast в `app.hub`.
4. Добавить метод в `shared/.../ConvertApi.kt` и DTO в `shared/model/Models.kt`.
5. При необходимости — тонкий адаптер в `src/utils/api.ts`.
6. Тест: backend integration + shared MockEngine/web adapter.
7. Обновить `API.md`.

## Как добавить экран в Compose

- Состояние — в `AppController` (`StateFlow`), UI — в `App.kt`/новом файле `composeApp/src/commonMain/kotlin/chat/convert/app`.
- Платформенные функции добавляются в `Platform.kt` (expect) и оба actual-файла.
- Не блокировать главный поток: сеть/файлы — в `scope.launch`, тяжёлое — `Dispatchers.IO`.
- Ресурсы звонка освобождаются в `DisposableEffect`/`finally`.

## Отладка

- Backend dev: `./gradlew :backend:devServer`, логи в консоли.
- Android: `adb logcat | grep -E 'chat.convert|AndroidRuntime'`; для физического устройства `adb reverse tcp:8080 tcp:8080`.
- Web: DevTools → Network; проверить `VITE_API_URL`.
- Compose Desktop: `./gradlew :composeApp:run` (на macOS/Linux); для звонков нужен JCEF (входит в дистрибутив Compose Desktop).

## Стиль и ограничения

- Kotlin official style, 4 пробела; TypeScript — без strict (исторические компоненты UI), новые файлы — с явными типами.
- Не добавлять фиктивные данные/заглушки вместо реальных запросов.
- Не включать `CryptoProvider`/старый `utils/crypto.ts` — это незавершённая и небезопасная реализация.
- Старый Edge Function перенесён в `legacy/edge-function/` и не используется/не развёртывается; оставлен только как исторический материал (см. `legacy/README.md`).
