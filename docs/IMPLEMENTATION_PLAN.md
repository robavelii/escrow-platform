# Ethiopia Escrow Platform: Architecture and Implementation Plan

Status: draft v3 (supersedes v2, the pilot-sized Django plan)
Prototype payment rail: a dedicated Android device. See [`DEVICE_GATEWAY_PLAN.md`](DEVICE_GATEWAY_PLAN.md).
Target: a production platform built to scale nationally. The first release is a prototype for 3–10 users that runs on simulated money until the legal and provider gates pass. The prototype runs on the *same* architecture as production; only the deployment size differs.

---

## 1. Verdict on the original plan

The original plan's core ideas hold up: a double-entry ledger, an explicit state machine, `UNKNOWN` treated as a hold and never as a retry, a transactional outbox, and legal gates. The rest has these problems:

| # | Problem | Why it matters |
|---|---------|----------------|
| 1 | **The plan relies on unattended USSD payouts and also promises that PINs are never stored.** Those two things can't both be true. | Every USSD payout needs the wallet PIN. An unattended device must therefore hold the PIN, so you end up with a hot wallet sitting on a phone. Android's `sendUssdRequest` handles single-step USSD only, so multi-step menus need fragile Accessibility-service automation. It also **doesn't scale**: one SIM is one serial session, held to the wallet's KYC-tier limits. |
| 2 | **Licensed aggregators are not considered.** | Chapa, ArifPay and SantimPay already collect payments from Telebirr, CBE Birr, M-Pesa and banks under NBE licences, and some offer payouts. That path is far more realistic than negotiating with Ethio telecom directly or automating a handset. |
| 3 | **Deposit attribution is not solved.** | A P2P Telebirr transfer has no reliable reference field. Matching on amount and sender phone is ambiguous when two buyers send the same amount, and it gets worse as volume grows. |
| 4 | **Data residency is not considered.** | Personal Data Protection Proclamation No. 1321/2024 is reported to require local storage of personal data collected in Ethiopia, and NBE rules may add more. An Oracle Cloud region outside Ethiopia may not be allowed. |
| 5 | **The plan has no explicit scaling design.** | "Add Redis + BullMQ" is not a scaling strategy. Systems like this hit limits through serialisation points, not through framework speed: hot ledger rows, global locks, single-chain audit logs, and a single provider account. Those have to be designed out from day 1. |

The plan also has these smaller gaps:

- The ledger example never moves the liability from the buyer to the seller on release. It has no fee account and no in-transit account.
- The state machine has no `CANCELLED`, no `REFUND_UNKNOWN`, no handling of partial or over-payment, and no default action when the inspection deadline passes.
- It has no fraud or AML transaction monitoring. A licensed operator at scale will be required to have it.
- An 8-week schedule that ends in real money is not credible while the licensing answers are unknown.

---

## 2. What "scale" means here, and where the real limits are

### Design targets

These are targets for load tests, not forecasts.

| Metric | Target |
|---|---|
| Registered users | 5M |
| Escrows created | 2M / month |
| Peak API throughput | 2,000 req/s |
| Peak ledger postings | 1,000 txn/s (≈ 4,000 entry rows/s) |
| API p99 latency (non-payment endpoints) | < 300 ms |
| Availability | 99.9% (≈ 43 min/month) |
| Recovery objectives | RPO ≤ 1 min, RTO ≤ 30 min |

Arithmetic check: 2M escrows a month averages under 1 escrow per second. A single well-tuned PostgreSQL primary handles thousands of short write transactions per second. **Raw throughput is not the risk.** These are the actual ceilings, in order:

1. **Payment provider limits.** Provider APIs have rate limits, settlement windows, per-account balance caps and per-wallet KYC limits. The fix is multi-provider routing, per-provider concurrency limits and multiple settlement accounts.
2. **Serialisation points in our own design.** Single-row balances on the provider and fee accounts, a global audit hash chain, and global locks for liability caps all funnel every transaction through one point. These are designed out in §4.
3. **Operations.** Manual review queues (disputes, `UNKNOWN` payouts, deposit mismatches) grow linearly with volume unless automated matching and tooling keep pace.
4. **Database growth.** Ledger, audit and webhook tables grow without bound. The fix is time partitioning from day 1, with sharding prepared but not used.

---

## 3. Backend stack decision (revised for scale)

v2 recommended Django because, for 10 users, its free admin console mattered most. With a long-lived national platform as the goal, the weighting changes. A real back-office gets built anyway. What matters now:

- static typing across a large financial codebase maintained by a growing team
- throughput per node
- mature concurrency
- the bank-integration ecosystem
- hiring

