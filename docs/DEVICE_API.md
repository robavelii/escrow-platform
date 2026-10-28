# Device API (wire contract)

How the Telebirr USSD Manager talks to the backend. The app implements this as of roadmap 3.2. The backend serves all of it as of 3.5 (`api` module, `DeviceApiController`; the device gateway in `devices.DeviceGateway`).

Design and threat model: [`DEVICE_GATEWAY_PLAN.md`](DEVICE_GATEWAY_PLAN.md) §4.

## Transport

- Base URL `https://<backend>/device/v1`. HTTPS only.
- **TLS is pinned.** The app trusts system CAs only, and additionally pins the backend's public keys: at least two SHA-256 SPKI pins, a primary and a backup. A connection without a matching pin fails.
- Bodies are JSON (UTF-8). Binary values (nonces, keys, certificates, signatures) are **base64url without padding**. Amounts are decimal strings, never numbers.
- Errors are RFC 9457 `application/problem+json`. The `type` values the app acts on are listed under each endpoint.

## Keys

| Key | Where it lives | Used for |
|---|---|---|
| **Device key** | Android Keystore, EC P-256, non-exportable, StrongBox when available. Generated once, at enrolment, **with the enrolment challenge as its attestation challenge**: the enrolment attestation proves this very key is hardware-backed on an intact phone. | Signing every request, and the nonce of each re-attestation |
| **Attestation key** | Android Keystore, generated fresh for each re-attestation with the server's challenge, then deleted | Proving the phone's integrity now |
| **Command key** | Backend (secret store). Its public key (SPKI) is built into the app. | Signing every command. The app executes nothing it cannot verify with this key. |

## Signed requests

Every request except the two enrolment calls carries:

```
X-Device-Id:        <device UUID>
X-Device-Timestamp: <epoch milliseconds>
X-Device-Nonce:     <16 random bytes, base64url>
X-Device-Signature: <ECDSA P-256 / SHA-256 signature by the device key, DER, base64url>
```

The signature covers this canonical text, joined with `\n`:

```
ESCROW-DEVICE-V1
<METHOD>
<path including the query string, e.g. /device/v1/commands/next>
<timestamp>
<nonce>
<lowercase hex SHA-256 of the body bytes; of the empty string when there is no body>
```

Test vectors for this text are in [`fixtures/device-api/canonical-requests.json`](../fixtures/device-api/canonical-requests.json). The app and the backend are both tested against them.

The backend rejects with `401` and type `urn:escrow:problem:request-signature`: an unknown device, a bad signature, a timestamp more than 60 s from its clock, or a nonce seen in the last 10 minutes.

Requests that need a current integrity ticket also carry `Authorization: Ticket <token>`. A missing, expired or revoked ticket gets `401` with type `urn:escrow:problem:ticket-required`, and the app re-attests before trying again.

## Endpoints

### Enrolment (unsigned: the device has no key yet)

`POST /enrolment/challenge` → `200 {"challengeId", "nonce", "expiresAt"}`

`POST /enrolment` with `{"challengeId", "chain": [leaf, …, root], "label", "enrolmentCode"}`
- `201 {"deviceId", "ticket", "ticketExpiresAt"}`
- `403` type `urn:escrow:problem:attestation-failed`, with `"failure"` (an `AttestationFailure` name)
- `409` type `urn:escrow:problem:challenge` (used, expired or unknown)

`enrolmentCode` is a one-time code an operator issues in the console, so a valid phone running our signed APK still cannot enrol itself without a person.
- **The code:** 12 characters (Crockford base32, dashes ignored). It lives 30 minutes and is stored only as a hash.
- **Its operator:** each code is bound to the operator who issued it, and each operator holds at most 3 unused codes.
- **One use:** presenting a code with a fresh challenge uses it up, whatever the outcome.
- **A bad code** (unknown, expired or used) gets `403` type `urn:escrow:problem:enrolment-code`. A key that is already enrolled gets `409` type `urn:escrow:problem:already-enrolled`.
- **Rate limit:** the two unsigned enrolment calls share one global limit, 20 a minute by default, with `429` type `urn:escrow:problem:rate-limited`.

