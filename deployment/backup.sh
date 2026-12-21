#!/usr/bin/env bash
# Creates a consistent PostgreSQL dump plus Storage volume and deployment config backup.
# Usage: sudo ./backup.sh   (BACKUP_DIR and BACKUP_RETENTION_DAYS come from .env)
set -Eeuo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=deployment/_lib.sh
source "$SCRIPT_DIR/_lib.sh"

require_root "$@"
load_env
DEST_DIR="${BACKUP_DIR:-$BACKUP_DIR_DEFAULT}"
RETENTION="${BACKUP_RETENTION_DAYS:-14}"
mkdir -p "$DEST_DIR" "$SCRIPT_DIR/backups"
chmod 700 "$DEST_DIR"

docker ps --format '{{.Names}}' | grep -qx 'convert-db' || die "Контейнер convert-db не запущен."
TS="$(date +%Y%m%d-%H%M%S)"
DB_FILE="$DEST_DIR/db-$TS.sql.gz"
STORAGE_FILE="$DEST_DIR/storage-$TS.tar.gz"
ENV_FILE_BCK="$DEST_DIR/env-$TS.env"

log "Резервное копирование PostgreSQL → $DB_FILE"
compose exec -T db pg_dump -U postgres -d postgres --clean --if-exists --no-owner | gzip -9 > "$DB_FILE"
chmod 600 "$DB_FILE"

if [[ -d "$SCRIPT_DIR/volumes/storage" ]]; then
  log "Резервное копирование Storage → $STORAGE_FILE"
  tar -czf "$STORAGE_FILE" -C "$SCRIPT_DIR/volumes" storage
  chmod 600 "$STORAGE_FILE"
fi

if [[ -f "$ENV_FILE" ]]; then
  cp "$ENV_FILE" "$ENV_FILE_BCK"
  chmod 600 "$ENV_FILE_BCK"
fi

# Retention: delete only files created by this script and older than the configured period.
find "$DEST_DIR" -maxdepth 1 -type f \( -name 'db-*.sql.gz' -o -name 'storage-*.tar.gz' -o -name 'env-*.env' \) -mtime +"$RETENTION" -delete
log "Резервная копия создана: $(du -h "$DB_FILE" | awk '{print $1}'), хранение $RETENTION дн."
