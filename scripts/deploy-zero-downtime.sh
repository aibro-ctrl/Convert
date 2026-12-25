#!/usr/bin/env bash
# Zero-downtime deploy for a Convert node (blue-green backend slots behind HAProxy + persistent PostgreSQL).
# Usage: scripts/deploy-zero-downtime.sh <host> <public-port> [ssh-user]
# Requires local build artifacts: backend/build/install/devdist and web build/ (npm run build).
set -euo pipefail

HOST="${1:?usage: $0 <host> <public-port> [ssh-user]}"
PUBLIC_PORT="${2:?usage: $0 <host> <public-port> [ssh-user]}"
SSH_USER="${3:-root}"
SSH="ssh -o ConnectTimeout=20 -o ServerAliveInterval=15 ${SSH_USER}@${HOST}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DIST="${ROOT}/backend/build/install/devdist"
WEB="${ROOT}/build"

[ -d "${DIST}/classes" ] || { echo "Missing backend dist: ${DIST}"; exit 1; }
[ -f "${WEB}/index.html" ] || { echo "Missing web build: ${WEB}"; exit 1; }

SLOT_A=$((PUBLIC_PORT + 1))
SLOT_B=$((PUBLIC_PORT + 2))
ACTIVE=$($SSH "cat /opt/convert-test/var/active_slot 2>/dev/null || echo a" | tr -d '[:space:]')
if [ "$ACTIVE" = "a" ]; then NEXT="b"; OLD="a"; NEXT_PORT="$SLOT_B"; OLD_PORT="$SLOT_A"; else NEXT="a"; OLD="b"; NEXT_PORT="$SLOT_A"; OLD_PORT="$SLOT_B"; fi

echo "[deploy] ${HOST}: active slot=${ACTIVE} -> new slot=${NEXT} (ports old=${OLD_PORT}, new=${NEXT_PORT})"

# 1. Stage backend release for the inactive slot (old slot keeps serving).
COPYFILE_DISABLE=1 tar --no-xattrs -czf - -C "${DIST}" . | $SSH "
set -e
rm -rf /opt/convert-test/release-${NEXT}.new
mkdir -p /opt/convert-test/release-${NEXT}.new
tar -xzf - -C /opt/convert-test/release-${NEXT}.new
systemctl stop convert-${NEXT} 2>/dev/null || true
rm -rf /opt/convert-test/release-${NEXT}
mv /opt/convert-test/release-${NEXT}.new /opt/convert-test/release-${NEXT}
chmod -R a+rX /opt/convert-test/release-${NEXT}
"

# 2. Stage web assets. Merge into shared web dir so old tabs keep old hashed assets, index.html is replaced atomically.
COPYFILE_DISABLE=1 tar --no-xattrs -czf - -C "${WEB}" . | $SSH "
set -e
rm -rf /opt/convert-test/web.stage
mkdir -p /opt/convert-test/web.stage /opt/convert-test/web
tar -xzf - -C /opt/convert-test/web.stage
chmod -R a+rX /opt/convert-test/web.stage
cp -a /opt/convert-test/web.stage/. /opt/convert-test/web/
rm -rf /opt/convert-test/web.stage
chmod -R a+rX /opt/convert-test/web
"

# 3. Start new slot and wait for its health endpoint (startup may take a while on slow nodes).
echo "[deploy] starting convert-${NEXT} (low CPU priority so the active slot stays responsive) ..."
$SSH "systemctl set-property convert-${OLD} CPUWeight=300 2>/dev/null || true; systemctl set-property convert-${NEXT} CPUWeight=10 2>/dev/null || true; systemctl restart convert-${NEXT}"
HEALTHY=0
for i in $(seq 1 120); do
  if $SSH "curl -sf --max-time 12 http://127.0.0.1:${NEXT_PORT}/api/v1/health >/dev/null" 2>/dev/null; then
    HEALTHY=1
    break
  fi
  sleep 5
done
if [ "$HEALTHY" != "1" ]; then
  echo "[deploy] new slot did not become healthy, rolling back (old slot still active)"
  $SSH "systemctl stop convert-${NEXT}; journalctl -u convert-${NEXT} -n 40 --no-pager"
  exit 1
fi
echo "[deploy] convert-${NEXT} is healthy"

# 4. Drain the old slot through HAProxy (new connections go to the new slot only), then stop it.
$SSH "python3 - <<'PY' || true
import socket
def set_state(name, state):
    try:
        s=socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        s.settimeout(3)
        s.connect('/opt/convert-test/var/proxy.sock')
        s.sendall(f'set server convert_apps/{name} state {state}\n'.encode())
        print(name, state, s.recv(1024).decode(errors='ignore').strip() or 'ok')
        s.close()
    except Exception as e:
        print('proxy state skipped:', name, state, e)
set_state('slot-${OLD}', 'drain')
set_state('slot-${NEXT}', 'ready')
PY"
sleep 8
$SSH "systemctl stop convert-${OLD} || true; echo ${NEXT} > /opt/convert-test/var/active_slot; chown convert:convert /opt/convert-test/var/active_slot; systemctl set-property convert-${NEXT} CPUWeight=300 2>/dev/null || true"

# 5. Optionally bring the now-idle old slot up on the same release as warm redundancy.
# On small/IO-throttled nodes keeping a second JVM resident causes swapping and slow standby
# recovery, so by default the old slot stays stopped and the next deploy simply starts it again.
if [ "${KEEP_INACTIVE_SLOT:-0}" = "1" ]; then
  $SSH "
set -e
rm -rf /opt/convert-test/release-${OLD}
cp -a /opt/convert-test/release-${NEXT} /opt/convert-test/release-${OLD}
chmod -R a+rX /opt/convert-test/release-${OLD}
systemctl set-property convert-${OLD} CPUWeight=10 2>/dev/null || true
systemctl start convert-${OLD}
"
  for i in $(seq 1 120); do
    if $SSH "curl -sf --max-time 12 http://127.0.0.1:${OLD_PORT}/api/v1/health >/dev/null" 2>/dev/null; then
      $SSH "systemctl set-property convert-${OLD} CPUWeight=100 2>/dev/null || true; systemctl set-property convert-${NEXT} CPUWeight=100 2>/dev/null || true; python3 - <<'PY' || true
import socket
for name in ('slot-${OLD}', 'slot-${NEXT}'):
    try:
        s=socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); s.settimeout(3)
        s.connect('/opt/convert-test/var/proxy.sock')
        s.sendall(f'set server convert_apps/{name} state ready\n'.encode())
        s.recv(1024); s.close()
    except Exception as e:
        print('proxy ready skipped:', name, e)
PY"
      break
    fi
    sleep 5
  done
else
  $SSH "rm -rf /opt/convert-test/release-${OLD}; cp -a /opt/convert-test/release-${NEXT} /opt/convert-test/release-${OLD}; chmod -R a+rX /opt/convert-test/release-${OLD}; systemctl set-property convert-${NEXT} CPUWeight=100 2>/dev/null || true; echo 'inactive slot kept stopped (KEEP_INACTIVE_SLOT=0)'"
fi

echo "[deploy] done: active slot=${NEXT}; verify: curl -s http://${HOST}:${PUBLIC_PORT}/api/v1/health"
