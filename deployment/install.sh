#!/usr/bin/env bash
# Convert 2.0 one-command VPS installer (Ubuntu/Debian x86_64 or arm64).
# Usage:
#   sudo ./install.sh                       # interactive
#   sudo ./install.sh --non-interactive     # uses deployment/.env (must exist)
# Re-running the installer is safe: existing .env secrets and all volumes are preserved.
set -Eeuo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=deployment/_lib.sh
source "$SCRIPT_DIR/_lib.sh"

NON_INTERACTIVE=false
SKIP_FIREWALL=false
for arg in "$@"; do
  case "$arg" in
    --non-interactive) NON_INTERACTIVE=true ;;
    --skip-firewall) SKIP_FIREWALL=true ;;
    -h|--help) sed -n '2,10p' "$0"; exit 0 ;;
    *) die "Неизвестный аргумент: $arg" ;;
  esac
done

require_root "$@"

# ---------------------------------------------------------------------------
# 1. OS / architecture / resources
# ---------------------------------------------------------------------------
[[ "$(uname -s)" == "Linux" ]] || die "Поддерживается только Linux (Ubuntu/Debian)."
ARCH="$(uname -m)"
case "$ARCH" in
  x86_64|amd64|aarch64|arm64) ;;
  *) die "Неподдерживаемая архитектура: $ARCH" ;;
esac
[[ -r /etc/os-release ]] || die "Не удалось определить операционную систему."
# shellcheck disable=SC1091
source /etc/os-release
log "ОС: ${PRETTY_NAME:-$ID} ($ARCH)"

TOTAL_MEM_MB="$(awk '/MemTotal/ {printf "%d", $2/1024}' /proc/meminfo)"
[[ "$TOTAL_MEM_MB" -ge 3500 ]] || die "Требуется минимум 3.5 ГБ RAM (обнаружено ${TOTAL_MEM_MB} МБ). Supabase + LiveKit не поместятся."
DISK_AVAIL_MB="$(df -Pk /var/lib 2>/dev/null | awk 'NR==2 {print $4}' || echo 0)"
DISK_AVAIL_MB="${DISK_AVAIL_MB:-0}"
if [[ "$DISK_AVAIL_MB" -lt 12000000 ]]; then
  die "Требуется минимум 12 ГБ свободного места в /var/lib (доступно $((DISK_AVAIL_MB/1024)) МБ)."
fi
log "RAM: ${TOTAL_MEM_MB} МБ, свободно на диске: $((DISK_AVAIL_MB/1024)) МБ"

if ! command -v curl >/dev/null 2>&1 || ! command -v openssl >/dev/null 2>&1 || ! command -v python3 >/dev/null 2>&1; then
  log "Установка базовых пакетов (curl, openssl, python3, ca-certificates)..."
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -qq
  apt-get install -y -qq curl ca-certificates openssl python3 >/dev/null
fi

# ---------------------------------------------------------------------------
# 2. Docker + Compose plugin
# ---------------------------------------------------------------------------
if ! command -v docker >/dev/null 2>&1; then
  log "Установка Docker..."
  curl -fsSL https://get.docker.com -o /tmp/get-docker.sh
  sh /tmp/get-docker.sh >/dev/null
  rm -f /tmp/get-docker.sh
  systemctl enable --now docker
fi
if ! docker compose version >/dev/null 2>&1; then
  log "Установка Docker Compose plugin..."
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -qq
  apt-get install -y -qq docker-compose-plugin >/dev/null || die "Не удалось установить docker-compose-plugin."
fi
docker info >/dev/null 2>&1 || die "Docker daemon недоступен. Проверьте: systemctl status docker"
log "Docker: $(docker --version)"

# ---------------------------------------------------------------------------
# 3. Load existing configuration (if any) and collect answers
# ---------------------------------------------------------------------------
if [[ -f "$ENV_FILE" ]]; then
  log "Найден существующий .env — секреты и данные будут сохранены."
  load_env
fi

