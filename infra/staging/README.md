# Staging

A test deployment on a shared ARM64 Ubuntu server, kept apart from the other apps there as the `escrow` compose project in `/opt/escrow`: the backend, Keycloak, the customer web app and the operator console. Payouts are simulated (`payments.simulated.enabled=true`, set in `compose.yml`) unless the server opts out (below), so by default it never pays anyone. It does call Verify.ET (read-only) and send sign-in SMS (AfroMessage), both with real keys. Not for production.

| URL | What |
|---|---|
| `https://escrow-staging.rfh.et` | The customer web app (sign in with a phone number and an SMS code), core-api (`/v1`), the device API (`/device/v1`), API docs (`/swagger-ui/index.html`), health (`/actuator/health`) |
| `https://escrow-staging.rfh.et/auth` | Keycloak, realm `escrow`. Its admin console is not public (below). |
| `https://escrow-console-staging.rfh.et` | The operator console and admin-api, proxied by Cloudflare behind the Access application `escrow-console-staging` (allowed emails, one-time PIN). Needs the DNS record below. |

| Path on the server | What it is |
|---|---|
| `/opt/escrow/compose.yml`, `Dockerfile` | A Postgres 17 primary and synchronous standby, plus the backend on `127.0.0.1:8090`, installed from this directory |
| `/opt/escrow/bin/receive-deploy` | Takes a jar on stdin, builds `escrow-backend:<label>`, rolls it out, and rolls back if readiness is not `UP` within 4 min |
| `/opt/escrow/bin/db-setup`, `db-failover`, `db-rebuild`, `pg-backup` | The database pair (below) |
| `/opt/escrow/postgres/` | Postgres configuration and entrypoints, from `postgres/` |
| `/opt/escrow/wal-archive/`, `/opt/escrow/backups/` | Every WAL segment, and the last 7 nightly base backups |
| `/opt/escrow/bin/keycloak-setup`, `keycloak-operator` | Fit the imported realm to staging's URLs; create an operator (below) |
| `/opt/escrow/keycloak/` | The realm file and the customer sign-in provider jar (phone and Telegram), from `infra/keycloak/` and `identity/keycloak-phone-otp` |
| `/opt/escrow/web/`, `/opt/escrow/console/` | The two static apps, installed by `deploy-apps.sh` |
| `/opt/escrow/.env` | `POSTGRES_PASSWORD`, `REPLICATION_PASSWORD`, `KEYCLOAK_DB_PASSWORD`, `KEYCLOAK_ADMIN_PASSWORD`, generated once on the server, never leave it; `PAYMENTS_SIMULATED_ENABLED=false` for real payouts (below) |
| `/opt/escrow/backend.env` | Secrets and per-server backend settings, never committed: `VERIFY_ET_API_KEY`, `IDENTITY_ISSUER_URI`, `ADMIN_CLOUDFLARE_ACCESS_TEAM_DOMAIN`, `ADMIN_CLOUDFLARE_ACCESS_AUDIENCE`, `DEVICES_ATTESTATION_SIGNING_CERT_SHA256`, `DEVICES_COMMAND_KEY_PRIVATE_KEY`; the wallet (`PAYMENTS_TELEBIRR_WALLET_ID`, `PAYMENTS_TELEBIRR_WALLET_MSISDN`), `PAYMENTS_DEVICE_GATEWAY_ENABLED`, `PAYMENTS_DEVICE_GATEWAY_MAX_PAYOUT`; deal notifications' VAPID keys (`PUSH_VAPID_PUBLIC_KEY`, `PUSH_VAPID_PRIVATE_KEY`, `PUSH_VAPID_SUBJECT`); the Telegram bot (`TELEGRAM_BOT_TOKEN`, `TELEGRAM_WEBHOOK_SECRET`, `TELEGRAM_APP_URL`, docs/TELEGRAM.md) |
| `/opt/escrow/keycloak.env` | Keycloak's: `AFROMESSAGE_API_KEY`, `PHONE_OTP_SMS_SENDER`, `TELEGRAM_BOT_TOKEN` (Telegram sign-in, docs/IDENTITY.md) |
| `/opt/escrow/RELEASE` | Label of the release that is live |
| `/etc/caddy/sites/escrow.caddy` | Both sites on the server's shared Caddy; from `escrow.caddy` |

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
- **Auth.** `/v1/**` needs a Keycloak token for the `escrow-web` client (docs/IDENTITY.md): sign in through the web app. `/admin/v1/**` is served only on the console's host, and needs a Cloudflare Access assertion as well as an operator token with a second factor; every other admin request gets 403 `access-required`. Device routes sign their own requests, and the health endpoints are open.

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

## The apps and Keycloak

