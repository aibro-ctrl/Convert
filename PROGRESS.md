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

## Редизайн UI (Convert Design System) — выполнено в объёме текущей среды

Документация: `DESIGN_SYSTEM.md` (токены, типографика, отступы, скругления, тени, иконки, компоненты, анимации, адаптивность, доступность).

### Backend и БД (минимальные обратимые расширения, бизнес-логика не менялась)
- Миграция `supabase/migrations/V20261222000100__conversation_member_prefs.sql`: `conversation_members.pinned_at`, `archived_at`, `draft` + частичные индексы; индекс `user_devices (user_id, last_seen_at desc)`.
- `ConversationDto`: `isPinned`, `isArchived`, `pinnedAt`, `archivedAt`, `draft`. Список чатов сортирует закреплённые первыми.
- `PATCH /api/v1/conversations/{id}/preferences` — личные закрепление/архив/черновик (черновик ≤ 4000 символов), только для участника; событие `conversation.updated` отправляется только этому пользователю.
- `GET /api/v1/devices`, `DELETE /api/v1/devices/{id}` — список и удаление только своих устройств.
- Backend-тест `conversation preferences are private, idempotent and authorized`: PASS (проверены приватность между участниками, 403 постороннему, снятие закрепления при архивации, идемпотентность, лимит черновика).

### Web
- `ThemeContext` переписан: `light` / `dark` / `system`, реакция на смену темы ОС, миграция старых значений `app-theme`, сохранение в `convert-theme`.
- `UiPreferencesContext`: размер текста сообщений, масштаб интерфейса, 4 варианта обоев, анимации (с учётом `prefers-reduced-motion`), звук входящих, превью, поведение Enter / Ctrl+Enter, автозагрузка медиа, автовоспроизведение, компактный список, показ статуса «в сети»; всё применяется к DOM и сохраняется в `convert-ui-prefs`.
- `src/styles/convert.css`: полная система токенов (переопределяет shadcn-переменные для старых компонентов) и компоненты оболочки.
- `App.tsx` переписан: рейка навигации (логотип, чаты, контакты, уведомления, настройки, переключатель темы, аватар), список чатов, основная область, панель информации, мобильная нижняя навигация и поочерёдный показ списка/чата на узких экранах.
- `ChatListPanel`: фильтры «Все / Личные / Группы / Каналы / Избранное / Архив», секции «Закреплённые / Все чаты / Открытые чаты», поиск по чатам, людям (сервер) и сообщениям (последние 6 чатов, до 12 результатов), контекстное меню (закрепить, архив, уведомления, прочитать, удалить/покинуть), диалог нового чата (личный/группа), редактор черновика.
- `ContactsPanel`: друзья, входящие заявки (принять/отклонить), глобальный поиск людей, добавить в друзья, написать, удалить из друзей.
- `NotificationsList`: список уведомлений, прочитать все, скрыть, переход в чат/профиль, принять/отклонить заявку.
- `SettingsPanel`: 12 разделов — профиль (имя, статус, аватар), аккаунт (email, выход), конфиденциальность (серверные `privacy_*`), безопасность (смена пароля), уведомления (звук, превью, разрешение браузера), чаты, внешний вид (тема, размер текста, масштаб, обои, анимации), язык, устройства и сеансы (список/добавление/удаление), звонки и аудио (устройства по умолчанию), хранилище (размер и очистка кэша), о приложении.
- `InfoPanel`: аватар/статус, действия (профиль, звонок, видео, звук), закрепление/архив/удаление, вкладки «Медиа / Файлы / Ссылки / Голос» из реальных сообщений, участники с ролями.
- `ChatRoom`: новая шапка (аватар, статус, звонки, поиск, меню, информация), закреплённое сообщение как кликабельная плашка, поиск по чату (Ctrl+F), разделители дат, скелетоны загрузки, composer с исправленной геометрией.
- `MessageBubble`: пузыри на токенах, мета-строка с временем, «изменено» и галочками ✓/✓✓ (по `readBy`).
- `MessageInput`: поведение Enter / Shift+Enter / Ctrl+Enter берётся из настроек.
- `CallContext`: выбранные в настройках микрофон/камера/динамик применяются к новому звонку.
- Горячие клавиши: Ctrl/⌘+K, Ctrl/⌘+N, Ctrl/⌘+, , Ctrl/⌘+F, Esc.
- Тесты: Vitest 13/13 PASS (добавлены проверки preferences, избранного/участников, устройств, сообщения при 429), `tsc --noEmit` PASS, `vite build` PASS.

