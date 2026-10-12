# Ethiopia Escrow Platform: Reviewed Plan and Implementation Plan

Status: draft v2 (supersedes the original NestJS/USSD plan)
Target: a controlled pilot with 3–10 users. It runs on simulated money until the legal and provider gates pass.

---

## 1. Verdict on the original plan

The original plan's core ideas hold up: a double-entry ledger, an explicit state machine, `UNKNOWN` treated as a hold and never as a retry, a transactional outbox, and legal gates. The rest has five problems:

| # | Problem | Why it matters |
|---|---------|----------------|
| 1 | **The plan relies on unattended USSD payouts and also promises that PINs are never stored.** Those two things can't both be true. | Every USSD payout needs the wallet PIN. An unattended device must therefore hold the PIN, so you end up with a hot wallet sitting on a phone. Android's `sendUssdRequest` handles single-step USSD only. Multi-step menus need Accessibility-service automation, which is brittle and likely breaks Telebirr's terms. |
| 2 | **Licensed aggregators are not considered.** | Chapa, ArifPay and SantimPay already collect payments from Telebirr, CBE Birr, M-Pesa and banks under NBE licences, and some offer payouts. That path is far more realistic than negotiating with Ethio telecom directly or automating a handset. |
| 3 | **Deposit attribution is not solved.** | A P2P Telebirr transfer has no reliable reference field. Matching on amount and sender phone is ambiguous when two buyers send the same amount. |
| 4 | **Data residency is not considered.** | Personal Data Protection Proclamation No. 1321/2024 is reported to require local storage of personal data collected in Ethiopia, and NBE rules may add more. An Oracle Cloud region outside Ethiopia may not be allowed. |
| 5 | **The infrastructure is too heavy for 10 users** (Redis + BullMQ + outbox + Next.js + NestJS). | Running Redis next to Postgres as a durable source of truth means two systems to keep consistent. A Postgres-backed queue is enough. |

The plan also has these smaller gaps:

- The ledger example never moves the liability from the buyer to the seller on release. It has no fee account and no in-transit account.
- The state machine has no `CANCELLED`, no `REFUND_UNKNOWN`, no handling of partial or over-payment, and no default action when the inspection deadline passes.
- There is no plan for user-facing channels. In Ethiopia, much small P2P commerce happens on Telegram, so Telegram is the obvious channel.
- An 8-week schedule that ends in real money is not credible while the licensing answers are unknown. The plan should separate the technical pilot from the real-money pilot.

---

## 2. Backend stack decision

### Comparison for this specific system

The system is a solo-built ledger with heavy transactions and an operator console, and it serves fewer than 10 users at first.

| Criterion | **Django** (+ Django Ninja) | **Spring Boot** (Kotlin) | **NestJS** | **FastAPI** |
|---|---|---|---|---|
| Transactions and row locking | `transaction.atomic`, `select_for_update(skip_locked=)`: first-class | JPA `@Lock(PESSIMISTIC_WRITE)`: first-class | Prisma has no `FOR UPDATE` (raw SQL needed); TypeORM works but has a history of bugs | SQLAlchemy: excellent, but you wire it up yourself |
| Money types | `Decimal` / int: fine | `BigDecimal` / Long: fine | JS `number` is a hazard; needs discipline (bigint/int only) | fine |
| Auth, MFA, RBAC, CSRF, sessions | Built in, plus `django-otp`; secure defaults | Spring Security: strongest, but complex and easy to misconfigure | Assemble from Passport and libraries | Assemble everything yourself |
| Operator console | **Django Admin for free** (locked down; see §6) | Build it | Build it | Build it |
| Migrations | Built in, reliable | Flyway | Prisma / TypeORM | Alembic |
| Durable background jobs on Postgres | Procrastinate or django-q2 | JobRunr / db-scheduler | pg-boss / graphile-worker | Procrastinate |
| Speed for a solo developer | **Fastest** | Slowest | Medium | Medium (glue code) |
| Supply-chain surface | Small | Small | **Largest** (npm) | Small |
| Credibility with banks and auditors later | Good | **Best** (Ethiopian banks run Java/SOAP stacks) | OK | OK |

### On "Spring is more secure"

That is mostly a myth. Vulnerabilities in a system like this come from design mistakes: missing locks, retrying an `UNKNOWN`, editable ledger rows, weak operator access. The framework rarely causes them. Spring Security is powerful, but it is the configuration most often gotten wrong. Django's secure defaults (CSRF, ORM parameterisation, password hashing, clickjacking headers, `check --deploy`) leave you less to get wrong.

