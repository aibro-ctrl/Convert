# Технический аудит Convert 1.x

Дата: 2026-12-21. Объект: `https://github.com/aibro-ctrl/Convert`, ветка `main`, коммит `3ee63f5`.
Исходное состояние сохранено тегом `backup/pre-modernization`.

## 1. Краткое резюме

Convert 1.x — веб-мессенджер на React 18 + Vite + TypeScript (Figma Make) с монолитным Deno/Hono backend, хранящим всё в одной KV-таблице Supabase `kv_store_b0f1e6d5`. Android- и Windows-клиентов, WebRTC-звонков, реляционной схемы, миграций, RLS, тестов, CI и скриптов развёртывания нет.

Заявленная функциональность (комнаты, личные сообщения, профили, друзья, реакции, опросы, достижения, модерация, файлы) в основном реализована, но содержит критические уязвимости и заметные дефекты. Проект нельзя считать готовым к продуктивной эксплуатации без переработки backend и устранения найденных ошибок.

## 2. Состав репозитория (до изменений)

| Путь | Назначение | Состояние |
|---|---|---|
| `src/App.tsx` | Корневой UI, «маршрутизация» через state | Работает |
| `src/components/Auth` | Вход, регистрация, сброс пароля | Сброс пароля сломан |
| `src/components/Chat` | Комнаты, сообщения, DM, вложения, опросы | Ядро работает, есть заглушки |
| `src/components/Profile` | Профиль, друзья, настройки, достижения, уведомления | Частично |
| `src/components/Admin` | DevPanel, health-check | Не подключены к UI |
| `src/contexts` | Auth, Connection, Theme, Achievements, SessionCrypto, Crypto | CryptoProvider не подключён |
| `src/utils/api.ts` | REST-клиент и типы | Работает через polling |
| `src/utils/supabase/client.ts` | Самописная обёртка Supabase | Заглушки, неполные методы |
| `src/supabase/functions/server/*` | Реальный Hono backend (~6 500 строк) | Не развёрнут |
| `supabase/functions/make-server-b0f1e6d5/index.ts` | Точка входа, указанная в `config.toml` | Hello-world заглушка |
| `supabase/config.toml` | Конфигурация Supabase CLI | Указывает на заглушку |
| `src/guidelines/*` | Документация Figma Make | Частично устарела |

Зависимости frontend: React 18, Radix UI, Tailwind, lucide-react, Vite 6, SWC. `typescript`, линтер, тестовый раннер и `tsc --noEmit` отсутствуют. Backend-зависимости: Hono, Supabase JS 2.49.8 (JSR).

## 3. Архитектура 1.x

```
React SPA (localStorage: access_token, refresh_token)
  │  fetch + polling 2–15 c
  ▼
Supabase Edge Function /functions/v1/make-server-b0f1e6d5 (Hono, Deno)
  │  service_role (обходит любые права)
  ▼
kv_store_b0f1e6d5 (key TEXT, value JSONB)  +  Supabase Auth + Storage
```

- Пароль и пользовательские данные не хранятся в KV в открытом виде (Auth — GoTrue), но профиль, роли, баны, друзья и ключи лежат в JSONB.
- Авторизация: JWT проверяется через `supabase.auth.getUser()`, затем загружается `user:{id}`.
- Все счётчики непрочитанного, списки участников и порядок сообщений — read-modify-write массивы в JSONB.
- Realtime отсутствует: клиенты опрашивают REST.
- Первый зарегистрированный пользователь получал роль `admin` и фиксированный ник (гонка + скрытая привилегия).

## 4. Найденные проблемы (сводка)

Полный перечень — в [BUGS.md](BUGS.md). Критичное:

1. **Entrypoint не соответствует коду**: `supabase/functions/make-server-b0f1e6d5/index.ts` — hello-world, реальный сервер лежит в `src/supabase/functions/server`.
2. **Неавторизованные endpoint’ы**: `DELETE /auth/delete-user/:email`, `GET /auth/list-users`, `GET /messages/:roomId/search`, `GET /polls/:pollId`, `GET /users/:id`, `GET /users/search`, все `/achievements/*`.
3. **IDOR/обход приватности**: `POST /rooms/:id/join` не проверяет тип и приглашение — можно войти в private/DM; голосование и реакции без членства; `mark-read` без проверки.
4. **Фиктивное E2EE**: `src/utils/sessionCrypto.ts` выводит AES-ключ из константы `convert-chat-global-session-key-v1`, одинаковой для всех. Это обфускация, а не сквозное шифрование.
5. **Секреты в исходниках**: fallback URL `http://158.255.0.177:8000` и anon JWT захардкожены в `src/utils/supabase/info.tsx`.
6. **Некорректное хранение**: `getByPrefix()` возвращает значения без ключей, из-за чего удаление сообщений/комнат и `clear-data` не работают; `mute_until` пишется, а читается `muted_until`.
7. **Дублирование DM**: параллельные системы `room:* type=dm` и `dm:*`.
8. **Нет ограничения `limit`** и пагинации; N+1 запросы; фоновые `Promise.all` не ожидаются.
9. **CORS `*`**, логирование фрагментов JWT, возврат внутренних ошибок.
10. **Нет тестов, CI, миграций, RLS, установочных скриптов, клиентов Android/Windows и звонков**.

## 5. Оценка готовности 1.x

| Область | Оценка | Комментарий |
|---|---|---|
| Функциональность Web | 65% | Основные сценарии есть, часть кнопок — заглушки |
| Безопасность | 20% | Критические IDOR и неавторизованные операции |
| Надёжность данных | 25% | JSONB-массивы, гонки, отсутствие транзакций |
| Масштабируемость | 20% | Polling, N+1, неограниченные массивы |
| Мобильные/desktop клиенты | 0% | Отсутствуют |
| Звонки | 0% | Отсутствуют |
| DevOps | 10% | Нет установки, CI, бэкапов |
| Тестирование | 0% | Автотестов нет |

## 6. Решение по модернизации

- Сохранить Web-UI и пользовательские сценарии; заменить транспортный слой (`src/utils/api.ts`) адаптером к новому API `/api/v1`.
- Новый backend — Kotlin/Ktor с PostgreSQL (Supabase DB), Supabase Auth и Storage, явными проверками прав и RLS для прямого доступа.
- Общая Kotlin Multiplatform-логика (`shared`): модели, DTO, валидация, Ktor-клиент, WebSocket-realtime.
- Android и Windows — Compose Multiplatform приложения с общей UI-логикой и платформенными интеграциями.
- Звонки — self-hosted LiveKit + TURN, временные JWT-токены с проверкой членства в чате.
- Развёртывание — `deployment/install.sh` (Docker Compose, Caddy, Supabase, LiveKit, coturn, бэкапы).

Детали: [ARCHITECTURE.md](ARCHITECTURE.md), [MIGRATION.md](MIGRATION.md), [FEATURES.md](FEATURES.md).