### Compose (Android + Windows)
- `Theme.kt`: `ConvertColors` (те же токены, что в Web), `ConvertTypography`, `ConvertShapes`, `ConvertTheme(themeSetting)`.
- `AppSettings`: `theme` (`system`/`light`/`dark`), `messageTextSize` (`sm`/`md`/`lg`); выбор — в «Настройки → Оформление», применяется сразу.
- `ConversationListPane`: поиск, чипы фильтров, сортировка с закреплёнными, бейджи «в архиве»/закрепление/черновик, градиентные аватары с точкой онлайн, долгое нажатие (мышь/палец) → меню «Закрепить / В архив / Уведомления / Покинуть или присоединиться».
- `MessageRow`: пузыри из `ConvertColors`, галочки ✓/✓✓, настраиваемый размер текста.
- `shared`: модель `Conversation` расширена `isPinned/isArchived/pinnedAt/archivedAt/draft`; `ConvertApi.setConversationPrefs`; `AppController.togglePinned/toggleArchived`.
- Проверено: `:shared:desktopTest`, `:composeApp:compileKotlinDesktop`, `:composeApp:assembleDebug` — PASS.

### Что в редизайне не проверено или ограничено
- Десктопная раскладка Web (≥ 1180 px: рейка + список + чат + правая панель одновременно) не проверялась визуально в браузере: встроенный браузер сессии имеет viewport 800×600 CSS px, поэтому проверены мобильная раскладка (≤ 860 px) и накладывающаяся панель информации. Правила для ≥ 1180 px написаны, но требуют взгляда на широком экране.
- Реальный drag-and-drop сортировки чатов не реализован: порядок определяется закреплением и временем последнего сообщения (как в Telegram); в ТЗ это было «там, где уместно».
- Пересылка в Web по-прежнему использует старый диалог, который показывает только комнаты (BUG-12, частично).
- Web сохраняет polling (4 с для списка, 3 с для сообщений); WebSocket-подписка в Web не добавлена.
- Панель информации загружает последние 100 сообщений для вкладок «Медиа/Файлы/Ссылки/Голос»; для очень длинных историй это не полный архив вложений.
- Глобальный поиск по сообщениям в Web ограничен 6 последними чатами; полнотекстовый поиск по всем чатам доступен только в рамках открытого чата.
- Язык интерфейса только русский; переключатель языков намеренно не добавлен.
- Автозагрузка медиа и автовоспроизведение в Web подключены к `MessageBubble`/`VideoPlayer`: при отключённой автозагрузке изображения и видео показывают кнопку «Показать», при включённом автовоспроизведении видео запускается без звука. Проверено типами и сборкой; визуально с реальным видео не проверялось.
- APK после редизайна установлен на физический телефон (Samsung SM-A566B, Android 15) и проверен вручную: новый экран входа, вход, список чатов с фильтрами/закреплёнными/черновиком/архивом, шапка чата, экран настроек («Оформление» с выбором темы и размера текста). Исправлены найденные на устройстве дефекты: переполнение чипов темы, сжатие заголовка чата из-за лишних кнопок в шапке (второстепенные действия перенесены в меню ⋮), двойная звезда у «Избранного», время в UTC вместо локального, акцентные цвета нижней навигации.
- Исправлен давний краш Android при пересоздании Activity (`KoinApplicationAlreadyStartedException`): вместо глобального `startKoin` используется локальный `koinApplication`, закрываемый вместе с композицией. Проверено с включённой системной опцией «Не оставлять активности» (Activity пересоздаётся, процесс остаётся) — крашей нет.

## Редизайн v2 — Convert Messenger (Premium Minimalism, градиент Purple → Blue)

Причина итерации: первый вариант редизайна сохранял старую индиго-палитру и не совпадал с присланным макетом; по итогам обратной связи визуальный язык заменён на Convert Messenger.

