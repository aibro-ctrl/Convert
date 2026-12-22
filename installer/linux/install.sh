#!/usr/bin/env bash
# Linux node installer wrapper: the deployment stack is a full Convert Mesh node
# (backend with MESH_ENABLED=true, persistent Ed25519 identity, LiveKit, Caddy HTTPS).
# Usage: sudo ./installer/linux/install.sh [--non-interactive] [--skip-firewall]
set -Eeuo pipefail
if [[ "$(uname -s)" != "Linux" ]]; then
  echo "This installer supports Linux only (Ubuntu/Debian)." >&2
  exit 1
fi
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
if [[ ! -f "$REPO_ROOT/deployment/install.sh" ]]; then
  echo "deployment/install.sh not found; run from the Convert repository checkout." >&2
  exit 1
fi
exec bash "$REPO_ROOT/deployment/install.sh" "$@"
