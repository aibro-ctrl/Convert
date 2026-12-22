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
    echo "Installing Lima into $HOME/.local (no Homebrew required)..."
    LIMA_VERSION="${LIMA_VERSION:-2.3.1}"
    case "$(uname -m)" in
      arm64|aarch64) LIMA_ARCH="arm64" ;;
      x86_64|amd64) LIMA_ARCH="x86_64" ;;
      *) echo "Unsupported macOS architecture: $(uname -m)" >&2; exit 1 ;;
    esac
    LIMA_TGZ="/tmp/lima-${LIMA_VERSION}-${LIMA_ARCH}.tgz"
    curl -fL "https://github.com/lima-vm/lima/releases/download/v${LIMA_VERSION}/lima-${LIMA_VERSION}-Darwin-${LIMA_ARCH}.tar.gz" -o "$LIMA_TGZ"
    mkdir -p "$HOME/.local"
    tar -xzf "$LIMA_TGZ" -C "$HOME/.local"
    rm -f "$LIMA_TGZ"
    export PATH="$HOME/.local/bin:$PATH"
  fi
fi
if ! command -v limactl >/dev/null 2>&1; then
  echo "limactl is still unavailable. Install Lima (https://lima-vm.io/docs/installation/) and retry." >&2
  exit 1
fi
echo "Lima: $(limactl --version 2>/dev/null || echo installed)"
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