### Attestation (signed, no ticket needed)

`POST /attestation/challenge` → `200 {"challengeId", "nonce", "expiresAt"}`

`POST /attestation` with `{"challengeId", "chain": [...], "nonceSignature"}`. `nonceSignature` is the device key's signature over the raw nonce bytes.
- `200 {"ticket", "ticketExpiresAt"}`
- `403` type `urn:escrow:problem:attestation-failed`, with `"failure"`: the device is now **quarantined**
- `423` type `urn:escrow:problem:device-quarantined`: the attestation passed, but the device waits for an operator release

Tickets live at most **15 minutes**. The app refreshes when less than 3 minutes remain.

### Commands (signed; ticket required except for results)

`GET /commands/next` is a long poll: `200` with a command envelope, or `204` after up to 30 s.
- **Which commands:** the backend issues PAYOUT commands to the phone assigned to the wallet (an approved `ASSIGN_PAYOUT_DEVICE` request), one at a time: a phone gets the next command only once it has reported the last.
- **Delivery:** each command is delivered once, only to an ACTIVE device holding a valid ticket, and only while at least 60 s of its life remain.
- **Online:** polling is how the backend knows the phone is there. Payouts wait while the phone has not polled for 2 minutes. Only one poll per device waits at a time; a second, concurrent one returns at once.

```json
{ "command": "<base64url of the command JSON bytes>", "signature": "<base64url ECDSA P-256 / SHA-256 by the command key>" }
```

The command JSON:

```json
{
  "id": "<UUID, single-use forever>",
  "deviceId": "<this device>",
  "type": "PAYOUT | BALANCE_CHECK",
  "issuedAt": "<ISO-8601 instant>",
  "expiresAt": "<ISO-8601 instant, at most 10 minutes after issuedAt>",
  "payload": { "intentId": "…", "recipient": "<MSISDN>", "amount": "4950.00", "currency": "ETB", "menuScript": "1" }
}
```

**The app executes a command only if all of these hold. It rejects it otherwise and executes nothing:**
- the signature verifies with the built-in command key, over exactly the bytes in `command`
- `deviceId` is this device
- it has not expired, and `issuedAt` is no later than 60 s in the future
- **its `id` has never been seen before**: the app checks its journal, which survives restarts
- the type is known, and the payload is valid for it
- the app holds a current ticket

`POST /commands/{id}/ack` with `{"state": "VERIFIED" | "STARTED" | "USSD_DONE"}` (ticket required)
- `204` when accepted, including a repeat of an accepted state. `404` type `urn:escrow:problem:unknown-command` when the command is not this device's.
- `409` type `urn:escrow:problem:command-state` when the step is out of order (STARTED before VERIFIED), or STARTED comes too late: the command expired, was given up, or already has a result.
- **STARTED is the gate for dialling.** The app dials only after the backend has accepted STARTED, and the backend accepts it only before the command expires and while the ticket is valid. So a command the backend never saw STARTED for was never dialled, and the backend may fail it safely once it expires.

`POST /commands/{id}/result` with `{"status": "SUCCEEDED" | "FAILED" | "UNKNOWN" | "REJECTED", "reason", "evidence": {...}}` (no ticket needed, so a result still arrives from a phone whose ticket lapsed)
- `204` when recorded, or when the same status was already recorded. `409` type `urn:escrow:problem:command-state` for a different status than the one recorded: the first result is final, and the backend raises an alert.
- Evidence keys other than those listed below are dropped.
- `REJECTED`: the app refused the command before anything started (bad signature, replay, expired, unsupported). Nothing was done.
- `FAILED`: definitely not executed, e.g. the USSD menu refused the transfer before the PIN step.
- `UNKNOWN`: it may have executed (crash, reboot or timeout after the PIN). The backend's resolver takes over, and **the command is never sent again**.

**PAYOUT commands:**
- **Script version:** `menuScript` names the menu script version the payout must run with. A device holding another version refuses it as FAILED, before dialling.
- **Evidence:**
  - always `transcript`: the screens seen, with the typed number and the recipient's name replaced by `<recipient>` and `<name>`
  - always `menuScript`
  - on `SUCCEEDED`, also `transactionId`, `serviceFee`, `vat` and `smsDedupeKey` from the matching debit SMS, plus `recipientName` (the account holder Telebirr showed)