### Что сделано
- **Палитра и токены**: точные значения из макета (Dark `#11131C / #1B1E2B / #292D40 / #713BFF / #2785FF / #F5F6FC / #9BA2B7 / #35D58A / #FF526B`; Light `#F5F6FA / #FFFFFF / #E9ECF4 / #6938EF / #2477E8 / #171927 / #737B91`) в `convert.css` и `Theme.kt`; фирменный градиент `--cv-gradient` для знака, главных кнопок, активной навигации и исходящих сообщений.
- **Бренд**: SVG-знак «C» (`ConvertLogoMark`), фавикон `public/favicon.svg`, шрифт Inter (Google Fonts + системный fallback), заголовок страницы «Convert Messenger».
- **Экран входа Web** (`src/components/Auth/AuthScreen.tsx`, новый, взамен legacy Login/Register/ResetPassword): брендовая область со знаком «C», слоганом и плавающими карточками; карточка с сегментированными вкладками «Вход / Регистрация»; вход по email или username; показать/скрыть пароль; «Запомнить меня» (localStorage ↔ sessionStorage); восстановление пароля и форма нового пароля по recovery-ссылке; регистрация с проверкой доступности username (`GET /auth/check-username`), индикатором надёжности пароля, проверкой совпадения, согласием с условиями (модалки с текстами), состоянием загрузки и экраном «Подтвердите email». OAuth-кнопки намеренно отсутствуют.
- **Backend**: `POST /auth/login` принимает `identifier` (email или username; username резолвится в email на сервере); `GET /auth/check-username`; тесты дополнены.
- **Web-оболочка**: рейка 92 px со знаком «C», подписями и градиентным активным пунктом; список чатов 360 px с поиском, чипами «Все / Личные / Группы / Архив / Избранное / Каналы», секциями «Закреплённые / Все чаты / Открытые чаты», фото-аватарами; свайпы строк (влево — «Закрепить / В архив / Удалить», вправо — «Прочитано / Без звука») на pointer-событиях, работают мышью и пальцем; контекстное меню и «⋯» сохранены.
- **Web-чат**: градиентные исходящие пузыри, фото-аватары, шапка с фото/статусом, composer-пилюля с градиентной круглой кнопкой отправки; панель информации открывается третьей колонкой на ≥ 1240 px (как в макете) и оверлеем на планшете/телефоне; обои по умолчанию — «Минимализм» (плоский фон), доступны «Точки», «Сияние», «Линии».
- **Compose**: `ConvertLogo`, `GradientButton`, `GradientIconButton`, `Avatar` с загрузкой фото по сети (ожидаемые `loadImageBitmap` в Android/Desktop actuals), полностью новый `AuthScreen` (вкладки, поля, проверка username, индикатор пароля, условия, восстановление, экран подтверждения email), список чатов с поиском, чипами и свайпами (`SwipeableChatRow` на `detectHorizontalDragGestures` + `Animatable`), чат с градиентными пузырями и новым composer, брендированная рейка на широком экране, пустое состояние со знаком «C», исправлено отображение превью голосовых/медиа в `Conversation.preview`.
- **Исправлено в shared**: `setConversationPrefs` теперь читает обёртку `{conversation}` (раньше закрепление/архив на Compose применялись на сервере, но показывали ошибку парсинга).

### Проверено
- Backend-тесты (2) — PASS; `:shared:desktopTest`, `:composeApp:compileKotlinDesktop`, `:composeApp:assembleDebug` — PASS.
- Web: `tsc --noEmit`, Vitest **15/15**, `vite build` — PASS.
- В браузере: экран входа (светлая/тёмная), вход по username, список чатов, чат, панель информации, десктопная раскладка 1440 px через iframe-превью, свайп-действия.
- На телефоне Samsung SM-A566B (Android 15): установлен APK, вход по username, список с фото-аватарами, свайп влево (`adb shell input swipe`), нажатие «Закрепить» (чат переместился в закреплённые, ошибок нет), открытие чата с градиентными пузырями.

