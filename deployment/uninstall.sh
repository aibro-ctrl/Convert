#!/usr/bin/env bash
# Stops and removes Convert containers. Data is kept unless --purge-data is passed and confirmed.
# Usage: sudo ./uninstall.sh [--yes] [--purge-data]
set -Eeuo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=deployment/_lib.sh
source "$SCRIPT_DIR/_lib.sh"

require_root "$@"
YES=false
PURGE=false
for arg in "$@"; do
  case "$arg" in
    --yes|-y) YES=true ;;
    --purge-data) PURGE=true ;;
    *) die "Неизвестный аргумент: $arg" ;;
  esac
done

if [[ "$PURGE" == true ]]; then
  warn "Будут удалены ВСЕ данные: PostgreSQL, Storage, резервные копии, сертификаты и .env."
else
  log "Контейнеры будут остановлены и удалены. Данные (volumes, backups, .env) сохранятся для повторной установки."
fi

if [[ "$YES" != true ]]; then
  read -r -p "Введите REMOVE для продолжения: " answer
  [[ "$answer" == "REMOVE" ]] || die "Отмена."
fi

if [[ -f "$ENV_FILE" && "$PURGE" == true ]]; then
  # shellcheck disable=SC1090
  load_env
  read -r -p "Последнее подтверждение: введите DELETE, чтобы безвозвратно удалить данные: " answer
  [[ "$answer" == "DELETE" ]] || die "Удаление данных отменено. Контейнеры не тронуты."
fi

if [[ -f "$ENV_FILE" ]]; then
  load_env || true
  compose down --remove-orphans || true
  if [[ "$PURGE" == true ]]; then
    compose down -v --remove-orphans || true
  fi
fi

rm -f /etc/cron.d/convert-backup /etc/cron.d/convert-turn-cert

if [[ "$PURGE" == true ]]; then
  # Remove only runtime data directories; tracked deployment configuration remains in git.
  rm -rf "$SCRIPT_DIR/volumes/db/data" "$SCRIPT_DIR/volumes/storage" "$SCRIPT_DIR/volumes/functions" "$SCRIPT_DIR/volumes/snippets"
  if [[ -n "${BACKUP_DIR:-}" && "$BACKUP_DIR" != "/" && "$BACKUP_DIR" == "$SCRIPT_DIR"/* ]]; then rm -rf "$BACKUP_DIR"; else rm -rf "$SCRIPT_DIR/backups"; fi
  rm -rf "$SCRIPT_DIR/certs" "$ENV_FILE" "$SCRIPT_DIR/livekit.yaml"
  log "Контейнеры и данные Convert удалены."
else
  log "Контейнеры удалены, данные сохранены. Для полного удаления запустите: sudo $SCRIPT_DIR/uninstall.sh --purge-data"
fi