| Criterion | **Spring Boot 3 + Kotlin** | Django | NestJS | FastAPI | Go (std + sqlc) |
|---|---|---|---|---|---|
| Type safety for money and domain code | **Strong** (Kotlin value classes, sealed types, null safety) | Weak (mypy is opt-in) | Medium (TS types erased at runtime; `number` hazard) | Weak to medium | Strong but verbose |
| Throughput per node | **High** (JVM + Java 21 virtual threads for blocking provider calls) | Low to medium | Medium | Medium | **High** |
| Transactions and locking | jOOQ `forUpdate().skipLocked()`, Spring `@Transactional`: first-class | First-class | Weak in Prisma | Good (SQLAlchemy) | Manual |
| Modular monolith enforcement | **Spring Modulith**: verified module boundaries plus a built-in transactional outbox (event publication registry) | Convention only | Convention only | Convention only | Convention only |
| Security framework | Spring Security plus an OAuth2 resource server: most complete, needs care | Good defaults | Assembled from libraries | Assembled from libraries | Assembled from libraries |
| Resilience (circuit breakers, bulkheads, rate limits) | Resilience4j, first-class | Libraries | Libraries | Libraries | Libraries |
| Bank / ISO 20022 / SOAP integrations (Ethiopian banks) | **Best ecosystem** | OK | OK | OK | OK |
| Hiring in Ethiopia | Strong (bank and telco Java base) | Strong | Strong | Medium | Smaller |
| Build speed for a solo developer at the start | Slowest | **Fastest** | Medium | Medium | Medium |

### Recommendation

**Kotlin + Spring Boot 3 (Java 21), structured as a modular monolith with Spring Modulith.**

- "Spring is more secure" is still mostly a myth. Its advantage here is ecosystem and the controls you can put on the codebase:
  - typed money
  - module boundaries enforced in tests
  - a built-in outbox
  - Resilience4j for provider calls
  - the same platform the banks you will integrate with run on
- **Cost:** about 30–40% slower to reach the prototype than Django. You pay that once. Rewriting a ledger later costs far more.
- **Use Kotlin, not Java.** It cuts boilerplate, and `@JvmInline value class Money(val centimes: Long)` makes it hard to mix currencies or use floats by accident.
- **Use jOOQ for the financial modules, not JPA.** Ledger and payment code must issue explicit SQL with explicit locks, without dirty-checking or lazy-loading surprises. Spring Data JDBC is fine for simple CRUD modules.

Alternatives:

- **Go** is a valid choice if you prefer it, with equal scaling and less framework. You would assemble more yourself: outbox, module enforcement, security.
- **Django** remains workable at this scale (stateless nodes scale horizontally), but you will fight weaker typing in money code as the team grows.
- **NestJS and FastAPI** are not recommended for the ledger core.

### Full stack

| Layer | Choice | Why |
|---|---|---|
| Core API | Kotlin, Spring Boot 3, Spring Modulith, jOOQ, Flyway | See above |
| Database | PostgreSQL 17, with HA via Patroni (VMs) or CloudNativePG (Kubernetes) and PgBouncer | Single source of truth. Partitioned. Shard-ready. |
| Async | Transactional outbox in Postgres, using the Spring Modulith event publication registry. **Phase 1:** db-scheduler workers on Postgres. **Scale step:** relay the outbox to **Redpanda/Kafka** when consumers or volume require it. | Exactly-once *effects* through idempotent consumers. Postgres remains the record. |
| Cache / rate limiting | Redis (Valkey), **non-authoritative only**: rate limits, OTP throttling, idempotency fast-path | Losing Redis must never lose money state |
| Identity | **Keycloak**: OIDC for the web app, mobile app, Telegram and back-office, with MFA for operators. Spring Security acts as the resource server. | One identity system for every client and partner API. Self-hostable in-country. |
| Secrets / keys | HashiCorp Vault (or OpenBao): dynamic DB credentials, transit encryption for PII, provider keys | Rotation and audit at scale |
| Customer web | Next.js (PWA, Amharic and English) | SEO, reuse for a Telegram Mini App |
| Telegram | Bot plus Mini App | Primary channel for P2P commerce in Ethiopia |
| Mobile (later) | **Native only:** Android in Kotlin + Jetpack Compose, iOS in Swift + SwiftUI. No Flutter or React Native. | Direct access to platform security: Android Keystore/StrongBox and Play Integrity / Key Attestation; iOS Keychain, Secure Enclave and App Attest. No bridge runtime or third-party plugin layer next to auth tokens. Shared logic stays on the backend; the two apps share only the OpenAPI contract. |
| Back-office | A separate React app (Refine), behind Cloudflare Access + Keycloak MFA, calling a separate `admin` API | Isolated blast radius from the customer API |
| API contracts | OpenAPI 3.1, contract-first. Server interfaces are generated with openapi-generator (`kotlin-spring`, interface only), and clients are generated in TypeScript, Kotlin and Swift. | Keeps the server and every client in sync. Drift fails the build. |
| API docs | Swagger UI through springdoc, serving the hand-written specs (local and staging only). Redocly lints the specs and builds a static reference. oasdiff blocks breaking changes. | Interactive docs for developers, with no public API surface in production. See §4.4. |
| Observability | OpenTelemetry → Prometheus, Grafana, Loki, Tempo; Sentry (self-hosted) | Traces across API, worker and provider |
| Deploy | Containers. **Prototype:** Docker Compose on 2 VMs. **Production:** Kubernetes (k3s or managed, in-country) with Helm and Argo CD. Terraform/Ansible from day 1. | The same images run at every stage, so no rework is needed |
| Edge | Cloudflare (WAF, DDoS, Access). **Confirm** that this is compatible with the data residency rules. | |
| Backups | pgBackRest: WAL archiving plus PITR, cross-site copy, monthly restore drills | RPO ≤ 1 min |
| Load testing | k6 in CI (nightly) against a production-shaped staging environment | Prove the targets in §2 |