### Ограничения этой итерации
- Compose Desktop-окно (Windows/macOS) визуально не запускалось: проверены только компиляция `compileKotlinDesktop` и Android-сборка; брендированная рейка и свайп мышью на desktop ожидают проверки на Windows.
- В Compose нет «Запомнить меня» (сессия хранится в защищённом хранилище устройства) и ссылки на политику как отдельных экранов — текст условий показывается в Web-модалках; в Compose чекбокс согласия без раскрывающего текста.
- В Compose свайп влево по строке открывает «Закрепить / В архив»; «Удалить» и «Прочитано» доступны из меню долгого нажатия и шапки чата; в Web свайп влево также содержит «Удалить», свайп вправо — «Прочитано / Без звука».
- Экран входа Compose проверен в светлой теме (системная тема устройства); тёмная тема использует те же токены, что проверенный тёмный Web.
- Реальные фото-аватары зависят от доступности `PUBLIC_URL` сервера из клиента (в локальном тесте — `http://localhost:8080` + `adb reverse`).

## Итерация v2.1 — исправления мобильного клиента, медиа и паритета (текущая)

Причина: обратная связь после второго редизайна — устаревшие меню вложений и эмодзи, «мигание» аватаров, ссылки вместо голосовых/файлов в превью, отсутствие голосовых и кружков в Android-приложении, несовпадение настроек, недоступные достижения.

### Что сделано
- **Web: меню композера переделаны под Convert**: единая панель «Прикрепить» (Кружок, Фото и видео, Камера, Файл, Опрос) вместо старых «Камера/Галерея» и long-press; новый пикер эмодзи (`cv-emoji`) с категориями, поиском по русским/английским ключевым словам и ровной сеткой без «стеклянных» градиентов; панель записи голосового (`cv-recbar`: пульсирующая точка, таймер, анимированная волна, отмена/отправка); запись кружка (`cv-vnote-overlay`: круглый предпросмотр, таймер до 60 с, переключение камеры, отмена/отправка).
- **Кружки (`video_note`)**: новый тип сообщения на backend (+миграция check-constraint), отправка из Web и Android, круглый плеер в Web (`CircleVideoMessage`) и Android (`PlatformVideoNote` на `VideoView`), превью «Видеосообщение (кружок)» в списке чатов и цитатах.
- **Web: голосовые сообщения**: новый компактный плеер `SimpleAudioPlayer` (кнопка play, кликабельная волна, время, скорость 1×/1.5×/2×); запись выбирает поддерживаемый браузером MIME (`webm/opus`, `mp4`, `ogg`).
- **Файлы и превью**: `src/utils/messagePreview.ts` (`previewOf`, `isAttachmentLike`, `parseFileLink`) — голосовые, кружки, файлы и изображения больше не показываются ссылками в списке чатов, цитатах, уведомлениях и вкладке «Ссылки» панели информации (вложения туда не попадают); в пузыре файл `📎 [имя](url)` рендерится карточкой с иконкой и скачиванием; в `shared` аналогично обновлён `Conversation.preview`, на backend — `replyToPreview` (`humanizePreview`).
- **«Мигание» аватаров**: причина — сервер подписывал новый URL с новой `expires` при каждом запросе списка (раз в 6 с), а Compose сбрасывал bitmap при смене URL. Исправлено: `MediaUrlSigner.url` округляет `expires` до часовой границы; Compose `Avatar` кэширует bitmap по стабильному пути без query и не сбрасывает уже загруженное изображение.
- **Android: голосовые и кружки**: `VoiceRecorder` (MediaRecorder, AAC/M4A), `AudioPlayer` (MediaPlayer), `PlatformVideoNote` (VideoView с подавлением системного диалога ошибки), `rememberVideoNotePicker` (системная камера, `ACTION_VIDEO_CAPTURE`, до 60 с), `rememberPhotoPicker` (снимок в камеру), `rememberPermissionRequest`; в `ChatPane` — градиентная кнопка микрофона, запись с таймером/отменой/отправкой (до 5 минут), кнопка кружка, меню «Прикрепить» (Кружок, Фото и видео, Камера, Файл), голосовые пузыри с кнопкой воспроизведения, карточки файлов/изображений/видео. `AppController.uploadAndSend` принимает `typeOverride` (`voice`, `video_note`).
- **Паритет настроек**: `AppSettings` расширен теми же переключателями, что Web (`animations`, `sounds`, `messagePreview`, `enterToSend`, `autoDownloadMedia`, `autoplayVideo`, `compactChats`, `showOnlineStatus`); `SettingsPane` в Compose разбит на разделы «Профиль», «Оформление», «Чаты», «Уведомления», «Достижения», «Устройства» (реальный список `GET /devices` и удаление), «Сервер», «О приложении». В Web в «Настройки → Достижения» добавлен раздел с `AchievementsPanel`.
- **Достижения**: в Compose добавлен каталог из 28 достижений и экран прогресса (`GET /achievements/me`, обновляется вместе с `refreshAll`); уведомления о достижениях и входящих сообщениях в Web переведены на Convert-стиль (`cv-ach-toast`, `cv-notif-toast`) вместо старых градиентных карточек.