### Recommendation

**Django 5.x + Django Ninja (typed REST) + PostgreSQL 16 + Procrastinate (Postgres job queue).**

- Django Admin, locked down, is the operator console. That saves about 1–2 weeks.
- Use one language and one database, and no Redis.
- Run type checks with mypy and django-stubs.

Alternatives:

- **Spring Boot (Kotlin)** is the right choice only if you already know it well, or a partner bank requires a JVM stack. Plan for about 30–50% more build time.
- **NestJS** is acceptable only if TypeScript is much stronger for you than Python. If you choose it, use Kysely or raw SQL instead of Prisma, keep money as integer centimes stored as `bigint`, and still plan to build an admin console.
- **FastAPI** is not recommended here. You would rebuild what Django gives you, and that rebuilt code is where the security bugs would be.

### Other stack choices

| Layer | Choice |
|---|---|
| Buyer/seller UI | Mobile-first server-rendered pages: Django templates + HTMX. Add a Telegram bot for notifications and confirmations, and possibly a Telegram Mini App later. Drop Next.js for the pilot. |
| Jobs | Procrastinate on the same Postgres. Workers claim jobs with `SKIP LOCKED`. Jobs survive restarts by construction. |
| Hosting | Docker Compose on a single VM. **Location to be confirmed against PDPP and NBE residency rules.** Ethiopian hosting options include Ethio telecom's data centre and local cloud providers. |
| Edge | Cloudflare. Put the admin behind Cloudflare Access (SSO + device posture), on its own hostname. |
| Backups | pgBackRest with WAL archiving to object storage, plus a monthly restore test |
| Observability | Structured JSON logs, Sentry (self-hosted if residency requires it), Uptime Kuma, and a daily reconciliation email |

---

## 3. Payment integration strategy (revised)

Rank the options by how realistic and how safe they are, and pursue the top two in parallel.

| Tier | Route | Deposits | Payouts | Action |
|---|---|---|---|---|
| **A** | **Licensed aggregator** (Chapa, ArifPay, SantimPay; possibly dLocal for wallet payouts) | Hosted checkout with *your* order reference, plus a signed webhook. This solves attribution. | Chapa's documented Transfer API sends to bank accounts. Ask each aggregator whether it supports wallet payouts. | **Contact them in week 1.** This is the most likely pilot path. Funds are held in the aggregator balance or a partner bank account. |
| **B** | **Telebirr official merchant API** (C2B checkout, B2C, or the disbursement API) | Merchant checkout with an order ID | B2C or disbursement, if granted under contract | Apply in parallel. Requires a registered business. |
| **C** | **Bank escrow/trust account** with a partner bank, holding the money in custody | Bank transfer with a reference | Bank transfer | This is the long-term answer to "who legally holds the funds". |
| **D** | **Operator-assisted manual payout.** An operator sends the money on their own phone and records the reference, with two-person approval. | Not applicable | Manual. Fine for 10 users. | **Fallback for the pilot.** No PIN ever touches the system. |
| ~~E~~ | Unattended USSD or modem automation | — | — | **Deprioritised.** Revisit only with written provider permission and an HSM-like answer for PIN custody. |

The system code does not change between tiers, because every tier sits behind the `PaymentProvider` port. Tier D is simply a provider that creates a task for an operator instead of making an API call.

### Deposit attribution, in order of preference

1. **Provider checkout with the order reference embedded.** The provider's webhook returns that reference, and the system then confirms it with a status query.
2. **Bank transfer reference:** a unique escrow code that the buyer types into the narration field.
3. **Unique-amount jitter (only if 1 and 2 are unavailable):** the requested amount carries a unique centime suffix, such as 5,000.37 ETB. Match on amount, sender MSISDN and time window, then have an operator confirm.

**SMS receipts never fund an escrow on their own.** SMS can be spoofed and forwarded. An SMS is a *hint* that triggers a lookup; it is not *evidence*.

---

## 4. Domain model

### 4.1 Escrow state machine (revised)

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

- **When the inspection deadline passes, funds release to the seller** unless the buyer opened a dispute. This default must be written into the participant terms.
- **Every transition is a single function** that runs inside one DB transaction. It takes `SELECT … FOR UPDATE` on the escrow row, validates the transition, writes the state, writes the audit event, and writes the outbox job. No other code path writes `escrows.state`.
- Disputes can be opened only before release has been submitted.

