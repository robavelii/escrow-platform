# Escrow

An escrow platform for Ethiopia. A buyer and a seller agree on a deal, the buyer pays into escrow, the seller delivers, and the money is released only when the buyer confirms, or refunded if the deal falls through. Underneath it is a double-entry ledger that the database itself keeps honest, one state machine every change goes through, and pluggable payment rails: the first is a dedicated Android phone that sends Telebirr payouts over USSD.

**Status:** a working prototype on staging. The full flow runs end to end on simulated money; real Telebirr payouts through the payment phone are built and wait on legal and provider gates before anyone outside the team uses them. Progress and what is blocked: [`docs/ROADMAP.md`](docs/ROADMAP.md).

## How a deal works

1. **Agree.** One side creates an offer (amount, who pays the fee, delivery deadline, inspection window) and shares its invite code. The other side claims it and gives the Telebirr number they are paid or refunded on. Once both accept, the terms and the payout destinations are frozen.
2. **Pay.** The buyer pays the escrow's Telebirr wallet and pastes the transaction number. The backend checks that receipt with the provider (amount, receiver, time, first use) and the escrow becomes **funded**; anything doubtful goes to an operator.
3. **Deliver and inspect.** The seller marks the item delivered; the buyer has the inspection window to release the money or open a dispute. Silence releases it when the window ends.
4. **Pay out.** Release pays the seller, a refund pays the buyer, through the payment rail. Both people are told at every step, by Web Push or by the Telegram bot.

Customers use a web app (installable, Amharic and English) or the same app as a **Telegram Mini App**. Operators use a separate console for disputes, payments in doubt, deposit reviews and device health.

## What it guarantees

These hold by construction, most of them in the database rather than in application code:

- **The ledger always balances.** Every journal entry has at least two lines and debits equal credits, checked by a deferred constraint trigger at commit. Ledger rows can never be updated or deleted; mistakes are corrected with new entries. Amounts are integer centimes.
- **One way to change an escrow.** Every change runs in one transaction: lock the escrow, check the transition is legal, post the ledger entries, write the state with a version check, append a hash-chained audit event, and write an outbox event. Fifty concurrent releases produce one winner.
- **A payout is submitted at most once, and "unknown" is never retried.** `SUBMITTED` commits before the provider is called; a timeout or crash after that makes the payout `UNKNOWN`, which only a lookup with evidence and a second operator can resolve. A missing record is never taken as proof that nothing was paid.
- **No double funding.** A Telebirr transaction can fund one escrow, once, ever; a property test throws random event sequences at it.
- **Two people for anything dangerous.** Maker-checker approvals, a kill switch for payouts and limits on everything are enforced by the database, which refuses self-approval.
- **Fail closed.** The payment phone proves its integrity with Android Key Attestation, payouts pause on the first centime of wallet shortfall, and every secret has no default.

## Architecture

| Part | What | Stack |
|---|---|---|
| `backend/` | Core API, admin API, device API and the workers, as a modular monolith (ledger, escrow, payments, devices, recon, ops, identity, notify, audit). | Kotlin, Spring Boot 4, Spring Modulith, PostgreSQL 17 |
| `apps/web/` | The customer app, and the Telegram Mini App. | Next.js (static PWA), TypeScript |
| `apps/backoffice/` | The operator console. | React, Refine |
| `apps/ussd-manager/` | The payment phone: picks up signed payout commands, runs the Telebirr USSD menu, reports the debit SMS as evidence. | Native Android, Kotlin, Jetpack Compose |
| `identity/` | Keycloak providers for customer sign-in: Ethiopian phone number and SMS code, or Telegram inside the Mini App. | Java, Keycloak SPI |
| `api/openapi/` | The contracts: `core-api`, `admin-api`, `device-api`. Server interfaces and every client are generated from them. | OpenAPI 3.1 |
| `infra/` | The local stack and the staging deployment: Postgres with a synchronous standby, WAL archiving and point-in-time recovery, Keycloak, Caddy. | Docker Compose |
| `drills/` | Load tests and recovery drills: failover, a worker killed mid-payout, restore. | k6, SQL |

Identity is Keycloak: customers sign in with a phone number and SMS code, or with Telegram inside the Mini App; operators with a password and TOTP, behind Cloudflare Access.

## Documentation

| Document | What it covers |
|---|---|
| [`docs/IMPLEMENTATION_PLAN.md`](docs/IMPLEMENTATION_PLAN.md) | The architecture and why: scale targets, the ledger, the state machine, payments, security |
| [`docs/ROADMAP.md`](docs/ROADMAP.md) | Every piece of work in order, with its acceptance criteria, PRs and status |
| [`docs/DEVICE_GATEWAY_PLAN.md`](docs/DEVICE_GATEWAY_PLAN.md), [`docs/DEVICE_API.md`](docs/DEVICE_API.md) | The payment phone: threat model, protocol and API |
| [`docs/VERIFY_ET_PLAN.md`](docs/VERIFY_ET_PLAN.md) | Deposits by Telebirr reference, checked with the provider's receipt |
| [`docs/IDENTITY.md`](docs/IDENTITY.md), [`docs/TELEGRAM.md`](docs/TELEGRAM.md) | Sign-in, roles and tokens; the Telegram bot and Mini App |
| [`docs/REDESIGN.md`](docs/REDESIGN.md) | The customer experience |
| [`docs/MANUAL.md`](docs/MANUAL.md), [`docs/RUNBOOKS.md`](docs/RUNBOOKS.md), [`docs/DEMO.md`](docs/DEMO.md) | Running it: the operator manual, incident runbooks, the demo script |
| [`docs/SECURITY_TESTING_ROADMAP.md`](docs/SECURITY_TESTING_ROADMAP.md) | How security is tested |
| [`backend/README.md`](backend/README.md) | Every backend module and setting in detail |
| [`infra/staging/README.md`](infra/staging/README.md) | The staging server: deploys, the database pair, failover, backups, Keycloak |

## Quick start

Requirements: JDK 21, Node.js 22 or newer, Docker.

```bash
cp infra/.env.example infra/.env                   # then set a local POSTGRES_PASSWORD
(cd backend && ./gradlew :keycloak-phone-otp:jar)  # the customer sign-in providers
docker compose -f infra/docker-compose.yml up -d   # PostgreSQL and Keycloak
```

Then run the backend (`backend/README.md`) and the apps (each app's README). `./gradlew build` in `backend/` runs every test, against real Postgres and Keycloak in containers.

Pushes to `main` deploy the backend to staging. Branch naming, commit conventions and the PR workflow: [`CONTRIBUTING.md`](CONTRIBUTING.md).