ask() {
  local var="$1" prompt="$2" default="${3:-}" answer
  if [[ "$NON_INTERACTIVE" == true ]]; then return 0; fi
  if [[ -n "$default" ]]; then
    read -r -p "$prompt [$default]: " answer || true
  else
    read -r -p "$prompt: " answer || true
  fi
  if [[ -n "$answer" ]]; then printf -v "$var" '%s' "$answer"; else printf -v "$var" '%s' "$default"; fi
}

ask_secret() {
  local var="$1" prompt="$2" answer
  if [[ "$NON_INTERACTIVE" == true ]]; then return 0; fi
  read -r -s -p "$prompt${!var:+ (Enter — оставить текущий)}: " answer || true
  printf '\n' >&2
  if [[ -n "$answer" ]]; then printf -v "$var" '%s' "$answer"; fi
}

DOMAIN="${DOMAIN:-}"
ACME_EMAIL="${ACME_EMAIL:-}"
ADMIN_EMAIL="${ADMIN_EMAIL:-}"
ADMIN_PASSWORD="${ADMIN_PASSWORD:-}"
PUBLIC_IP="${PUBLIC_IP:-}"
BACKUP_DIR="${BACKUP_DIR:-$BACKUP_DIR_DEFAULT}"
BACKUP_RETENTION_DAYS="${BACKUP_RETENTION_DAYS:-14}"
SMTP_HOST="${SMTP_HOST:-}"
SMTP_PORT="${SMTP_PORT:-587}"
SMTP_USER="${SMTP_USER:-}"
SMTP_PASS="${SMTP_PASS:-}"
SMTP_ADMIN_EMAIL="${SMTP_ADMIN_EMAIL:-$ADMIN_EMAIL}"
SMTP_SENDER_NAME="${SMTP_SENDER_NAME:-Convert}"

if [[ "$NON_INTERACTIVE" == false ]]; then
  log "Интерактивная настройка Convert. Enter принимает значение по умолчанию."
  ask DOMAIN "Домен (например, chat.example.com; A-записи api/livekit/turn/supabase → IP сервера)" "$DOMAIN"
  if [[ -z "$PUBLIC_IP" ]]; then PUBLIC_IP="$(curl -4 -fsS --max-time 10 https://api.ipify.org 2>/dev/null || true)"; fi
  ask PUBLIC_IP "Публичный IPv4 сервера" "$PUBLIC_IP"
  ask ACME_EMAIL "Email для Let's Encrypt" "$ACME_EMAIL"
  ask ADMIN_EMAIL "Email администратора Convert" "$ADMIN_EMAIL"
  ask_secret ADMIN_PASSWORD "Пароль администратора (минимум 10 символов)"
  ask BACKUP_DIR "Каталог резервных копий" "$BACKUP_DIR"
  ask BACKUP_RETENTION_DAYS "Сколько дней хранить резервные копии" "$BACKUP_RETENTION_DAYS"
  ask SMTP_HOST "SMTP-сервер для писем (пусто — авто-подтверждение email, без писем)" "$SMTP_HOST"
  if [[ -n "$SMTP_HOST" ]]; then
    ask SMTP_PORT "SMTP-порт" "$SMTP_PORT"
    ask SMTP_USER "SMTP-пользователь" "$SMTP_USER"
    ask_secret SMTP_PASS "SMTP-пароль"
    ask SMTP_ADMIN_EMAIL "Email отправителя" "$SMTP_ADMIN_EMAIL"
  fi
fi

[[ -n "$DOMAIN" ]] || die "DOMAIN не задан (interactive или deployment/.env)."
[[ "$DOMAIN" =~ ^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$ ]] || die "Некорректный DOMAIN: $DOMAIN"
DOMAIN="$(printf '%s' "$DOMAIN" | tr '[:upper:]' '[:lower:]')"
[[ -n "$ACME_EMAIL" && "$ACME_EMAIL" == *@*.* ]] || die "ACME_EMAIL не задан или некорректен."
[[ -n "$ADMIN_EMAIL" && "$ADMIN_EMAIL" == *@*.* ]] || die "ADMIN_EMAIL не задан или некорректен."
if [[ -z "$PUBLIC_IP" ]]; then
  PUBLIC_IP="$(curl -4 -fsS --max-time 10 https://api.ipify.org 2>/dev/null || true)"
