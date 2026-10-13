# Implementation Roadmap

This is the ordered, PR-sized build plan. Each item is one pull request: it is branched from the latest `main`, merges with green CI, and ticks its box here in the same PR.

The design behind it lives in [`IMPLEMENTATION_PLAN.md`](IMPLEMENTATION_PLAN.md), [`DEVICE_GATEWAY_PLAN.md`](DEVICE_GATEWAY_PLAN.md) and [`VERIFY_ET_PLAN.md`](VERIFY_ET_PLAN.md).

## How work moves

1. The **next unticked, unblocked item** is always the one in progress.
2. When its PR merges, the next item starts from the new `main` with no further prompt. Items marked ⛔ need an input from the owner first, so they are skipped until that input arrives; the next unblocked item proceeds instead.
3. A PR is done when:
   - CI is green
   - its acceptance criteria are met and tested
   - this file is updated
4. Branch names, commit style and authorship follow [`CONTRIBUTING.md`](../CONTRIBUTING.md). In feature PRs, implementation and test commits are authored by the owner's GitHub identity. Build, CI and docs commits are authored by Claude. Commits carry no `Co-Authored-By` trailer.

Legend: ✅ merged · 🔨 in progress · ⬜ not started · ⛔ blocked on owner input

---

## Phase 0: Foundations ✅

| # | PR | Status |
|---|---|---|
| 0.1 | `chore: repository foundation and contribution workflow` | ✅ robavelii/escrow#1 |
| 0.2 | `docs: native clients and fail-closed boot integrity gate` | ✅ robavelii/escrow#2 |
| 0.3 | `feat(backend): Kotlin Spring Boot foundation, Money, UUIDv7` | ✅ robavelii/escrow#3 |
| 0.4 | `feat(ussd-manager): native app with fail-closed integrity gate` | ✅ robavelii/escrow#4 |
| 0.5 | `security: remove default database credentials` | ✅ robavelii/escrow#5 |

## Phase 1: Ledger and escrow core (backend) ✅

| # | PR | Acceptance criteria | Status |
|---|---|---|---|
| 1.1 | `feat(ledger): double-entry ledger with database-enforced invariants` | Accounts, transactions and entries. The **database** rejects unbalanced or single-entry transactions at commit, and rejects any UPDATE, DELETE or TRUNCATE. Postings are idempotent by key, and a replay with different contents is rejected. Concurrent posts with the same key produce exactly one transaction. | ✅ robavelii/escrow#7 |
| 1.2 | `feat(ledger): account balances with snapshots for high-volume accounts` | Per-escrow accounts keep a running balance under row lock. High-volume accounts compute snapshot + delta. A snapshot job runs. A test proves snapshot + delta equals a full recomputation. | ✅ robavelii/escrow#8 |
| 1.3 | `feat(audit): tamper-evident per-entity audit trail` | Append-only `audit_events` with a hash chain per entity, a verifier that detects edits, deletes and reordering, and an hourly Merkle root | ✅ robavelii/escrow#9 |
| 1.4 | `feat(escrow): agreements and escrow state machine` | Agreement create/accept with a terms snapshot and a locked payout destination. A single `transition()` that runs in one transaction: lock, version check, ledger postings, audit event, outbox event. Illegal transitions are rejected. 50 concurrent releases produce 1 winner. | ✅ robavelii/escrow#10 |
| 1.5 | `feat(escrow): deadline timers` | Deposit and inspection timers are stored as rows and claimed with `SKIP LOCKED`. A timer racing a dispute leaves exactly one outcome. | ✅ robavelii/escrow#11 |
| 1.6 | `test(ledger): property-based invariant tests` | jqwik runs random event sequences. Every invariant in IMPLEMENTATION_PLAN §5.3 holds. | ✅ robavelii/escrow#12 |

## Phase 2: Payment orchestration (backend)

| # | PR | Acceptance criteria | Status |
|---|---|---|---|
| 2.1 | `feat(payments): payment intents, provider port, simulated provider` | A `PaymentProvider` port with capabilities. `SimulatedProvider` with success, failure, timeout and *succeeded-but-timed-out* modes. | ✅ robavelii/escrow#13 |
| 2.2 | `feat(payments): payout worker and UNKNOWN resolver` | `SUBMITTED` is committed before the provider call. Any timeout or error leads to `UNKNOWN`. The resolver only looks up and never resubmits. A crash after `SUBMITTED` recovers without a duplicate. | ✅ robavelii/escrow#16 |
| 2.3 | `feat(payments): event inbox and API idempotency keys` | Deduplicated inbox for provider and device events. `Idempotency-Key` on every mutating endpoint. | 🔨 next |
| 2.4 | `feat(ops): limits, kill switch and maker-checker` | Per-escrow, daily and global limits. `payouts_paused` is checked inside the payout transaction. Two-person approval is enforced by the database. | ⬜ |
| 2.5 | `feat(payments): Verify.ET client and reference-verification port` | A `ReferenceVerifier` port, kept separate from `PaymentProvider` because it moves no money. A `VerifyEtClient` with a scoped key read from `VERIFY_ET_API_KEY` (no default, never logged), `Idempotency-Key` = claim ID, `waitMs` plus a status poller, and Resilience4j. Every error code maps to "not yet verified", never to success. A `verify_et_enabled` kill switch. WireMock contract tests built from synthetic fixtures. See VERIFY_ET_PLAN §3. | ⬜ |
| 2.6 | `feat(payments): deposit-by-reference funding` | `deposit_claims` with `UNIQUE (provider, reference)`. The matcher enforces every check in VERIFY_ET_PLAN §4: receiver is our wallet, exact amount, receipt time after `AWAITING_DEPOSIT`, first use, escrow still awaiting. Verify-only funding is allowed up to `verify_only_cap`, and above it goes to `DEPOSIT_REVIEW`. Unresolved after 30 min → review. 20 concurrent claims of one reference produce one `FUNDED`. A jqwik property test shows no response sequence double-funds. | ⬜ |
| 2.7 | `test(payments): Verify.ET live smoke check` | A tagged test, excluded from CI, verifies one real low-value Telebirr transfer between team wallets end to end. Records whether `receiverAccount` comes back masked, and the observed rate-limit headers. | ⛔ needs a Verify.ET API key in the secret store and a registered escrow wallet (see below) |