### 4.2 Ledger accounts and postings

Every account is denominated in ETB, and all amounts are stored as integer centimes (`BIGINT`).

| Account | Type |
|---|---|
| `asset:provider:{provider}` | Asset: money held at the aggregator, wallet or bank |
| `asset:in_transit:{provider}` | Asset: payouts submitted but not yet confirmed |
| `liability:escrow:{escrow_id}:buyer` | Liability: funds held for the buyer |
| `liability:escrow:{escrow_id}:seller` | Liability: funds released and owed to the seller |
| `liability:unallocated_receipts` | Liability: money received but not yet matched |
| `revenue:fees` | Revenue |
| `expense:provider_fees` | Expense |

Example: a 5,000 ETB escrow with a 1% platform fee paid by the seller.

| Event | Debit | Credit | Amount |
|---|---|---|---|
| Deposit verified | asset:provider | liability:escrow:buyer | 5,000.00 |
| Release authorised | liability:escrow:buyer | liability:escrow:seller | 4,950.00 |
|  | liability:escrow:buyer | revenue:fees | 50.00 |
| Payout submitted | liability:escrow:seller | asset:in_transit | 4,950.00 |
| Payout confirmed | asset:in_transit | asset:provider | 4,950.00 |
| Provider charged a fee | expense:provider_fees | asset:provider | x |

Money in `asset:in_transit` shows up on the balance sheet, so a `PAYOUT_UNKNOWN` amount stays visible. It is neither "paid" nor "available".

### 4.3 Invariants enforced *in the database*, not just in code

1. **Each transaction balances.** A `DEFERRABLE INITIALLY DEFERRED` constraint trigger on `ledger_entries` checks that `SUM(debit) = SUM(credit)` per `ledger_txn_id` at commit.
2. **Ledger entries are append-only.** The app DB role is `REVOKE UPDATE, DELETE ON ledger_entries, ledger_transactions, audit_events`. Errors are corrected only with compensating transactions.
3. **One payout per escrow.** `UNIQUE (escrow_id, kind)` on `payout_intents` where `kind ∈ {RELEASE, REFUND}`, with a partial index that excludes `CANCELLED_SAFE`.
4. **External references are unique.** `UNIQUE (provider, provider_reference)` on `provider_transactions`.
5. **No escrow balance goes negative.** Check `CHECK` on derived balance rows, or check with a lock before posting.
6. **The audit trail is tamper-evident.** `audit_events.hash = sha256(prev_hash || row)`, and a nightly job verifies the chain.
7. **Money fields are integers.** `amount BIGINT CHECK (amount > 0)`, `currency CHAR(3) CHECK (currency = 'ETB')`.

---

## 5. Schema (core tables)

```
users(id, phone, telegram_id, full_name, kyc_level, fayda_id_hash, role, mfa_enabled, created_at)
agreements(id, buyer_id, seller_id, amount, currency, fee_bps, fee_payer, description,
           delivery_deadline, inspection_hours, terms_version, buyer_accepted_at, seller_accepted_at)
escrows(id, agreement_id UNIQUE, state, version, funded_at, released_at, updated_at)
escrow_transitions(id, escrow_id, from_state, to_state, actor_id, reason, created_at)    -- append-only
payment_intents(id, escrow_id, direction[IN|OUT], kind, amount, provider, idempotency_key UNIQUE,
                status[PENDING|SUBMITTED|SUCCEEDED|FAILED|UNKNOWN|CANCELLED_SAFE],
                approved_by, second_approved_by, created_at)
provider_transactions(id, payment_intent_id, provider, provider_reference, status,
                      raw_response_redacted JSONB, received_at, UNIQUE(provider, provider_reference))
webhook_inbox(id, provider, signature_valid, payload JSONB, dedupe_key UNIQUE, processed_at)
ledger_accounts(id, code UNIQUE, type, currency)
ledger_transactions(id, escrow_id, kind, payment_intent_id, created_at)
ledger_entries(id, ledger_txn_id, account_id, debit BIGINT, credit BIGINT,
               CHECK ((debit > 0) <> (credit > 0)))
api_idempotency_keys(key, user_id, request_hash, response JSONB, created_at, PRIMARY KEY(user_id, key))
reconciliation_runs(id, provider, period_start, period_end, statement_file_sha256,
                    opening_balance, closing_balance, status)
reconciliation_exceptions(id, run_id, kind, ref, amount, status, resolved_by, resolution_note)
audit_events(id, actor_id, action, entity, entity_id, before JSONB, after JSONB,
             correlation_id, ip, prev_hash, hash, created_at)                            -- append-only
system_flags(key PRIMARY KEY, value, updated_by, updated_at)                            -- e.g. payouts_paused
```

