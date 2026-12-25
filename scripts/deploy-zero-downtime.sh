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
# Compare dependency jars by hash: usually only classes changed (10 MB instead of 128 MB),
# which keeps staging fast and avoids disk/CPU spikes on a small node.
LOCAL_LIB_HASH="$(cd "${DIST}/lib" && shasum -a 256 * | LC_ALL=C sort | shasum -a 256 | awk '{print $1}')"
REMOTE_LIB_HASH="$($SSH "cd /opt/convert-test/release-${ACTIVE}/lib 2>/dev/null && sha256sum * | LC_ALL=C sort | sha256sum | awk '{print \$1}'" || true)"
if [ "$LOCAL_LIB_HASH" = "$REMOTE_LIB_HASH" ]; then
  echo "[deploy] dependency jars unchanged; sending classes only"
  TAR_PATHS="classes test-classes"
else
  echo "[deploy] dependency jars changed; sending full runtime"
  TAR_PATHS="."
fi
COPYFILE_DISABLE=1 tar --no-xattrs -czf - -C "${DIST}" ${TAR_PATHS} | $SSH "
set -e
ionice -c 3 -p \$\$ 2>/dev/null || true
renice -n 10 -p \$\$ >/dev/null 2>&1 || true
rm -rf /opt/convert-test/release-${NEXT}.new
mkdir -p /opt/convert-test/release-${NEXT}.new
tar -xzf - -C /opt/convert-test/release-${NEXT}.new
if [ ! -d /opt/convert-test/release-${NEXT}.new/lib ] && [ -d /opt/convert-test/release-${ACTIVE}/lib ]; then
  cp -al /opt/convert-test/release-${ACTIVE}/lib /opt/convert-test/release-${NEXT}.new/lib
fi
systemctl stop convert-${NEXT} 2>/dev/null || true
rm -rf /opt/convert-test/release-${NEXT}
mv /opt/convert-test/release-${NEXT}.new /opt/convert-test/release-${NEXT}
chmod -R a+rX /opt/convert-test/release-${NEXT}
"