- **What SUCCEEDED means:** the device reports it only when that debit SMS arrived within 3 minutes of the USSD session. The backend still corroborates it (balance delta, Verify.ET in 3.7).

**How the backend settles a payout:**

| What it has | Payout |
|---|---|
| A debit SMS from this device (`POST /events/sms`), re-parsed by the backend: exactly the amount, a number that fits the recipient, written after STARTED, claimed by no other payout, and fitting no other started payout | SUCCEEDED, whatever the device reported. The fee in the SMS is booked. |
| No STARTED: the command expired uncollected, expired unstarted, or the device reported before starting | FAILED. Nothing was dialled. |
| STARTED, then FAILED from a device that is not quarantined | FAILED once 6 minutes have passed since the report (the menu refused the transfer before the PIN). Until then a debit SMS may still prove it was sent, and the retry cannot start. |
| STARTED, then UNKNOWN or REJECTED, or FAILED from a quarantined device | UNKNOWN |
| STARTED, then SUCCEEDED or silence, with no fitting SMS 30 minutes after expiry | UNKNOWN |

- **Late SMS:** a debit SMS that arrives later still settles an UNKNOWN payout.
- **SMS after the report:** an SMS that Telebirr dated more than 5 minutes after a payout's result was reported is not that payout's, because its USSD session was already over.
- **Ambiguous SMS:** one that still fits more than one started payout settles none, and raises an alert.
- **Contradictions:** a debit SMS for a payout already recorded as failed, or a success reported for a payout that never started, pauses all payouts and quarantines the device.
- **Recipients:** payouts go only to Ethio telecom numbers (`09…` or `2519…`), the only form a debit SMS shows that can be matched.
- **Stuck commands:** if a device will never report a command (lost or wiped), two operators can give it up with `ABANDON_DEVICE_COMMAND`. A queued command expires; a delivered one is recorded as UNKNOWN, which frees the device.
- **One wallet per device:** a device pays out from one wallet at a time. Delivery and STARTED also need the payout still open and the device still assigned to the wallet.
- **Trust:** all of this trusts the device key to report SMS faithfully. A device whose key is stolen can forge SMS; wallet reconciliation (and Verify.ET in 3.7) are the checks against that.

### Menu scripts

`GET /menu-script` (signed, ticket required) returns the current script as `{"script": "<base64url of the JSON bytes>", "signature": "<base64url ECDSA P-256 / SHA-256 by the command key>"}`.
- **What the device accepts:** only a script that verifies with the built-in command key and is newer than the one it holds. It re-verifies the script whenever it loads it.
- **Format:** [`apps/ussd-manager/menu-scripts/README.md`](../apps/ussd-manager/menu-scripts/README.md).
- **Source:** the backend serves `apps/ussd-manager/menu-scripts/telebirr.json`, packaged at build time, and puts its version in every PAYOUT command. `503` type `urn:escrow:problem:menu-script-unavailable` when there is no script or no command key.

### Events

**Every signed request:**
- **Rate limit:** each device is limited to 120 requests a minute by default (`429` type `urn:escrow:problem:rate-limited`).
- **Body size:** bodies are capped at 64 KB (`413` type `urn:escrow:problem:request-too-large`).
- **Idempotency:** device routes are outside the customer API's `Idempotency-Key` filter. Devices make retries safe themselves, through SMS dedupe keys and single-use command IDs.

`POST /events/integrity-failed` with `{"reason"}` (signed, no ticket). The backend quarantines the device.

**A quarantined device's SMS and balance events are refused** with `423` type `urn:escrow:problem:device-quarantined`.

`POST /events/balance` (signed, no ticket) with `{"balance": "1234.56", "observedAt": "<instant>", "source": "USSD" | "SMS"}`: a wallet balance the device read.
- **`200`** with `{"status": "MATCHED" | "SHORTFALL" | "SURPLUS"}`: the balance was reconciled against the ledger (3.6).
- **`422`** type `urn:escrow:problem:observation-refused`: the reading is too old or dated in the future.

