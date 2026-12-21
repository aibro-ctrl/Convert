# PROGRESS — состояние работ по модернизации Convert

Обновлено: 2026-12-21. Ветка: `main`. Исходное состояние 1.x сохранено тегом `backup/pre-modernization`.

## Краткий итог

Выполнены фазы 1–12 в объёме, который можно собрать и проверить в текущей среде: аудит и документация, новая архитектура, KMP-модуль, backend на Ktor/PostgreSQL с RLS, Android-приложение (собрано и установлено на физический телефон), Windows-приложение (компилируется, установщик собирается в CI), перевод Web на новый API, звонки LiveKit, система развёртывания VPS, тесты и CI. Не выполнены и не заявлены как готовые: реальный прогон полного VPS-стека и звонков через TURN (нет Docker/VPS в среде), Windows-установщик (macOS), FCM без ключей владельца, ETL старых данных 1.x.

## Что сделано по фазам

### Фаза 1 — Аудит и инвентаризация — ЗАВЕРШЕНА
- `AUDIT.md`, `FEATURES.md`, `BUGS.md`, `MIGRATION.md`.
- Прочитаны все исходники frontend и backend 1.x, зафиксированы критические уязвимости (SEC-01…SEC-18) и функциональные баги (BUG-01…BUG-30).

### Фаза 2 — Архитектура — ЗАВЕРШЕНА
- `ARCHITECTURE.md`: диаграмма, компоненты, синхронизация, звонки, развёртывание, ограничения.
- Решение: отказаться от псевдо-E2EE и двух систем DM; единый `conversations`; Ktor backend + Supabase Auth/DB/Storage; LiveKit + встроенный TURN.

### Фаза 3 — KMP-структура — ЗАВЕРШЕНА
- `shared/`: модели, DTO, валидация, `ConvertApi` (Ktor), `RealtimeClient` (WebSocket, auth первым кадром, backoff), `ChatCache` (SQLDelight), `SessionStore`, HTTP-движки Android (OkHttp) и Desktop (Java).
- Тесты `shared/desktopTest` — PASS.

### Фаза 4 — Backend и БД — ЗАВЕРШЕНА (код и тесты)
- `backend/`: Ktor 3, HikariCP, Flyway, JDBC-репозитории, Supabase Auth Gateway, Storage (Supabase + локальный dev), медиа-прокси с HMAC, LiveKit JWT, WebSocket-хаб, rate limiting, CORS, редактируемые логи.
- `supabase/migrations/V20261221000100__convert_core.sql`: 19 таблиц, индексы, FK, CHECK, RLS, колоночные гранты, Storage bucket и политики.
- `BackendIntegrationTest`: полный API-сценарий + RLS — PASS.
- `DevServer` для локальной разработки без Docker.
- `scripts/e2e-smoke.mjs`: 30/30 проверок против `backend:devServer` — PASS.

### Фаза 5 — Android — РЕАЛИЗОВАНА И ПРОВЕРЕНА НА УСТРОЙСТВЕ
- `composeApp` (android): Compose Material3, Koin, EncryptedSharedPreferences, SQLDelight-кэш, Ktor, WebView-звонки LiveKit, локальные уведомления, опциональный FCM.
- `assembleDebug` — PASS; APK установлен на Samsung SM-A566B (Android 15).
- На устройстве проверено: экран входа, регистрация, главный экран, поиск пользователей, открытие личного чата, отправка сообщения «Hello from Android» (сообщение отображается в чате; backend `devServer` его сохранил).

### Фаза 6 — Windows — КОД ГОТОВ, УПАКОВКА В CI
- `composeApp` (desktop): Compose Desktop, трей, сворачивание в трей, уведомления трея, автозапуск через реестр Windows, настройки, звонки через встроенный WebView (JCEF) со страницей `/call`.
- `:composeApp:compileKotlinDesktop` — PASS.
- `:composeApp:createDistributable` — PASS (собран macOS `.app` ~208 МБ с KCEF/JOGL, что подтверждает упаковку runtime для WebView-звонков).
- `packageMsi`/`packageExe` настроены в `composeApp/build.gradle.kts`, job `windows` в CI и `Release`. Локально на macOS не запускались.