### Проверено
- Web: `tsc --noEmit`, Vitest **17/17** (добавлены тесты `messagePreview`), `vite build` — PASS. В браузере проверены новый пикер эмодзи, панель «Прикрепить», настройки → «Достижения».
- Backend: `:backend:test` PASS (миграция `V20261223000100__video_note.sql` применяется Flyway).
- Compose: `:shared:desktopTest`, `:composeApp:compileKotlinDesktop`, `:composeApp:assembleDebug` — PASS.
- Android (Samsung SM-A566B): вход, список чатов, запись и отправка голосового (отображается пузырём с волной), съёмка кружка через системную камеру и отправка (круглый пузырь, превью в списке «Видеосообщение (кружок)»), новый экран настроек; крашей 0, системный диалог ошибки видео подавлен.

### Ограничения
- Воспроизведение кружка на Android зависит от кодека, записанного системной камерой: при ошибке плеер тихо возвращается к постеру (без системного диалога); на Web воспроизведение зависит от браузера.
- На Compose Desktop (Windows/macOS) запись голосовых/кружков пока недоступна (можно отправить готовый файл через «Прикрепить»), воспроизведение аудио на Desktop не реализовано; проверена только компиляция.
- Полный паритет 12 разделов Web и 8 разделов Compose не буквальный: «Аккаунт»/«Безопасность» в Compose находятся на вкладке «Профиль», «Язык»/«Звонки»/«Хранилище» в Compose отсутствуют (в Web язык только русский, остальные разделы — справочные).
- Голосовые/кружки, отправленные из Web, и файлы в Web по-прежнему передаются как markdown-ссылка `📎 [имя](url)` для файлов (рендерится карточкой); тип `file` используется в Compose.

## Итерация v2.2 — кружки, эмодзи, единая кнопка записи, лёгкий экран звонка

