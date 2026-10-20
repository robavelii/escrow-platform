#!/bin/sh
# The staging primary. It refuses to start once bin/db-failover has fenced it: postgres-standby is then the primary,
# and this one serving again (a restart, a deploy's `docker compose up`) would split the database in two, with the
# backend writing to whichever it reached first. bin/db-rebuild lifts the fence.
if [ -e /etc/postgresql/primary.fenced ]; then
  echo "primary: fenced by bin/db-failover; postgres-standby is the primary. Run bin/db-rebuild." >&2
  exit 1
fi
exec docker-entrypoint.sh "$@"