---

## 6. Security controls (pilot-sized)

| Area | Control |
|---|---|
| Operator access | The admin runs on a separate hostname behind Cloudflare Access, with Django `django-otp` TOTP on top and an IP allowlist where possible. Ledger, transition and audit models are **read-only in the admin**. Every financial action is a custom admin action that calls a domain service. |
| Maker-checker | Exception payouts, manual (Tier D) payouts, `UNKNOWN → retry`, beneficiary changes and policy changes each need **two different operators**. The DB records `approved_by` and `second_approved_by`, with a `CHECK` that they differ. |
| Limits | Per-escrow maximum (e.g. 10,000 ETB in the pilot), per-user daily maximum, global outstanding-liability cap, and a payout velocity limit. All values live in `system_flags`. |
| Kill switch | `payouts_paused` is checked inside the payout worker's transaction. Reconciliation sets it automatically on a balance shortfall. |
| Beneficiary integrity | The payout destination is locked when the seller accepts the agreement. Changing it re-runs acceptance and triggers a cooling-off delay. |
| Webhooks | Each webhook's signature is verified, the raw payload goes to `webhook_inbox`, duplicates are rejected by `dedupe_key`, and the system **always confirms the result with a status query** before posting to the ledger. |
| Secrets | Secrets live in env files or Docker secrets, root-owned with mode 600. Rotate them quarterly. The system never stores a wallet PIN. |
| User authentication | Phone OTP via an SMS aggregator or the Telegram login widget. Use step-up OTP for release confirmation. |
| Data | Collect minimal PII and hash Fayda IDs. Encrypt sensitive columns with `pgcrypto` or app-level encryption. Retention follows the PDPP and NBE recordkeeping rules. |
| Supply chain | Pin dependencies (`uv.lock`), use Dependabot, and run `pip-audit` in CI. |

---

## 7. Launch gates

| Gate | Pass condition | Owner |
|---|---|---|
| **G0 Legal** | Written opinion from Ethiopian counsel covering the activity classification under the NBE payment directives (including ONPS/10/2025), whether a licence or licensed partner is required, the PDPP data residency position, and KYC/AML obligations | Founder + counsel |
| **G1 Custody** | A named legal entity holds the funds in an account that is permitted for third-party funds: aggregator balance, merchant wallet or bank escrow account | Founder |
| **G2 Provider** | A signed agreement or written approval for the exact deposit and payout flows, with sandbox and production credentials, or Tier D formally accepted | Founder |
| **G3 Technical** | Every test in §9 passes, a restore drill is done, and a kill-switch drill is done | Developer |
| **G4 Operational** | Signed participant terms, a dispute SOP, an `UNKNOWN`-handling runbook, a support contact, and two trained operators | Founder |

**No participant money moves before G0–G4.** The technical pilot (Phases 1–4) runs on the `SimulatedProvider`.

---

## 8. Phased implementation plan

The plan assumes one developer working full-time. Business tracks (legal, provider) run in parallel from day 1.

### Phase 0: Discovery and setup (week 1)

**Business track**
- [ ] Book Ethiopian fintech counsel and send them the question list from G0.
- [ ] Email Chapa, ArifPay and SantimPay with: escrow use case; hold funds; wallet and bank payouts; webhook signing; sandbox; fees; KYC requirements.
- [ ] Apply on the Telebirr developer portal. Ask about B2C or disbursement eligibility.
- [ ] Find out what hosting options are compliant (in-country vs. Oracle region).

**Tech track**
- [ ] Repo skeleton: `uv`, Django 5, Django Ninja, Procrastinate, `ruff`, `mypy` + django-stubs, `pytest`, `pytest-django`, `hypothesis`.
- [ ] Docker Compose (`web`, `worker`, `postgres:16`, `caddy` or Cloudflare tunnel) with two DB roles: `app` (restricted) and `migrator` (owner).
- [ ] CI pipeline: lint, typecheck, tests against real Postgres (no SQLite), `pip-audit`, and `manage.py check --deploy`.
- [ ] ADR-001 (stack), ADR-002 (money as integer centimes), ADR-003 (provider port).

