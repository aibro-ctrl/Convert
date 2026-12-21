#!/usr/bin/env bash
# Restores PostgreSQL and Storage from a backup produced by backup.sh.
# Usage: sudo ./restore.sh [db-YYYYMMDD-HHMMSS.sql.gz] [--yes]
# Without an argument the newest db-*.sql.gz in BACKUP_DIR is used.
set -Eeuo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=deployment/_lib.sh
source "$SCRIPT_DIR/_lib.sh"

require_root "$@"
load_env
DEST_DIR="${BACKUP_DIR:-$BACKUP_DIR_DEFAULT}"
YES=false
DB_FILE=""
for arg in "$@"; do
  case "$arg" in
    --yes|-y) YES=true ;;
    -*) die "Неизвестный аргумент: $arg" ;;
    *) DB_FILE="$arg" ;;
  esac
done
if [[ -z "$DB_FILE" ]]; then
  DB_FILE="$(find "$DEST_DIR" -maxdepth 1 -type f -name 'db-*.sql.gz' | sort | tail -n 1 || true)"
fi
[[ -n "$DB_FILE" && -f "$DB_FILE" ]] || die "Резервная копия БД не найдена в $DEST_DIR."
TS="$(basename "$DB_FILE" | sed -E 's/^db-(.*)\.sql\.gz$/\1/')"
STORAGE_FILE="$(dirname "$DB_FILE")/storage-$TS.tar.gz"

if [[ "$YES" != true ]]; then
  warn "Текущие данные PostgreSQL и Storage будут заменены данными из $DB_FILE."
  read -r -p "Введите RESTORE для продолжения: " answer
  [[ "$answer" == "RESTORE" ]] || die "Восстановление отменено."
fi

log "Остановка сервисов, использующих БД..."
compose stop backend web auth rest realtime storage api-gw studio meta functions imgproxy supavisor >/dev/null 2>&1 || true

log "Восстановление PostgreSQL..."
if ! gunzip -c "$DB_FILE" | compose exec -T db psql -U postgres -d postgres -v ON_ERROR_STOP=1 -q >/dev/null; then
  warn "pg_restore завершился с предупреждениями/ошибками. Проверьте: $SCRIPT_DIR/logs.sh db"
fi

if [[ -f "$STORAGE_FILE" ]]; then
  log "Восстановление файлов Storage..."
  mkdir -p "$SCRIPT_DIR/volumes/storage"
  tar -xzf "$STORAGE_FILE" -C "$SCRIPT_DIR/volumes"
fi

log "Запуск сервисов..."
compose up -d --remove-orphans
wait_for_supabase 80 || warn "Supabase Auth ещё не готов."
wait_for_backend 80 || die "Backend не поднялся после восстановления. Смотрите: $SCRIPT_DIR/logs.sh backend db"
ensure_storage_bucket || true
log "Восстановление завершено."