---

## 4. Architecture

### 4.1 Shape: a modular monolith first, with services extracted on evidence

```
               Cloudflare (WAF, Access)
                        │
      ┌─────────────────┼──────────────────────┐
  Next.js / Mini App   Android (Kotlin) · iOS (Swift)   Back-office (React)
      └───────┬─────────┴──────────┬───────────┘
              │ OIDC (Keycloak)    │
      ┌───────▼────────┐   ┌───────▼────────┐
      │ core-api (N×)  │   │ admin-api (N×) │   same codebase, separate deployables
      └───────┬────────┘   └───────┬────────┘
              │   Spring Modulith modules:
              │   identity · agreements · escrow · ledger · payments ·
              │   recon · risk · audit · notify · ops
      ┌───────▼───────────────────────────────┐
      │ PostgreSQL primary ── sync standby ── async replicas (reporting)
      │   outbox / event_publication table    │
      └───────┬───────────────────────────────┘
              │ outbox relay
      ┌───────▼────────┐       ┌──────────────────────┐
      │ workers (N×)   │──────►│ payments-gateway     │ ← first service to extract:
      │ escrow, recon, │       │ provider adapters,   │   separate network zone,
      │ notify, risk   │       │ webhooks, secrets    │   provider-specific scaling
      └────────────────┘       └──────────┬───────────┘
                                          │ mTLS, egress allowlist
                      Chapa · ArifPay · SantimPay · Telebirr API · bank APIs
```

Rules:

- **Every node is stateless.** Any API or worker node can die at any time without losing state. All money state lives in Postgres.
- **One deployable at first** (`core`, with role flags `api`, `admin-api` and `worker`). Spring Modulith tests enforce that modules talk only through public APIs and events. Extracting a module later is then a deployment change, not a rewrite.
- **Extraction order (only when triggered):**
  1. `payments-gateway`: different security zone, provider credentials, egress rules
  2. `notify`: bursty, external SMS/Telegram rate limits
  3. `risk`: heavier compute, ML later

  **The ledger is extracted last, if ever.** Splitting it from escrow state turns local transactions into sagas.
- **The read side is separate.** User dashboards, statements and reports read from replicas or projections. Decisions that move money always read from the primary under lock.

### 4.2 Removing serialisation points (the scaling work that matters)

| Hotspot | Naive design | Scalable design |
|---|---|---|
| Provider and fee account balances | One `balance` row updated by every transaction, so every transaction locks it | **No running balance on high-traffic accounts.** Balance = latest `account_balance_snapshots` row + sum of entries since. A snapshot job runs every N minutes. Per-escrow accounts *may* keep running balances, because contention there is per escrow. |
| Audit integrity | One global hash chain, so every write serialises | **A hash chain per entity** (e.g. per escrow). An **hourly Merkle root** over all events is written to a WORM bucket (object lock) and an external timestamp. |
| Global liability cap | A global lock on every release | Per-user and per-escrow limits are enforced inline. The **global cap** is a materialised aggregate updated asynchronously, plus a reconciliation check. A breach flips `payouts_paused`. |
| Payout submission | One worker, one provider account | Workers claim with `SKIP LOCKED`. A per-provider token bucket and concurrency limit, a Resilience4j circuit breaker, and **multiple settlement accounts per provider** where contracts allow. |
| IDs | `BIGSERIAL` | **UUIDv7**: time-ordered and index-friendly, not enumerable, and safe for future sharding |
| Table growth | Single tables | **Monthly partitions** (`pg_partman`) on `ledger_entries`, `audit_events`, `provider_transactions`, `webhook_inbox` and `outbox`. Old partitions are detached to cold storage according to the retention policy. |
| Future sharding | Not possible | Every financial row carries `escrow_id`, and no cross-escrow transaction exists except fee sweeps (batched). If Postgres ever runs out, shard by `escrow_id` with Citus. |
| Webhook bursts | Processed inline | Verify the signature, insert into `webhook_inbox`, return 200, then process asynchronously and idempotently |