**Exit:** CI is green on an empty app and every vendor and counsel enquiry has been sent.

### Phase 1: Ledger and escrow core (weeks 2–3)

Django apps:

```
escrow/
  core/         # money type, ids, clock, errors
  accounts/     # users, auth, OTP, roles
  ledger/       # accounts, post(), balance(), invariants (SQL triggers in migrations)
  agreements/   # create/accept/amend
  escrows/      # state machine + transition services
  audit/        # hash-chained audit_events
  payments/     # intents, provider port, adapters, webhook inbox
  recon/        # statement import, matching, exceptions, daily report
  ops/          # admin site, maker-checker, system_flags, kill switch
  notify/       # Telegram bot, SMS
```

Tasks:

- [ ] Write the `Money` value object (int centimes plus currency), with no float anywhere. Add a lint rule that bans `float` in `ledger` and `payments`.
- [ ] Write `ledger.post(txn_kind, escrow, lines)`. It validates the lines, inserts them atomically, and lets the deferred trigger enforce balance.
- [ ] Add the DB migrations: the balance trigger, the `REVOKE`s, the unique constraints, and the `CHECK`s.
- [ ] Build the state machine as a transition table plus `transition(escrow_id, event, actor)`, using `select_for_update` and the audit and outbox writes inside the same transaction.
- [ ] Build agreements: both-party acceptance and a `terms_version` snapshot.
- [ ] Add the hash-chained audit and the nightly verifier.
- [ ] Write property tests (Hypothesis). For random sequences of events, every ledger transaction balances, no balance goes negative, and the sum of liabilities equals the sum of assets.

**Exit:** the full lifecycle runs in tests with simulated deposits and payouts, and every invariant holds under property tests.

### Phase 2: Payment orchestration (weeks 4–5)

- [ ] Define the provider port:
  ```python
  class PaymentProvider(Protocol):
      capabilities: Capabilities                     # deposit_checkout, deposit_lookup, payout, payout_lookup, statement
      def create_deposit(self, intent) -> DepositInstructions: ...
      def verify_deposit(self, ref) -> ProviderResult: ...
      def submit_payout(self, intent) -> ProviderResult: ...      # SUCCEEDED | FAILED | PENDING | UNKNOWN
      def lookup(self, ref) -> ProviderResult: ...
      def parse_webhook(self, headers, body) -> WebhookEvent: ...  # raises on bad signature
  ```
- [ ] Build `SimulatedProvider`, with configurable latency, failure, timeout and *succeeded-but-timed-out* modes.
- [ ] Build `ManualOperatorProvider` (Tier D). `submit_payout` creates an operator task. The operator enters the provider reference and a screenshot hash, and a second operator approves.
- [ ] Build the payout worker. It claims the intent with `SKIP LOCKED`, sets `SUBMITTED` *before* calling the provider, and maps every exception and timeout to `UNKNOWN`, never to `FAILED`.
- [ ] Build the `UNKNOWN` resolver job. It polls `lookup()` with backoff and escalates to operators after N attempts. It **never resubmits**.
- [ ] Build the webhook endpoint: verify, store in the inbox, dedupe, enqueue, confirm by lookup, then post.
- [ ] Add API idempotency keys on every mutating endpoint.
- [ ] Add a Chapa or Telebirr adapter **once sandbox credentials arrive**. Do not block the phase on it.

**Exit:** the fault-injection suite (§9) passes against `SimulatedProvider`.

### Phase 3: Reconciliation and operations (week 6)

- [ ] Build the statement import (CSV/PDF from the provider or bank), keeping the file's SHA-256 for evidence.
- [ ] Build the matcher, which handles exact match, mismatch, missing, duplicate and unallocated receipts and implements the rules table in the original plan.
- [ ] Add the balance check `asset:provider` (statement) ≥ Σ open escrow liabilities. A failure auto-pauses payouts and alerts.
- [ ] Send the daily report (email plus Telegram to operators): opening, deposits, payouts, refunds, fees, closing, outstanding liabilities, in-transit, exceptions.
- [ ] Build the admin: queues for `UNKNOWN`, `DEPOSIT_REVIEW`, disputes and exceptions; maker-checker actions; the kill switch.

**Exit:** a seeded month of simulated activity reconciles to zero differences, and every injected discrepancy is caught.

