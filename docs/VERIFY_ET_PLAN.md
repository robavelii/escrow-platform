# Secondary Payment-Evidence Rail: Verify.ET Reference Verification

Status: draft v1, researched 2026-10-13 from the public docs, pricing and terms pages (§11). This rail sits **alongside** the device gateway in [`DEVICE_GATEWAY_PLAN.md`](DEVICE_GATEWAY_PLAN.md). It does not replace the device gateway. It plugs into the engine in [`IMPLEMENTATION_PLAN.md`](IMPLEMENTATION_PLAN.md) as an evidence source behind the payments module.

## Verdict

**Feasible as a secondary rail for deposits and as independent payout evidence. Not feasible as a replacement for the USSD Manager.**

- Verify.ET and Verify Checkout **verify** that a transfer happened. They do not collect, hold or send money, and they have no payout API. Payouts still need the device gateway (Tier E) or a manual operator (Tier D).
- What they do give us:
  1. **Deposit-by-reference.** The buyer pays our Telebirr wallet, then gives us the Telebirr transaction number. Verify.ET checks it against the provider's receipt and returns the amount, receiver, sender and time. This solves deposit attribution without unique-centime amounts.
  2. **Deposits without the device.** Funding can work before 3.3 (SMS parser) and 3.4 (USSD executor) are unblocked. It also keeps working while the device is offline.
  3. **A second, independent signal.** A verified receipt plus the device's balance delta is stronger than SMS plus balance delta.
  4. **Payout evidence.** Verifying the transaction ID from a debit SMS, or one an operator reads from Telebirr history, gives the `UNKNOWN` resolver evidence from outside the device.
- The free tier (200 API verifications a month) covers the 3–10 user prototype. The paid tier costs 500 ETB a month for 5,000 verifications.
- Main risks: no SLA, a small single vendor, no sandbox, and a dependency on the providers' public receipt pages. Each is mitigated in §9: Verify.ET is never the only path to funding, it sits behind a kill switch, and money above a cap still needs device corroboration.

---

## 1. What the two products are

Both products are operated by Suba Software Solution (Ethiopia) and governed by Ethiopian law. Neither is affiliated with Ethio telecom or the banks.

| | **Verify.ET API** (`verify.et`) | **Verify Checkout** (`checkout.verify.et`) |
|---|---|---|
| What it is | A verification API. You send a provider and transaction reference; it returns the normalised receipt. | A hosted checkout page built on Verify.ET. The customer sees our receiving account, pays it, and types the reference on *their* page. |
| Who holds funds | Nobody. Money goes straight to our own account. | Nobody. Money goes straight to our own account. |
| Telebirr | Yes (`bank: telebirr`, `transactionNumber`) | Yes (`payment_method: telebirr`) |
| Others | CBE, CBE Birr, BOA, Dashen, Awash, Siinqee, M-Pesa, Kaafi eBirr, Coopay eBirr | Same set except Coopay |
| Auth | `x-api-key: VERIFY_BANK_ET_…`, scoped (`verification:read`, `verification:write`) | `Authorization: Bearer vchk_…`, scoped (`deposits:create`, `deposits:read`) |
| Core calls | `POST /api/verify?waitMs=…` → 200 (done) or 202 (queued, with `statusUrl`); `GET /api/verify/{requestId}`; SSE events; `GET /api/verify/history` | `POST /v1/deposits` (requires `Idempotency-Key`) → `checkout_url`; `GET /v1/deposits/{id}`; `GET /v1/deposits`; `GET /v1/deposits/{id}/events` |
| Idempotency | `Idempotency-Key` header. A reused key with a different body returns 409. | Required on create. A retry returns 200 with the original body; a different body returns 409. |
| Result fields | `verified`, `status`, `amount`, `currency`, `senderName`, `receiverName`, `receiverAccount` (may be masked), `referenceNumber`, `timestamp`, `confirmationHistory` (first confirmation or reuse), `settlementAccountMatch` | Deposit `status` (`awaiting_transfer` … `succeeded`, `failed`, `expired`, `cancelled`, `review_required`). Webhooks add `amount_match`, `receiver_match`, `receiver_match_confidence`, `confirmed_before`. |
| Webhooks | HMAC-SHA256 over `<timestamp>.<raw body>`, header `X-Webhook-Signature: sha256=<hex>`. 5 retries over about 40 minutes. Two signatures are valid during a 24-hour rotation window. | HMAC-SHA256 `v1=` over `<timestamp>.<raw body>`, with `VerifyCheckout-Event-Id`, `VerifyCheckout-Timestamp` and a 300 s tolerance. At least once, possibly out of order. |
| Rate limits | 429 with `Retry-After`. The numbers are not published. | `RateLimit-*` headers, and 429 `rate_limited`. The numbers are not published. |
| Sandbox | None found | None. The docs say there is "one API runtime". |
| Free tier | **Starter: 200 verifications a month, API included** | **Starter: 100 checkouts a month** |
| Paid | Dev Plus 500 ETB/mo (5,000), Dev Pro 3,000 ETB/mo (30,000) | Plus 500/mo (3,000), Pro 4,000/mo (30,000), Ultra 10,000/mo (100,000). Credits start after admin approval. |
| Checkout constraints | — | Links expire after 60 min. `return_url` must match a registered, activated HTTPS origin. Create takes no merchant order reference or metadata, so correlation is by deposit ID only. |