### 4.3 Payment integration strategy

Rank the options by how realistic and how safe they are, and pursue A and B in parallel. All of them sit behind one `PaymentProvider` port. At scale, a **router** picks a provider per payout based on capability, health, cost and limits.

| Tier | Route | Deposits | Payouts | Role |
|---|---|---|---|---|
| **A** | **Licensed aggregator** (Chapa, ArifPay, SantimPay; dLocal for wallet payouts) | Hosted checkout with *your* order reference, plus a signed webhook | Chapa's documented Transfer API sends to bank accounts. Ask each aggregator about wallet payouts. | Primary at launch |
| **B** | **Telebirr official merchant API** (C2B, B2C or disbursement under contract) | Merchant checkout with an order ID | B2C, if granted | Primary for Telebirr at scale (lower cost, no intermediary) |
| **C** | **Bank escrow/trust account** with a partner bank | Transfer with a reference | Bank transfer | Long-term custody model |
| **D** | **Operator-assisted manual payout** with maker-checker | — | Manual | Prototype fallback and break-glass. Does not scale; must not be on the main path. |
| **E** | **Dedicated Android device gateway** (our own Telebirr wallet; SMS for deposits, automated USSD for payouts) | SMS + balance check, unique-amount matching | USSD via the device agent | **Prototype/demo rail only.** It doesn't scale, and it is a hot wallet (holds the PIN). See `DEVICE_GATEWAY_PLAN.md`. Replaced by A or B after the demo. |
| **E′** | **Reference verification** (Verify.ET; non-custodial, moves no money) | The payer submits the provider's transaction number, which is verified against the provider's receipt | — (evidence only: verifies payout transaction IDs) | Secondary evidence source for E and D. It is a `ReferenceVerifier`, not a `PaymentProvider`. See `VERIFY_ET_PLAN.md`. |

**Deposit attribution:**

1. Provider checkout with the order reference embedded, confirmed by a status lookup.
2. A payer-submitted transaction reference, verified against the provider's own receipt (Tier E′), with receiver, amount, time and first-use checks.
3. A bank narration reference.
4. Unique-amount jitter as the last resort, prototype only.

SMS receipts and screenshots are hints, never evidence. A receipt fetched from the provider by reference is evidence, but on its own it is not proof of settlement.

### 4.4 API contracts and documentation

There are three APIs, each with its own OpenAPI 3.1 spec in `api/openapi/`. They are kept separate so that admin and device endpoints never appear in customer docs or clients.

| Spec | Served by | Consumers | Auth |
|---|---|---|---|
| `core-api.yaml` | `core-api` | Next.js PWA, Telegram Mini App, Android, iOS | Keycloak customer token |
| `admin-api.yaml` | `admin-api` | Back-office console | Cloudflare Access + Keycloak operator token with an MFA claim |
| `device-api.yaml` | `core-api` (device routes) | USSD Manager | Device-key signed requests + integrity ticket (DEVICE_GATEWAY_PLAN) |

- **Contract-first.** Each spec is the source of truth. The build generates Kotlin interfaces and DTOs from it, and controllers implement them, so the code cannot drift from the spec without a compile error. Specs are never generated from code.
- **Conventions.** Paths are versioned (`/v1/...`). Errors use RFC 9457 `application/problem+json` with a stable `type` per error. Every mutating operation declares an `Idempotency-Key` header. Money is sent as a string of minor units plus a currency, never as a float. IDs are UUIDv7 strings.
- **CI gates.** `redocly lint` with project rules checks that every operation has an `operationId`, a security requirement, an error response and examples. `oasdiff breaking` against `main` fails the PR on a breaking change unless the major version changes. Client generation runs on every build.
- **Docs.** springdoc's Swagger UI serves the hand-written spec, not a code scan (`springdoc.api-docs.enabled=false`, with `swagger-ui.urls` pointing at the static YAML). It runs on the local and staging profiles only and is off in production. Admin docs exist only on the `admin-api` deployable. CI builds a static Redoc HTML reference as an artifact for partner hand-off.
- **Examples use synthetic data only.** Real phone numbers, transaction references and names never appear in specs.

---

## 5. Domain model

### 5.1 Escrow state machine

