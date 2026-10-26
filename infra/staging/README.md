# Staging

A test deployment of the backend on a shared ARM64 Ubuntu server, kept apart from the other apps there as the `escrow` compose project in `/opt/escrow`. It runs with `payments.simulated.enabled=true` and no Verify.ET key, so it never moves real money. Not for production.

| Path on the server | What it is |
|---|---|
| `/opt/escrow/compose.yml`, `Dockerfile` | A Postgres 17 primary and synchronous standby, plus the backend on `127.0.0.1:8090`, installed from this directory |
| `/opt/escrow/bin/receive-deploy` | Takes a jar on stdin, builds `escrow-backend:<label>`, rolls it out, and rolls back if readiness is not `UP` within 4 min |
| `/opt/escrow/bin/db-setup`, `db-failover`, `db-rebuild`, `pg-backup` | The database pair (below) |
| `/opt/escrow/postgres/` | Postgres configuration and entrypoints, from `postgres/` |
| `/opt/escrow/wal-archive/`, `/opt/escrow/backups/` | Every WAL segment, and the last 7 nightly base backups |
| `/opt/escrow/.env` | `POSTGRES_PASSWORD` and `REPLICATION_PASSWORD`, generated once on the server, never leave it |
| `/opt/escrow/backend.env` | Optional extra backend settings (e.g. `PAYMENTS_TELEBIRR_WALLET_ID`, `DEVICES_ATTESTATION_SIGNING_CERT_SHA256`); empty by default |
| `/opt/escrow/RELEASE` | Label of the release that is live |
| `/etc/caddy/sites/escrow.caddy` | `https://escrow-staging.rfh.et` on the server's shared Caddy, which gets the certificate itself; from `escrow.caddy` |

The jar is built off the server (it is architecture-independent); the server only wraps it in a JRE image. A deploy ships nothing but the jar.

## Deploying

Every push to `main` that touches `backend/` deploys automatically: the **Deploy to staging** job in `backend.yml` ships the jar that the build job just tested.

To deploy your working tree by hand (label `<sha>-dirty-<time>` if `backend/` has uncommitted changes):

```bash
infra/staging/deploy.sh
```

This needs an `escrow-staging` alias in `~/.ssh/config` (or set `DEPLOY_HOST` to any ssh destination):

```
Host escrow-staging
    HostName <server ip>
    User ubuntu
    IdentityFile ~/.ssh/<your key>
```

A hand deploy is overwritten by the next push to `main`. Flyway does not re-run a migration that has changed, so if you deploy a branch whose migration later changes before merge, reset the database (below).

## Using it

The API is at `https://escrow-staging.rfh.et`. The DNS record is an `A` record for `escrow-staging` in the `rfh.et` Cloudflare zone, set to DNS only.

- **API docs.** Swagger UI is at `https://escrow-staging.rfh.et/swagger-ui/index.html`. It shows the committed core-api and device-api specs, which are also served raw at `/docs/openapi/core-api.yaml` and `/docs/openapi/device-api.yaml`. It is on only with the `staging` profile, which `compose.yml` sets, so rerun `setup-server.sh` once after pulling that change.
- **Auth.** `/v1/**` and `/admin/v1/**` need Keycloak tokens (docs/IDENTITY.md). Until a Keycloak is set up for staging and `IDENTITY_ISSUER_URI` is put in `backend.env`, every token is refused. `/admin/v1/**` also needs Cloudflare Access: until `ADMIN_CLOUDFLARE_ACCESS_TEAM_DOMAIN` and `ADMIN_CLOUDFLARE_ACCESS_AUDIENCE` are in `backend.env`, every admin request gets 403 `access-required`. Device routes sign their own requests, and the health endpoints are open.

```bash
ssh -N -L 8090:127.0.0.1:8090 escrow-staging         # then http://localhost:8090
ssh escrow-staging /opt/escrow/bin/receive-deploy status
ssh escrow-staging docker logs -f escrow-backend-1
```

Put a secret in `backend.env` without it reaching your shell history or the repo, e.g. the Verify.ET key (a GitHub
secret cannot be read back, and deploys ship only the jar), then restart the backend to load it:

```bash
ssh -t escrow-staging 'read -rsp "VERIFY_ET_API_KEY: " k && echo && printf "VERIFY_ET_API_KEY=%s\n" "$k" >> /opt/escrow/backend.env && cd /opt/escrow && docker compose up -d backend'
```

Reset the database (both servers, the WAL archive and the backups; a new database would collide with the old WAL's
file names):

