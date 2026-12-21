#!/usr/bin/env bash
# Copies the Let's Encrypt certificate for TURN_DOMAIN from Caddy's storage into ./certs
# and restarts LiveKit so its embedded TURN server uses the renewed certificate.
set -Eeuo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=deployment/_lib.sh
source "$SCRIPT_DIR/_lib.sh"

QUIET=false
[[ "${1:-}" == "--quiet" ]] && QUIET=true
require_root "$@"
load_env
say() { [[ "$QUIET" == true ]] || log "$*"; }

docker ps --format '{{.Names}}' | grep -qx 'convert-caddy' || die "Контейнер convert-caddy не запущен."
mkdir -p "$SCRIPT_DIR/certs"
chmod 700 "$SCRIPT_DIR/certs"

FOUND=false
for _ in $(seq 1 40); do
  CRT_PATH="$(docker exec convert-caddy sh -c "find /data/caddy/certificates -type f -name '${TURN_DOMAIN}.crt' 2>/dev/null | head -n 1" | tr -d '\r' || true)"
  KEY_PATH="$(docker exec convert-caddy sh -c "find /data/caddy/certificates -type f -name '${TURN_DOMAIN}.key' 2>/dev/null | head -n 1" | tr -d '\r' || true)"
  if [[ -n "$CRT_PATH" && -n "$KEY_PATH" ]]; then FOUND=true; break; fi
  [[ "$QUIET" == true ]] || sleep 5
  [[ "$QUIET" == true ]] && break
done

if [[ "$FOUND" != true ]]; then
  warn "Сертификат для ${TURN_DOMAIN} пока не найден в Caddy. Проверьте DNS и логи Caddy, затем запустите sync-turn-cert.sh."
  exit 1
fi

TMP_CRT="$SCRIPT_DIR/certs/turn.crt.tmp"
TMP_KEY="$SCRIPT_DIR/certs/turn.key.tmp"
docker cp "convert-caddy:${CRT_PATH}" "$TMP_CRT" >/dev/null
docker cp "convert-caddy:${KEY_PATH}" "$TMP_KEY" >/dev/null
chmod 600 "$TMP_CRT" "$TMP_KEY"

CHANGED=false
if [[ ! -f "$SCRIPT_DIR/certs/turn.crt" ]] || ! cmp -s "$TMP_CRT" "$SCRIPT_DIR/certs/turn.crt" || ! cmp -s "$TMP_KEY" "$SCRIPT_DIR/certs/turn.key"; then
  mv "$TMP_CRT" "$SCRIPT_DIR/certs/turn.crt"
  mv "$TMP_KEY" "$SCRIPT_DIR/certs/turn.key"
  CHANGED=true
else
  rm -f "$TMP_CRT" "$TMP_KEY"
fi

if [[ "$CHANGED" == true ]]; then
  if docker ps --format '{{.Names}}' | grep -qx 'convert-livekit'; then
    compose restart livekit >/dev/null
    say "Сертификат TURN обновлён, LiveKit перезапущен."
  else
    say "Сертификат TURN сохранён."
  fi
else
  say "Сертификат TURN актуален."
fi