### Фаза 7 — Web — ЗАВЕРШЕНА
- `src/utils/api.ts` полностью переписан как адаптер к `/api/v1` с сохранением старых методов и форм ответов.
- Исправлены: восстановление пароля, `toast`, удаление DM, `SelectItem`, вкладка «Друзья», сброс непрочитанных, отметка уведомлений, анонимность опросов, жалобы на `roomsAPI.delete`, `temp_password`, `info.tsx` без секретов, `lang=ru`, заглушки управления комнатой, блокировка/удаление в профиле, подсветка достижений без мигания.
- Псевдо-E2EE отключено для новых сообщений; legacy-сообщения читаются.
- `CallProvider`/`CallOverlay` на вендоренном LiveKit Web SDK: входящие/исходящие звонки, устройства, переключение камер, демонстрация экрана (publication ScreenShare), освобождение ресурсов.
- `tsc --noEmit`, 9 тестов Vitest, `vite build` — PASS.

### Фаза 8 — Звонки — КОД ГОТОВ, ИНТЕГРАЦИОННО НЕ ПРОВЕРЕН НА РЕАЛЬНОМ LIVEKIT
- Backend: `call_sessions`, `call_participants`, выдача JWT только участникам чата, один активный звонок на чат, accept/decline/end/leave, события WebSocket.
- LiveKit: `livekit/livekit-server:v1.14.1`, встроенный TURN (UDP 3478, TLS 5349) с сертификатом от Caddy, UDP 50000–50100, TCP 7881.
- Страница `/call` + вендоренный `livekit-client.esm.mjs` для Android/Desktop WebView.
- Не проверено: медиа-соединение между реальными устройствами через TURN (требуется VPS с публичным IP и DNS).

### Фаза 9 — Автоматическое развёртывание VPS — КОД ГОТОВ, НЕ ЗАПУСКАЛСЯ В ЭТОЙ СРЕДЕ
- `deployment/install.sh`, `update.sh`, `backup.sh`, `restore.sh`, `status.sh`, `logs.sh`, `uninstall.sh`, `sync-turn-cert.sh`, `_lib.sh`.
- `docker-compose.base.yml` (вендоренный Supabase self-hosted) + `docker-compose.convert.yml` (backend, livekit, caddy, web).
- `Caddyfile`, `livekit.yaml.tpl`, `web.Dockerfile`, `nginx.conf`, `.env.example`.
- Standalone-сборка backend (`gradle -c settings.standalone.gradle.kts installDist`, как в `backend/Dockerfile`) — PASS.
- Все shell-скрипты проходят `bash -n`; YAML-файлы валидны (PyYAML).
- Ограничение среды: Docker отсутствует, поэтому `docker compose config`, сборка образов и установка на VPS не выполнялись локально; они включены в CI job `docker`.

### Фаза 10 — Тестирование — ВЫПОЛНЕНО ЧАСТИЧНО
- Пройдено: backend integration (включая RLS), shared tests, web typecheck/tests/build, Android build + установка + ручной сценарий на телефоне, e2e smoke 30/30.
- Не пройдено: звонки Android↔Web↔Windows на реальном LiveKit/TURN, Windows MSI/EXE, FCM, полный VPS install.
- Чек-лист ручной проверки — в `TESTING.md`.

### Фаза 11 — CI/CD — ГОТОВО
- `.github/workflows/ci.yml`: web, backend, docker, android, windows.
- `.github/workflows/release.yml`: сборка и публикация APK/AAB, MSI/EXE, web tar.gz по тегу `v*`.

### Фаза 12 — Документация — ГОТОВА
- `README.md`, `ARCHITECTURE.md`, `INSTALL.md`, `UPDATE.md`, `BACKUP.md`, `API.md`, `DATABASE.md`, `SECURITY.md`, `DEVELOPMENT.md`, `TESTING.md`, `PROGRESS.md`, а также `AUDIT.md`, `FEATURES.md`, `BUGS.md`, `MIGRATION.md`.

## Что не работает / не проверено (честный список)

