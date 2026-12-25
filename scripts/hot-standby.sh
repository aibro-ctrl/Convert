#!/usr/bin/env bash
# Hot-standby setup/promotion for a Convert home node.
# Usage:
#   scripts/hot-standby.sh setup <primary-host> <standby-host> <primary-public-port> <standby-public-port> \
#       [primary-pg-port=15432] [standby-pg-port=25433] [standby-app-port=28083] [ssh-user=root]
#   scripts/hot-standby.sh promote <standby-host> <standby-pg-port=25433> [standby-app-port=28083] [ssh-user=root] [primary-host]
#   scripts/hot-standby.sh fence <primary-host> [ssh-user=root]
#   scripts/hot-standby.sh unfence <primary-host> [ssh-user=root]
#   scripts/hot-standby.sh recover <fenced-primary> <promoted-standby> \
#       [primary-pg-port=15432] [standby-pg-port=25433] [standby-app-port=28083] [ssh-user=root] [primary-public-port=18080]
#   scripts/hot-standby.sh status <primary-host> <standby-host> <primary-pg-port=15432> <standby-pg-port=25433> [ssh-user=root]
#
# The standby gets a streaming PostgreSQL replica, the same node identity and release, uploads sync,
# and a local API instance serving the same home server id. Automatic failover uses synchronous
# replication plus primary self-fencing: if the standby stops receiving/acknowledging WAL, the
# primary stops its backends and PostgreSQL before the standby promotes its replica. This prevents
# split-brain on a two-node setup; the old primary must be re-seeded from the promoted node before
# returning as a standby.
set -euo pipefail

CMD="${1:?usage: $0 setup|promote|status ...}"; shift || true
SSH_OPTS=(-o ConnectTimeout=20 -o ServerAliveInterval=15)

