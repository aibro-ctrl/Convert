# Обновление Convert 2.0

## Сервер

```bash
cd /opt/convert/deployment
sudo ./update.sh
```

`update.sh`:

1. Создаёт резервную копию (`backup.sh`), если не указан `--no-backup`.
2. Выполняет `git pull --ff-only` (если каталог — Git-репозиторий).
3. Обновляет `livekit.yaml` из шаблона (IP и TURN-домен сохраняются).
4. Загружает новые образы Supabase/LiveKit/Caddy (`--skip-pull` отключает).
5. Пересобирает `backend` и `web` из текущего кода.
6. Выполняет `docker compose up -d --remove-orphans`.
7. Backend при старте применяет новые Flyway-миграции из `supabase/migrations`.
8. Проверяет bucket, синхронизирует TURN-сертификат, чистит старые образы.

Тома PostgreSQL, Storage, Caddy и данные пользователей не удаляются. Повторный запуск миграций безопасен (Flyway проверяет контрольные суммы).

### Откат

1. `git checkout <предыдущий-тег>` (или `git reset --hard <коммит>`).
2. `sudo ./update.sh --no-backup --skip-pull` — пересоберёт предыдущую версию.
3. Если новая миграция несовместима с данными, восстановите БД из копии, созданной перед обновлением (`restore.sh`).

## Android

- Debug: `./gradlew :composeApp:assembleDebug && adb install -r composeApp/build/outputs/apk/debug/composeApp-debug.apk`.
- Release: скачайте AAB из GitHub Release (тег `v*`) или соберите `bundleRelease`, загрузите в Play Console.
- Пользователи получают обновление через Google Play / распространяемый APK. Сессия и кэш сохраняются, повторный вход не требуется.

## Windows

- Скачайте новый `.msi`/`.exe` из GitHub Release и установите поверх старой версии.
- `upgradeUuid` в `composeApp/build.gradle.kts` обеспечивает обновление поверх.
- Данные хранятся в `%USERPROFILE%\.convert` и не удаляются.
- Полностью автоматическая установка обновлений не реализована: клиент не запускает скачивание и установку без действий пользователя. Для централизованного обновления используйте Winget/Intune/GPO с MSI.

## Web

Web-клиент собирается в Docker-образ `convert-web` при `update.sh`; пользователям достаточно обновить страницу. При отдельном хостинге:

```bash
npm ci && npm run typecheck && npm test && npm run build
# выложите содержимое build/ на статический хостинг/CDN
```

## Проверка после обновления

```bash
sudo ./status.sh
API_URL=https://chat.example.com node ../scripts/e2e-smoke.mjs
```

Smoke-тест создаёт временных пользователей и проверяет регистрацию, чаты, файлы, опросы, звонки и права доступа. На продакшене запускайте его только с явного согласия (данные не удаляются, но остаются тестовые аккаунты).