1. **Полный серверный стек на VPS** не запускался: нет Docker в среде. Возможны правки при первом реальном `install.sh` (теги образов Supabase, маршруты Envoy, здоровье сервисов).
2. **Реальные звонки** через LiveKit/TURN не выполнялись; проверены только сигнализация, выдача и структура JWT, сборка клиентов.
3. **Windows-установщик** не собирался на этой машине; код компилируется, CI настроен.
4. **FCM push** не тестировался без `google-services.json`.
5. **ETL данных 1.x** не реализован: `MIGRATION.md` описывает правила, но скрипта импорта `kv_store_b0f1e6d5` в репозитории нет.
6. **Web:** остались исторические polling-интервалы (2–15 с) и часть частично исправленных багов (см. `BUGS.md`: BUG-11, BUG-12, BUG-20, BUG-26, BUG-30). Web не использует WebSocket для сообщений (кроме звонковых REST-запросов), поэтому синхронизация Web с Android/Windows идёт через polling до 3–6 с.
7. **Старый Edge Function** перенесён в `legacy/edge-function/` (не собирается и не развёртывается, см. `legacy/README.md`); физическое удаление возможно отдельным коммитом после согласования.
8. **Горизонтальное масштабирование** realtime-хаба не реализовано (одна реплика backend).
9. **Автообновление Windows** реализовано только как доставка новых установщиков через релизы; тихая установка не выполняется.
10. **Демонстрация экрана в звонках** отображается, если публикация ScreenShare уже создана, но отдельной кнопки «Поделиться экраном» в панели управления нет.

## Изменённые и добавленные файлы (основное)

- Документация: `AUDIT.md`, `FEATURES.md`, `BUGS.md`, `ARCHITECTURE.md`, `MIGRATION.md`, `README.md`, `INSTALL.md`, `UPDATE.md`, `BACKUP.md`, `API.md`, `DATABASE.md`, `SECURITY.md`, `DEVELOPMENT.md`, `TESTING.md`, `PROGRESS.md`.
- Gradle: `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `gradlew`, `gradle/wrapper/*`, `local.properties` (не коммитится).
- Backend: `backend/build.gradle.kts`, `backend/Dockerfile`, `backend/settings.standalone.gradle.kts`, `backend/src/main/kotlin/chat/convert/backend/**`, `backend/src/main/resources/static/{call.html,livekit-client.esm.mjs}`, `backend/src/test/kotlin/**`.
- БД: `supabase/migrations/V20261221000100__convert_core.sql`.
- Shared: `shared/build.gradle.kts`, `shared/src/commonMain/**`, `shared/src/androidMain/**`, `shared/src/desktopMain/**`, `shared/src/commonTest/**`.
- Compose: `composeApp/build.gradle.kts`, `composeApp/src/commonMain/**`, `composeApp/src/androidMain/**`, `composeApp/src/desktopMain/**`.
- Web: `src/utils/api.ts`, `src/contexts/CallContext.tsx`, `src/components/Call` (в составе контекста), `src/components/ui/sonner.tsx`, `src/components/ui/button.tsx`, `src/components/ui/icons.tsx`, `src/components/ui/select.tsx`, `src/components/ui/chart.tsx`, `src/components/Auth/ResetPassword.tsx`, `src/components/Auth/Login.tsx`, `src/App.tsx`, `src/contexts/AuthContext.tsx`, `src/contexts/ConnectionContext.tsx`, `src/contexts/SessionCryptoContext.tsx`, `src/contexts/AchievementsContext.tsx` (без изменений), `src/components/Chat/*`, `src/components/Profile/*`, `src/utils/messageEncryption.ts`, `src/utils/sessionCrypto.ts`, `src/utils/supabase/info.tsx`, `src/utils/__tests__/api.test.ts`, `src/vendor/livekit-client.mjs`, `src/vendor/livekit-client.d.ts`.
- Deployment: `deployment/*` (кроме генерируемых `.env`, `livekit.yaml`, `certs/`, `backups/`).
- CI: `.github/workflows/ci.yml`, `.github/workflows/release.yml`.
- Прочее: `scripts/e2e-smoke.mjs`, `package.json`, `package-lock.json`, `tsconfig.json`, `.gitignore`, `.dockerignore`, `index.html`.

## С какого шага продолжать

1. Запушить ветку и прогнать GitHub Actions (особенно job `docker`, `windows`, `android`).
2. На тестовом VPS с чистой Ubuntu выполнить `deployment/install.sh`; исправить возможные несовместимости compose/образов; проверить `status.sh`, `backup.sh`, `restore.sh`.
3. Развернуть три клиента, пройти чек-лист `TESTING.md`, особенно звонки через TURN и групповые звонки.
4. Реализовать ETL `scripts/migrate-legacy.mjs` (Node + `pg`) по правилам `MIGRATION.md`, покрыть тестом на синтетической `kv_store_b0f1e6d5`.
5. Добавить WebSocket-подписку в Web (единый `RealtimeProvider`) и убрать лишние polling-интервалы; закрыть оставшиеся частичные баги.
6. Удалить `legacy/edge-function` после согласования (сейчас перенесён и не развёртывается).
7. Подключить FCM (`google-services.json`) и проверить push на реальном устройстве.
