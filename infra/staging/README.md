# Staging

A test deployment of the backend on a shared ARM64 Ubuntu server, kept apart from the other apps there as the `escrow` compose project in `/opt/escrow`. It runs with `payments.simulated.enabled=true` and no Verify.ET key, so it never moves real money. Not for production.

| Path on the server | What it is |
|---|---|
| `/opt/escrow/compose.yml`, `Dockerfile` | Postgres 17 plus the backend on `127.0.0.1:8090`, installed from this directory |
| `/opt/escrow/bin/receive-deploy` | Takes a jar on stdin, builds `escrow-backend:<label>`, rolls it out, and rolls back if readiness is not `UP` within 4 min |
| `/opt/escrow/.env` | `POSTGRES_PASSWORD`, generated once on the server, never leaves it |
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

Reset the database: `ssh escrow-staging 'cd /opt/escrow && docker compose down -v && docker compose up -d'`.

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
