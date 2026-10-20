# Escrow

Escrow platform for Ethiopia: a double-entry ledger and escrow state machine with pluggable payment rails. The first rail is an internal Telebirr USSD Manager app on a dedicated Android device.

## Repository layout

| Path | What |
|---|---|
| `backend/` | Core API and workers (Kotlin, Spring Boot, Spring Modulith, PostgreSQL) |
| `apps/web/` | Customer web app on core-api (Next.js PWA, Amharic and English) |
| `apps/backoffice/` | Operator console on admin-api (React, Refine) |
| `apps/ussd-manager/` | Internal Telebirr USSD Manager (native Android, Kotlin) |
| `infra/` | Local development stack (Docker Compose) |
| `docs/` | Architecture and implementation plans |

## Quick start

```bash
cp infra/.env.example infra/.env                   # then set a local POSTGRES_PASSWORD
docker compose -f infra/docker-compose.yml up -d   # PostgreSQL for local development
```

Module-specific instructions live in each module's README.

Build order and status: [`docs/ROADMAP.md`](docs/ROADMAP.md). See [`CONTRIBUTING.md`](CONTRIBUTING.md) for branch naming, commit conventions and the PR workflow.
