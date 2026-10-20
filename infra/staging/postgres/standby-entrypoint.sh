#!/bin/sh
# The staging standby: on first start it clones the primary (pg_basebackup over a replication slot), then runs as a hot
# standby streaming from it. Promote it with `docker compose exec postgres-standby pg_ctl promote` (README).
set -eu

PGDATA=/var/lib/postgresql/data
PRIMARY_HOST="${PRIMARY_HOST:-postgres}"
: "${REPLICATION_PASSWORD:?REPLICATION_PASSWORD is required}"

if [ ! -s "$PGDATA/PG_VERSION" ]; then
  echo "standby: cloning $PRIMARY_HOST"
  # The primary may still be starting, or may not have the replicator role yet (setup-server.sh creates it).
  until PGPASSWORD="$REPLICATION_PASSWORD" pg_basebackup -h "$PRIMARY_HOST" -U replicator -D "$PGDATA" \
      -X stream -R -C -S standby1 -c fast; do
    echo "standby: primary not ready, retrying in 5s"
    rm -rf "${PGDATA:?}"/* 2>/dev/null || true
    sleep 5
  done
  # Identify as standby1 to the primary's synchronous_standby_names.
  echo "primary_conninfo = 'host=$PRIMARY_HOST user=replicator password=$REPLICATION_PASSWORD application_name=standby1'" \
    >> "$PGDATA/postgresql.auto.conf"
  # Archiving as the primary does (it starts only if this one is promoted), so a new primary's WAL is archived too.
  echo "include '/etc/postgresql/archive.conf'" >> "$PGDATA/postgresql.conf"
  chmod 0700 "$PGDATA"
fi

exec postgres -c hot_standby=on -c listen_addresses='*' -c hba_file=/etc/postgresql/pg_hba.conf "$@"