```
DRAFT ──accept(both)──► AWAITING_DEPOSIT ──deposit verified (exact)──► FUNDED
  │                       │   │                                         │
  └─cancel─► CANCELLED ◄──┘   └─deadline──► EXPIRED                     │
                              └─amount mismatch──► DEPOSIT_REVIEW        │
                                                  (refund or accept)     │
FUNDED ──seller marks delivered──► DELIVERED ──buyer confirms / inspection deadline──► RELEASE_PENDING
FUNDED|DELIVERED ──dispute──► DISPUTED ──resolution──► RELEASE_PENDING | REFUND_PENDING | SPLIT_PENDING
FUNDED ──mutual cancel / seller no-show deadline──► REFUND_PENDING

RELEASE_PENDING ──submitted──► PAYOUT_IN_FLIGHT ──confirmed──► RELEASED
                                     └─timeout / ambiguous──► PAYOUT_UNKNOWN ──reconciled──► RELEASED | RELEASE_PENDING*
REFUND_PENDING  ──submitted──► REFUND_IN_FLIGHT ──confirmed──► REFUNDED
                                     └─timeout / ambiguous──► REFUND_UNKNOWN ──reconciled──► REFUNDED | REFUND_PENDING*

* a return to *_PENDING requires recorded evidence of non-execution plus a second operator's approval.
```

Rules:

- **When the inspection deadline passes, funds release to the seller** unless the buyer opened a dispute. This default must be written into the terms.
- **There is one transition function per escrow.** It runs in one transaction: `SELECT … FOR UPDATE` on the escrow row, validate, write the state with an optimistic `version`, then write the audit event and the outbox event. No other code writes `escrows.state`. The lock is per escrow, so the design scales.
- **Deadline timers** are rows (`escrow_timers(escrow_id, fire_at, kind)`) scanned by workers with `SKIP LOCKED`. There are no in-memory schedulers.

### 5.2 Ledger accounts and postings

Every account is denominated in ETB, and all amounts are stored as integer centimes (`BIGINT`).

| Account | Type | Balance strategy |
|---|---|---|
| `asset:provider:{provider}:{settlement_acct}` | Asset | Snapshot + delta (hot) |
| `clearing:payouts_in_flight:{provider}` | Clearing | Snapshot + delta (hot) |
| `liability:escrow:{escrow_id}:buyer` | Liability | Running balance (per escrow) |
| `liability:escrow:{escrow_id}:seller` | Liability | Running balance (per escrow) |
| `liability:unallocated_receipts` | Liability | Snapshot + delta |
| `revenue:fees` | Revenue | Snapshot + delta. Fees accrue per escrow and are swept in batches. |
| `expense:provider_fees` | Expense | Snapshot + delta |

Example: a 5,000 ETB escrow with a 1% platform fee paid by the seller.

| Event | Debit | Credit | Amount |
|---|---|---|---|
| Deposit verified | asset:provider | liability:escrow:buyer | 5,000.00 |
| Release authorised | liability:escrow:buyer | liability:escrow:seller | 4,950.00 |
|  | liability:escrow:buyer | revenue:fees | 50.00 |
| Payout submitted | liability:escrow:seller | clearing:payouts_in_flight | 4,950.00 |
| Payout confirmed | clearing:payouts_in_flight | asset:provider | 4,950.00 |
| Provider charged a fee | expense:provider_fees | asset:provider | x |

### 5.3 Invariants enforced *in the database*

1. **Each transaction balances.** A `DEFERRABLE INITIALLY DEFERRED` constraint trigger checks `SUM(debit) = SUM(credit)` per `ledger_txn_id` at commit.
2. **Ledger entries are append-only.** The app role is `REVOKE UPDATE, DELETE` on the ledger and audit tables. Errors are corrected only with compensating transactions.
3. **One payout per escrow per kind.** `UNIQUE (escrow_id, kind)` on `payout_intents` (partial, excluding `CANCELLED_SAFE`).
4. **External references are unique.** `UNIQUE (provider, provider_reference)`.
5. **No per-escrow liability goes negative.** Enforced by `CHECK` on the running-balance rows.
6. **Money fields are integers.** `amount BIGINT CHECK (amount > 0)`, `currency CHAR(3) CHECK (currency = 'ETB')`.
7. **The audit trail is tamper-evident.** There is a hash chain per entity, and hourly Merkle roots are anchored in WORM storage.

---

## 6. Schema (core tables)

All IDs are UUIDv7. `(P)` marks a table partitioned monthly.

