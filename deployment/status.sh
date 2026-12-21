#!/usr/bin/env bash
# Shows service state and endpoint health without revealing secrets.
set -Eeuo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=deployment/_lib.sh
source "$SCRIPT_DIR/_lib.sh"

if [[ "${EUID:-$(id -u)}" -ne 0 ]]; then warn "Для docker может потребоваться sudo."; fi
load_env
echo "Convert 2.0 — $(date -Is)"
echo "Домен: https://${DOMAIN} | API: https://${API_DOMAIN} | LiveKit: wss://${LIVEKIT_DOMAIN}"
echo
compose ps
echo
check_url() {
  local name="$1" url="$2" code
  code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 8 "$url" || true)"
  if [[ "$code" =~ ^2|^3 ]]; then printf '  [OK]   %-18s %s (%s)\n' "$name" "$url" "$code"; else printf '  [FAIL] %-18s %s (%s)\n' "$name" "$url" "${code:-000}"; fi
}
echo "Проверка HTTP:"
check_url "Backend health" "https://${API_DOMAIN}/health"
check_url "Auth (GoTrue)" "https://${SUPABASE_DOMAIN}/auth/v1/health"
check_url "Web" "https://${DOMAIN}/"
if docker exec convert-backend curl -fsS http://127.0.0.1:8080/health >/dev/null 2>&1; then echo "  [OK]   backend container"; else echo "  [FAIL] backend container"; fi

echo
echo "Ресурсы:"
docker stats --no-stream --format '  {{.Name}}: CPU {{.CPUPerc}}, RAM {{.MemUsage}}' $(docker ps --filter 'name=convert-' --format '{{.Names}}') 2>/dev/null | head -8 || true
echo "  Диск /: $(df -h / | awk 'NR==2 {print $4 " свободно из " $2}')"
LATEST_BACKUP="$(find "${BACKUP_DIR:-$BACKUP_DIR_DEFAULT}" -maxdepth 1 -type f -name 'db-*.sql.gz' 2>/dev/null | sort | tail -n 1 || true)"
if [[ -n "$LATEST_BACKUP" ]]; then echo "  Последняя копия БД: $(basename "$LATEST_BACKUP") ($(du -h "$LATEST_BACKUP" | awk '{print $1}'))"; else echo "  Резервных копий БД пока нет."; fi
