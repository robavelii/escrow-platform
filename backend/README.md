# Backend

Kotlin + Spring Boot 4 modular monolith (Spring Modulith) on PostgreSQL 17.

## Requirements

- JDK 21
- Docker (for the local database and for Testcontainers-based tests)

## Commands

```bash
cp ../infra/.env.example ../infra/.env                # once; then set POSTGRES_PASSWORD in it
docker compose -f ../infra/docker-compose.yml up -d   # local Postgres
SPRING_DATASOURCE_USERNAME=escrow_migrator \
SPRING_DATASOURCE_PASSWORD=<your POSTGRES_PASSWORD> \
  ./gradlew bootRun                                   # run the API on :8080
./gradlew build                                       # compile, ktlint, all tests
./gradlew ktlintFormat                                # auto-format
```

Pushes to `main` deploy to a staging server, and `../infra/staging/deploy.sh` deploys your working tree there; see [infra/staging](../infra/staging/README.md).

Database credentials have no defaults anywhere in the code. Tests do not need them, because Testcontainers starts its own database.

## Layout

`src/main/kotlin/et/escrow/<module>`: each direct sub-package of `et.escrow` is a Spring Modulith application module. `ModularityTests` fails the build if one module reaches into another module's internals.

| Module | Responsibility |
|---|---|
| `shared` | Money (integer centimes) and identifier types used by every module |
| `ledger` | Double-entry ledger. The only writer of `ledger_*` tables; the database enforces balance and append-only rules on its own. Per-escrow accounts keep a database-maintained running balance (never negative); high-volume accounts use snapshots (`ledger.snapshots.interval`, default 5 min) so no single balance row is locked by every transaction |
| `audit` | Tamper-evident audit trail: a database-assigned hash chain per entity, chain verification, and hourly Merkle anchors published outside the database (`audit.anchors.interval`, default 1 h) |
| `escrow` | Agreements and the escrow state machine. Every change runs in one transaction: lock the escrow, check the transition, post ledger entries, write the state (re-checked by the database), append an audit event, write an outbox event. Deadline timers are database rows fired by `EscrowTimerJob` (`escrow.timers.interval`, default 10 s; deposit window `escrow.deposit-window`, default 24 h) |
| `payments` | Payment intents and the `PaymentProvider` port. An intent is created once per escrow and payout kind, submitted at most once (the database rejects any path back to `SUBMITTED`), and only a provider-guaranteed `FAILED` frees the slot for a retry. Providers declare capabilities (operations, destination schemes, amount range). `SimulatedProvider` (`payments.simulated.enabled=true`, off by default; `payments.simulated.mode`, `payments.simulated.latency`) succeeds, fails, times out, succeeds but times out, or stays pending, and keeps its own books so tests can see what was actually paid. `PayoutWorker` pays escrows in `RELEASE_PENDING`/`REFUND_PENDING` in two transactions around the provider call: `SUBMITTED` and the in-flight ledger entries commit first, and any exception or timeout records `UNKNOWN`, which is never retried. Refused payouts are reversed and retried after `payments.payouts.retry-delay` (default 1 min), at most `payments.payouts.max-attempts` (default 3) times. `PayoutResolver` only looks payouts up, never resubmits: it settles `UNKNOWN` intents and `SUBMITTED` ones idle for `payments.resolver.stale-after` (default 5 min). Jobs: `payments.payouts.interval` (10 s), `payments.resolver.interval` (1 min). `EventInbox` stores provider and device events once per `(source, dedupe_key)` (only signature-valid events count, so a forged copy cannot shadow the genuine one), and `EventInboxJob` (`payments.inbox.interval`, 2 s) hands each to its `InboxHandler` exactly once, under a savepoint, retrying with exponential backoff up to `payments.inbox.max-attempts` (default 10). `ReferenceVerifier` is a separate port for checking a transfer against the provider's own receipt; it moves no money and never appears on the payout path. `VerifyEtClient` implements it for Telebirr behind a rate limiter and circuit breaker (`payments.verify-et.*`), exists only when `VERIFY_ET_API_KEY` is set (no default, never logged), and is gated by the `verify_et_enabled` kill switch (off by default; turning it on needs maker-checker). No error ever counts as verified. `DepositClaims` is deposit-by-reference: the payer submits the transaction reference (extracted locally from a pasted SMS or link; only the reference is kept), each `(provider, reference)` can be claimed once ever, and `DepositClaimJob` (`payments.deposit-claims.interval`, 5 s) verifies it and applies `DepositMatcher` (VERIFY_ET_PLAN §4) with the escrow locked: fund, reject, or review (escrow to `DEPOSIT_REVIEW`). Funding above `ops.limits.verify-only-cap` (default 2,000 ETB) needs an operator. Not-found is re-checked once after 2 min; anything unresolved after 30 min goes to review. The receiving wallet comes from `payments.telebirr.wallet-id`, `wallet-msisdn` and `wallet-name` (no defaults; without them every claim goes to review) |
| `ops` | Operational controls. Maker-checker (`Approvals`): one operator requests, a different one approves, and the action runs in the approving transaction; the database refuses self-approval. Kill switch (`SystemFlags`): `payouts_paused` is read under a share lock inside every payout transaction; pausing is one person's call, resuming needs an approval. Limits (`Limits`): per-escrow (at creation and payout), daily payouts (reserved in the payout transaction, released on definitive failure) and cash held at providers (at acceptance), seeded once from `ops.limits.*` and changed only through an approved `SET_LIMIT`. Marking an `UNKNOWN` payout as not executed needs an approved `PAYOUT_NOT_EXECUTED` with evidence. Every guarded change is checked by the database and each approval can be used once |
| `devices` | Payment devices (the USSD Manager phones). `Devices` enrols a phone from an Android Key Attestation chain made with a single-use challenge, re-attests it on requests signed by its device key, and issues integrity tickets valid for at most 15 minutes. `AttestationVerifier` checks the chain up to Google's roots (`attestation/google-roots.pem`), Google's revocation list (refreshed hourly; none recent means fail closed), the challenge, a hardware security level, a locked bootloader with verified boot, the OS patch level and the app's package and signing digest (`devices.attestation.signing-cert-sha256`, required; `min-os-patch-level` or `max-patch-age-months`, default 12). A failing attestation quarantines the device; leaving quarantine needs an approved `RELEASE_DEVICE` plus a fresh pass |
| `api` | HTTP concerns shared by every endpoint. `IdempotencyFilter` requires an `Idempotency-Key` on every mutating `/v1/**` request and runs the request in one transaction: a 2xx response is stored together with the request's effect and replayed for a retry (`Idempotent-Replayed: true`); a key reused for a different request gets 422; any failure rolls everything back. Keys are kept for `api.idempotency.retention` (default 24 h). Errors are RFC 9457 `application/problem+json` |
