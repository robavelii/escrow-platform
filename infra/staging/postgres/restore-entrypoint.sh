#!/bin/sh
# Point-in-time recovery into an empty data directory (README.md, "Database"): unpack a base backup made by
# bin/pg-backup, replay the archived WAL up to TARGET_TIME, then promote and serve. Run as root in a postgres:17-alpine
# container with the backup and /wal-archive mounted (root reads the backup wherever it is kept; Postgres itself runs
# as the postgres user); never against a live data directory.
#
#   BACKUP=/backups/base-20261020T020000Z.tar.gz TARGET_TIME='2026-10-20 14:30:00+00'
set -eu

PGDATA=/var/lib/postgresql/data
: "${BACKUP:?BACKUP is the base backup to restore}"
: "${TARGET_TIME:?TARGET_TIME is the moment to recover to}"

if [ ! -s "$PGDATA/PG_VERSION" ]; then
  echo "restore: unpacking $BACKUP"
  tar -xzf "$BACKUP" -C "$PGDATA"
  # A restored copy archives nothing and replicates to nobody until someone decides it is the new primary.
  cat >> "$PGDATA/postgresql.auto.conf" <<CONF
restore_command = 'gunzip -c /wal-archive/%f.gz > %p'
recovery_target_time = '$TARGET_TIME'
recovery_target_action = 'promote'
archive_mode = off
synchronous_standby_names = ''
CONF
  touch "$PGDATA/recovery.signal"
  chown -R postgres:postgres "$PGDATA"
  chmod 0700 "$PGDATA"
  echo "restore: recovering to $TARGET_TIME"
fi

exec gosu postgres postgres -c listen_addresses='*' -c hba_file=/etc/postgresql/pg_hba.conf "$@"
