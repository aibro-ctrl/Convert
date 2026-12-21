# Тестирование Convert 2.0

## Автоматические тесты

### Backend — `./gradlew :backend:test`

`BackendIntegrationTest` поднимает настоящий PostgreSQL (embedded, zonky), применяет миграцию, включает роли `authenticated`/`anon` и `auth.uid()`, затем запускает Ktor `testApplication`. Проверяется:

- регистрация/вход, ошибка неверного пароля, первый пользователь — admin, доступ без токена — 401;
- приватность групп и direct-чатов: посторонний получает 403 на чтение, отправку, вступление, голосование, принятие звонка;
- идемпотентность отправки по `clientId` (повтор не создаёт дубль);
- упоминания `@username` и уведомления;
- реакции (идемпотентность), прочтение и сброс unread;
- анонимный опрос: один голос, `voters=[]`, `poll_votes.user_id IS NULL`;
- редактирование/удаление/пересылка, права автора и модератора;
- звонки: старт, входящий список, accept/end, формат LiveKit JWT, изоляция постороннего;
- модерация: мут блокирует отправку, admin-endpoint’ы закрыты для обычного пользователя;
- достижения: whitelist ID;
- **RLS**: под ролью `authenticated` посторонний видит 0 чатов/сообщений, участник — свои; `select email from profiles` запрещён; чужой профиль нельзя обновить.

`FakeAuthGateway` эмулирует GoTrue в тестах; продакшен использует `SupabaseAuthGateway` (GoTrue REST).

### Общая Kotlin-логика — `./gradlew :shared:desktopTest`

`ConvertApiTest` (MockEngine): валидация email/username/пароля/сообщений, вход и сохранение сессии, передача `Authorization`, 401 → refresh → повтор, ошибки с кодом, формат UUID.

### Web — `npm test`, `npm run typecheck`, `npm run build`

`src/utils/__tests__/api.test.ts` (Vitest, 9 тестов): маппинг пользователя, комнат/DM, отправка сообщения с `clientId`, парсинг legacy-текста опроса и анонимность, маппинг результатов опроса, настройки профиля, восстановление пароля, создание DM, сигнализация звонков, сообщения об ошибках.

`npm run typecheck` — `tsc --noEmit` по всему Web-исходнику (кроме исторического Deno-кода и мёртвого крипто-модуля, исключённых в `tsconfig.json`).

### Сквозной smoke развёрнутого API — `scripts/e2e-smoke.mjs`

```bash
API_URL=https://chat.example.com node scripts/e2e-smoke.mjs
```

30 проверок: health, регистрация трёх пользователей, группа, запрет постороннему, сообщение + идемпотентность + упоминание, реакции, прочтение, загрузка и скачивание файла по signed URL, анонимный опрос, direct-чат и пересылка, старт/принятие/завершение звонка и JWT-гранты, запрет admin-endpoint’а, недопустимое достижение.

### CI — `.github/workflows/ci.yml`

Jobs: `web` (typecheck, tests, build), `backend` (backend:test + shared:desktopTest), `docker` (compose config, сборка backend/web образов), `android` (APK + AAB), `windows` (MSI + EXE). `release.yml` по тегу `v*` собирает и публикует артефакты.

## Что реально проверено в среде разработки

