#!/usr/bin/env bash
# Updates code and images without touching persistent data.
# Usage: sudo ./update.sh [--no-backup] [--skip-pull]
set -Eeuo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=deployment/_lib.sh
source "$SCRIPT_DIR/_lib.sh"

require_root "$@"
load_env
DO_BACKUP=true
DO_PULL=true
for arg in "$@"; do
  case "$arg" in
    --no-backup) DO_BACKUP=false ;;
    --skip-pull) DO_PULL=false ;;
    *) die "Неизвестный аргумент: $arg" ;;
  esac
done

if [[ "$DO_BACKUP" == true ]]; then
  "$SCRIPT_DIR/backup.sh" || die "Резервное копирование не удалось — обновление остановлено."
fi

if [[ -d "$REPO_DIR/.git" ]]; then
  log "Обновление исходного кода (git pull --ff-only)..."
  git -C "$REPO_DIR" pull --ff-only || warn "git pull не выполнен (локальные изменения или недоступен remote). Продолжаю с текущим кодом."
fi

# Refresh livekit config from the template while keeping existing secrets and .env untouched.
sed -e "s|__PUBLIC_IP__|${PUBLIC_IP}|g" -e "s|__TURN_DOMAIN__|${TURN_DOMAIN}|g" \
  "$SCRIPT_DIR/livekit.yaml.tpl" > "$SCRIPT_DIR/livekit.yaml"
mkdir -p "$SCRIPT_DIR/certs" "$BACKUP_DIR"

if [[ "$DO_PULL" == true ]]; then
  log "Загрузка обновлённых образов..."
  compose pull --ignore-buildable --quiet
fi
log "Пересборка backend и web..."
compose build backend web
compose config -q
log "Перезапуск с сохранением volumes..."
compose up -d --remove-orphans

wait_for_supabase 80 || warn "Supabase Auth не ответил вовремя."
wait_for_backend 80 || die "Backend не запустился после обновления. Логи: $SCRIPT_DIR/logs.sh backend db"
ensure_storage_bucket || warn "Bucket convert-media не подтверждён."
"$SCRIPT_DIR/sync-turn-cert.sh" --quiet || warn "Сертификат TURN не обновлён (не критично для обновления)."
docker image prune -f >/dev/null 2>&1 || true
log "Обновление завершено. Данные пользователей, сообщения и файлы не затронуты."