`POST /events/sms` (signed, no ticket, so SMS evidence keeps flowing while a ticket is refreshed) with:

```json
{
  "dedupeKey": "<Telebirr transaction id, or sha256:<hex of the body> when the SMS has none>",
  "sender": "127",
  "receivedAt": "<when the phone received it>",
  "body": "<the SMS exactly as received>",
  "timeSuspect": false,
  "source": "BROADCAST | RESCAN",
  "parsed": { "kind": "CREDIT | DEBIT | BALANCE", "amount": "2206.02", "balance": "4624.92", "transactionId": "…",
              "counterpartyName": "…", "counterpartyPhone": "2519****9571", "serviceFee": "…", "vat": "…",
              "occurredAt": "<the time in the body, EAT>" }
}
```

- **What the app sends:**
  - Only sender `127`, and only credit, debit and balance messages.
  - Each transaction once (by `dedupeKey`), whether it came live or from an inbox re-scan, which catches missed broadcasts.
  - `timeSuspect` marks a body time far from the arrival time. One real SMS says the year 2611.
- **How the backend must treat it:**
  - **An SMS is a hint, never evidence.** Funding needs a matching balance delta (DEVICE_GATEWAY_PLAN), and the backend re-parses `body` itself.
  - It deduplicates on **its own key**, not the device's `dedupeKey`: the transaction ID it parses from `body`, or a hash of the body, through the event inbox (2.3).
  - A live broadcast and a re-scan of the same SMS are one event. A different body under the same transaction ID is a conflict, kept for review.
- **What the backend answers:** `202` with `{"status": "ACCEPTED" | "DUPLICATE" | "CONFLICT" | "IGNORED"}`. `IGNORED` means the body isn't a Telebirr transaction SMS.
- **Balance readings:** the wallet balance in a newly stored SMS is a reading for reconciliation, but only when the time in its body is within minutes of its arrival.
- **Deposits (3.5):** a credit SMS funds an escrow only when this device's `*127#` balance checks (`source: USSD`) just before and just after it reached the backend show the balance rose by at least the sum of every credit SMS the device reported in between. The balance in an SMS never counts for this: it is as spoofable as the SMS. So the app:
  - **posts the credit SMS first, then runs a `*127#` balance check and posts it**, so the check lands after the SMS.
    Telebirr shows no balance on screen: Query Balance closes with "Your request is being processed" and the balance
    comes in an SMS from 127. The app takes the balance SMS that answers its own query (received after the query
    started, within two minutes) and posts that as `source: USSD`. An SMS can be spoofed, but one that must answer a
    query the phone just made is much harder to fake; wallet reconciliation and Verify.ET stay the checks behind it;
  - runs a balance check at least every 15 minutes while idle, so there is always a recent "before" (the backend looks back 30 minutes at most);
  - expects a credit with no balance check after it within 15 minutes to be left to an operator (`UNCORROBORATED`).

## The journal and crash recovery (app side)

Every command passes through an append-only journal on the phone before anything happens. Each record is encrypted with AES-GCM under a Keystore key, and written with `fsync`:

```
RECEIVED → VERIFIED → STARTED → USSD_DONE → CONFIRMED → REPORTED
                   ↘ REJECTED → REPORTED
```

On every start, the app replays the journal. For each command not yet `REPORTED`:

| Last state | Action | Re-executes? |
|---|---|---|
| `RECEIVED` / `VERIFIED` / `REJECTED` | Report `REJECTED` ("interrupted before start") | No: nothing started |
| `STARTED` / `USSD_DONE` | Report `UNKNOWN` and collect evidence (SMS, balance) | **Never** |
| `CONFIRMED` | Re-send the recorded result | No |

A torn last record, for example from power lost mid-write, is cut off. The command it belonged to is then reported from its last complete state. This is safe because the app dials only after `STARTED` is on disk, so a torn `STARTED` means the dial never began.

Damage anywhere else, or a record that won't decrypt, means the app refuses to run. The file is left untouched: forgetting what was done is the one thing the journal must never do.
