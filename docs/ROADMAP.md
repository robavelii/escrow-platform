# Implementation Roadmap

This is the ordered, PR-sized build plan. Each item is one pull request: it is branched from the latest `main`, merges with green CI, and ticks its box here in the same PR.

The design behind it lives in [`IMPLEMENTATION_PLAN.md`](IMPLEMENTATION_PLAN.md), [`DEVICE_GATEWAY_PLAN.md`](DEVICE_GATEWAY_PLAN.md) and [`VERIFY_ET_PLAN.md`](VERIFY_ET_PLAN.md).

Security testing runs alongside this plan: build-time gates now, and a pre-go-live campaign once Phases 3 and 4 are merged. See [`SECURITY_TESTING_ROADMAP.md`](SECURITY_TESTING_ROADMAP.md), tracked in #25. Each remaining item also carries the security tests listed there in §4.1.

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
| 0.1 | `chore: repository foundation and contribution workflow` | ✅ [#1](https://github.com/robavelii/escrow-platform/commit/22e61a96d737) |
| 0.2 | `docs: native clients and fail-closed boot integrity gate` | ✅ [#2](https://github.com/robavelii/escrow-platform/commit/af553dee4e99) |
| 0.3 | `feat(backend): Kotlin Spring Boot foundation, Money, UUIDv7` | ✅ [#3](https://github.com/robavelii/escrow-platform/commit/7389ac04873f) |
| 0.4 | `feat(ussd-manager): native app with fail-closed integrity gate` | ✅ [#4](https://github.com/robavelii/escrow-platform/commit/eb6b6d345515) |
| 0.5 | `security: remove default database credentials` | ✅ [#5](https://github.com/robavelii/escrow-platform/commit/5dc4c7acaf31) |

## Phase 1: Ledger and escrow core (backend) ✅

| # | PR | Acceptance criteria | Status |
|---|---|---|---|
| 1.1 | `feat(ledger): double-entry ledger with database-enforced invariants` | Accounts, transactions and entries. The **database** rejects unbalanced or single-entry transactions at commit, and rejects any UPDATE, DELETE or TRUNCATE. Postings are idempotent by key, and a replay with different contents is rejected. Concurrent posts with the same key produce exactly one transaction. | ✅ [#7](https://github.com/robavelii/escrow-platform/commit/ca26bd7d64fd) |
| 1.2 | `feat(ledger): account balances with snapshots for high-volume accounts` | Per-escrow accounts keep a running balance under row lock. High-volume accounts compute snapshot + delta. A snapshot job runs. A test proves snapshot + delta equals a full recomputation. | ✅ [#8](https://github.com/robavelii/escrow-platform/commit/24257e8a2563) |
| 1.3 | `feat(audit): tamper-evident per-entity audit trail` | Append-only `audit_events` with a hash chain per entity, a verifier that detects edits, deletes and reordering, and an hourly Merkle root | ✅ [#9](https://github.com/robavelii/escrow-platform/commit/1f1c99f92369) |
| 1.4 | `feat(escrow): agreements and escrow state machine` | Agreement create/accept with a terms snapshot and a locked payout destination. A single `transition()` that runs in one transaction: lock, version check, ledger postings, audit event, outbox event. Illegal transitions are rejected. 50 concurrent releases produce 1 winner. | ✅ [#10](https://github.com/robavelii/escrow-platform/commit/d7d08dbf422c) |
| 1.5 | `feat(escrow): deadline timers` | Deposit and inspection timers are stored as rows and claimed with `SKIP LOCKED`. A timer racing a dispute leaves exactly one outcome. | ✅ [#11](https://github.com/robavelii/escrow-platform/commit/7ae5d2311613) |
| 1.6 | `test(ledger): property-based invariant tests` | jqwik runs random event sequences. Every invariant in IMPLEMENTATION_PLAN §5.3 holds. | ✅ [#12](https://github.com/robavelii/escrow-platform/commit/eb54a60872f0) |

## Phase 2: Payment orchestration (backend)

| # | PR | Acceptance criteria | Status |
|---|---|---|---|
| 2.1 | `feat(payments): payment intents, provider port, simulated provider` | A `PaymentProvider` port with capabilities. `SimulatedProvider` with success, failure, timeout and *succeeded-but-timed-out* modes. | ✅ [#13](https://github.com/robavelii/escrow-platform/commit/a647f400d028) |
| 2.2 | `feat(payments): payout worker and UNKNOWN resolver` | `SUBMITTED` is committed before the provider call. Any timeout or error leads to `UNKNOWN`. The resolver only looks up and never resubmits. A crash after `SUBMITTED` recovers without a duplicate. | ✅ [#16](https://github.com/robavelii/escrow-platform/commit/e051dac624d8) |
| 2.3 | `feat(payments): event inbox and API idempotency keys` | Deduplicated inbox for provider and device events. `Idempotency-Key` on every mutating endpoint. | ✅ [#17](https://github.com/robavelii/escrow-platform/commit/3cd6d1ec2444) |
| 2.4 | `feat(ops): limits, kill switch and maker-checker` | Per-escrow, daily and global limits. `payouts_paused` is checked inside the payout transaction. Two-person approval is enforced by the database. | ✅ [#18](https://github.com/robavelii/escrow-platform/commit/ee93843787b6) |
| 2.5 | `feat(payments): Verify.ET client and reference-verification port` | A `ReferenceVerifier` port, kept separate from `PaymentProvider` because it moves no money. A `VerifyEtClient` with a scoped key read from `VERIFY_ET_API_KEY` (no default, never logged), `Idempotency-Key` = claim ID, `waitMs` plus a status poller, and Resilience4j. Every error code maps to "not yet verified", never to success. A `verify_et_enabled` kill switch. WireMock contract tests built from synthetic fixtures. See VERIFY_ET_PLAN §3. | ✅ [#19](https://github.com/robavelii/escrow-platform/commit/474816e9b63f) |
| 2.6 | `feat(payments): deposit-by-reference funding` | `deposit_claims` with `UNIQUE (provider, reference)`. The matcher enforces every check in VERIFY_ET_PLAN §4: receiver is our wallet, exact amount, receipt time after `AWAITING_DEPOSIT`, first use, escrow still awaiting. Verify-only funding is allowed up to `verify_only_cap`, and above it goes to `DEPOSIT_REVIEW`. Unresolved after 30 min → review. 20 concurrent claims of one reference produce one `FUNDED`. A jqwik property test shows no response sequence double-funds. | ✅ [#20](https://github.com/robavelii/escrow-platform/commit/10e06d6e090d) |
| 2.7 | `test(payments): Verify.ET live smoke check` | A tagged test, excluded from CI, verifies one real low-value Telebirr transfer between team wallets end to end. Records whether `receiverAccount` comes back masked, and the observed rate-limit headers. | ⛔ needs a Verify.ET API key in the secret store and a registered escrow wallet (see below) |

## Phase 3: Device gateway (Telebirr USSD Manager)

| # | PR | Acceptance criteria | Status |
|---|---|---|---|
| 3.1 | `feat(devices): device enrolment and remote attestation` | The backend verifies the attestation chain against Google's root and revocation list, the nonce, `deviceLocked`, the boot state, the patch level and the signing digest. It issues a 15-minute integrity ticket and quarantines the device on failure. | ✅ [#21](https://github.com/robavelii/escrow-platform/commit/2e75373dc354) |
| 3.2 | `feat(ussd-manager): enrolment and signed command channel` | Keystore device key, pinned TLS, signed long-poll, ticket refresh, and a local journal with crash recovery that never re-executes a command | ✅ [#23](https://github.com/robavelii/escrow-platform/commit/930f36059822) |
| 3.3 | `feat(ussd-manager): Telebirr SMS ingest and parser` | The parser is driven by redacted real fixtures, with a sender-ID filter and inbox re-scan | ✅ [#24](https://github.com/robavelii/escrow-platform/commit/7f1420355252) |
| 3.4 | `feat(ussd-manager): USSD executor and menu scripts` | The Accessibility-driven `*127#` flow comes from a versioned JSON menu script and aborts on any unexpected prompt. The PIN never leaves the vault. | ✅ [#31](https://github.com/robavelii/escrow-platform/commit/ab5f8a0c2109) |
| 3.5 | `feat(payments): device gateway provider and deposit matcher` | Unique-amount matching. Funding requires an SMS plus a balance delta. A verified Verify.ET reference plus a balance delta also funds, at any amount. Payout evidence is classified as SUCCEEDED, FAILED or UNKNOWN. | ✅ [#32](https://github.com/robavelii/escrow-platform/commit/7c7eca2fcf12), [#33](https://github.com/robavelii/escrow-platform/commit/b212de3685bf), [#34](https://github.com/robavelii/escrow-platform/commit/f1f36761a47d) |
| 3.6 | `feat(recon): continuous wallet reconciliation and auto-pause` | Wallet balance is compared with the ledger every 15 minutes and after each payout. A mismatch pauses payouts and verify-only funding, and raises an alert. | ✅ [#28](https://github.com/robavelii/escrow-platform/commit/bd8c29170f75) |
| 3.7 | `feat(payments): Verify.ET payout evidence` | A debit-SMS transaction ID is verified through Verify.ET (amount, receiver = locked payout destination) before SUCCEEDED. The `UNKNOWN` resolver verifies any late transaction ID, still never re-dials, and never treats a missing receipt as non-execution. See VERIFY_ET_PLAN §5. | ✅ [#35](https://github.com/robavelii/escrow-platform/commit/ab165ac85dc1) |

## Phase 4: Identity, API and user interfaces

| # | PR | Acceptance criteria | Status |
|---|---|---|---|
| 4.1 | `feat(identity): Keycloak OIDC and roles` | Customer phone OTP, operator MFA, and roles enforced in Spring Security | ✅ in two parts: realm, roles, operator MFA and the resource server, [#36](https://github.com/robavelii/escrow-platform/commit/afb8e70c102d); customer phone sign-in by SMS code through AfroMessage (a Keycloak provider, IDENTITY.md), in review. Live SMS on staging needs Keycloak there (5.1). |
| 4.2 | `feat(api): OpenAPI contracts and API documentation` | OpenAPI 3.1 specs in `api/openapi/` are the source of truth: `core-api`, `admin-api` and `device-api`, with the device endpoints from 3.1 and 3.2 brought under contract. Server interfaces and DTOs are generated at build time, so a controller that drifts from its spec fails to compile. CI lints the specs with Redocly (every operation has an `operationId`, security, RFC 9457 errors and examples; every mutating operation declares `Idempotency-Key`) and fails on breaking changes against `main` (oasdiff). Swagger UI serves the specs on local and staging profiles only. Admin docs exist only on the `admin-api` deployable. See IMPLEMENTATION_PLAN §4.4. | ✅ [#37](https://github.com/robavelii/escrow-platform/commit/2d5fda474140) |
| 4.3 | `feat(api): agreements and escrow REST API` | Implements `core-api` v1: create, accept, fund (submit reference), confirm, release, dispute, and read status and history. Generated TypeScript client. Per-user and per-IP rate limits, plus OTP throttling. A customer can only ever read or act on their own agreements. | ✅ [#38](https://github.com/robavelii/escrow-platform/commit/d983d3916b90) (OTP throttling arrives with 4.1 part 2) |
| 4.4 | `feat(admin-api): operator API` | Implements `admin-api` v1 as a separate deployable (`admin-api` role flag). Every endpoint requires the operator role and an MFA claim, and refuses requests that did not come through Cloudflare Access. Queue reads for `UNKNOWN`, deposit review, disputes, risk and exceptions. Actions call domain services, never SQL. Maker-checker approvals, the kill switch and limit changes, device health, and Verify.ET transaction-ID lookup. Ledger and audit are read-only. Every action writes an audit event. | ✅ [#39](https://github.com/robavelii/escrow-platform/commit/5e0517e576c5), [#50](https://github.com/robavelii/escrow-platform/commit/44a0b1cf4370). Money the ledger lacks recorded by two operators from evidence (`RECORD_RECEIPT`: an uncorroborated credit, or a claim in `REVIEW` whose money the device never recorded), [#66](https://github.com/robavelii/escrow-platform/commit/a837b65a08a5). Returning unallocated money to its payer (`RETURN_RECEIPT`, paid by the wallet's payment phone), [#67](https://github.com/robavelii/escrow-platform/commit/b3cd4f49a4c8). |
| 4.5 | `feat(backoffice): operator console` | A React (Refine) app on the generated `admin-api` client. Queues for `UNKNOWN`, deposit review, disputes and exceptions. Maker-checker screens where the approver cannot be the maker. Kill switch. Device health. A transaction-ID lookup through Verify.ET for manual payouts and `UNKNOWN` review. | ✅ [#51](https://github.com/robavelii/escrow-platform/commit/d84d7c434457) |
| 4.6 | `feat(web): customer web app and Telegram bot` | Next.js PWA in Amharic and English, and a Telegram bot with a Mini App, both on the generated `core-api` client. Create → fund (pay, then paste the Telebirr transaction number) → confirm → release, and dispute → refund, on a phone. Only the extracted reference leaves the backend, never the pasted SMS. | ✅ in two parts: (1) the web app on Keycloak sign-in, [#60](https://github.com/robavelii/escrow-platform/commit/25608e51915e); (2) the Telegram bot and Mini App, with Telegram-only sign-in inside the Mini App (decided 2026-11-27): [#117](https://github.com/robavelii/escrow-platform/commit/81e1c2b2a1b0), #118, #119, #120, #132 (docs/TELEGRAM.md). Live on staging since 2026-12-01: the bot answers `/start`, the Mini App signs in from Telegram. |
| 4.7 | `feat(payments): Verify Checkout hosted deposit adapter` | Optional. Decide after 2.6 has run with real users. One Checkout deposit per attempt, keyed `{intent_id}:{attempt}`. Signed webhooks go into the inbox and are always confirmed with `GET /v1/deposits/{id}`. The VERIFY_ET_PLAN §4 checks are re-run before `FUNDED`. See VERIFY_ET_PLAN §6. | ⬜ optional |

## Phase 5: Hardening and demo

| # | PR | Acceptance criteria | Status |
|---|---|---|---|
| 5.1 | `ci: staging deployment` | Containers, IaC, and Postgres with a standby | 🔨 containers, CI deploys and the server scripts: [#29](https://github.com/robavelii/escrow-platform/commit/85e8f3dc112a), [#30](https://github.com/robavelii/escrow-platform/commit/d875d97a7f2e). Postgres with a synchronous standby, WAL archiving, nightly base backups, fenced failover and rebuild (infra/staging/README.md, "Database"), [#65](https://github.com/robavelii/escrow-platform/commit/1a8a314a57d6), live on the server since 2026-10-26. The standby is on the same host as the primary, and the backups on its disk, until there is a second machine and an off-server bucket. |
| 5.2 | `test: load, chaos and recovery drills` | k6 meets the targets. Primary failover, worker kill mid-payout, and a restore drill all pass. | 🔨 in two parts: (1) `verify.sql`, worker kill mid-payout and logical restore in CI, the k6 harness, [#63](https://github.com/robavelii/escrow-platform/commit/b3872d972f26); (2) primary failover and point-in-time recovery drills in CI on staging's Postgres configuration, [#65](https://github.com/robavelii/escrow-platform/commit/1a8a314a57d6), and run on the staging server 2026-10-26 (drills/README.md); k6 against the targets ⛔ needs a separate load machine |
| 5.3 | `docs: demo script and runbooks` | The demo runs end to end, including the airplane-mode `UNKNOWN` safety demo | 🔨 docs/DEMO.md and docs/RUNBOOKS.md, [#64](https://github.com/robavelii/escrow-platform/commit/6af6051332ca); the rehearsal on staging with the payment phone ⛔ needs 5.1 |

## Phase 6: Native mobile apps (after the demo)

These start only after the demo, once the web app (4.6) has run with real users. Both apps share only the `core-api` contract with the backend. All logic stays on the server.

| # | PR | Acceptance criteria | Status |
|---|---|---|---|
| 6.1 | `feat(android): native customer app` | Kotlin and Jetpack Compose on the generated Kotlin client. Tokens are kept in Android Keystore (StrongBox where available). Play Integrity is checked server-side before money-moving actions. It covers the same flows as 4.6. | ⬜ later |
| 6.2 | `feat(ios): native customer app` | Swift and SwiftUI on the generated Swift client. Tokens are kept in Keychain behind the Secure Enclave. App Attest is checked server-side before money-moving actions. It covers the same flows as 4.6. | ⬜ later |

## Owner inputs that unblock Phase 3

- [x] Phone model, Android version and security patch level: Pixel 7a (`lynx`), Android 17, patch 2026-09-05
- [x] 10+ redacted Telebirr SMS samples each for credit, debit and balance (`fixtures/telebirr-sms/`)
- [ ] Recorded `*127#` menu screens (text) for balance, send money and transaction history

## Owner inputs that unblock the Verify.ET rail (2.7)

Details are in [`VERIFY_ET_PLAN.md`](VERIFY_ET_PLAN.md) §10.

- [ ] Verify.ET account. Confirm the Starter plan allows API keys. (Checked 2026-10-26: the key is not on the server. A GitHub secret cannot be read back and deploys ship only the jar, so it goes in `/opt/escrow/backend.env` as `VERIFY_ET_API_KEY`; see infra/staging/README.md.)
- [ ] API key scoped to `verification:read` and `verification:write`, stored in the secret store as `VERIFY_ET_API_KEY`. Never put it in the repo or in chat.
- [ ] Escrow Telebirr wallet registered under the account's bank accounts
- [ ] `verify_only_cap` decided (default 2,000 ETB)
- [x] SMS provider: AfroMessage (https://www.afromessage.com/developers). The key is on the staging server (`AFROMESSAGE_API_KEY` in `/opt/escrow/backend.env`) for Keycloak there; checked against the API 2026-10-26.
- [x] A manual of every workflow to test end to end, and the deployment procedures: [MANUAL.md](MANUAL.md). It is updated as staging gains real money (its section 7).