### Что сделано
- **Фон вокруг кружков убран**: в Web видео-сообщение рендерится сразу кругом 196 px без градиентного пузыря (мета — пилюля поверх); в Compose `MessageRow` для `video_note` рисует прозрачный контейнер с мета-пилюлей.
- **Воспроизведение кружков на Android**: `PlatformVideoNote` переведён с `VideoView` на Media3 ExoPlayer (`PlayerView`, `RESIZE_MODE_ZOOM`, повтор, без системных диалогов); backend `/api/v1/media/...` теперь поддерживает HTTP Range (`Accept-Ranges`, `206 Partial Content`), чтобы MP4 с `moov` в конце воспроизводился и перематывался. На Web `CircleVideoMessage` проигрывает кружок по клику.
- **Эмодзи в мобильном приложении**: в Composer Compose добавлена кнопка эмодзи и диалог `EmojiPickerDialog` (6 категорий, сетка 8 колонок, вставка в текст).
- **Позиционирование пикера эмодзи в Web исправлено**: убран `autoFocus` (на телефоне клавиатура сдвигала окно), позиция считается от кнопки и жёстко ограничивается viewport; на узких экранах (≤600 px) — компактная панель над строкой ввода; сетка получила фиксированную высоту строк.
- **Одна кнопка записи (Web и Compose)**: микрофон и кружок объединены. Короткое нажатие фиксирует запись голосового (отправка/отмена в панели записи), удержание ≥250 мс — отправка голосового по отпусканию, удержание 3 секунды переключает тот же жест на запись кружка. Отдельная кнопка камеры из composer убрана; «Кружок» остался в меню «Прикрепить».
- **Экран звонка переработан (Web + Android WebView)**: вместо тяжёлых панелей и селектов — полноэкранное видео, плавающая плашка с названием/статусом и нижний док с круглыми иконками (микрофон, камера, смена камеры, завершение). В мобильном WebView собственный кадр — PiP-карточка сверху справа; на Web — плитки участников. Выбор устройств по умолчанию вынесен в «Настройки → Звонки и аудио» (Web/Desktop).
- **Камера в WebView на Android**: `call.html` фиксирует layout (`position: fixed`, запрет прокрутки, safe-area), явно выбирает фронтальную камеру с перебором устройств при ошибке (устранена ошибка «Could not start video source»), WebView загружает `/call` с `LOAD_NO_CACHE`.
- **Тестовый видеозвонок ПК ↔ телефон**: поднят локальный LiveKit v1.44.1 (собран из исходников, `enable_loopback_candidate: true`, `adb reverse` для 7880/7881), backend `devServer` + `seed_demo.py`. ПК (Chromium) вошёл как `phone_demo` (Алина Петрова), телефон — как `maksim` (Максим Орлов); звонок из DM «Максим Орлов» → «Принять» на телефоне → оба участника в одной комнате, на ПК отображается живое видео с камеры телефона, на телефоне — плитка собеседника и минимальный док; смена камеры и камера на телефоне работают.

### Проверено
- `:backend:test`, `:shared:desktopTest`, `:composeApp:compileKotlinDesktop`, `:composeApp:assembleDebug` — PASS; Web `tsc`, Vitest 17/17, `vite build` — PASS.
- В браузере: новый экран звонка (плашка, плитки, док из 4 круглых кнопок), пикер эмодзи (границы 371..739 × 186..626 при viewport 800×656, без обрезки).
- На Samsung SM-A566B: новый экран звонка (плашка «Алина Петрова · Подключено», PiP локальной камеры, 4 круглые кнопки, зелёная обводка активного), входящий вызов, реальный обмен видео с ПК.

### Ограничения
- Встроенный браузер OpenCode на ПК не выдаёт доступ к камере/микрофону, поэтому на телефоне собеседник отображается аватаром «АП»; видео с камеры телефона на ПК приходит (проверено). В обычном браузере с разрешениями камера ПК также будет работать.
- На Compose Desktop (Windows/macOS) звонок, как и раньше, открывается через WebView с тем же `call.html`; запись голосовых/кружков на Desktop не реализована.
- Автовоспроизведение кружка на Android зависит от кодека; ExoPlayer корректно обрабатывает H.264/HEVC, при ошибке возвращается к постеру.

## Итерация v2.3 — фикс «мигания» списка при входе, качество видео в звонках, доступ к камере на macOS

- **Мобильный вход без вспышки старого списка**: `onLoggedIn` больше не подставляет кэш прошлой сессии; при входе состояние прошлого аккаунта очищается (`clearSessionState`), показывается индикатор «Загрузка чатов…» до прихода свежего списка; при неудачном восстановлении сессии кэш также очищается.
- **Качество видео в звонках**: Web и `call.html` переведены на захват 720p (1280×720, до 2 Мбит/с, 30 fps) с simulcast-слоями 360p/720p — большие плитки получают чёткий слой, слабая сеть автоматически опускается на 360p. В мобильном WebView при ошибке 720p камера автоматически переключается на 360p (перебор устройств + разрешений).
- **Локальное превью на Web**: `VideoView` теперь выставляет `muted`/`autoplay`/`playsInline` до `track.attach()` и повторно вызывает `play()` на `loadedmetadata`/`canplay` — локальная плитка больше не остаётся чёрной из-за autoplay-политики.
- **Доступ к камере и микрофону для OpenCode на macOS**: сброшены TCC-разрешения (`tccutil reset Camera/Microphone` для `ai.opencode.desktop` и `co.anomaly.opencode.browser-engine`) и повторно вызван запрос через кнопку в браузере; первый тест вернул «камера и микрофон доступны, 640×480 @ 30 fps». Для последующих вызовов macOS снова показывает системный запрос — его нужно подтвердить кнопкой «Разрешить» на экране.