**Where the data comes from (inference, not stated by the vendor):** Telebirr publishes a receipt for every transaction at `transactioninfo.ethiotelecom.et/receipt/{txn}`, and community libraries scrape it. Several of those libraries note that Telebirr lookups only work from Ethiopian IP addresses. Verify.ET most likely wraps these official receipt pages. That has three consequences:

- the evidence is the provider's own receipt, not a customer screenshot
- an upstream page change can break verification for a while (§9)
- a hosted service in Ethiopia saves us running our own in-country scraper

**What the terms say**
- Permitted: verification for "a legitimate business … fraud-prevention" purpose, on accounts we are authorised to check.
- Prohibited: reselling, sublicensing or white-labelling the service.
- Disclaimers: no SLA, results are not guaranteed accurate, and "a successful verification response does not mean that funds are finally settled".
- Liability: capped at three months of fees.
- Our use fits the permitted purpose: we verify transfers into and out of our own wallet. We never expose Verify.ET to users as a service.

---

## 2. What it can and cannot do for us

| Need | Covered? | Notes |
|---|---|---|
| Know a buyer paid our Telebirr wallet, and attribute it to an escrow | **Yes** | The reference ties the transfer to the escrow. The amount, receiver and time are checked against the escrow. |
| Stop the same receipt funding two escrows | **Yes, with our own constraint** | `UNIQUE (provider, provider_reference)` (invariant §5.3 #4) is the control. `confirmationHistory` is a supporting signal. |
| Stop old receipts being replayed | **Yes** | The receipt `timestamp` must fall after the escrow entered `AWAITING_DEPOSIT`. |
| Send payouts or refunds | **No** | There is no money movement. The device gateway or the manual operator stays on the payout path. |
| Custody funds | **No** | Funds sit in our wallet exactly as in the device plan. The legal gates G0–G2 are unchanged. |
| Prove a payout happened | **Partly** | Only when we have the Telebirr transaction ID, from the debit SMS or the operator reading it off the device's history. It confirms that a specific transfer exists. It cannot prove that *no* transfer happened. |
| Wallet balance, for reconciliation | **No** | Balance still comes from the device (3.6) or an operator reading. |
| Deposits from CBE or other banks | **Possible, deferred** | It would need a bank receiving account and would create cross-rail float, since payouts are Telebirr-only. Out of scope for the prototype. |

---

## 3. How it fits the architecture

```
 Buyer: Telebirr P2P → our wallet (09XXXXXXXX)     Device (when online): SMS + balance delta
        then submits txn number (e.g. DET1AB2C3D)            │
                 │                                           ▼
                 ▼                                 device_inbox (existing plan)
   POST /api/v1/escrows/{id}/deposit-claims                  │
                 │                                           │
                 ▼                                           ▼
   ┌─────────────── payments module ─────────────────────────────────────┐
   │ DepositClaimService ──► ReferenceVerifier port ──► VerifyEtAdapter ─┼──► verify.et/api/verify
   │        │                                                            │
   │        └──► DepositMatcher (combines reference + device signals) ───┼──► escrow.transition(FUNDED | DEPOSIT_REVIEW)
   │ UnknownResolver ──► ReferenceVerifier (payout txn IDs) ─────────────┤
   └─────────────────────────────────────────────────────────────────────┘
```

### 3.1 Design decisions

1. **New port: `ReferenceVerifier`, not a `PaymentProvider`.** Verify.ET moves no money, so it must not appear in the payout router. Its capability is `VERIFY_REFERENCE(provider)`. The port returns a normalised `ReferenceEvidence`: provider, reference, amount in centimes, receiver (raw or masked), receiver name, sender name, transaction time, first-confirmation flag, and a redacted raw payload. Callers apply policy; the adapter never decides funding.
2. **One wallet, many evidence sources.** The ledger asset account belongs to the **wallet**, not to whatever observed it: `asset:provider:telebirr:{wallet_id}`, following the `asset:provider:{provider}:{settlement_acct}` pattern in IMPLEMENTATION_PLAN §5.2. The device plan's `asset:device_wallet:{device_id}` becomes this account, and the device is one evidence source for it. Swapping to the standby wallet changes the account. Swapping the phone does not.
3. **Verify.ET results are evidence, never instructions.** Every field is re-checked against our own records. An outage or error can only *delay* funding. It can never cause it.
4. **Polling first, webhooks later.** The prototype backend isn't publicly reachable yet. Each claim calls `POST /api/verify?waitMs=8000`; a 202 response leaves the claim `VERIFYING`, and a poller job calls `GET /api/verify/{requestId}` with backoff. When staging is public (5.1), add a webhook receiver into the event inbox (2.3) as a latency improvement only. The poller stays as the recovery path.
5. **Kill switch.** `system_flags.verify_et_enabled`. When it is off, claims are accepted and queued as `PENDING` with no outbound calls, and the device or operator path carries deposits.

### 3.2 Data model

Forward-only Flyway migration in the `payments` module:

```
deposit_claims(id, escrow_id, payment_intent_id, provider, reference,
               submitted_by, submitted_at, status, verify_request_id,
               decision, decision_reason, decided_at,
               UNIQUE (provider, reference))         -- one receipt funds at most one escrow, ever
provider_transactions(...)                           -- existing table; one row per Verify.ET result,
                                                     -- raw_response_redacted holds the normalised evidence
```

- `deposit_claims.status`: `PENDING → VERIFYING → ACCEPTED | REJECTED | REVIEW`.
- The `UNIQUE (provider, reference)` constraint makes concurrent claims with the same reference race safely. The loser gets `REJECTED / reference_already_claimed` and never calls Verify.ET.
- References are stored normalised (upper case, trimmed). They are not secret, but they appear in support conversations, so log only the masked form.
- Sender and receiver names are personal data. They are stored only inside `raw_response_redacted`, and dropped after the retention period set by the PDPP review (IMPLEMENTATION_PLAN §11 Q4).

### 3.3 Client

- `VerifyEtClient` uses Spring's `RestClient`, wrapped in Resilience4j (timeout, circuit breaker, rate limiter) as planned for every provider in Phase 2.
- `Idempotency-Key` is set to the `deposit_claims.id` (UUIDv7). Retries reuse it, so a network retry never spends a second credit.
- Error mapping. **No error ever produces `ACCEPTED`.**

| Verify.ET response | Claim outcome |
|---|---|
| 200 with `verified: true` | Run the funding checks (§4) |
| 200 with `verified: false` and status `not_found` | `REJECTED`, after one re-check 2 min later to cover provider lag |
| 202 | `VERIFYING`; the poller takes over |
| 402 `INSUFFICIENT_CREDITS` | `PENDING`, plus an ops alert. Claims queue until credits return. |
| 429 / 503 | `PENDING`; retry after `Retry-After` |
| 401 / 403 | `PENDING`, plus a critical alert (key revoked or scope missing) |
| 409 | Bug: same key, different body. Alert. |
| Timeout or I/O error | `VERIFYING` when a `requestId` is known, otherwise `PENDING` |

- A claim still unresolved after 30 minutes goes to `REVIEW`, which surfaces it in the operator console's DEPOSIT_REVIEW queue.
- The API key lives in the secret store and is read from `VERIFY_ET_API_KEY`. It has no default (as PR #5 did for the database password) and is never logged. Without the key, the adapter bean is absent and the kill switch reports "off".
- Request only `verification:read` and `verification:write`. No reports, metrics or bank-account scopes.

---

## 4. Deposit-by-reference: funding rules

The buyer sees:

> Send exactly **5,000.00 ETB** to **09XXXXXXXX** (*Escrow Wallet Name*) from Telebirr. Then paste the transaction number from your Telebirr SMS (it looks like `DET1AB2C3D`).

- The buyer pastes the transaction number, the receipt link or the whole SMS, and the backend extracts the 10-character reference locally. **Only the reference is sent to Verify.ET, never the full SMS**, because the buyer's SMS contains their own balance.
- Unique-centime amounts are no longer needed on this path. The device path keeps them until it is retired.

The `DepositMatcher` accepts a claim only if **all** of these hold. They are evaluated in one transaction with the escrow row locked:

| # | Check | Failure → |
|---|---|---|
| 1 | `verified == true` and `bank == telebirr` | `REJECTED` |
| 2 | The receiver is **our** wallet. `receiverAccount` matches our MSISDN, on visible digits when masked; `settlementAccountMatch.matched && !ambiguous`; and `receiverName` equals the registered wallet name. | `REJECTED` (wrong receiver) |
| 3 | `amount` equals the escrow amount exactly, compared in centimes | `REVIEW`, which maps to the state machine's `DEPOSIT_REVIEW` (over- or under-payment) |
| 4 | `timestamp` is no earlier than the escrow's `AWAITING_DEPOSIT` time minus 5 min of clock skew, and no later than now | `REJECTED` (stale receipt) |
| 5 | The reference was never claimed before (DB `UNIQUE`), **and** `confirmationHistory.isFirstConfirmation` holds for our account | `REJECTED`. A reference confirmed elsewhere but never claimed with us → `REVIEW`. |
| 6 | The escrow is still `AWAITING_DEPOSIT`, so the deposit deadline has not fired | `REVIEW` (late payment that needs a refund) |
| 7 | Soft check: `senderName` resembles the buyer's registered name | Mismatch → `REVIEW` (a third party paid for the buyer) |

**Corroboration policy.** Verification is not settlement, and a masked receiver match isn't a full match, so the amount decides how much evidence is required:

| Evidence available | Amount ≤ `verify_only_cap` (default 2,000 ETB) | Amount > cap |
|---|---|---|
| Verified reference **and** a device balance delta of exactly the amount | `FUNDED` | `FUNDED` |
| Verified reference only (device offline or not yet built) | `FUNDED` | `DEPOSIT_REVIEW`. An operator checks the wallet balance on the phone and approves. |
| Device SMS and balance delta only (no reference) | Existing device flow (unique-amount match) | Existing device flow |

- The cap, together with the per-escrow, daily and wallet-total limits from 2.4, bounds the loss if Verify.ET is ever wrong.
- Every `FUNDED` posts `Dr asset:provider:telebirr:{wallet} / Cr liability:escrow:{id}:buyer` through the existing `transition()`. The deposit claim ID becomes the ledger idempotency key.
- Continuous wallet reconciliation (3.6) compares the wallet with the ledger every 15 minutes and after every payout. A shortfall, or no balance observed within `recon.max-observation-age`, pauses payouts and verify-only funding (`verify_only_funding_paused`: every verified reference then goes to `DEPOSIT_REVIEW`). Until the device reports balances, an operator records them (`BalanceSource.OPERATOR`) and the maximum age is set to match.

---

## 5. Payout evidence and the `UNKNOWN` resolver

Verify.ET adds one evidence row to the device plan's classification table (DEVICE_GATEWAY_PLAN §3):

| Evidence | Result |
|---|---|
| Verify.ET confirms the payout's transaction ID: amount equals the payout, receiver equals the locked payout destination, sender equals our wallet | Counts as **one** of the two signals for SUCCEEDED. Combined with a debit SMS or a balance delta, it is conclusive. |

How it is used:

- **Device path.** When the debit SMS arrives, the backend verifies its transaction ID before marking SUCCEEDED. The money moved according to the provider's own receipt, not just according to our phone.
- **`UNKNOWN` resolver**, as a new step between "late SMS" and "operator alert": if a transaction ID is known from a late SMS, verify it. It still **never re-dials**, and absence of a receipt is never treated as proof of non-execution.
- **Operator console.** When the operator reads a transaction ID off the phone's Telebirr history, the console verifies it through Verify.ET. A failed lookup can't count as evidence of non-execution. Returning an intent to `*_PENDING` still needs recorded evidence plus a second operator.
- **Manual operator payouts (Tier D).** The operator enters the transaction ID of the transfer they made, and the console verifies it before the intent is confirmed. This turns "the operator says so" into receipt-backed evidence.

---

**As built (3.7).**

- **When it applies.** The check is mandatory whenever a Verify.ET key is configured (`DeviceGateway.verifyPayouts`). Without a key, which is the prototype until 2.7, the debit SMS alone corroborates, as before.
- **Hand-off.** `DeviceGateway` hands the matched debit SMS to `PayoutVerifications` as a `PENDING` check in `payout_verifications`. The payout waits, and becomes `UNKNOWN` after the result deadline. Neither the SMS nor the phone's own `SUCCEEDED` pays anything on its own.
- **`VERIFIED`.** Telebirr's receipt matches the transaction, the exact amount, the locked destination (on visible digits), our wallet's name as sender, and a time after the payout started. The payout is then SUCCEEDED and its fee is booked from the SMS.
- **`MISMATCH`.** Any of those fields contradicts the payout. This is a contradiction: payouts are paused, the phone is quarantined, a critical alert is raised, and the payout stays `UNKNOWN`. If the receipt doesn't show enough of the receiver's number to tell, the result is also `MISMATCH`, with a warning instead.
- **`NOT_FOUND`.** There is still no receipt after 30 minutes of re-checks every 2 minutes. A critical alert is raised and the payout stays `UNKNOWN`. A missing receipt never makes it `FAILED`, and nothing is dialled again.
- **Verify.ET down or switched off.** The check retries with backoff, and raises a warning after 30 minutes.
- **Late SMS.** A late debit SMS for an `UNKNOWN` payout goes through the same check, and the resolver then settles the payout.

## 6. Verify Checkout: optional, later

Verify Checkout replaces our own "paste the transaction number" screen with their hosted page. **We recommend starting with the Verify.ET API instead:**

- **One dependency instead of two.** Checkout calls Verify.ET, so it adds a second vendor layer and a second failure point.
- **The API is needed anyway.** Payout evidence (§5) and operator lookups require it.
- **The Telegram bot** (4.6) can collect the reference in-chat. Checkout needs a browser redirect and a registered HTTPS return origin.
- **Checkout's own rules still need re-checking.** Its risk engine (receiver match, amount, duplicate, freshness) applies its policy, and we would re-check every field ourselves regardless.

Revisit Checkout when the web app (4.6) exists and the hosted Amharic and Afaan Oromo UI would save real work. If adopted, the mapping is:

| Ours | Checkout |
|---|---|
| Deposit intent | One `POST /v1/deposits` per attempt. Fixed `amount`, `payment_method: telebirr`. `Idempotency-Key` = `{intent_id}:{attempt}`. Persist `data.id` before redirecting. |
| Escrow deposit deadline (hours) vs link expiry (60 min) | An expired link creates a new attempt. The escrow timer stays authoritative. |
| `succeeded` | Re-run §4 checks 2–7 on `GET /v1/deposits/{id}`, then `FUNDED` |
| `review_required` | `DEPOSIT_REVIEW` |
| `failed` / `expired` / `cancelled` | Stay in `AWAITING_DEPOSIT` and offer a new link |
| Webhook | Verify the signature into the inbox, dedupe on `VerifyCheckout-Event-Id`, and **always** confirm with `GET /v1/deposits/{id}` before posting |

---

## 7. Costs

| Stage | Plan | Monthly cost | Covers |
|---|---|---|---|
| Prototype (3–10 users) | Verify.ET Starter | 0 | 200 verifications: about 2 per escrow (deposit + payout) → about 100 escrows |
| Pilot | Verify.ET Dev Plus | 500 ETB (20% off yearly) | 5,000 verifications |
| Scale | Dev Pro, or an Enterprise contract | 3,000 ETB+ | By then Tier A or B (aggregator or Telebirr merchant API) should own deposits |

Image or OCR credits are not used. We never send receipt screenshots.

---

## 8. Testing

- **Contract tests** run against WireMock stubs built from the documented response shapes: 200 verified, 200 not found, 202 then poll, 402, 429 with `Retry-After`, 401, 409, malformed JSON, and timeout. Per CONTRIBUTING, fixtures are synthetic or redacted, with no real MSISDNs, names or references.
- **Matcher tests** cover each row of the §4 table:
  - wrong receiver
  - masked receiver with the same visible digits but a different name
  - amount ±1 centime
  - a receipt one minute before `AWAITING_DEPOSIT`
  - a reused reference
  - a late payment after expiry
- **Concurrency.** 20 concurrent claims of one reference across 2 escrows produce exactly one `ACCEPTED`. Two claims on one escrow with different valid references produce one `FUNDED` and one `REVIEW` (overpayment).
- **Property test** (jqwik, as in 1.6): no sequence of Verify.ET responses, including errors, timeouts and contradictory polls, ever funds an escrow twice or funds one without a passing evidence set.
- **Live smoke test** (manual, tagged, excluded from CI): one real low-value Telebirr transfer between team wallets, verified end to end. It spends about 2 credits.

---

## 9. Risks and mitigations

| Risk | Mitigation |
|---|---|
| No SLA. Small vendor; may vanish, change pricing or change the API. | Never the only path: the device and manual paths remain. Kill switch. Claims queue instead of failing. A thin adapter behind the port. A possible future fallback is the device fetching the official Telebirr receipt URL directly from an Ethiopian IP. |
| Telebirr changes its receipt page and verification breaks | Errors cause delay, never funding. Claims move to `REVIEW` after 30 min. Alert on the error rate. |
| A false-positive verification | The verify-only cap, receiver name and number checks, a time window, limits from 2.4, and daily (later continuous) wallet reconciliation |
| Masked receiver (`2519****0897`) | The name check plus device corroboration above the cap |
| Reversal after verification ("not final settlement") | Inspection period before release, plus reconciliation. Accepted risk for the prototype. |
| Receipt replay or sharing | DB `UNIQUE (provider, reference)`, the time window, and `confirmationHistory` |
| API key leak | Server-side only, least-privilege scopes, secret store, never logged, and a documented rotation procedure |
| Credit exhaustion (402) | Claims queue. Alert at 80% usage via `GET /api/credits/balance`. |
| No sandbox | WireMock contract tests, plus one budgeted live smoke test |
| Personal data sent to a third party | Send only the reference. Store names in the redacted payload with a retention period. Mention Verify.ET as a processor in the privacy notice (PDPP 1321/2024). |
| Terms change | Re-read the terms before moving from prototype to pilot, and ask Suba for written confirmation that escrow verification on our own wallet is a permitted use |

---

## 10. Owner actions and open questions

I couldn't open the dashboards during research because the browser extension was not connected. The owner should confirm these items there:

- [ ] Create a Verify.ET account (Telegram sign-in). Confirm that the **Starter plan really allows API keys** with `verification:read` and `verification:write`.
- [ ] Create an API key with only those two scopes, and store it in the secret store as `VERIFY_ET_API_KEY`. Never commit it or paste it in chat.
- [ ] Register the escrow Telebirr wallet under *Bank accounts* (`/api/bank-accounts`) so `settlementAccountMatch` works. Do the same later for the standby wallet.
- [ ] Note the **numeric rate limit** and any per-day caps shown for the key.
- [ ] From one real verification, note whether `receiverAccount` for Telebirr comes back masked, and which name fields appear. This decides how strong check #2 is.
- [ ] Confirm the webhook timestamp header name, which the API page doesn't state. It is only needed once webhooks are added.
- [ ] Decide `verify_only_cap`. The default is 2,000 ETB.
- [ ] Optional: ask Suba (contact page) about an SLA, data retention, and written confirmation of the escrow use case.

---

## 11. Sources

- Verify.ET: [home](https://verify.et/), [API docs](https://verify.et/docs/api), [pricing](https://verify.et/pricing), [terms](https://verify.et/terms), [Telebirr guide](https://verify.et/verify/telebirr)
- Verify Checkout: [home](https://checkout.verify.et/), [docs](https://checkout.verify.et/docs), [full docs text](https://checkout.verify.et/llms-full.txt), [OpenAPI, version 2026-06-01](https://checkoutapi.verify.et/openapi/public-api.json), [pricing](https://checkout.verify.et/pricing), [terms](https://checkout.verify.et/terms)
- Public Telebirr receipt URL and the Ethiopian-IP restriction, from community libraries: [cheki](https://pypi.org/project/cheki/), [ethiobank_receipts](https://awesome.ecosyste.ms/projects/github.com%2Fnahomal%2Fethiobank_receipts), [verpay](https://github.com/robiabebe/verpay)