```
users(id, phone, telegram_id, keycloak_sub UNIQUE, full_name, kyc_level, fayda_id_hash, status, created_at)
agreements(id, buyer_id, seller_id, amount, currency, fee_bps, fee_payer, description,
           delivery_deadline, inspection_hours, terms_version, payout_destination_id,
           buyer_accepted_at, seller_accepted_at)
escrows(id, agreement_id UNIQUE, state, version, funded_at, released_at, updated_at)
escrow_transitions(id, escrow_id, from_state, to_state, actor_id, reason, created_at)          (P)
escrow_timers(id, escrow_id, kind, fire_at, fired_at)
payout_destinations(id, user_id, provider, account_ref_encrypted, verified_at, locked_at)
payment_intents(id, escrow_id, direction, kind, amount, provider, settlement_account,
                idempotency_key UNIQUE, status, approved_by, second_approved_by, created_at)
provider_transactions(id, payment_intent_id, provider, provider_reference, status,
                      raw_response_redacted JSONB, received_at)                                (P)
webhook_inbox(id, provider, signature_valid, payload JSONB, dedupe_key, processed_at)           (P)
ledger_accounts(id, code UNIQUE, type, currency, balance_strategy)
ledger_transactions(id, escrow_id, kind, payment_intent_id, created_at)                         (P)
ledger_entries(id, ledger_txn_id, escrow_id, account_id, debit, credit, created_at,
               CHECK ((debit > 0) <> (credit > 0)))                                             (P)
account_balances(account_id PK, balance, version)              -- per-escrow (cold) accounts only
account_balance_snapshots(account_id, as_of_entry_id, balance, created_at)  -- hot accounts
event_publication(...)                                         -- Spring Modulith outbox       (P)
api_idempotency_keys(user_id, key, request_hash, response JSONB, created_at, PK(user_id, key))
risk_alerts(id, rule, subject_type, subject_id, score, status, created_at)
reconciliation_runs(id, provider, settlement_account, period, statement_sha256, opening, closing, status)
reconciliation_exceptions(id, run_id, kind, ref, amount, status, resolved_by, note)
audit_events(id, entity, entity_id, actor_id, action, before JSONB, after JSONB,
             correlation_id, ip, prev_hash, hash, created_at)                                   (P)
audit_anchors(id, period_start, period_end, merkle_root, worm_object_key, created_at)
system_flags(key PK, value, updated_by, updated_at)
```

---

## 7. Security controls

| Area | Control |
|---|---|
| Identity | Keycloak. Customers log in with phone OTP or Telegram; operators use WebAuthn or TOTP MFA. Short-lived access tokens; refresh-token rotation. |
| Network zones | Public: edge + core-api. Private: DB, workers. **Restricted:** payments-gateway, the only component with provider credentials and egress (allowlisted). Service-to-service traffic uses mTLS. |
| Back-office | A separate app and API, behind Cloudflare Access, Keycloak MFA and an IP allowlist. Ledger and audit are read-only. Actions call domain services. |
| Maker-checker | Exception payouts, manual payouts, `UNKNOWN → retry`, beneficiary changes, limit changes and policy changes each need two different operators. The DB enforces `approved_by <> second_approved_by`. |
| Limits and kill switch | Per-escrow, per-user daily, per-provider velocity and global liability limits, plus `payouts_paused`, which reconciliation can trip automatically |
| Risk / AML | A rules engine in the `risk` module covers velocity, new-account large escrows, circular buyer↔seller patterns and structuring. Alerts go to a case queue, with reporting hooks for the Financial Intelligence Service. |
| Beneficiary integrity | The payout destination is locked at acceptance. Changing it requires re-acceptance and a cooling-off delay. |
| Secrets and PII | Vault holds dynamic DB credentials and transit-encrypts PII columns. Fayda IDs are hashed. No wallet PINs are ever stored. |
| Webhooks | Verify the signature, store in the inbox, dedupe, and **confirm by status lookup** before posting |
| Supply chain | Gradle dependency locking and verification metadata, Renovate, OWASP dependency-check, signed container images (cosign), SBOM |
| AppSec | OWASP ASVS L2 as the baseline. An external penetration test before real money moves, then yearly. |

---

## 8. Launch gates

| Gate | Pass condition |
|---|---|
| **G0 Legal** | Written opinion from Ethiopian counsel covering the activity classification under the NBE payment directives (including ONPS/10/2025), the licence or licensed-partner route, PDPP data residency and KYC/AML obligations |
| **G1 Custody** | A named legal entity holds the funds in an account that is permitted for third-party funds |
| **G2 Provider** | A signed agreement for the exact deposit and payout flows, with sandbox and production credentials |
| **G3 Technical** | §10 tests pass, load targets in §2 are met in staging, failover, restore and kill-switch drills pass, and the penetration test findings are closed |
| **G4 Operational** | Terms, a dispute SOP, runbooks, on-call, and two trained operators |

**No participant money moves before G0–G4.**

---

## 9. Phased implementation plan

The plan assumes one developer at first and adding people from Phase 3. Legal and provider tracks run in parallel from day 1.

### Phase 0: Foundations (weeks 1–2)

