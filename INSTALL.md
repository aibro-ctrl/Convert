# Установка Convert 2.0

## 1. Требования к VPS

- Ubuntu 22.04/24.04 или Debian 12, архитектура x86_64 или arm64.
- Минимум 4 ГБ RAM (рекомендуется 8 ГБ), 20 ГБ диска (минимум 12 ГБ свободно в `/var/lib`).
- Публичный IPv4, root-доступ (или sudo).
- Свободные порты: `80/tcp`, `443/tcp`, `443/udp`, `3478/udp`, `5349/tcp`, `7881/tcp`, `50000-50200/udp`.
- Установленные `curl`, `openssl`, `python3` (скрипт доустановит при необходимости), доступ к Docker Hub / GHCR.

## 2. DNS

Создайте A-записи, указывающие на IP сервера:

| Имя | Назначение |
|---|---|
| `chat.example.com` (`DOMAIN`) | Web-клиент, REST API `/api/v1`, WebSocket `/api/v1/ws`, страница звонков `/call` |
| `livekit.example.com` | WebRTC signaling (WSS) |
| `turn.example.com` | TURN/TLS сертификат |
| `supabase.example.com` | Supabase API и Studio (Basic Auth) |

`api.chat.example.com` по умолчанию совпадает с `DOMAIN`; при необходимости можно задать отдельный `API_DOMAIN` в `.env` и добавить A-запись.

## 3. Установка одной командой

```bash
git clone https://github.com/aibro-ctrl/Convert.git /opt/convert
cd /opt/convert/deployment
chmod +x *.sh
sudo ./install.sh
```

Интерактивно скрипт запросит:

1. `DOMAIN` — основной домен.
2. `PUBLIC_IP` — определяется автоматически, можно исправить.
3. `ACME_EMAIL` — email для Let's Encrypt.
4. `ADMIN_EMAIL`, `ADMIN_PASSWORD` — учётная запись администратора Convert.
5. Каталог и срок хранения резервных копий.
6. SMTP (необязательно). Без SMTP включается авто-подтверждение email; восстановление пароля по почте в этом режиме работать не будет.

Пароли и секреты не выводятся в терминал. Они сохраняются в `deployment/.env` с правами `600`.

### Что делает install.sh

1. Проверяет ОС, архитектуру, RAM, диск, root и занятость портов.
2. Устанавливает Docker и Compose plugin.
3. Генерирует `POSTGRES_PASSWORD`, `JWT_SECRET`, `ANON_KEY`, `SERVICE_ROLE_KEY`, ключи LiveKit, Supabase и bcrypt-хеш пароля Studio.
4. Рендерит `livekit.yaml` (IP сервера, TURN-домен) из `livekit.yaml.tpl`.
5. Поднимает Supabase self-hosted (`db`, `auth`, `rest`, `realtime`, `storage`, `imgproxy`, `meta`, `api-gw`, `studio`, `functions`, `supavisor`), `backend`, `web`, `livekit`, `caddy`.
6. Ждёт готовности Supabase Auth и backend; backend автоматически применяет Flyway-миграции из `supabase/migrations`.
7. Создаёт приватный bucket `convert-media` и администратора.
8. Настраивает UFW.
9. Синхронизирует TURN-сертификат из Caddy в `deployment/certs` и перезапускает LiveKit; ставит cron на ежедневное обновление сертификата и резервное копирование.
10. Выводит итоговые адреса и команды (без секретов).

Повторный запуск безопасен: существующие `.env`, тома и данные не перезаписываются.

## 4. Неинтерактивная установка

```bash
cd /opt/convert/deployment
cp .env.example .env
chmod 600 .env
# Отредактируйте DOMAIN, ACME_EMAIL, ADMIN_EMAIL, ADMIN_PASSWORD, PUBLIC_IP.
# Остальные секреты можно оставить пустыми — install.sh сгенерирует их.
sudo ./install.sh --non-interactive
```

Флаг `--skip-firewall` пропускает настройку UFW.

## 5. Проверка после установки

```bash
sudo ./status.sh
curl -fsS https://chat.example.com/api/v1/health
```

Ожидаемый ответ: `{"status":"ok","version":"2.0.0","timestamp":"..."}`.

Откройте `https://chat.example.com`, войдите под `ADMIN_EMAIL`/`ADMIN_PASSWORD`. Studio доступна на `https://supabase.example.com` с логином `DASHBOARD_USERNAME` и паролем `DASHBOARD_PASSWORD` из `.env` (Basic Auth Caddy).

### Если TURN-сертификат ещё не выпущен

Caddy выпускает сертификаты после появления DNS. Если установка завершилась раньше:

```bash
sudo ./sync-turn-cert.sh
sudo ./logs.sh caddy livekit
```

Cron `/etc/cron.d/convert-turn-cert` повторяет синхронизацию ежедневно.

## 6. SMTP и подтверждение email

Без SMTP: `ENABLE_EMAIL_AUTOCONFIRM=true` — регистрация работает сразу, письма не отправляются. Восстановление пароля требует SMTP.

С SMTP укажите в `.env`:

```env
SMTP_HOST=smtp.example.com
SMTP_PORT=587
SMTP_USER=user@example.com
SMTP_PASS=...
SMTP_ADMIN_EMAIL=noreply@example.com
SMTP_SENDER_NAME=Convert
ENABLE_EMAIL_AUTOCONFIRM=false
```