| Проверка | Результат |
|---|---|
| `./gradlew :backend:test` | PASS (2 теста: полный API-сценарий с RLS и отдельный тест приватности/идемпотентности закрепления, архива и черновиков) |
| `./gradlew :shared:desktopTest` | PASS |
| `npm run typecheck` | PASS |
| `npm test` (Vitest) | 13/13 PASS (включая настройки чата, устройства, сообщение о rate limit) |
| `npm run build` (Vite) | PASS |
| `./gradlew :composeApp:assembleDebug` | PASS, APK ~22 МБ |
| `./gradlew :composeApp:compileKotlinDesktop` | PASS |
| `./gradlew :composeApp:createDistributable` | PASS (macOS `.app` ~208 МБ, в дистрибутив вошли KCEF/JOGL для WebView-звонков) |
| `cd backend && gradle -c settings.standalone.gradle.kts installDist` (как в backend/Dockerfile) | PASS |
| Установка APK на физический телефон (Samsung SM-A566B, Android 15) | PASS |
| Реальный сценарий на телефоне через `adb reverse` к `backend:devServer`: регистрация → вход → поиск пользователя → открытие чата → отправка «Hello from Android» | PASS (UI и backend) |
| `node scripts/e2e-smoke.mjs` к `backend:devServer` | 30/30 PASS (прогон до редизайна; существующий API-контракт не менялся, добавлены только новые поля и endpoint'ы) |
| UI в браузере (Chromium, 800×600 CSS px): список чатов, фильтры, закреплённые, черновик, архив, чат с реальными сообщениями, composer, панель информации, настройки; тёмная и светлая темы | PASS (скриншоты в ходе сессии) |
| APK после редизайна на физическом телефоне (Samsung SM-A566B, Android 15): экран входа, вход, список чатов (закреплённый чат, «Избранное», черновик, счётчики), шапка группового чата, «Настройки → Оформление» | PASS (скриншоты в ходе сессии) |
| Пересоздание Activity без убийства процесса (системная настройка «Не оставлять активности»): два цикла home → запуск | PASS, 0 крашей (ранее — `KoinApplicationAlreadyStartedException`) |
| Docker Compose config / сборка образов / полный VPS-стек | Не выполнялось в локальной среде (Docker отсутствует); проверяется в CI job `docker` и на VPS |
| Реальные звонки между Android/Web/Windows через LiveKit + TURN | Не выполнялось (нужен развёрнутый LiveKit с публичным IP и TURN-сертификатом) |
| Windows MSI/EXE | Не собиралось локально (macOS); job `windows` в CI |
| FCM push | Не проверялось (нет `google-services.json` владельца) |

## Ручной чек-лист синхронизации (после развёртывания на VPS)

Подготовьте три клиента: Web (`https://DOMAIN`), Android (APK, адрес API — `https://DOMAIN`), Windows (установщик, тот же API). Создайте пользователей A и B, добавьте друг друга в друзья или создайте общий чат.

1. **Android → Web/Windows:** A отправляет текст с Android — появляется в Web и Windows без перезагрузки (WebSocket; при разрыве — polling ≤ 6 с).
2. **Windows → Android:** B отправляет файл (изображение/документ) с Windows — A видит карточку вложения и открывает файл по подписанной ссылке.
3. **Прочтение:** A открывает чат в Web — сообщение B помечается прочитанным в Web; Android/Windows обновляют статус/счётчик.
4. **Звонок:** A инициирует видеозвонок с Android — у B в Windows и Web появляется входящий вызов (≤ 4 с). B принимает в Windows — оба видят/слышат друг друга.
5. **Групповой звонок:** добавьте третьего участника C (Web) — C получает приглашение, подключается, все трое в одной комнате.
6. **Аватар:** A меняет аватар в Android — в Web и Windows отображается новый (событие `user.updated` / обновление списка).
7. **Офлайн:** выключите сеть на Android, отправьте сообщение (оно не уйдёт, показывается ошибка), включите сеть и повторите — дубль не создаётся (`clientId`), сообщение появляется на всех устройствах.
8. **Мультиустройство:** A одновременно в Web и Windows; отправка/прочтение/реакции синхронизируются; звонок можно принять на одном устройстве, на втором он исчезает после accept/end.
9. **TURN:** подключите Android к мобильной сети (NAT), Web — к другой сети; звонок должен установиться через TURN (`turn.DOMAIN:5349` или UDP 3478). Проверьте `sudo ./logs.sh livekit` и `sudo ./status.sh`.
10. **Отсутствие разрешений:** запретите камеру/микрофон — звонок не падает, показывается понятное сообщение.
11. **Восстановление соединения:** во время звонка кратковременно отключите Wi-Fi на Android — статус «Переподключение…», затем звонок продолжается.

## Отладка тестов

- Backend: `./gradlew :backend:test --info`; отчёт `backend/build/reports/tests/test/index.html`.
- Embedded PostgreSQL при первом запуске скачивает бинарники из Maven; в закрытой сети тест не запустится.
- Web: `npx vitest run --reporter=verbose`.
- Android instrumented-тесты требуют эмулятор/устройство; базовый smoke выполнен вручную через `adb` (см. таблицу выше).