## Phase 3: Device gateway (Telebirr USSD Manager)

| # | PR | Acceptance criteria | Status |
|---|---|---|---|
| 3.1 | `feat(devices): device enrolment and remote attestation` | The backend verifies the attestation chain against Google's root and revocation list, the nonce, `deviceLocked`, the boot state, the patch level and the signing digest. It issues a 15-minute integrity ticket and quarantines the device on failure. | ⬜ |
| 3.2 | `feat(ussd-manager): enrolment and signed command channel` | Keystore device key, pinned TLS, signed long-poll, ticket refresh, and a local journal with crash recovery that never re-executes a command | ⬜ |
| 3.3 | `feat(ussd-manager): Telebirr SMS ingest and parser` | The parser is driven by redacted real fixtures, with a sender-ID filter and inbox re-scan | ⛔ needs 10+ redacted credit, debit and balance SMS samples |
| 3.4 | `feat(ussd-manager): USSD executor and menu scripts` | The Accessibility-driven `*127#` flow comes from a versioned JSON menu script and aborts on any unexpected prompt. The PIN never leaves the vault. | ⛔ needs recorded `*127#` menu screens, phone model and Android version |
| 3.5 | `feat(payments): device gateway provider and deposit matcher` | Unique-amount matching. Funding requires an SMS plus a balance delta. A verified Verify.ET reference plus a balance delta also funds, at any amount. Payout evidence is classified as SUCCEEDED, FAILED or UNKNOWN. | ⬜ (after 3.3 and 3.4) |
| 3.6 | `feat(recon): continuous wallet reconciliation and auto-pause` | Wallet balance is compared with the ledger every 15 minutes and after each payout. A mismatch pauses payouts and verify-only funding, and raises an alert. | ⬜ |
| 3.7 | `feat(payments): Verify.ET payout evidence` | A debit-SMS transaction ID is verified through Verify.ET (amount, receiver = locked payout destination) before SUCCEEDED. The `UNKNOWN` resolver verifies any late transaction ID, still never re-dials, and never treats a missing receipt as non-execution. See VERIFY_ET_PLAN §5. | ⬜ (after 3.5) |

## Phase 4: Identity, API and user interfaces

| # | PR | Acceptance criteria | Status |
|---|---|---|---|
| 4.1 | `feat(identity): Keycloak OIDC and roles` | Customer phone OTP, operator MFA, and roles enforced in Spring Security | ⬜ |
| 4.2 | `feat(api): agreements and escrow REST API` | OpenAPI-first, generated clients, rate limits | ⬜ |
| 4.3 | `feat(backoffice): operator console` | Queues for `UNKNOWN`, deposit review, disputes and exceptions. Maker-checker. Kill switch. Device health. A transaction-ID lookup through Verify.ET for manual payouts and `UNKNOWN` review. | ⬜ |
| 4.4 | `feat(web): customer web app and Telegram bot` | Create → fund (pay, then paste the Telebirr transaction number) → confirm → release, and dispute → refund, on a phone. Only the extracted reference leaves the backend, never the pasted SMS. | ⬜ |
| 4.5 | `feat(payments): Verify Checkout hosted deposit adapter` | Optional. Decide after 2.6 has run with real users. One Checkout deposit per attempt, keyed `{intent_id}:{attempt}`. Signed webhooks go into the inbox and are always confirmed with `GET /v1/deposits/{id}`. The VERIFY_ET_PLAN §4 checks are re-run before `FUNDED`. See VERIFY_ET_PLAN §6. | ⬜ optional |

## Phase 5: Hardening and demo

| # | PR | Acceptance criteria | Status |
|---|---|---|---|
| 5.1 | `ci: staging deployment` | Containers, IaC, and Postgres with a standby | ⬜ |
| 5.2 | `test: load, chaos and recovery drills` | k6 meets the targets. Primary failover, worker kill mid-payout, and a restore drill all pass. | ⬜ |
| 5.3 | `docs: demo script and runbooks` | The demo runs end to end, including the airplane-mode `UNKNOWN` safety demo | ⬜ |

## Owner inputs that unblock Phase 3

- [ ] Phone model, Android version and security patch level
- [ ] 10+ redacted Telebirr SMS samples each for credit, debit and balance
- [ ] Recorded `*127#` menu screens (text) for balance, send money and transaction history

## Owner inputs that unblock the Verify.ET rail (2.7)

Details are in [`VERIFY_ET_PLAN.md`](VERIFY_ET_PLAN.md) §10.

- [ ] Verify.ET account. Confirm the Starter plan allows API keys.
- [ ] API key scoped to `verification:read` and `verification:write`, stored in the secret store as `VERIFY_ET_API_KEY`. Never put it in the repo or in chat.
- [ ] Escrow Telebirr wallet registered under the account's bank accounts
- [ ] `verify_only_cap` decided (default 2,000 ETB)
