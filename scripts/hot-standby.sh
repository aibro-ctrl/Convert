#!/usr/bin/env bash
# Hot-standby setup/promotion for a Convert home node.
# Usage:
#   scripts/hot-standby.sh setup <primary-host> <standby-host> <primary-public-port> <standby-public-port> \
#       [primary-pg-port=15432] [standby-pg-port=25433] [standby-app-port=28083] [ssh-user=root]
#   scripts/hot-standby.sh promote <standby-host> <standby-pg-port=25433> [standby-app-port=28083] [ssh-user=root]
#   scripts/hot-standby.sh status <primary-host> <standby-host> <primary-pg-port=15432> <standby-pg-port=25433> [ssh-user=root]
#
# The standby gets a streaming PostgreSQL replica, the same node identity and release, uploads sync,
# and a local API instance serving the same home server id. The regional gateway is then configured
# with MESH_FAILOVER_TARGETS=<home-id>=http://127.0.0.1:<standby-app-port> and keeps proxying to the
# primary until it becomes unreachable, then transparently uses the promoted standby.
set -euo pipefail

CMD="${1:?usage: $0 setup|promote|status ...}"; shift || true
SSH_OPTS=(-o ConnectTimeout=20 -o ServerAliveInterval=15)

setup() {
  local PRIMARY="${1:?primary host}"; local STANDBY="${2:?standby host}"
  local PRIMARY_PORT="${3:?primary public port}"; local STANDBY_PORT="${4:?standby public port}"
  local PRIMARY_PG="${5:-15432}"; local STANDBY_PG="${6:-25433}"; local STANDBY_APP="${7:-28083}"; local USER="${8:-root}"
  local PSSH="ssh ${SSH_OPTS[*]} ${USER}@${PRIMARY}"; local SSSH="ssh ${SSH_OPTS[*]} ${USER}@${STANDBY}"

  echo "[standby] installing PostgreSQL client tools..."
  $PSSH "DEBIAN_FRONTEND=noninteractive apt-get install -y postgresql-client >/dev/null 2>&1 || true"
  $SSSH "DEBIAN_FRONTEND=noninteractive apt-get install -y postgresql-client rsync >/dev/null 2>&1 || true"

  echo "[standby] configuring SSH tunnel standby -> primary..."
  $SSSH "mkdir -p /root/.ssh; chmod 700 /root/.ssh; [ -f /root/.ssh/id_ed25519 ] || ssh-keygen -q -t ed25519 -N '' -f /root/.ssh/id_ed25519"
  local PUB; PUB=$($SSSH "cat /root/.ssh/id_ed25519.pub")
  $PSSH "mkdir -p /root/.ssh; chmod 700 /root/.ssh; touch /root/.ssh/authorized_keys; grep -qF '$PUB' /root/.ssh/authorized_keys || echo '$PUB' >> /root/.ssh/authorized_keys"
  $SSSH "cat > /etc/systemd/system/convert-standby-tunnel.service <<UNIT
[Unit]
Description=SSH tunnel to primary PostgreSQL for Convert hot standby
After=network-online.target
Wants=network-online.target
[Service]
ExecStart=/usr/bin/ssh -N -o BatchMode=yes -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o ServerAliveInterval=10 -o ServerAliveCountMax=3 -o ExitOnForwardFailure=yes -i /root/.ssh/id_ed25519 -L 127.0.0.1:15433:127.0.0.1:${PRIMARY_PG} ${USER}@${PRIMARY}
Restart=always
RestartSec=3
[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload; systemctl enable --now convert-standby-tunnel; sleep 2; systemctl is-active convert-standby-tunnel"

  echo "[standby] creating base backup and replication slot..."
  $PSSH "set -e
PGBIN=\$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true)
[ -x \"\$PGBIN/pg_basebackup\" ] || PGBIN=/opt/convert-test/pgbin/bin
\"\$PGBIN/psql\" -h 127.0.0.1 -p ${PRIMARY_PG} -U postgres -d postgres -Atc \"select pg_drop_replication_slot('convert_standby') where exists (select 1 from pg_replication_slots where slot_name='convert_standby' and not active);\" >/dev/null 2>&1 || true
rm -rf /tmp/convert-standby-base
\"\$PGBIN/pg_basebackup\" -h 127.0.0.1 -p ${PRIMARY_PG} -U postgres -D /tmp/convert-standby-base -Xs -c fast -C -S convert_standby
cat >> /tmp/convert-standby-base/postgresql.auto.conf <<CONF
primary_conninfo = 'host=127.0.0.1 port=15433 user=postgres application_name=convert_standby'
primary_slot_name = 'convert_standby'
hot_standby = on
CONF
touch /tmp/convert-standby-base/standby.signal"
  $PSSH "COPYFILE_DISABLE=1 tar --no-xattrs -czf - -C /tmp/convert-standby-base ." | $SSSH "set -e; rm -rf /opt/convert-test/var/pg-standby; mkdir -p /opt/convert-test/var/pg-standby; tar -xzf - -C /opt/convert-test/var/pg-standby; chown -R convert:convert /opt/convert-test/var/pg-standby; chmod 700 /opt/convert-test/var/pg-standby"
  $PSSH "rm -rf /tmp/convert-standby-base"

  echo "[standby] starting PostgreSQL replica..."
  $SSSH "cat > /etc/systemd/system/convert-pg-standby.service <<UNIT
[Unit]
Description=Convert PostgreSQL hot standby replica
After=network-online.target convert-standby-tunnel.service
Wants=network-online.target convert-standby-tunnel.service
[Service]
User=convert
Group=convert
WorkingDirectory=/opt/convert-test
ExecStart=/opt/convert-test/pgbin/bin/postgres -D /opt/convert-test/var/pg-standby -h 127.0.0.1 -p ${STANDBY_PG} -F -c synchronous_commit=off -c shared_buffers=16MB -c work_mem=2MB -c maintenance_work_mem=8MB -c max_connections=80 -c timezone=UTC -c hot_standby=on
Restart=always
RestartSec=2
LimitNOFILE=4096
[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload; systemctl enable --now convert-pg-standby; sleep 3; systemctl is-active convert-pg-standby"
  $SSSH "set -e; PGBIN=\$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x \"\$PGBIN/psql\" ] || PGBIN=/opt/convert-test/pgbin/bin; for i in \$(seq 1 20); do R=\$(\"\$PGBIN/psql\" -h 127.0.0.1 -p ${STANDBY_PG} -U postgres -d postgres -Atc 'select pg_is_in_recovery()' 2>/dev/null || true); [ \"\$R\" = t ] && break; sleep 1; done; echo \"recovery=\$R\"; [ \"\$R\" = t ]"

  echo "[standby] copying identity, release and uploads..."
  local SLOT; SLOT=$($PSSH "cat /opt/convert-test/var/active_slot 2>/dev/null || echo a" | tr -d '[:space:]')
  $SSSH "rm -rf /opt/convert-test/standby-app-new /opt/convert-test/mesh-standby; mkdir -p /opt/convert-test/standby-app-new /opt/convert-test/var/mesh-standby"
  $PSSH "COPYFILE_DISABLE=1 tar --no-xattrs -czf - -C /opt/convert-test/release-${SLOT} ." | $SSSH "tar -xzf - -C /opt/convert-test/standby-app-new; rm -rf /opt/convert-test/standby-app; mv /opt/convert-test/standby-app-new /opt/convert-test/standby-app; chmod -R a+rX /opt/convert-test/standby-app"
  $PSSH "cat /opt/convert-test/var/mesh/node-identity.json" | $SSSH "cat > /opt/convert-test/var/mesh-standby/node-identity.json; chown -R convert:convert /opt/convert-test/var/mesh-standby; chmod 600 /opt/convert-test/var/mesh-standby/node-identity.json"
  $PSSH "COPYFILE_DISABLE=1 tar --no-xattrs -czf - -C /opt/convert-test/var/uploads ." | $SSSH "mkdir -p /opt/convert-test/var/uploads; tar -xzf - -C /opt/convert-test/var/uploads; chown -R convert:convert /opt/convert-test/var/uploads"

  echo "[standby] installing uploads sync timer..."
  $SSSH "cat > /opt/convert-test/sync-uploads.sh <<'SH'
#!/usr/bin/env bash
rsync -a --delete -e 'ssh -o BatchMode=yes -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o ConnectTimeout=5 -i /root/.ssh/id_ed25519' ${USER}@${PRIMARY}:/opt/convert-test/var/uploads/ /opt/convert-test/var/uploads/ >/dev/null 2>&1 || true
chown -R convert:convert /opt/convert-test/var/uploads 2>/dev/null || true
SH
chmod +x /opt/convert-test/sync-uploads.sh
cat > /etc/systemd/system/convert-uploads-sync.service <<'UNIT'
[Service]
Type=oneshot
ExecStart=/opt/convert-test/sync-uploads.sh
UNIT
cat > /etc/systemd/system/convert-uploads-sync.timer <<'UNIT'
[Unit]
Description=Sync uploads to Convert hot standby
[Timer]
OnBootSec=5s
OnUnitActiveSec=10s
AccuracySec=2s
[Install]
WantedBy=timers.target
UNIT
systemctl daemon-reload; systemctl enable --now convert-uploads-sync.timer"

  echo "[standby] writing standby backend service..."
  local ZONES="http://${PRIMARY}:${PRIMARY_PORT},https://${PRIMARY}:18443,http://${STANDBY}:${STANDBY_PORT},https://${STANDBY}:28443,http://localhost:3000,http://localhost:5173"
  $SSSH "cat > /opt/convert-test/standby.env <<ENV
DEV_SERVER_PORT=${STANDBY_APP}
DEV_SERVER_HOST=127.0.0.1
DEV_PUBLIC_URL=http://${STANDBY}:${STANDBY_PORT}
DEV_UPLOAD_DIR=/opt/convert-test/var/uploads
DEV_PG_JDBC_URL=jdbc:postgresql://127.0.0.1:${STANDBY_PG}/postgres
DEV_PG_USER=postgres
DEV_PG_PASSWORD=
DEV_PERSIST_AUTH=true
MIGRATE_ON_START=false
MESH_IDENTITY_FILE=/opt/convert-test/var/mesh-standby/node-identity.json
MESH_REPLICA_MODE=true
MESH_BASE_URL=http://${PRIMARY}:${PRIMARY_PORT}
MESH_NAME=Convert Hot Standby
MESH_REGION=standby
MESH_BOOTSTRAP_URLS=
CORS_ORIGINS=${ZONES}
ENV
cat > /etc/systemd/system/convert-standby.service <<UNIT
[Unit]
Description=Convert backend hot standby
After=network-online.target convert-pg-standby.service
Wants=convert-pg-standby.service
[Service]
User=convert
Group=convert
WorkingDirectory=/opt/convert-test
EnvironmentFile=/opt/convert-test/standby.env
ExecStart=/usr/bin/java -XX:TieredStopAtLevel=1 -Xms32m -Xmx160m -cp /opt/convert-test/standby-app/classes:/opt/convert-test/standby-app/test-classes:/opt/convert-test/standby-app/lib/* chat.convert.backend.DevServer
Restart=always
RestartSec=2
LimitNOFILE=4096
[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload; systemctl enable convert-standby; systemctl restart convert-standby"

  echo "[standby] waiting for standby API..."
  local OK=0
  for i in $(seq 1 120); do
    if $SSSH "curl -sf --max-time 5 http://127.0.0.1:${STANDBY_APP}/api/v1/health >/dev/null" 2>/dev/null; then OK=1; break; fi
    sleep 5
  done
  [ "$OK" = 1 ] || { echo "[standby] standby backend did not become healthy"; $SSSH "journalctl -u convert-standby -n 60 --no-pager"; exit 1; }
  echo "[standby] standby is healthy on 127.0.0.1:${STANDBY_APP}"
  echo "[standby] next: add to the regional gateway backend environment:"
  echo "  MESH_FAILOVER_TARGETS=<primary-server-id>=http://127.0.0.1:${STANDBY_APP}"
  echo "Then restart the gateway slots. Do NOT run primary and promoted standby writable at the same time without fencing/quorum."
}

promote() {
  local STANDBY="${1:?standby host}"; local STANDBY_PG="${2:-25433}"; local STANDBY_APP="${3:-28083}"; local USER="${4:-root}"
  local SSSH="ssh ${SSH_OPTS[*]} ${USER}@${STANDBY}"
  $SSSH "set -e
PGBIN=\$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x \"\$PGBIN/psql\" ] || PGBIN=/opt/convert-test/pgbin/bin
R=\$(\"\$PGBIN/psql\" -h 127.0.0.1 -p ${STANDBY_PG} -U postgres -d postgres -Atc 'select pg_is_in_recovery()')
if [ \"\$R\" = t ]; then
  runuser -u convert -- /opt/convert-test/pgbin/bin/pg_ctl -D /opt/convert-test/var/pg-standby promote
  for i in \$(seq 1 30); do R=\$(\"\$PGBIN/psql\" -h 127.0.0.1 -p ${STANDBY_PG} -U postgres -d postgres -Atc 'select pg_is_in_recovery()' 2>/dev/null || true); [ \"\$R\" = f ] && break; sleep 1; done
fi
systemctl disable --now convert-uploads-sync.timer 2>/dev/null || true
systemctl disable --now convert-standby-tunnel 2>/dev/null || true
echo promoted; echo \"recovery=\$R\""
}

status() {
  local PRIMARY="${1:?primary host}"; local STANDBY="${2:?standby host}"; local PRIMARY_PG="${3:-15432}"; local STANDBY_PG="${4:-25433}"; local USER="${5:-root}"
  echo "--- primary replication slots/receivers ---"
  ssh ${SSH_OPTS[*]} ${USER}@${PRIMARY} "PGBIN=\$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x \"\$PGBIN/psql\" ] || PGBIN=/opt/convert-test/pgbin/bin; \"\$PGBIN/psql\" -h 127.0.0.1 -p ${PRIMARY_PG} -U postgres -d postgres -c \"select slot_name,active,restart_lsn from pg_replication_slots;\" 2>/dev/null || true"
  echo "--- standby recovery/health ---"
  ssh ${SSH_OPTS[*]} ${USER}@${STANDBY} "PGBIN=\$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x \"\$PGBIN/psql\" ] || PGBIN=/opt/convert-test/pgbin/bin; \"\$PGBIN/psql\" -h 127.0.0.1 -p ${STANDBY_PG} -U postgres -d postgres -Atc 'select pg_is_in_recovery();' 2>/dev/null || true; systemctl is-active convert-pg-standby convert-standby convert-standby-tunnel 2>/dev/null || true; curl -sf --max-time 5 http://127.0.0.1:28083/api/v1/health || true; echo"
}

case "$CMD" in
  setup) setup "$@" ;;
  promote) promote "$@" ;;
  status) status "$@" ;;
  *) echo "unknown command: $CMD" >&2; exit 2 ;;
esac