Затем `sudo ./update.sh --no-backup` (сервис `auth` перезапустится с новым `.env`).

## 7. Локальный запуск без VPS

```bash
# Backend с embedded PostgreSQL и тестовой авторизацией (только разработка)
./gradlew :backend:devServer

# Web
VITE_API_URL=http://localhost:8080 npm run dev
```

Android-эмулятор видит такой backend по `http://10.0.2.2:8080` (значение по умолчанию). Для физического телефона:

- соберите APK с `CONVERT_API_URL=http://<LAN-IP>:8080` и подключитесь к той же сети, либо
- используйте HTTPS-домен развёрнутого сервера и укажите его на экране входа.

## 8. Сборка Web

```bash
npm ci
npm run typecheck
npm test
npm run build
```

`VITE_API_URL`:

- пусто — same-origin (`https://chat.example.com/api/v1`), используется в production-сборке за Caddy;
- `http://localhost:8080` — локальный backend;
- любой HTTPS-origin — отдельный API-сервер (нужно добавить домен в `CORS_ORIGINS` на backend).

## 9. Android

### Сборка

```bash
export ANDROID_HOME="$HOME/Library/Android/sdk"   # или путь к SDK
./gradlew :composeApp:assembleDebug
# APK: composeApp/build/outputs/apk/debug/composeApp-debug.apk

./gradlew :composeApp:bundleRelease
# AAB: composeApp/build/outputs/bundle/release/composeApp-release-unsigned.aab
```

Адрес API по умолчанию задаётся при сборке:

```bash
CONVERT_API_URL=https://chat.example.com ./gradlew :composeApp:assembleDebug
```

### Установка на телефон

```bash
adb install -r composeApp/build/outputs/apk/debug/composeApp-debug.apk
adb shell am start -n chat.convert.app/.MainActivity
```

При первом запуске разрешите уведомления; разрешения на камеру и микрофон запрашиваются при звонке.

### Публикация

1. Создайте keystore (`keytool -genkeypair ...`) и сохраните его вне репозитория.
2. Настройте `signingConfigs.release` в `composeApp/build.gradle.kts` или подпишите AAB через Play App Signing.
3. Загрузите AAB в Google Play Console.
4. Для release-сборки используйте HTTPS API (cleartext разрешён только для отладки; при публикации рекомендуется отключить `usesCleartextTraffic`).

### Push-уведомления FCM (опционально)

1. Создайте Firebase-проект и Android-приложение с package `chat.convert.app`.
2. Положите `google-services.json` в `composeApp/` (файл в `.gitignore`).
3. При сборке плагин `com.google.gms.google-services` применится автоматически, `ConvertMessagingService` начнёт принимать push.
4. Backend уже принимает токен через `POST /api/v1/devices`.

Без `google-services.json` приложение работает, а уведомления показываются, пока процесс активен (локальные уведомления Android).

## 10. Windows

Сборка установщика выполняется на Windows (или в GitHub Actions `windows-latest`):

```powershell
.\gradlew.bat :composeApp:packageMsi :composeApp:packageExe
```

Артефакты: `composeApp\build\compose\binaries\main\msi\` и `...\exe\`.

- Приложение сворачивается в системный трей при закрытии окна; выход — через меню трея.
- Автозапуск включается в «Настройки → Автозапуск при входе в систему» (реестр `HKCU\Software\Microsoft\Windows\CurrentVersion\Run`; работает в установленной версии).
- Адрес API по умолчанию — `http://localhost:8080`; для продакшена задайте `CONVERT_API_URL=https://chat.example.com` при сборке или смените сервер в настройках приложения.
- Автообновление: клиент не устанавливает обновления молча; релизы публикуются workflow `Release` (тег `v*`), установщик обновляется поверх старой версии с сохранением `%USERPROFILE%\.convert` (сессия и кэш).

## 11. Диагностика

| Симптом | Что проверить |
|---|---|
| `install.sh`: порт занят | `ss -lntp \| grep ':80\|:443'`, остановите конфликтующий сервис |
| Caddy не выдаёт сертификат | DNS A-записи, `sudo ./logs.sh caddy` |
| Backend перезапускается | `sudo ./logs.sh backend db`; чаще всего неверный `DATABASE_PASSWORD` или БД не готова |
| 502 на `/api/v1` | `sudo ./status.sh`, `docker exec convert-backend curl -fsS http://127.0.0.1:8080/health` |
| Звонок подключается, но нет видео/звука | открыты ли UDP `50000-50200`, `3478/udp`, TCP `7881`, `5349`; `sudo ./logs.sh livekit`; `sudo ./sync-turn-cert.sh` |
| Android не подключается к локальному backend | используйте LAN IP или `adb reverse tcp:8080 tcp:8080` и `CONVERT_API_URL=http://127.0.0.1:8080` |
| Нет писем восстановления пароля | настройте SMTP (раздел 6) |

## 12. Что должен предоставить владелец

- Домен и DNS-доступ.
- VPS с публичным IPv4.
- SMTP-учётные данные (для писем).
- Firebase `google-services.json` (для push Android).
- Keystore и пароли для подписи Android-релиза.