## Итерация v2.4 — диагностика «чёрного экрана» камеры в браузере OpenCode и запасной путь

- **Причина найдена на уровне окружения**: тестовая страница с «сырым» `navigator.mediaDevices.getUserMedia` в том же встроенном браузере OpenCode получает живой трек `HD-камера FaceTime (1280×720)`, но за 3 секунды приходит **0 кадров** (`videoWidth=0`, `requestVideoFrameCallback` не срабатывает). Значит, проблема не в коде звонка Convert, а в захвате камеры внутри OpenCode Browser Engine (TCC-запросы повторяются, кадры не доставляются). В обычном браузере (Chrome/Vivaldi/Safari) захват камеры работает штатно.
- **Запасной путь в окне звонка**: если через 4,5 с после включения камеры локальное превью так и не получило кадры (`videoWidth === 0`), в окне звонка появляется подсказка «Камера не передаёт кадры в этом встроенном браузере…» с кнопкой «Открыть в браузере». Кнопка копирует ссылку на страницу звонка (`/call#url=…&token=…`) в буфер обмена и открывает её в новом окне; текущая комната отключается без завершения звонка на сервере, чтобы разговор продолжился в обычном браузере.
- **Локальное превью**: `VideoView` выставляет `muted`/`autoplay`/`playsInline` до `track.attach()` и повторно вызывает `play()`.

## Convert Mesh — Stage 0: архитектура и план (документация)

По запросу на универсальные установщики, E2EE (Signal/MLS) и федеративную инфраструктуру подготовлен комплект проектных документов: `UNIVERSAL_INSTALLATION.md`, `WINDOWS_NODE.md`, `WINDOWS_VPS_INSTALLER.md`, `LINUX_INSTALLER.md`, `MACOS_INSTALLER.md`, `E2EE_ARCHITECTURE.md`, `KEY_MANAGEMENT.md`, `SECURE_MEDIA.md`, `FEDERATION_SETUP.md`, `FEDERATION_CLIENT_PROTOCOL.md`, `SERVER_ADMINISTRATION.md`, `SERVER_DISCOVERY_AND_ROUTING.md`, `FRONTEND_FEDERATION_REDESIGN.md`.

**Статус:** только проектирование. Код установщиков, федерации, директории серверов, E2EE, шифрования вложений и медиа не реализован; приложение по-прежнему не заявляет E2EE. Все пункты критериев готовности остаются невыполненными до этапов 1–7 (см. `UNIVERSAL_INSTALLATION.md`).

## Convert Mesh — Stage 1: Discovery & Routing Core (реализовано ядро)

Подробный контракт и ограничения: `protocol/MESH_PROTOCOL.md`.

