#!/usr/bin/env bash
# macOS node installer. Convert backend needs Linux containers (Supabase/PostgreSQL/Auth, LiveKit, Caddy);
# on macOS the stack is installed into a Lima Linux VM (https://lima-vm.io) with automatic port forwarding.
# Usage: ./installer/macos/install.sh [--non-interactive] [--skip-firewall]
set -Eeuo pipefail
if [[ "$(uname -s)" != "Darwin" ]]; then
  echo "This installer is for macOS only." >&2
  exit 1
fi
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
VM_NAME="${CONVERT_LIMA_VM:-convert-node}"
if ! command -v limactl >/dev/null 2>&1; then
  if command -v brew >/dev/null 2>&1; then
    echo "Installing Lima via Homebrew..."
    brew install lima
  else
    echo "Lima is required (https://lima-vm.io/docs/installation/). Install Homebrew or limactl and retry." >&2
    exit 1
  fi
fi
if ! limactl list -q 2>/dev/null | grep -qx "$VM_NAME"; then
  echo "Creating Linux VM '$VM_NAME' (4 CPU, 6 GiB RAM, 30 GiB disk)..."
  limactl start --name="$VM_NAME" --tty=false --cpus=4 --memory=6 --disk=30 template://docker
fi
echo "Copying repository into the VM..."
tar -C "$REPO_ROOT" --exclude node_modules --exclude .git --exclude build -czf - . > /tmp/convert-repo.tgz
limactl copy /tmp/convert-repo.tgz "$VM_NAME:/tmp/convert-repo.tgz"
rm -f /tmp/convert-repo.tgz
limactl shell "$VM_NAME" -- bash -lc 'rm -rf /tmp/convert-deploy && mkdir -p /tmp/convert-deploy && tar -xzf /tmp/convert-repo.tgz -C /tmp/convert-deploy'
cat <<'INFO'
A Linux VM is ready. Run the node installer inside it:
  limactl shell convert-node -- bash -lc 'cd /tmp/convert-deploy && sudo bash deployment/install.sh'
For non-interactive install, copy deployment/.env.example into the VM deployment/.env first.
Lima forwards localhost ports (80/443/8080) to the Mac. For public access configure a tunnel/reverse proxy.
INFO
if [[ "${1:-}" == "--run" ]]; then
  shift
  limactl shell "$VM_NAME" -- bash -lc "cd /tmp/convert-deploy && sudo bash deployment/install.sh $*"
fi