# 2. Stage web assets. Merge into shared web dir so old tabs keep old hashed assets.
# Root files (index.html, version.json, favicon) are replaced with atomic rename so clients never read a partial file.
COPYFILE_DISABLE=1 tar --no-xattrs -czf - -C "${WEB}" . | $SSH "
set -e
ionice -c 3 -p \$\$ 2>/dev/null || true
renice -n 10 -p \$\$ >/dev/null 2>&1 || true
rm -rf /opt/convert-test/web.stage
mkdir -p /opt/convert-test/web.stage /opt/convert-test/web/assets
tar -xzf - -C /opt/convert-test/web.stage
chmod -R a+rX /opt/convert-test/web.stage
if [ -d /opt/convert-test/web.stage/assets ]; then cp -a /opt/convert-test/web.stage/assets/. /opt/convert-test/web/assets/; fi
for entry in /opt/convert-test/web.stage/*; do
  [ -e \"\$entry\" ] || continue
  base=\$(basename \"\$entry\")
  [ \"\$base\" = assets ] && continue
  cp -a \"\$entry\" \"/opt/convert-test/web/.\${base}.tmp\"
  mv -f \"/opt/convert-test/web/.\${base}.tmp\" \"/opt/convert-test/web/\$base\"
done
rm -rf /opt/convert-test/web.stage
chmod -R a+rX /opt/convert-test/web
"

# 3. Start new slot and wait for its health endpoint (startup may take a while on slow nodes).
echo "[deploy] starting convert-${NEXT} (low CPU priority so the active slot stays responsive) ..."
$SSH "systemctl set-property convert-${OLD} CPUWeight=500 IOWeight=1000 MemoryHigh=infinity 2>/dev/null || true; systemctl set-property convert-${NEXT} CPUWeight=10 IOWeight=10 MemoryHigh=160M 2>/dev/null || true; systemctl restart convert-${NEXT}"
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
# Give the new slot normal scheduling/memory priority now that startup class-loading is finished.
$SSH "systemctl set-property convert-${NEXT} CPUWeight=300 IOWeight=1000 MemoryHigh=infinity 2>/dev/null || true"

# 4. Add the new slot to HAProxy FIRST and wait until health checks mark it UP.
# Draining the old slot before the new one is operationally UP causes a visible 503 window.
$SSH "python3 - ${OLD} ${NEXT} <<'PY'
import socket, sys, time
old, new = sys.argv[1], sys.argv[2]
def cmd(text):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); s.settimeout(3)
    s.connect('/opt/convert-test/var/proxy.sock')
    s.sendall((text if text.endswith('\n') else text + '\n').encode())
    data = s.recv(65536).decode(errors='ignore')
    s.close()
    return data
try:
    print('ready', new, cmd(f'set server convert_apps/slot-{new} state ready').strip() or 'ok')
except Exception as e:
    print('proxy ready failed:', e)
deadline = time.time() + 75
while time.time() < deadline:
    try:
        status = ''
        for line in cmd('show stat\n').splitlines():
            parts = line.split(',')
            if len(parts) > 17 and parts[0] == 'convert_apps' and parts[1] == f'slot-{new}':
                status = parts[17]
        if status == 'UP':
            print('slot UP:', new)
            break
    except Exception as e:
        print('proxy stat failed:', e)
        break
    time.sleep(1)
else:
    print('new slot did not become UP in HAProxy; keeping old slot active')
    sys.exit(1)
try:
    print('drain', old, cmd(f'set server convert_apps/slot-{old} state drain').strip() or 'ok')
except Exception as e:
    print('proxy drain failed:', e)
PY"
# Wait for in-flight HTTP requests on the old slot to finish before stopping it. Long-lived
# websockets are allowed a grace period; clients reconnect to the new slot automatically.
$SSH "python3 - ${OLD} <<'PYWAIT' || true
import socket, sys, time
old = sys.argv[1] if len(sys.argv) > 1 else ''
name = f'slot-{old}'
deadline = time.time() + 35
while time.time() < deadline:
    try:
        s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); s.settimeout(2)
        s.connect('/opt/convert-test/var/proxy.sock')
        s.sendall(b'show stat\n')
        data = b''
        while True:
            chunk = s.recv(65536)
            if not chunk: break
            data += chunk
        s.close()
        active = 0
        for line in data.decode(errors='ignore').splitlines():
            parts = line.split(',')
            if len(parts) > 5 and parts[0] == 'convert_apps' and parts[1] == name:
                try: active = int(parts[4])
                except Exception: active = 0
        if active <= 0:
            break
    except Exception:
        break
    time.sleep(1)
PYWAIT
systemctl stop convert-${OLD} || true; echo ${NEXT} > /opt/convert-test/var/active_slot; chown convert:convert /opt/convert-test/var/active_slot; systemctl set-property convert-${NEXT} CPUWeight=300 IOWeight=1000 MemoryHigh=infinity 2>/dev/null || true"

# 5. Optionally bring the now-idle old slot up on the same release as warm redundancy.
# On small/IO-throttled nodes keeping a second JVM resident causes swapping and slow standby
# recovery, so by default the old slot stays stopped and the next deploy simply starts it again.
if [ "${KEEP_INACTIVE_SLOT:-0}" = "1" ]; then
  $SSH "
set -e
rm -rf /opt/convert-test/release-${OLD}
cp -al /opt/convert-test/release-${NEXT} /opt/convert-test/release-${OLD}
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
  # Do not copy the release tree to the idle slot here: a recursive copy on a small VPS
  # competes with the active JVM for I/O and makes the service look frozen. The next deploy
  # stages the idle slot explicitly while the active one keeps serving.
  $SSH "systemctl set-property convert-${NEXT} CPUWeight=300 IOWeight=1000 MemoryHigh=infinity 2>/dev/null || true; echo 'inactive slot kept stopped (KEEP_INACTIVE_SLOT=0)'"
fi

echo "[deploy] done: active slot=${NEXT}; verify: curl -s http://${HOST}:${PUBLIC_PORT}/api/v1/health"