```bash
ssh escrow-staging 'cd /opt/escrow && rm -f postgres/primary.fenced && docker compose down -v &&
    sudo find wal-archive backups -mindepth 1 -delete && bin/db-setup && docker compose up -d'
```

## Server setup

`setup-server.sh` installs or updates the server-side files and is safe to rerun; rerun it after changing `compose.yml`, `Dockerfile`, `receive-deploy` or `escrow.caddy`, since deploys do not ship them. Given a public key, it also authorises that key for CI, restricted to `receive-deploy` (forced command, no forwarding, no pty):

```bash
ssh-keygen -t ed25519 -N "" -C escrow-ci-deploy -f ci_deploy_key
infra/staging/setup-server.sh ci_deploy_key.pub
gh secret set STAGING_SSH_KEY < ci_deploy_key && rm ci_deploy_key
gh secret set STAGING_HOST --body <server ip>
ssh-keyscan -t ed25519 <server ip> | gh secret set STAGING_KNOWN_HOSTS
```

To revoke CI's access, delete the `escrow-ci-deploy` line from `~/.ssh/authorized_keys` on the server.

## Database

Two Postgres 17 servers on the same host: `postgres`, the primary, and `postgres-standby`, a hot standby streaming from
it. Replication is synchronous (`ANY 1 (standby1)`): a commit returns only once the standby has it, so a failover loses
no acknowledged write. The backend's database URL names both with `targetServerType=primary`, so it uses whichever is
primary and follows a failover by itself. Both on one host protects against a database crash or a corrupt data
directory, not against losing the server: that needs the standby on a second machine and the backups off it.

`setup-server.sh` sets it all up with `bin/db-setup`, which is idempotent: the primary, the `replicator` role, the
standby (cloned from the primary on its first start), and, only once the standby streams, synchronous commit.

**While the standby is down, every write waits.** That is the price of losing nothing. If it cannot be brought back
quickly and writes must go on, drop to asynchronous replication deliberately (a decision for two people, written down):

```bash
docker compose exec postgres psql -U escrow_migrator -d escrow -c 'ALTER SYSTEM RESET synchronous_standby_names' -c 'SELECT pg_reload_conf()'
# once the standby streams again:
bin/db-setup
```

The standby's replication slot (`standby1`) keeps on the primary all the WAL the standby has not received, so while
it is down and writes go on, the primary's disk fills. If the standby will be gone for long, or is to be cloned again
from scratch (its slot exists, so its clone would fail), drop the slot:
`docker compose exec postgres psql -U escrow_migrator -d escrow -c "SELECT pg_drop_replication_slot('standby1')"`.

### Failover

When the primary is gone or broken, on the server in `/opt/escrow`:

```bash
bin/db-failover    # fences the primary, stops it, promotes postgres-standby
```

The backend reconnects to the new primary within seconds; nothing else changes. The old primary is **fenced**
(`postgres/primary.fenced`): it refuses to start, whatever starts it (a restart, a deploy's `docker compose up`), since
a second primary would split the data. Until the pair is rebuilt there is no standby, so writes do not wait for one.
Then run `drills/verify.sql` against the new primary (docs/RUNBOOKS.md, "After a crash, failover or restore").

To put the pair back (stops the backend for the copy, minutes at staging's size):

```bash
bin/db-rebuild     # re-clones postgres from postgres-standby, lifts the fence, re-clones the standby
```

### Backups and point-in-time recovery

Every WAL segment goes to `/opt/escrow/wal-archive` within a minute (`archive_timeout`), and `bin/pg-backup` takes a
base backup every night at 02:17 (cron, `/etc/cron.d/escrow-pg-backup`), keeping 7 and the WAL back to the oldest.
Together they restore the database as it was at any moment of the last week. Restore into a new container, never over
the running servers:

```bash
cd /opt/escrow
docker run -d --name escrow-restore --network escrow_default \
  -v "$PWD/backups:/backups:ro" -v "$PWD/wal-archive:/wal-archive:ro" -v "$PWD/postgres:/etc/postgresql:ro" \
  -e BACKUP=/backups/base-20261020T021700Z.tar.gz -e TARGET_TIME='2026-10-20 14:30:00+00' \
  --entrypoint /bin/sh postgres:17-alpine /etc/postgresql/restore-entrypoint.sh
docker logs -f escrow-restore      # "recovery stopping before ...", then "database system is ready"
```

Use the newest backup taken before `TARGET_TIME`. Check the copy with `drills/verify.sql` and look at what you came for;
moving it into place is a decision for two people (dump from the copy, or swap the volumes with the stack stopped).
Backups and archive are on the same disk as the database for now: copy them off the server before relying on them.

