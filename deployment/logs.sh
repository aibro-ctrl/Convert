#!/usr/bin/env bash
# Follows logs of all services or specific ones: sudo ./logs.sh backend caddy
set -Eeuo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=deployment/_lib.sh
source "$SCRIPT_DIR/_lib.sh"

load_env
if [[ $# -gt 0 ]]; then
  compose logs -f --tail=200 "$@"
else
  compose logs -f --tail=120
fi
