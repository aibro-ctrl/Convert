#!/usr/bin/env bash
# Shared helpers for Convert deployment scripts. Source this file; never execute directly.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ENV_FILE="$SCRIPT_DIR/.env"
BACKUP_DIR_DEFAULT="$SCRIPT_DIR/backups"

log()  { printf '[convert] %s\n' "$*" >&2; }
warn() { printf '[convert] WARNING: %s\n' "$*" >&2; }
die()  { printf '[convert] ERROR: %s\n' "$*" >&2; exit 1; }

require_root() {
  [[ "${EUID:-$(id -u)}" -eq 0 ]] || die "Запустите скрипт с правами root: sudo $0 $*"
}

require_env_file() {
  [[ -f "$ENV_FILE" ]] || die "Файл $ENV_FILE не найден. Сначала выполните install.sh."
}

load_env() {
  require_env_file
  set -a
  # shellcheck disable=SC1090
  source "$ENV_FILE"
  set +a
}

compose() {
  docker compose -p convert --env-file "$ENV_FILE" \
    -f "$SCRIPT_DIR/docker-compose.base.yml" \
    -f "$SCRIPT_DIR/docker-compose.convert.yml" "$@"
}

gen_hex() { openssl rand -hex "${1:-24}"; }
gen_b64() { openssl rand -base64 "${1:-36}" | tr -d '\n'; }
gen_token() { openssl rand -base64 48 | tr -d '/+=\n' | cut -c1-"${1:-40}"; }

b64url() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }

# make_jwt <role> <secret> [ttl_seconds]
make_jwt() {
  local role="$1" secret="$2" ttl="${3:-315360000}" now exp header payload sig
  now="$(date +%s)"
  exp=$((now + ttl))
  header="$(printf '{"alg":"HS256","typ":"JWT"}' | b64url)"
  payload="$(printf '{"role":"%s","iss":"supabase","iat":%s,"exp":%s}' "$role" "$now" "$exp" | b64url)"
  sig="$(printf '%s.%s' "$header" "$payload" | openssl dgst -sha256 -hmac "$secret" -binary | b64url)"
  printf '%s.%s.%s' "$header" "$payload" "$sig"
}

env_quote() {
  # Single-quote a value for both shell sourcing and Docker Compose .env parsing.
  printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"
}

compose_ready() {
  [[ -f "$ENV_FILE" ]] && docker info >/dev/null 2>&1
}

wait_for_backend() {
  local attempts="${1:-60}" i
  for ((i = 1; i <= attempts; i++)); do
    if docker exec convert-backend curl -fsS http://127.0.0.1:8080/health >/dev/null 2>&1; then
      return 0
    fi
    sleep 3
  done
  return 1
}

wait_for_supabase() {
  local attempts="${1:-80}" i code
  load_env
  for ((i = 1; i <= attempts; i++)); do
    code="$(curl -s -o /dev/null -w '%{http_code}' -H "apikey: ${ANON_KEY}" "http://127.0.0.1:${API_GW_LOCAL_PORT:-8000}/auth/v1/health" || true)"
    if [[ "$code" == "200" ]]; then return 0; fi
    sleep 3
  done
  return 1
}

ensure_storage_bucket() {
  load_env
  local base="http://127.0.0.1:${API_GW_LOCAL_PORT:-8000}" code
  code="$(curl -s -o /dev/null -w '%{http_code}' -X POST "$base/storage/v1/bucket" \
    -H "apikey: ${SERVICE_ROLE_KEY}" -H "Authorization: Bearer ${SERVICE_ROLE_KEY}" \
    -H "Content-Type: application/json" \
    --data '{"id":"convert-media","name":"convert-media","public":false,"file_size_limit":52428800,"allowed_mime_types":["image/jpeg","image/png","image/gif","image/webp","video/mp4","video/webm","video/quicktime","audio/mpeg","audio/ogg","audio/wav","audio/mp4","application/pdf","text/plain","application/zip","application/msword","application/vnd.openxmlformats-officedocument.wordprocessingml.document","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","application/octet-stream"]}' || true)"
  if [[ "$code" == "200" || "$code" == "201" || "$code" == "409" ]]; then
    log "Storage bucket convert-media готов (HTTP $code)"
    return 0
  fi
  warn "Не удалось создать bucket convert-media (HTTP $code)"
  return 1
}

backup_root() {
  load_env
  printf '%s' "${BACKUP_DIR:-$BACKUP_DIR_DEFAULT}"
}