`deploy-apps.sh` builds the customer web app and the console for staging (their Keycloak issuer is `https://escrow-staging.rfh.et/auth/realms/escrow`) and swaps them in on the server. It does not run from CI yet: run it after changing `apps/web` or `apps/backoffice`.

```bash
infra/staging/deploy-apps.sh            # both; or: web | console
```

**Keycloak** runs from the realm in `infra/keycloak/escrow-realm.json`, imported on first start; `bin/keycloak-setup` (run by `setup-server.sh`) points `escrow-web` and `escrow-backoffice` at staging's URLs. A later change to the realm file is not re-imported: make it in Keycloak too, or reset Keycloak's database. Its admin console is reached over SSH only:

```bash
ssh -N -L 8180:127.0.0.1:8180 escrow-staging    # then http://localhost:8180/auth/admin, user admin,
                                                # password KEYCLOAK_ADMIN_PASSWORD in /opt/escrow/.env
```

**Operators** sign in to the console through Cloudflare Access (their email must be in the Access application's policy), then Keycloak with a password and a TOTP code. Create one with a temporary password, printed once:

```bash
ssh escrow-staging /opt/escrow/bin/keycloak-operator <username> [email]
```

**The console's hostname** is an `A` record `escrow-console-staging` → `<server IP>`, **proxied** (orange cloud), in the `rfh.et` zone. Cloudflare's SSL mode for the zone is "full", so Caddy's own certificate (`tls internal`) is enough behind it. Change the zone to "full (strict)" only after giving that site a publicly trusted or Cloudflare Origin CA certificate. `escrow-staging.rfh.et` stays DNS only: payment phones pin its certificate chain (ISRG roots).

**Payment phones.** Staging pins its own release signing certificate (`DEVICES_ATTESTATION_SIGNING_CERT_SHA256`) and command key (`DEVICES_COMMAND_KEY_PRIVATE_KEY`); both were generated for staging only and are kept off the server too, never in the repo. The device gateway is off, so an enrolled phone attests, polls and uploads SMS, but is never sent a payout.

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

## Real payouts through the payment phone

Off by default. To turn them on, all of these, in this order:

1. `backend.env`: the wallet (`PAYMENTS_TELEBIRR_WALLET_ID=main`, `PAYMENTS_TELEBIRR_WALLET_MSISDN=09…`), `PAYMENTS_DEVICE_GATEWAY_ENABLED=true` and a cap, `PAYMENTS_DEVICE_GATEWAY_MAX_PAYOUT=5.00`.
2. `.env` (not `backend.env`: `compose.yml` sets the simulator in its `environment` block, which overrides `env_file`): `PAYMENTS_SIMULATED_ENABLED=false`. Then `docker compose up -d backend`, and check with `docker compose exec backend env | grep PAYMENTS_`.
3. In the console: enrol the release build of the payment phone, **Payment phones → Assign to wallet**, and have the second operator approve it.
4. Lower the limits (**Controls and limits → Lower now**) and lift `payouts_paused` (two operators).

The console's **Today** page shows whether payouts run, through which provider (a simulator is called out), and whether the phone is assigned and polling. Wallet reconciliation pauses payouts by itself when the phone has not reported a balance for a while; lifting the pause again takes two operators.

## Keycloak changes after the first start

The realm in `infra/keycloak/escrow-realm.json` is imported once. A later change to it is made by hand on the server, with `kcadm.sh` inside the Keycloak container (log in as the bootstrap admin from `.env`). For example, the `preferred_username` mapper on `escrow-backoffice` (operators' names in the console):

```
kcadm.sh create clients/<escrow-backoffice id>/protocol-mappers/models -r escrow -s name=username \
  -s protocol=openid-connect -s protocolMapper=oidc-usermodel-property-mapper \
  -s 'config."user.attribute"=username' -s 'config."claim.name"=preferred_username' \
  -s 'config."jsonType.label"=String' -s 'config."access.token.claim"=true' -s 'config."id.token.claim"=true'
```

## Deal notifications

Web Push is off until `backend.env` has a VAPID key pair. Generate one on the server, so the private key never leaves it:

```
openssl ecparam -name prime256v1 -genkey -noout -out /tmp/vapid.pem
openssl ec -in /tmp/vapid.pem -outform DER | dd bs=1 skip=7 count=32 | base64 -w0 | tr '+/' '-_' | tr -d =   # PUSH_VAPID_PRIVATE_KEY
openssl ec -in /tmp/vapid.pem -pubout -outform DER | tail -c 65 | base64 -w0 | tr '+/' '-_' | tr -d =       # PUSH_VAPID_PUBLIC_KEY
shred -u /tmp/vapid.pem
```

with `PUSH_VAPID_SUBJECT` a `mailto:` or `https:` contact for the push services. Changing the key pair silently ends every existing subscription: customers turn notifications on again.