arm() {
  local PRIMARY="${1:?primary host}"; local STANDBY="${2:?standby host}"
  local PRIMARY_PG="${3:-15432}"; local STANDBY_PG="${4:-25433}"; local STANDBY_APP="${5:-28083}"; local USER="${6:-root}"
  local PSSH="ssh ${SSH_OPTS[*]} ${USER}@${PRIMARY}"; local SSSH="ssh ${SSH_OPTS[*]} ${USER}@${STANDBY}"

  echo "[standby] configuring automatic failover (synchronous replication + self-fencing)..."
  # 1) Primary makes commits wait for the standby WAL flush. If the standby is unreachable the
  #    primary cannot commit new transactions, so a promoted standby can never diverge from it.
  $PSSH "set -e
PGBIN=\$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x \"\$PGBIN/psql\" ] || PGBIN=/opt/convert-test/pgbin/bin
\"\$PGBIN/psql\" -h 127.0.0.1 -p ${PRIMARY_PG} -U postgres -d postgres -v ON_ERROR_STOP=1 -c \"ALTER SYSTEM SET synchronous_standby_names = 'convert_standby';\" -c \"ALTER SYSTEM SET synchronous_commit = 'on';\" >/dev/null
\"\$PGBIN/psql\" -h 127.0.0.1 -p ${PRIMARY_PG} -U postgres -d postgres -Atc 'select pg_reload_conf()' >/dev/null
for i in \$(seq 1 20); do S=\$(\"\$PGBIN/psql\" -h 127.0.0.1 -p ${PRIMARY_PG} -U postgres -d postgres -Atc \"select sync_state from pg_stat_replication where application_name='convert_standby' limit 1\" 2>/dev/null || true); [ \"\$S\" = sync ] && break; sleep 1; done
echo \"standby replication sync_state=\$S\"
[ \"\$S\" = sync ]"

  # 2) Primary guard: fence the old primary if the synchronous standby stops replying.
  $PSSH "cat > /opt/convert-test/hot-standby-primary-guard.sh <<'SH'
#!/usr/bin/env bash
# Self-fence the primary when the synchronous standby stops acknowledging WAL.
# Safe two-node failover: the old primary can no longer serve stale reads or accept writes.
set -u
MARKER=/opt/convert-test/var/hot-standby-fenced
STATE=/run/convert-hot-standby-lost-since
STALE_AFTER=\${STALE_AFTER:-30}
LOST_AFTER=\${LOST_AFTER:-15}
PGBIN=\$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x \"\$PGBIN/psql\" ] || PGBIN=/opt/convert-test/pgbin/bin
[ -f \"\$MARKER\" ] && exit 0
active=\$(\"\$PGBIN/psql\" -h 127.0.0.1 -p ${PRIMARY_PG} -U postgres -d postgres -Atc \"select count(*) from pg_stat_replication where application_name='convert_standby' and state='streaming' and reply_time is not null and now() - reply_time < interval '\${STALE_AFTER} seconds'\" 2>/dev/null || echo 0)
if [ \"\$active\" -ge 1 ] 2>/dev/null; then rm -f \"\$STATE\"; exit 0; fi
now=\$(date +%s)
if [ ! -f \"\$STATE\" ]; then echo \"\$now\" > \"\$STATE\"; exit 0; fi
start=\$(cat \"\$STATE\" 2>/dev/null || echo \"\$now\")
if [ \$((now - start)) -lt \$LOST_AFTER ]; then exit 0; fi
date -Is > \"\$MARKER\"
logger -t convert-hot-standby \"Standby replication lost for \$((now - start))s; fencing primary (stopping backends and PostgreSQL)\"
systemctl stop convert-a convert-b convert-proxy >/dev/null 2>&1 || true
systemctl stop convert-pg >/dev/null 2>&1 || true
SH
chmod +x /opt/convert-test/hot-standby-primary-guard.sh
mkdir -p /etc/systemd/system/convert-pg.service.d /etc/systemd/system/convert-a.service.d /etc/systemd/system/convert-b.service.d /etc/systemd/system/convert-proxy.service.d
for UNIT in convert-pg convert-a convert-b convert-proxy; do
cat > /etc/systemd/system/\${UNIT}.service.d/10-hot-standby-fence.conf <<'DROPIN'
[Service]
ExecStartPre=/bin/sh -c 'test ! -f /opt/convert-test/var/hot-standby-fenced'
DROPIN
done
cat > /etc/systemd/system/convert-hot-standby-guard.service <<'UNIT'
[Unit]
Description=Convert hot-standby primary self-fencing guard
[Service]
Type=oneshot
ExecStart=/opt/convert-test/hot-standby-primary-guard.sh
UNIT
cat > /etc/systemd/system/convert-hot-standby-guard.timer <<'UNIT'
[Unit]
Description=Run Convert hot-standby primary guard every 3 seconds
[Timer]
OnBootSec=5s
OnUnitActiveSec=3s
AccuracySec=1s
Unit=convert-hot-standby-guard.service
[Install]
WantedBy=timers.target
UNIT
systemctl daemon-reload
systemctl enable --now convert-hot-standby-guard.timer"

  # 3) Standby auto-promote: when replication stalls, fence via SSH (if reachable), then promote.
  $SSSH "cat > /opt/convert-test/hot-standby-auto-promote.sh <<'SH'
#!/usr/bin/env bash
# Promote the standby when the primary stops streaming WAL for longer than the lease.
set -u
MARKER=/opt/convert-test/var/hot-standby-promoted
STATE=/run/convert-hot-standby-primary-seen
STALE_AFTER=\${STALE_AFTER:-30}
LOST_AFTER=\${LOST_AFTER:-15}
PGBIN=\$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x \"\$PGBIN/psql\" ] || PGBIN=/opt/convert-test/pgbin/bin
[ -f \"\$MARKER\" ] && exit 0
R=\$(\"\$PGBIN/psql\" -h 127.0.0.1 -p ${STANDBY_PG} -U postgres -d postgres -Atc 'select pg_is_in_recovery()' 2>/dev/null || true)
[ \"\$R\" = t ] || exit 0
fresh=\$(\"\$PGBIN/psql\" -h 127.0.0.1 -p ${STANDBY_PG} -U postgres -d postgres -Atc \"select coalesce((select (status='streaming' and last_msg_receipt_time is not null and now() - last_msg_receipt_time < interval '\${STALE_AFTER} seconds') from pg_stat_wal_receiver limit 1), false)\" 2>/dev/null || echo false)
if [ \"\$fresh\" = t ]; then rm -f \"\$STATE\"; exit 0; fi
now=\$(date +%s)
if [ ! -f \"\$STATE\" ]; then echo \"\$now\" > \"\$STATE\"; exit 0; fi
start=\$(cat \"\$STATE\" 2>/dev/null || echo \"\$now\")
if [ \$((now - start)) -lt \$LOST_AFTER ]; then exit 0; fi
logger -t convert-hot-standby \"Primary WAL stream lost for \$((now - start))s; fencing primary and promoting standby\"
# Best-effort fence of the old primary if it is still reachable over SSH (asymmetric partition).
ssh -o BatchMode=yes -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o ConnectTimeout=5 -i /root/.ssh/id_ed25519 ${USER}@${PRIMARY} \"date -Is > /opt/convert-test/var/hot-standby-fenced; systemctl stop convert-a convert-b convert-proxy >/dev/null 2>&1 || true; systemctl stop convert-pg >/dev/null 2>&1 || true\" >/dev/null 2>&1 || true
touch \"\$MARKER\"
systemctl disable --now convert-uploads-sync.timer >/dev/null 2>&1 || true
systemctl disable --now convert-standby-tunnel >/dev/null 2>&1 || true
runuser -u convert -- /opt/convert-test/pgbin/bin/pg_ctl -D /opt/convert-test/var/pg-standby promote >/dev/null 2>&1 || true
SH
chmod +x /opt/convert-test/hot-standby-auto-promote.sh
cat > /etc/systemd/system/convert-hot-standby-autopromote.service <<'UNIT'
[Unit]
Description=Convert hot-standby automatic promotion watcher
[Service]
Type=oneshot
ExecStart=/opt/convert-test/hot-standby-auto-promote.sh
UNIT
cat > /etc/systemd/system/convert-hot-standby-autopromote.timer <<'UNIT'
[Unit]
Description=Run Convert hot-standby promotion watcher every 2 seconds
[Timer]
OnBootSec=5s
OnUnitActiveSec=2s
AccuracySec=1s
Unit=convert-hot-standby-autopromote.service
[Install]
WantedBy=timers.target
UNIT
systemctl daemon-reload
systemctl enable --now convert-hot-standby-autopromote.timer"
}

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
OnUnitActiveSec=2s
AccuracySec=1s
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

  arm "$PRIMARY" "$STANDBY" "$PRIMARY_PG" "$STANDBY_PG" "$STANDBY_APP" "$USER"

  echo "[standby] standby is healthy on 127.0.0.1:${STANDBY_APP}"
  echo "[standby] automatic failover armed: synchronous replication + primary self-fencing + standby promotion"
  echo "[standby] next: add to the regional gateway backend environment:"
  echo "  MESH_FAILOVER_TARGETS=<primary-server-id>=http://127.0.0.1:${STANDBY_APP}"
  echo "Then restart the gateway slots. After a failover run 'unfence <old-primary>' and rebuild it as a standby."
}


# After an automatic failover the old primary is fenced and the standby is writable. `recover`
# brings the old primary back as a streaming replica of the promoted node, waits until it has all
# failover writes, switches writable leadership back to the old primary, and rebuilds the standby
# as its replica. Planned switchover: brief downtime, no data loss (uploads are merged first).
recover() {
  local PRIMARY="${1:?fenced primary host}"; local STANDBY="${2:?promoted standby host}"
  local PRIMARY_PG="${3:-15432}"; local STANDBY_PG="${4:-25433}"; local STANDBY_APP="${5:-28083}"
  local USER="${6:-root}"; local PRIMARY_PORT="${7:-18080}"
  local PSSH="ssh ${SSH_OPTS[*]} ${USER}@${PRIMARY}"; local SSSH="ssh ${SSH_OPTS[*]} ${USER}@${STANDBY}"
  local TS; TS=$(date +%Y%m%d%H%M%S)
  local PGBIN_EXPR='PGBIN=$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x "$PGBIN/psql" ] || PGBIN=/opt/convert-test/pgbin/bin'

  echo "[recover] quiescing promoted standby ${STANDBY} and fencing ${PRIMARY}..."
  $SSSH "systemctl stop convert-hot-standby-autopromote.timer 2>/dev/null || true; systemctl stop convert-standby 2>/dev/null || true; rm -f /run/convert-hot-standby-primary-seen"
  $PSSH "systemctl stop convert-hot-standby-guard.timer 2>/dev/null || true; date -Is > /opt/convert-test/var/hot-standby-fenced; systemctl stop convert-a convert-b convert-proxy 2>/dev/null || true; systemctl stop convert-pg 2>/dev/null || true"

  echo "[recover] preparing reverse SSH tunnel ${PRIMARY} -> ${STANDBY}..."
  local PUB; PUB=$($PSSH "mkdir -p /root/.ssh; chmod 700 /root/.ssh; [ -f /root/.ssh/id_ed25519 ] || ssh-keygen -q -t ed25519 -N '' -f /root/.ssh/id_ed25519 >/dev/null; cat /root/.ssh/id_ed25519.pub" | tr -d '\r' | tail -1)
  [ -n "$PUB" ] || { echo "[recover] failed to read SSH public key from ${PRIMARY}" >&2; exit 1; }
  $SSSH "mkdir -p /root/.ssh; chmod 700 /root/.ssh; touch /root/.ssh/authorized_keys; grep -qF '$PUB' /root/.ssh/authorized_keys || echo '$PUB' >> /root/.ssh/authorized_keys"
  $PSSH "bash -s -- ${USER} ${STANDBY} ${STANDBY_PG}" <<'REMOTE'
set -e
USER="$1"; STANDBY="$2"; STANDBY_PG="$3"
cat > /etc/systemd/system/convert-recover-tunnel.service <<UNIT
[Unit]
Description=Temporary reverse tunnel to promoted standby PostgreSQL
After=network-online.target
Wants=network-online.target
[Service]
ExecStart=/usr/bin/ssh -N -o BatchMode=yes -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o ServerAliveInterval=10 -o ServerAliveCountMax=3 -o ExitOnForwardFailure=yes -i /root/.ssh/id_ed25519 -L 127.0.0.1:25434:127.0.0.1:${STANDBY_PG} ${USER}@${STANDBY}
Restart=always
RestartSec=2
[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable --now convert-recover-tunnel.service
sleep 2
systemctl is-active convert-recover-tunnel.service
REMOTE

  echo "[recover] basebackup of promoted standby into ${PRIMARY} (replica catch-up)..."
  $PSSH "bash -s -- ${PRIMARY_PG} ${TS}" <<'REMOTE'
set -e
PRIMARY_PG="$1"; TS="$2"
PGBIN=$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x "$PGBIN/psql" ] || PGBIN=/opt/convert-test/pgbin/bin
rm -rf /tmp/convert-recover-base
"$PGBIN/pg_basebackup" -h 127.0.0.1 -p 25434 -U postgres -D /tmp/convert-recover-base -Xs -c fast
cat >> /tmp/convert-recover-base/postgresql.auto.conf <<CONF
primary_conninfo = 'host=127.0.0.1 port=25434 user=postgres application_name=convert_failback'
hot_standby = on
CONF
touch /tmp/convert-recover-base/standby.signal
systemctl stop convert-pg 2>/dev/null || true
rm -rf "/opt/convert-test/var/pg.pre-recover-${TS}"
[ -d /opt/convert-test/var/pg ] && mv /opt/convert-test/var/pg "/opt/convert-test/var/pg.pre-recover-${TS}"
cp -a /tmp/convert-recover-base /opt/convert-test/var/pg
chown -R convert:convert /opt/convert-test/var/pg
chmod 700 /opt/convert-test/var/pg
rm -rf /tmp/convert-recover-base
# Temporarily remove the fence marker/drop-ins so PostgreSQL can start as a replica.
rm -f /opt/convert-test/var/hot-standby-fenced /run/convert-hot-standby-lost-since
rm -f /etc/systemd/system/convert-pg.service.d/10-hot-standby-fence.conf /etc/systemd/system/convert-a.service.d/10-hot-standby-fence.conf /etc/systemd/system/convert-b.service.d/10-hot-standby-fence.conf /etc/systemd/system/convert-proxy.service.d/10-hot-standby-fence.conf
systemctl daemon-reload
systemctl start convert-pg
R=""
for i in $(seq 1 60); do R=$("$PGBIN/psql" -h 127.0.0.1 -p "$PRIMARY_PG" -U postgres -d postgres -Atc 'select pg_is_in_recovery()' 2>/dev/null || true); [ "$R" = t ] && break; sleep 1; done
echo "recovery=$R"
[ "$R" = t ]
REMOTE

  local TARGET_LSN
  TARGET_LSN=$($SSSH "PGBIN=\$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x \"\$PGBIN/psql\" ] || PGBIN=/opt/convert-test/pgbin/bin; \"\$PGBIN/psql\" -h 127.0.0.1 -p ${STANDBY_PG} -U postgres -d postgres -Atc 'select pg_current_wal_lsn()'" | tr -d '[:space:]')
  [ -n "$TARGET_LSN" ] || { echo "[recover] failed to read target LSN from ${STANDBY}" >&2; exit 1; }
  echo "[recover] waiting for replay up to ${TARGET_LSN}..."
  $PSSH "bash -s -- ${PRIMARY_PG} ${TARGET_LSN}" <<'REMOTE'
set -e
PRIMARY_PG="$1"; TARGET_LSN="$2"
PGBIN=$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x "$PGBIN/psql" ] || PGBIN=/opt/convert-test/pgbin/bin
OK=false
for i in $(seq 1 60); do
  OK=$("$PGBIN/psql" -h 127.0.0.1 -p "$PRIMARY_PG" -U postgres -d postgres -Atc "select coalesce(pg_wal_lsn_diff(pg_last_wal_replay_lsn(), '$TARGET_LSN'::pg_lsn) >= 0, false)" 2>/dev/null || echo false)
  [ "$OK" = t ] && break
  sleep 1
done
echo "caught_up=$OK"
[ "$OK" = t ]
REMOTE

  echo "[recover] promoting ${PRIMARY} and merging uploads from ${STANDBY}..."
  $PSSH "bash -s -- ${PRIMARY_PG} ${STANDBY}" <<'REMOTE'
set -e
PRIMARY_PG="$1"; STANDBY="$2"
PGBIN=$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x "$PGBIN/psql" ] || PGBIN=/opt/convert-test/pgbin/bin
R=$("$PGBIN/psql" -h 127.0.0.1 -p "$PRIMARY_PG" -U postgres -d postgres -Atc 'select pg_is_in_recovery()')
if [ "$R" = t ]; then
  runuser -u convert -- /opt/convert-test/pgbin/bin/pg_ctl -D /opt/convert-test/var/pg promote >/dev/null
  for i in $(seq 1 30); do R=$("$PGBIN/psql" -h 127.0.0.1 -p "$PRIMARY_PG" -U postgres -d postgres -Atc 'select pg_is_in_recovery()' 2>/dev/null || true); [ "$R" = f ] && break; sleep 1; done
fi
echo "primary_recovery=$R"
[ "$R" = f ]
# New files uploaded while the standby was promoted must be merged into the primary before serving.
rsync -a -e 'ssh -o BatchMode=yes -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o ConnectTimeout=5 -i /root/.ssh/id_ed25519' ${STANDBY}:/opt/convert-test/var/uploads/ /opt/convert-test/var/uploads/ >/dev/null 2>&1 || true
chown -R convert:convert /opt/convert-test/var/uploads 2>/dev/null || true
REMOTE

  echo "[recover] stopping promoted PostgreSQL on ${STANDBY} and reversing standby services..."
  $SSSH "bash -s" <<'REMOTE'
set -e
systemctl stop convert-standby 2>/dev/null || true
systemctl stop convert-pg-standby
rm -f /opt/convert-test/var/hot-standby-promoted /run/convert-hot-standby-primary-seen
systemctl enable --now convert-standby-tunnel
systemctl enable --now convert-uploads-sync.timer
REMOTE

  echo "[recover] removing temporary reverse tunnel and preparing empty replication slot..."
  $PSSH "bash -s -- ${PRIMARY_PG}" <<'REMOTE'
set -e
PRIMARY_PG="$1"
PGBIN=$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x "$PGBIN/psql" ] || PGBIN=/opt/convert-test/pgbin/bin
systemctl disable --now convert-recover-tunnel.service 2>/dev/null || true
rm -f /etc/systemd/system/convert-recover-tunnel.service
systemctl daemon-reload
"$PGBIN/psql" -h 127.0.0.1 -p "$PRIMARY_PG" -U postgres -d postgres -Atc "select pg_drop_replication_slot('convert_standby') where exists (select 1 from pg_replication_slots where slot_name='convert_standby' and not active);" >/dev/null 2>&1 || true
rm -rf /tmp/convert-standby-base
"$PGBIN/pg_basebackup" -h 127.0.0.1 -p "$PRIMARY_PG" -U postgres -D /tmp/convert-standby-base -Xs -c fast -C -S convert_standby
cat >> /tmp/convert-standby-base/postgresql.auto.conf <<CONF
primary_conninfo = 'host=127.0.0.1 port=15433 user=postgres application_name=convert_standby'
primary_slot_name = 'convert_standby'
hot_standby = on
CONF
touch /tmp/convert-standby-base/standby.signal
REMOTE

  echo "[recover] re-seeding standby PostgreSQL from ${PRIMARY}..."
  $PSSH "COPYFILE_DISABLE=1 tar --no-xattrs -czf - -C /tmp/convert-standby-base ." | $SSSH "set -e; rm -rf /opt/convert-test/var/pg-standby; mkdir -p /opt/convert-test/var/pg-standby; tar -xzf - -C /opt/convert-test/var/pg-standby; chown -R convert:convert /opt/convert-test/var/pg-standby; chmod 700 /opt/convert-test/var/pg-standby; systemctl start convert-pg-standby"
  $PSSH "rm -rf /tmp/convert-standby-base"

  $SSSH "bash -s -- ${STANDBY_PG}" <<'REMOTE'
set -e
STANDBY_PG="$1"
PGBIN=$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x "$PGBIN/psql" ] || PGBIN=/opt/convert-test/pgbin/bin
R=""
for i in $(seq 1 40); do R=$("$PGBIN/psql" -h 127.0.0.1 -p "$STANDBY_PG" -U postgres -d postgres -Atc 'select pg_is_in_recovery()' 2>/dev/null || true); [ "$R" = t ] && break; sleep 1; done
echo "standby_recovery=$R"
[ "$R" = t ]
REMOTE

  echo "[recover] arming synchronous replication and failover timers..."
  arm "$PRIMARY" "$STANDBY" "$PRIMARY_PG" "$STANDBY_PG" "$STANDBY_APP" "$USER"

  echo "[recover] starting backends..."
  $PSSH "bash -s" <<'REMOTE'
set -e
systemctl reset-failed convert-a convert-b 2>/dev/null || true
systemctl start convert-proxy 2>/dev/null || true
SLOT=$(cat /opt/convert-test/var/active_slot 2>/dev/null || echo a)
systemctl start convert-$SLOT 2>/dev/null || true
echo "started convert-$SLOT"
REMOTE
  $SSSH "systemctl start convert-standby"

  echo "[recover] waiting for primary API health..."
  local OK=0
  for i in $(seq 1 100); do
    if curl -sf --max-time 8 "http://${PRIMARY}:${PRIMARY_PORT}/api/v1/health" >/dev/null 2>&1; then OK=1; break; fi
    sleep 5
  done
  [ "$OK" = 1 ] || { echo "[recover] primary API did not become healthy" >&2; $PSSH "journalctl -u convert-a -n 40 --no-pager; journalctl -u convert-b -n 40 --no-pager"; exit 1; }
  echo "[recover] waiting for standby API health..."
  OK=0
  for i in $(seq 1 100); do
    if $SSSH "curl -sf --max-time 5 http://127.0.0.1:${STANDBY_APP}/api/v1/health >/dev/null" 2>/dev/null; then OK=1; break; fi
    sleep 5
  done
  [ "$OK" = 1 ] || { echo "[recover] standby API did not become healthy" >&2; $SSSH "journalctl -u convert-standby -n 60 --no-pager"; exit 1; }
  echo "[recover] done: ${PRIMARY} is primary again, ${STANDBY} is hot standby"
}

promote() {
  local STANDBY="${1:?standby host}"; local STANDBY_PG="${2:-25433}"; local STANDBY_APP="${3:-28083}"; local USER="${4:-root}"; local PRIMARY="${5:-}"
  local SSSH="ssh ${SSH_OPTS[*]} ${USER}@${STANDBY}"
  if [ -n "$PRIMARY" ]; then fence "$PRIMARY" "$USER"; else echo "[promote] warning: no primary host supplied; fence the old primary before promoting to avoid split-brain" >&2; fi
  $SSSH "set -e
PGBIN=\$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x \"\$PGBIN/psql\" ] || PGBIN=/opt/convert-test/pgbin/bin
R=\$(\"\$PGBIN/psql\" -h 127.0.0.1 -p ${STANDBY_PG} -U postgres -d postgres -Atc 'select pg_is_in_recovery()')
if [ \"\$R\" = t ]; then
  touch /opt/convert-test/var/hot-standby-promoted
  systemctl disable --now convert-uploads-sync.timer 2>/dev/null || true
  systemctl disable --now convert-standby-tunnel 2>/dev/null || true
  runuser -u convert -- /opt/convert-test/pgbin/bin/pg_ctl -D /opt/convert-test/var/pg-standby promote
  for i in \$(seq 1 30); do R=\$(\"\$PGBIN/psql\" -h 127.0.0.1 -p ${STANDBY_PG} -U postgres -d postgres -Atc 'select pg_is_in_recovery()' 2>/dev/null || true); [ \"\$R\" = f ] && break; sleep 1; done
fi
echo promoted; echo \"recovery=\$R\""
}

fence() {
  local PRIMARY="${1:?primary host}"; local USER="${2:-root}"
  ssh ${SSH_OPTS[*]} ${USER}@${PRIMARY} "set -e; date -Is > /opt/convert-test/var/hot-standby-fenced; systemctl stop convert-a convert-b convert-proxy 2>/dev/null || true; systemctl stop convert-pg 2>/dev/null || true; echo fenced"
}

unfence() {
  local PRIMARY="${1:?primary host}"; local USER="${2:-root}"
  ssh ${SSH_OPTS[*]} ${USER}@${PRIMARY} "set -e
rm -f /opt/convert-test/var/hot-standby-fenced /run/convert-hot-standby-lost-since
rm -f /etc/systemd/system/convert-pg.service.d/10-hot-standby-fence.conf /etc/systemd/system/convert-a.service.d/10-hot-standby-fence.conf /etc/systemd/system/convert-b.service.d/10-hot-standby-fence.conf /etc/systemd/system/convert-proxy.service.d/10-hot-standby-fence.conf
systemctl daemon-reload
systemctl reset-failed convert-a convert-b 2>/dev/null || true
systemctl start convert-pg
sleep 3
systemctl start convert-proxy 2>/dev/null || true
SLOT=\$(cat /opt/convert-test/var/active_slot 2>/dev/null || echo a)
systemctl start convert-\$SLOT 2>/dev/null || true
echo \"unfenced (started convert-\$SLOT; run deploy or start the second slot after the first is healthy)\""
}

status() {
  local PRIMARY="${1:?primary host}"; local STANDBY="${2:?standby host}"; local PRIMARY_PG="${3:-15432}"; local STANDBY_PG="${4:-25433}"; local USER="${5:-root}"
  echo "--- primary replication slots/receivers ---"
  ssh ${SSH_OPTS[*]} ${USER}@${PRIMARY} "PGBIN=\$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x \"\$PGBIN/psql\" ] || PGBIN=/opt/convert-test/pgbin/bin; \"\$PGBIN/psql\" -h 127.0.0.1 -p ${PRIMARY_PG} -U postgres -d postgres -c \"select slot_name,active,restart_lsn from pg_replication_slots;\" 2>/dev/null || true"
  echo "--- primary fence state ---"
  ssh ${SSH_OPTS[*]} ${USER}@${PRIMARY} "systemctl is-active convert-hot-standby-guard.timer 2>/dev/null || true; systemctl is-active convert-pg convert-a convert-b 2>/dev/null || true; [ -f /opt/convert-test/var/hot-standby-fenced ] && echo FENCED || echo not-fenced"
  echo "--- standby recovery/health ---"
  ssh ${SSH_OPTS[*]} ${USER}@${STANDBY} "PGBIN=\$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | head -1 || true); [ -x \"\$PGBIN/psql\" ] || PGBIN=/opt/convert-test/pgbin/bin; \"\$PGBIN/psql\" -h 127.0.0.1 -p ${STANDBY_PG} -U postgres -d postgres -Atc 'select pg_is_in_recovery();' 2>/dev/null || true; systemctl is-active convert-pg-standby convert-standby convert-standby-tunnel convert-hot-standby-autopromote.timer 2>/dev/null || true; [ -f /opt/convert-test/var/hot-standby-promoted ] && echo PROMOTED || echo not-promoted; curl -sf --max-time 5 http://127.0.0.1:28083/api/v1/health || true; echo"
}

case "$CMD" in
  setup) setup "$@" ;;
  arm) arm "$@" ;;
  promote) promote "$@" ;;
  fence) fence "$@" ;;
  unfence) unfence "$@" ;;
  recover) recover "$@" ;;
  status) status "$@" ;;
  *) echo "unknown command: $CMD" >&2; exit 2 ;;
esac