- **Backend (`backend/.../mesh/`)**: постоянная идентичность узла Ed25519 (`MESH_IDENTITY_FILE`, права 0600, приватный ключ не публикуется и не логируется); канонические line-based подписи записи сервера и health-отчёта; эндпоинты `GET /api/v1/mesh/node`, `GET /api/v1/mesh/health`, `GET /api/v1/mesh/directory`, `POST /api/v1/mesh/register`; миграция `V20261224000100__mesh_directory.sql`.
- **Health**: многсигнальные проверки `api/auth/db/realtime/storage/media/federation`, CPU/память/диск/соединения, пороги отказа/восстановления, статусы `ONLINE/DEGRADED/OVERLOADED/OFFLINE/MAINTENANCE/UNVERIFIED`. Реальные пробы: SQL `SELECT 1`, GoTrue `/auth/v1/health`, upload+download+delete в storage, HTTP к LiveKit, счётчик WebSocket-соединений.
- **Репликация**: каждый узел хранит свою копию директории с write-once fingerprint; фоновый цикл опрашивает bootstrap/известных пиров, проверяет подписи и health, регистрирует узел, сливает проверенные записи, игнорирует подмену ключей и невалидные подписи.
- **Клиентские движки**: Kotlin shared (`shared/.../mesh/`, Ed25519 через JDK на desktop и Google Tink на Android) и TypeScript (`src/services/mesh/`, `@noble/ed25519`): `ServerIdentityVerifier` (TOFU-пиннинг), `ServerSelectionEngine` (фильтрация статусов/протухшего health/несовместимых capability, скоринг latency+регион+нагрузка, гистерезис 150 мс и min connection 60 с), `ServerHealthTracker` (пороги), `OfflineMessageQueue` (идемпотентность по `clientMessageId`, retry с экспоненциальным backoff и jitter, FAILED без потери, JSON-персистентность), `MeshConnectionManager` (discovery → verify → probe → select → authenticate/session restore → sync cursor → flush, немедленный failover, cooldown, восстановление).
- **Общие фикстуры и conformance**: `protocol/generate_fixtures.mjs` генерирует `valid-directory.json`, `tampered-directory.json`, `key-change-record.json`, `selection-scenarios.json` независимой реализацией Ed25519; одни и те же сценарии проверяются в Kotlin и TypeScript.
- **Тесты**: backend `MeshIntegrationTest` — три независимых узла (отдельные порты, PostgreSQL, identity-файлы, storage и fake LiveKit) находят друг друга по HTTP, все записи и health подписаны и проверяются, испорченные записи/health/подмена ключа отклоняются, приватный ключ не утекает, мёртвый media-сервис переводит узел в `DEGRADED`; shared `desktopTest` — 21 тест (conformance + выбор + failover + очередь); Web Vitest — 17 новых mesh-тестов (conformance + connection + queue), всего 34 теста.
- **Осознанно не сделано в Stage 1**: федеративная доставка сообщений и серверный `/sync`, реальный HTTP-адаптер `MeshGatewayTransport` и подключение движков к UI входа/настроек, trust anchors кроме TOFU и allow-list регистрации, relay для NAT, push, E2EE, установщики. Приложение по-прежнему не заявляет E2EE.

## Администрирование: единственный защищённый суперадминистратор

- Bootstrap-суперадминистратор задаётся **только переменной окружения** `SUPERADMIN_USERNAME` (в репозитории нет конкретного ника и нет упоминаний удалённого legacy-режима). При первом же аутентифицированном запросе роль принудительно становится `admin`; снять её, забанить, замутить или удалить такой аккаунт нельзя (даже другому админу или напрямую через БД — роль восстановится на следующем запросе). Суперадминистратор может модерировать других администраторов.
- В тестовой БД запущенного dev-сервера аккаунт создателя получил роль `admin` точечным обновлением; для постоянного закрепления при следующем запуске задайте `SUPERADMIN_USERNAME` в окружении (в `deployment/.env` он уже поддержан, пример пустой переменной — в `.env.example`).
- Удалены все legacy-упоминания скрытого режима и сам каталог `legacy/edge-function/` (история сохранена в Git), из UI убраны неиспользуемые переключатели и поля.

## Что не работает / не проверено (честный список)

1. **Полный серверный стек на VPS** не запускался: нет Docker в среде. Возможны правки при первом реальном `install.sh` (теги образов Supabase, маршруты Envoy, здоровье сервисов).
2. **Реальные звонки** через LiveKit/TURN не выполнялись; проверены только сигнализация, выдача и структура JWT, сборка клиентов.
3. **Windows-установщик** не собирался на этой машине; код компилируется, CI настроен.
4. **FCM push** не тестировался без `google-services.json`.
5. **ETL данных 1.x** не реализован: `MIGRATION.md` описывает правила, но скрипта импорта `kv_store_b0f1e6d5` в репозитории нет.
6. **Web:** остались исторические polling-интервалы (2–15 с) и часть частично исправленных багов (см. `BUGS.md`: BUG-11, BUG-12, BUG-20, BUG-26, BUG-30). Web не использует WebSocket для сообщений (кроме звонковых REST-запросов), поэтому синхронизация Web с Android/Windows идёт через polling до 3–6 с.
7. **Старый Edge Function** удалён из репозитория (история сохранена в Git).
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
6. ~~Удалить `legacy/edge-function`~~ — удалён.
7. Подключить FCM (`google-services.json`) и проверить push на реальном устройстве.