**Business track**
- [ ] Engage counsel on G0.
- [ ] Contact Chapa, ArifPay, SantimPay and dLocal about holding funds, wallet payouts, webhook signing, rate limits, settlement accounts and fees.
- [ ] Apply on the Telebirr developer portal and ask about B2C or disbursement.
- [ ] Shortlist in-country hosting options with Kubernetes or VM HA.

**Tech track**
- [ ] Gradle multi-project build in Kotlin: `app` plus module packages under Spring Modulith, ktlint, detekt, JUnit 5, Testcontainers (Postgres, Keycloak, Redpanda), jqwik (property tests), ArchUnit.
- [ ] Flyway baseline: roles (`migrator` and `app`, with `REVOKE`s), `pg_partman`, UUIDv7 function.
- [ ] Local stack in Docker Compose: Postgres, PgBouncer, Keycloak, Redis, Vault, Grafana/Loki/Tempo/Prometheus.
- [ ] CI: build, test, Modulith verification, dependency-check, image build and sign, SBOM.
- [ ] IaC skeleton (Terraform/Ansible), and Helm chart stubs for the single `core` image.
- [ ] ADRs: stack, money representation, modular monolith and extraction triggers, outbox, provider port, partitioning and IDs.

**Exit:** CI is green on an empty modular app, with observability wired end to end.

### Phase 1: Ledger and escrow core (weeks 3–5)

```
com.<org>.escrow
  shared/        Money (value class), ids, clock, errors
  identity/      user profile, Keycloak mapping, KYC level
  agreements/    create/accept/amend, terms versioning, payout destination lock
  escrow/        state machine, transition service, timers
  ledger/        post(), balances (running + snapshot), invariants (SQL triggers)
  audit/         per-entity hash chain, Merkle anchoring job
  payments/      intents, provider port, router, adapters, webhook inbox
  recon/         statement import, matching, exceptions, reports
  risk/          rules, alerts, limits
  notify/        Telegram, SMS, email
  ops/           admin API, maker-checker, system flags, kill switch
```

- [ ] Build `Money`, the jOOQ codegen and the ledger `post()`, plus the DB triggers and constraints.
- [ ] Implement both balance strategies (running vs. snapshot + delta), with a snapshot job.
- [ ] Write the state machine plus `transition()`, with locking, the version check, audit and outbox in one transaction.
- [ ] Add timers using `SKIP LOCKED`.
- [ ] Add the per-entity audit chain and the Merkle anchor job.
- [ ] Write property tests (jqwik): random event sequences keep every invariant, and Σ assets equals Σ liabilities plus equity.

**Exit:** the full lifecycle runs on `SimulatedProvider` with the invariants proven.

### Phase 2: Payments orchestration (weeks 6–8)

- [ ] Write the provider port and capability model, and the router (capability → health → limits → cost).
- [ ] Build `SimulatedProvider`, with latency, failure, timeout and *succeeded-but-timed-out* modes.
- [ ] Build `ManualOperatorProvider` (Tier D).
- [ ] Build the payout worker. It sets `SUBMITTED` before the call, maps every exception and timeout to `UNKNOWN`, and wraps provider calls in Resilience4j (circuit breaker, bulkhead, rate limiter).
- [ ] Build the `UNKNOWN` resolver. It only looks up, never resubmits, and escalates.
- [ ] Build the webhook inbox pipeline and API idempotency keys.
- [ ] Add the Chapa and/or Telebirr adapters once sandbox credentials exist.

**Exit:** the fault-injection suite passes.

### Phase 3: Reconciliation and risk (weeks 9–10)

- [ ] Build statement import per settlement account, the matcher, the exceptions queue, and the daily report.
- [ ] Add the global liability aggregate and the auto-pause.
- [ ] Add the risk rules v1 and the alert queue.

**Exit:** a month of seeded simulated activity reconciles with zero unexplained differences. The queues can be worked through the domain services; the operator UI comes in Phase 4.

### Phase 4: Identity, APIs and user interfaces (weeks 11–14)

- [ ] Set up Keycloak: customer phone OTP, operator WebAuthn/TOTP MFA, and roles in Spring Security.
- [ ] Write the OpenAPI contracts (`core-api`, `admin-api`, `device-api`), plus generated server interfaces and clients, the lint and breaking-change gates, and Swagger UI on non-production profiles (§4.4).
- [ ] Build the customer `core-api` v1, with rate limiting and OTP throttling.
- [ ] Build the `admin-api` as a separate deployable: queues, maker-checker, kill switch, limits, device health and Verify.ET lookup.
- [ ] Build the back-office React app (Refine) on the `admin-api` client: queues (`UNKNOWN`, deposit review, disputes, risk, exceptions), maker-checker and the kill switch.
- [ ] Build the Next.js PWA in Amharic and English: create, accept, fund, track, confirm, dispute.
- [ ] Build the Telegram bot and Mini App: notifications and step-up confirmation for release.