### Phase 4: User-facing flows (week 7)

- [ ] Build the mobile-first pages (Django + HTMX), in Amharic and English: create an agreement, accept it, see deposit instructions, track status, confirm delivery, open a dispute.
- [ ] Build the Telegram bot: login, notifications at each transition, and a "confirm receipt" button with a step-up OTP.
- [ ] Generate receipts with the provider reference for each deposit, payout and refund.
- [ ] Add rate limiting (`django-ratelimit`), OTP throttling and account lockout.

**Exit:** a non-technical tester completes the create → fund → deliver → release flow and the dispute → refund flow on a phone.

### Phase 5: Hardening and pilot readiness (week 8, then gated)

- [ ] Do a restore drill: rebuild from pgBackRest onto a fresh VM and confirm the ledger and audit chain verify.
- [ ] Do a kill-switch drill, and a worker-crash drill run mid-payout.
- [ ] Run a security pass: `check --deploy`, OWASP ASVS L2 checklist for auth and session, dependency audit, and a review of admin permissions.
- [ ] Write the runbooks: the `UNKNOWN` payout, a deposit mismatch, a balance shortfall, a lost device or credential, and a compromised operator account.
- [ ] Run the internal real-money dry run with **your own funds**, 3–5 transactions at ≤100 ETB, and only after G0–G2.
- [ ] Start the pilot: 3–10 users, a 10,000 ETB per-escrow cap, daily reconciliation reviewed by a human, and a 4-week review point.

**Exit:** G0–G4 are all signed off.

> Realistic timeline: the technical build takes about 8 weeks. Real money starts when G0–G2 clear, which may take longer than the build. Don't compress the gates to match the code.

---

## 9. Test plan (required for G3)

| Category | Cases |
|---|---|
| Ledger properties | Random event sequences keep every invariant in §4.3. Direct `UPDATE`/`DELETE` on ledger tables fails at the DB level. An unbalanced insert fails at commit. |
| Concurrency | 50 parallel "release" calls on one escrow produce exactly 1 payout intent. A release racing a dispute leaves exactly one winner. Two workers produce no double-claim. |
| Fault injection | The provider times out after succeeding, giving `UNKNOWN` and no resubmit. The worker is killed after `SUBMITTED` and before the response; it recovers to `UNKNOWN` and the lookup resolves it. The DB commit fails after provider success; the resolver posts the missing entries. |
| Webhooks | Bad signature, a replay, out-of-order delivery, a webhook arriving before the intent commits, and a webhook that the lookup contradicts |
| Deposits | Exact match, underpayment, overpayment, unknown sender, duplicate receipt, two buyers sending the same amount |
| Reconciliation | Missing payout evidence, a statement short vs. liabilities (auto-pause), unallocated receipt |
| Security | Admin without MFA is blocked. A single operator cannot complete a maker-checker action. Beneficiary change after acceptance is blocked. OTP brute-force is throttled. |
| Recovery | Restore from backup; the audit chain verifies; outstanding jobs resume with no duplicates |

---

## 10. Open questions to resolve in week 1

1. Which entity will legally hold participant funds, and under which licence (yours, or a partner's)?
2. Does any aggregator support **wallet** payouts (Telebirr / M-Pesa / CBE Birr), or only bank payouts?
3. Can an aggregator balance or merchant wallet hold funds for days or weeks, or do they require prompt settlement?
4. What are the data residency requirements under PDPP 1321/2024 and NBE rules? Is a non-Ethiopian cloud region acceptable?
5. Which KYC tier is required for buyers and sellers at the pilot's limits? Is Fayda eKYC available to you?
6. Who are the two operators for maker-checker?

---

## References

- Telebirr developer portal: https://developer.ethiotelecom.et/user/home
- Chapa Transfers API (documented for bank accounts; ask Chapa about wallets): https://developer.chapa.co/docs/transfers
- NBE payment system directives: https://nbe.gov.et/directives/poyment-system/
- NBE PSO licensing guide: https://nbe.gov.et/files/a-complete-guide-on-payment-system-operator-license-process/
- Personal Data Protection Proclamation No. 1321/2024, analysis: https://cipit.org/?p=3121
- ArifPay NBE licence (news): https://www.thereporterethiopia.com/article/central-bank-grants-arifpay-first-fintech-license
- dLocal Ethiopia payouts (wallet transfers): https://docs.dlocal.com/docs/ethiopia-payouts-v3