fi
[[ "$PUBLIC_IP" =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}$ ]] || die "PUBLIC_IP не задан или некорректен. Укажите IPv4 в .env и повторите установку."
[[ "$BACKUP_RETENTION_DAYS" =~ ^[0-9]+$ ]] || die "BACKUP_RETENTION_DAYS должен быть числом."
if [[ -z "$ADMIN_PASSWORD" ]]; then
  ADMIN_PASSWORD="$(gen_b64 21 | tr -d '/+=' | cut -c1-24)"
  warn "Пароль администратора не задан — сгенерирован случайный и сохранён в .env."
fi
[[ ${#ADMIN_PASSWORD} -ge 10 ]] || die "Пароль администратора должен быть не короче 10 символов."

# ---------------------------------------------------------------------------
# 4. Port checks (skip on re-install when our own Caddy is already running)
# ---------------------------------------------------------------------------
if ! docker ps --format '{{.Names}}' 2>/dev/null | grep -qx 'convert-caddy'; then
  for port in 80 443; do
    if command -v ss >/dev/null 2>&1 && ss -H -lnt 2>/dev/null | awk '{print $4}' | grep -Eq "[:.]${port}$"; then
      die "TCP-порт $port уже занят другим процессом. Освободите его и повторите установку."
    fi
  done
fi

# ---------------------------------------------------------------------------
# 5. Secrets and .env
# ---------------------------------------------------------------------------
SECRETS_WERE_GENERATED=false
POSTGRES_PASSWORD="${POSTGRES_PASSWORD:-$(gen_hex 24)}"
JWT_SECRET="${JWT_SECRET:-$(gen_b64 40)}"
[[ ${#JWT_SECRET} -ge 32 ]] || die "JWT_SECRET должен быть не короче 32 символов."
ANON_KEY="${ANON_KEY:-$(make_jwt anon "$JWT_SECRET")}"
SERVICE_ROLE_KEY="${SERVICE_ROLE_KEY:-$(make_jwt service_role "$JWT_SECRET")}"
SECRET_KEY_BASE="${SECRET_KEY_BASE:-$(gen_b64 48)}"
VAULT_ENC_KEY="${VAULT_ENC_KEY:-$(gen_hex 16)}"
PG_META_CRYPTO_KEY="${PG_META_CRYPTO_KEY:-$(gen_hex 16)}"
REALTIME_DB_ENC_KEY="${REALTIME_DB_ENC_KEY:-$(gen_token 32)}"
LOGFLARE_PUBLIC_ACCESS_TOKEN="${LOGFLARE_PUBLIC_ACCESS_TOKEN:-$(gen_token 36)}"
LOGFLARE_PRIVATE_ACCESS_TOKEN="${LOGFLARE_PRIVATE_ACCESS_TOKEN:-$(gen_token 36)}"
S3_PROTOCOL_ACCESS_KEY_ID="${S3_PROTOCOL_ACCESS_KEY_ID:-$(gen_hex 16)}"
S3_PROTOCOL_ACCESS_KEY_SECRET="${S3_PROTOCOL_ACCESS_KEY_SECRET:-$(gen_hex 32)}"
MINIO_ROOT_USER="${MINIO_ROOT_USER:-supa$(gen_hex 4)}"
MINIO_ROOT_PASSWORD="${MINIO_ROOT_PASSWORD:-$(gen_hex 24)}"
POOLER_TENANT_ID="${POOLER_TENANT_ID:-$(gen_hex 8)}"
LIVEKIT_API_KEY="${LIVEKIT_API_KEY:-LK$(gen_hex 6)}"
LIVEKIT_API_SECRET="${LIVEKIT_API_SECRET:-$(gen_token 42)}"
[[ ${#LIVEKIT_API_SECRET} -ge 32 ]] || die "LIVEKIT_API_SECRET должен быть не короче 32 символов."

DASHBOARD_USERNAME="${DASHBOARD_USERNAME:-admin}"
DASHBOARD_PASSWORD="${DASHBOARD_PASSWORD:-$(gen_token 20)}"
if [[ -z "${DASHBOARD_PASSWORD_HASH:-}" ]]; then
  log "Генерация хеша пароля Supabase Studio..."
  DASHBOARD_PASSWORD_HASH="$(docker run --rm caddy:2.11.9 caddy hash-password --plaintext "$DASHBOARD_PASSWORD" 2>/dev/null | tr -d '\r\n')"
  [[ "$DASHBOARD_PASSWORD_HASH" == \$2* ]] || die "Не удалось сгенерировать bcrypt-хеш для Supabase Studio."
  SECRETS_WERE_GENERATED=true
fi
: "${LIVEKIT_API_KEY:=LK$(gen_hex 6)}"

API_DOMAIN="${API_DOMAIN:-$DOMAIN}"
LIVEKIT_DOMAIN="${LIVEKIT_DOMAIN:-livekit.$DOMAIN}"
TURN_DOMAIN="${TURN_DOMAIN:-turn.$DOMAIN}"
SUPABASE_DOMAIN="${SUPABASE_DOMAIN:-supabase.$DOMAIN}"
API_GW_HTTP_PORT="127.0.0.1:8000"
API_GW_LOCAL_PORT=8000

umask 077
cat > "$ENV_FILE" <<EOF
# Convert 2.0 deployment configuration. Generated by install.sh; keep this file private.
COMPOSE_PROJECT_NAME=convert
DOMAIN=$DOMAIN
API_DOMAIN=$API_DOMAIN
LIVEKIT_DOMAIN=$LIVEKIT_DOMAIN
TURN_DOMAIN=$TURN_DOMAIN
SUPABASE_DOMAIN=$SUPABASE_DOMAIN
PUBLIC_URL=https://$API_DOMAIN
PUBLIC_IP=$PUBLIC_IP
ACME_EMAIL=$ACME_EMAIL
ADMIN_EMAIL=$ADMIN_EMAIL
ADMIN_PASSWORD=$(env_quote "$ADMIN_PASSWORD")
BACKUP_DIR=$(env_quote "$BACKUP_DIR")
BACKUP_RETENTION_DAYS=$BACKUP_RETENTION_DAYS

# --- Supabase ---
POSTGRES_PASSWORD=$POSTGRES_PASSWORD
POSTGRES_HOST=db
POSTGRES_DB=postgres
POSTGRES_PORT=5432
JWT_SECRET=$JWT_SECRET
ANON_KEY=$ANON_KEY
SERVICE_ROLE_KEY=$SERVICE_ROLE_KEY
SUPABASE_PUBLISHABLE_KEY=
SUPABASE_SECRET_KEY=
JWT_KEYS=
JWT_JWKS=
DASHBOARD_USERNAME=$DASHBOARD_USERNAME
DASHBOARD_PASSWORD=$(env_quote "$DASHBOARD_PASSWORD")
DASHBOARD_PASSWORD_HASH=$(env_quote "$DASHBOARD_PASSWORD_HASH")
SECRET_KEY_BASE=$SECRET_KEY_BASE
REALTIME_DB_ENC_KEY=$REALTIME_DB_ENC_KEY
VAULT_ENC_KEY=$VAULT_ENC_KEY
PG_META_CRYPTO_KEY=$PG_META_CRYPTO_KEY
LOGFLARE_PUBLIC_ACCESS_TOKEN=$LOGFLARE_PUBLIC_ACCESS_TOKEN
LOGFLARE_PRIVATE_ACCESS_TOKEN=$LOGFLARE_PRIVATE_ACCESS_TOKEN
S3_PROTOCOL_ACCESS_KEY_ID=$S3_PROTOCOL_ACCESS_KEY_ID
S3_PROTOCOL_ACCESS_KEY_SECRET=$S3_PROTOCOL_ACCESS_KEY_SECRET
MINIO_ROOT_USER=$MINIO_ROOT_USER
MINIO_ROOT_PASSWORD=$MINIO_ROOT_PASSWORD
POOLER_TENANT_ID=$POOLER_TENANT_ID
POOLER_PROXY_PORT_TRANSACTION=6543
POOLER_DEFAULT_POOL_SIZE=20
POOLER_MAX_CLIENT_CONN=100
POOLER_DB_POOL_SIZE=5
SITE_URL=https://$DOMAIN
SUPABASE_PUBLIC_URL=https://$SUPABASE_DOMAIN
API_EXTERNAL_URL=https://$SUPABASE_DOMAIN/auth/v1
ADDITIONAL_REDIRECT_URLS=https://$DOMAIN,https://$DOMAIN/reset-password
JWT_EXPIRY=3600
DISABLE_SIGNUP=false
MAILER_URLPATHS_CONFIRMATION="/auth/v1/verify"
MAILER_URLPATHS_INVITE="/auth/v1/verify"
MAILER_URLPATHS_RECOVERY="/auth/v1/verify"
MAILER_URLPATHS_EMAIL_CHANGE="/auth/v1/verify"
ENABLE_EMAIL_SIGNUP=true
ENABLE_EMAIL_AUTOCONFIRM=$([[ -n "$SMTP_HOST" ]] && echo false || echo true)
ENABLE_ANONYMOUS_USERS=false
ENABLE_PHONE_SIGNUP=false
ENABLE_PHONE_AUTOCONFIRM=false
SMTP_ADMIN_EMAIL=${SMTP_ADMIN_EMAIL:-$ADMIN_EMAIL}
SMTP_HOST=${SMTP_HOST:-supabase-mail}
SMTP_PORT=${SMTP_PORT:-587}
SMTP_USER=$(env_quote "${SMTP_USER:-fake_mail_user}")
SMTP_PASS=$(env_quote "${SMTP_PASS:-fake_mail_password}")
SMTP_SENDER_NAME=$(env_quote "${SMTP_SENDER_NAME:-Convert}")
GLOBAL_S3_BUCKET=stub
REGION=stub
STORAGE_TENANT_ID=stub
FUNCTIONS_VERIFY_JWT=false
FUNCTIONS_MEMORY_LIMIT=1g
PGRST_DB_SCHEMAS=public,graphql_public
PGRST_DB_MAX_ROWS=1000
PGRST_DB_EXTRA_SEARCH_PATH=public
DOCKER_SOCKET_LOCATION=/var/run/docker.sock
GOOGLE_PROJECT_ID=convert
GOOGLE_PROJECT_NUMBER=0
API_GW_HTTP_PORT=$API_GW_HTTP_PORT
KONG_HTTP_PORT=8000
KONG_HTTPS_PORT=8443
IMGPROXY_AUTO_WEBP=true
PROXY_DOMAIN=$SUPABASE_DOMAIN
CERTBOT_EMAIL=$ACME_EMAIL
STUDIO_DEFAULT_ORGANIZATION=Convert
STUDIO_DEFAULT_PROJECT=Convert
OPENAI_API_KEY=

# --- Convert backend / LiveKit ---
CORS_ORIGINS=https://$DOMAIN,https://www.$DOMAIN
LIVEKIT_URL=wss://$LIVEKIT_DOMAIN
LIVEKIT_API_KEY=$LIVEKIT_API_KEY
LIVEKIT_API_SECRET=$LIVEKIT_API_SECRET
LIVEKIT_NODE_IP=$PUBLIC_IP
EOF
chmod 600 "$ENV_FILE"
load_env

# ---------------------------------------------------------------------------
# 6. Render LiveKit config (contains server-specific IP/domain, no secrets)
# ---------------------------------------------------------------------------
sed -e "s|__PUBLIC_IP__|${PUBLIC_IP}|g" -e "s|__TURN_DOMAIN__|${TURN_DOMAIN}|g" \
  "$SCRIPT_DIR/livekit.yaml.tpl" > "$SCRIPT_DIR/livekit.yaml"
mkdir -p "$SCRIPT_DIR/certs" "$BACKUP_DIR" "$SCRIPT_DIR/backups"
chmod 700 "$SCRIPT_DIR/certs" "$BACKUP_DIR"

# ---------------------------------------------------------------------------
# 7. Pull images, build Convert services, start
# ---------------------------------------------------------------------------
log "Загрузка Docker-образов (может занять несколько минут)..."
compose pull --ignore-buildable --quiet
log "Сборка backend и web..."
compose build backend web
compose config -q
log "Запуск сервисов..."
compose up -d --remove-orphans

log "Ожидание Supabase Auth..."
if wait_for_supabase 80; then log "Supabase Auth готов."; else warn "Supabase Auth не ответил вовремя — проверьте: $SCRIPT_DIR/logs.sh auth api-gw db"; fi
log "Ожидание Convert backend и применения миграций..."
if wait_for_backend 80; then log "Backend готов, миграции применены."; else die "Backend не запустился. Логи: $SCRIPT_DIR/logs.sh backend db"; fi
ensure_storage_bucket || warn "Bucket можно создать повторно: $SCRIPT_DIR/update.sh"

# ---------------------------------------------------------------------------
# 8. Create administrator (idempotent)
# ---------------------------------------------------------------------------
ADMIN_USERNAME="$(printf '%s' "${ADMIN_EMAIL%%@*}" | tr '[:upper:]' '[:lower:]' | tr -cd 'a-z0-9_.-' | cut -c1-30)"
[[ -n "$ADMIN_USERNAME" ]] || ADMIN_USERNAME="admin"
ADMIN_EMAIL_SQL="${ADMIN_EMAIL//\'/\'\'}"
ADMIN_USERNAME_SQL="${ADMIN_USERNAME//\'/\'\'}"
ADMIN_ID="$(compose exec -T db psql -U postgres -d postgres -tAc "select id from auth.users where lower(email)=lower('${ADMIN_EMAIL_SQL}') limit 1" 2>/dev/null | tr -d '[:space:]' || true)"
if [[ -z "$ADMIN_ID" ]]; then
  ADMIN_JSON="$(ADMIN_EMAIL="$ADMIN_EMAIL" ADMIN_PASSWORD="$ADMIN_PASSWORD" ADMIN_USERNAME="$ADMIN_USERNAME" python3 - <<'PY'
import json, os
print(json.dumps({
    "email": os.environ["ADMIN_EMAIL"],
    "password": os.environ["ADMIN_PASSWORD"],
    "email_confirm": True,
    "user_metadata": {"username": os.environ["ADMIN_USERNAME"], "display_name": os.environ["ADMIN_USERNAME"]},
}))
PY
)"
  ADMIN_RESP="$(curl -fsS -X POST "http://127.0.0.1:${API_GW_LOCAL_PORT}/auth/v1/admin/users" \
    -H "apikey: ${SERVICE_ROLE_KEY}" -H "Authorization: Bearer ${SERVICE_ROLE_KEY}" \
    -H "Content-Type: application/json" --data "$ADMIN_JSON" 2>/dev/null || true)"
  ADMIN_ID="$(printf '%s' "$ADMIN_RESP" | python3 -c 'import sys,json; print(json.load(sys.stdin).get("id",""))' 2>/dev/null || true)"
  if [[ -z "$ADMIN_ID" ]]; then
    ADMIN_ID="$(compose exec -T db psql -U postgres -d postgres -tAc "select id from auth.users where lower(email)=lower('${ADMIN_EMAIL_SQL}') limit 1" 2>/dev/null | tr -d '[:space:]' || true)"
  fi
fi
if [[ -n "$ADMIN_ID" ]]; then
  compose exec -T db psql -U postgres -d postgres -v ON_ERROR_STOP=1 -q -c \
    "insert into profiles (id, email, username, display_name, role, last_seen_at) values ('${ADMIN_ID}', lower('${ADMIN_EMAIL_SQL}'), '${ADMIN_USERNAME_SQL}', '${ADMIN_USERNAME_SQL}', 'admin', now()) on conflict (id) do update set role='admin', deleted_at=null, email=excluded.email" \
    >/dev/null
  log "Администратор ${ADMIN_EMAIL} готов."
else
  warn "Не удалось создать администратора автоматически. Первый зарегистрированный пользователь станет администратором."
fi

# ---------------------------------------------------------------------------
# 9. Firewall
# ---------------------------------------------------------------------------
if [[ "$SKIP_FIREWALL" == false ]]; then
  if ! command -v ufw >/dev/null 2>&1 && [[ "$ID" == "ubuntu" || "$ID" == "debian" ]]; then
    export DEBIAN_FRONTEND=noninteractive
    apt-get update -qq && apt-get install -y -qq ufw >/dev/null || true
  fi
  if command -v ufw >/dev/null 2>&1; then
    log "Настройка UFW..."
    SSH_PORT="${SSH_CONNECTION:-}"; SSH_PORT="${SSH_PORT##* }"; SSH_PORT="${SSH_PORT:-22}"
    ufw allow "${SSH_PORT}/tcp" >/dev/null
    ufw allow 22/tcp >/dev/null
    ufw allow 80/tcp >/dev/null
    ufw allow 443/tcp >/dev/null
    ufw allow 443/udp >/dev/null
    ufw allow 3478/udp >/dev/null
    ufw allow 5349/tcp >/dev/null
    ufw allow 7881/tcp >/dev/null
    ufw allow 50000:50100/udp >/dev/null
    ufw allow 50101:50200/udp >/dev/null
    ufw --force enable >/dev/null
  else
    warn "UFW не найден — настройте firewall вручную (порты в конце установки)."
  fi
fi

# ---------------------------------------------------------------------------
# 10. TURN certificate sync + cron jobs
# ---------------------------------------------------------------------------
chmod +x "$SCRIPT_DIR"/*.sh
if "$SCRIPT_DIR/sync-turn-cert.sh" --quiet; then
  log "Сертификат TURN синхронизирован, LiveKit перезапущен."
else
  warn "Сертификат TURN ещё не выпущен (проверьте DNS A-записи). Повторите позже: $SCRIPT_DIR/sync-turn-cert.sh"
fi
cat > /etc/cron.d/convert-turn-cert <<EOF
17 4 * * * root $SCRIPT_DIR/sync-turn-cert.sh --quiet >> $SCRIPT_DIR/backups/turn-cert.log 2>&1
EOF
cat > /etc/cron.d/convert-backup <<EOF
30 3 * * * root BACKUP_DIR='$BACKUP_DIR' $SCRIPT_DIR/backup.sh >> $SCRIPT_DIR/backups/backup.log 2>&1
EOF
chmod 644 /etc/cron.d/convert-turn-cert /etc/cron.d/convert-backup

# ---------------------------------------------------------------------------
# 11. Summary
# ---------------------------------------------------------------------------
cat <<EOF

====================================================================
Convert 2.0 установлен.
  Web / API:        https://${API_DOMAIN}
  LiveKit (WebRTC): wss://${LIVEKIT_DOMAIN}
  TURN:             ${TURN_DOMAIN}:5349 (TLS), :3478 (UDP)
  Supabase Studio:  https://${SUPABASE_DOMAIN} (логин: ${DASHBOARD_USERNAME})
  Администратор:    ${ADMIN_EMAIL}
  Конфигурация:     ${ENV_FILE} (права 600)
  Резервные копии:  ${BACKUP_DIR} (ежедневно в 03:30, хранение ${BACKUP_RETENTION_DAYS} дн.)

Проверьте DNS A-записи: ${DOMAIN}, ${LIVEKIT_DOMAIN}, ${TURN_DOMAIN}, ${SUPABASE_DOMAIN} → ${PUBLIC_IP}.
Открытые порты: 80/tcp, 443/tcp+udp, 3478/udp, 5349/tcp, 7881/tcp, 50000-50200/udp.
Полезные команды:
  ${SCRIPT_DIR}/status.sh
  ${SCRIPT_DIR}/logs.sh backend
  ${SCRIPT_DIR}/backup.sh
  ${SCRIPT_DIR}/restore.sh <файл>
  ${SCRIPT_DIR}/update.sh
Секреты не выводятся в терминал. Не передавайте файл .env третьим лицам.
====================================================================
EOF