**Exit:** two operators clear every queue type through the console with maker-checker enforced, and non-technical testers complete the main flow and the dispute flow on low-end Android phones.

### Phase 5: Scale and hardening (weeks 15–16, then gated)

- [ ] Deploy to a production-shaped staging environment (k3s or VMs with Patroni) with 2+ API nodes, 2+ workers, a sync standby and a replica.
- [ ] Run **k6 load tests** to the §2 targets. Profile, then fix hot paths and lock waits (`pg_stat_statements`, `pg_locks`).
- [ ] Chaos drills: kill the primary (failover within RTO), kill workers mid-payout, cut provider egress, wipe Redis.
- [ ] Restore drill (PITR), kill-switch drill, external penetration test.
- [ ] Write the runbooks and set up on-call alerts tied to SLOs.
- [ ] Do an internal real-money dry run (≤100 ETB, your own funds) once G0–G2 pass.
- [ ] Start the prototype pilot: 3–10 users with caps. Then ramp in cohorts (50 → 500 → 5,000), gated on reconciliation staying clean and manual-queue volume staying manageable.

**Exit:** G0–G4 are signed off.

> Realistic timeline: about 16 weeks to a production-grade technical pilot with one developer, or about 10–12 with two. Real money depends on G0–G2, not on code.

### Phase 6: Native mobile apps (after the pilot, gated)

- [ ] Build the Android app in Kotlin + Jetpack Compose on the generated Kotlin client. Tokens live in Keystore/StrongBox, and Play Integrity is verified server-side.
- [ ] Build the iOS app in Swift + SwiftUI on the generated Swift client. Tokens live in Keychain/Secure Enclave, and App Attest is verified server-side.

**Gate:** the PWA has run with real users and mobile is justified by usage. Both apps cover the PWA flows and share only the `core-api` contract.

---

## 10. Test plan

| Category | Cases |
|---|---|
| Ledger properties | Random event sequences keep every invariant. `UPDATE`/`DELETE` fails at the DB. An unbalanced transaction fails at commit. Snapshot + delta equals the full recomputation. |
| Concurrency | 50 parallel releases on one escrow produce 1 intent. A release racing a dispute leaves one winner. N workers produce no double-claim. |
| Fault injection | Provider success then timeout gives `UNKNOWN`, with no resubmit. The worker is killed after `SUBMITTED`, and the system recovers. The DB commit fails after provider success, and the resolver posts the missing entries. Outbox relay crash produces no lost and no duplicated effects. |
| Webhooks | Bad signature, replay, out-of-order delivery, a webhook arriving before the intent commits, and a webhook the lookup contradicts |
| Deposits | Exact match, under- and over-payment, unknown sender, duplicates, two buyers sending the same amount |
| Reconciliation | Missing evidence, a statement shortfall (auto-pause), unallocated receipts |
| Scale | Sustained and peak load to the §2 targets. Lock-wait and p99 budgets. Partition rollover under load. Replica lag stays within budget. |
| Resilience | Primary failover, Redis loss, broker loss, provider outage (circuit opens, router fails over) |
| Security | Operator without MFA is blocked. A single operator cannot complete maker-checker. Post-acceptance beneficiary change is blocked. OTP brute-force is throttled. Module-boundary violations fail CI. |

---

## 11. Open questions for week 1

1. Which entity will legally hold participant funds, and under which licence?
2. Which aggregators support **wallet** payouts, and what are their rate limits and per-account caps?
3. Can aggregator balances or merchant wallets hold funds for weeks? Can you get multiple settlement accounts?
4. What are the data residency requirements under PDPP 1321/2024 and NBE rules? Which in-country hosts offer HA Postgres or Kubernetes?
5. What KYC tiers apply, and is Fayda eKYC available to you?
6. What are the AML reporting obligations (Financial Intelligence Service) at your licence category?

---

## References

- Telebirr developer portal: https://developer.ethiotelecom.et/user/home
- Chapa Transfers API (documented for bank accounts; ask Chapa about wallets): https://developer.chapa.co/docs/transfers
- dLocal Ethiopia payouts (wallet transfers): https://docs.dlocal.com/docs/ethiopia-payouts-v3
- NBE payment system directives: https://nbe.gov.et/directives/poyment-system/
- NBE PSO licensing guide: https://nbe.gov.et/files/a-complete-guide-on-payment-system-operator-license-process/
- PDPP No. 1321/2024, analysis: https://cipit.org/?p=3121
- ArifPay NBE licence (news): https://www.thereporterethiopia.com/article/central-bank-grants-arifpay-first-fintech-license
- Spring Modulith (module verification, event publication registry): https://docs.spring.io/spring-modulith/reference/
- Verify.ET API (reference verification): https://verify.et/docs/api; Verify Checkout: https://checkout.verify.et/docs
