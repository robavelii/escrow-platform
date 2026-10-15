# Prototype Payment Rail: Dedicated Android Device Gateway

Status: draft v1. This is the payment rail for the **demo prototype**. It plugs into the engine in `IMPLEMENTATION_PLAN.md` as one more `PaymentProvider` adapter.

## Goal

Demonstrate a working escrow end to end with real Telebirr money and no third-party gateway:

1. The buyer sends Telebirr to **our number**, which is a SIM in a dedicated Android phone.
2. The phone detects the deposit and reports it to the backend, which marks the escrow **FUNDED**.
3. The money sits in the phone's wallet while the deal runs.
4. On release or refund, the backend sends a signed command to the phone. The phone pays the seller (or buyer) through Telebirr USSD and reports evidence back.

Migrating to Chapa or the Telebirr API later means swapping this adapter. The escrow engine, ledger, state machine and UI stay unchanged.

## Prototype ground rules

These are non-negotiable for the demo.

- **Participants:** only the team and known testers. No public users.
- **Amounts:** small. Cap total funds held on the device, for example 20,000 ETB, and keep it below the wallet's KYC-tier limits.
- **Telebirr may freeze a personal wallet** that shows commercial-looking patterns. Keep a second registered wallet and SIM ready so a demo can't be killed by one freeze.
- **The phone is a hot wallet** because it holds the PIN. Physical security and a low balance are the main controls (§6).
- Moving from demo to real customers still requires the legal gates (G0–G2) in the main plan.

---

## 1. Architecture

```
 Buyer's phone                              Seller's phone
   │ Telebirr P2P transfer                      ▲ Telebirr P2P transfer
   ▼                                            │
┌──────────────────────── Telebirr USSD Manager (internal app) ───────────────────────┐
│  SmsReceiver ──┐                                         ┌── UssdExecutor           │
│  (Telebirr     │     Local journal (SQLite, WAL)         │   (AccessibilityService  │
│   sender only) ├──►  every event & command persisted ◄───┤    drives *127# menus)   │
│  BalanceProbe ─┘     BEFORE acting                       └── EvidenceCollector      │
│                              │  ▲                           (debit SMS + balance)   │
│                     DeviceAgent (foreground service)                                │
│                 signs every request with Keystore key, verifies command signatures  │
└──────────────────────────────┼──┼───────────────────────────────────────────────────┘
                 outbound HTTPS│  │ long-poll for commands (device never listens on a port)
                               ▼  │
┌────────────────────── Backend (Spring Boot, from main plan) ──────────────────────────┐
│ device-api ─► device_inbox (SMS, balances, results) ─► DeviceGatewayProvider adapter  │
│ escrow engine · ledger · payout worker · UNKNOWN resolver · reconciliation · console  │
└───────────────────────────────────────────────────────────────────────────────────────┘
```

Principles:

- **The phone is dumb and careful.** It executes signed commands, collects evidence and reports. It makes no business decisions.
- **The backend never trusts a single signal.** A deposit needs an SMS plus a matching balance increase. A payout needs a debit SMS or a matching balance decrease.
- **One USSD session at a time.** Payouts are strictly sequential, roughly 1–2 per minute, which is fine for a demo. That throughput ceiling is one of the reasons to migrate later.

---

## 2. Deposit flow (money in)

```
1. Escrow → AWAITING_DEPOSIT. The buyer sees: "Send exactly 5,000.37 ETB to 09XXXXXXXX
   from your registered number 09YYYYYYYY before 18:00."
   (The unique centime suffix identifies the escrow. Telebirr P2P has no reliable reference field.)
2. The buyer sends the money in their Telebirr app or *127#.
3. The phone receives the Telebirr credit SMS.
   SmsReceiver: drop it unless the sender ID is the official Telebirr sender → persist raw SMS to the journal
   → POST /device/v1/events/sms (signed)
4. The phone immediately runs a balance check (*127# → balance) → POST /device/v1/events/balance
5. Backend: insert into device_inbox (dedupe on telebirr_txn_id) → parse →
   match: amount == 5,000.37 AND sender MSISDN/name ≈ buyer AND inside the time window
   AND balance_after − balance_before == amount (accounting for other events in between)
6. All checks pass → standard engine transaction:
   lock escrow, ledger Dr asset:device_wallet / Cr buyer-held, state → FUNDED, outbox event
   Anything ambiguous → DEPOSIT_REVIEW in the operator console (a human matches it or orders a refund)
```

**Alternative path: deposit-by-reference.** The buyer can instead paste the Telebirr transaction number. The backend verifies it through Verify.ET (receiver, amount, time and first use) and funds without the device, up to a cap. Above the cap it also needs the balance delta from step 4. This needs no unique centimes. See [`VERIFY_ET_PLAN.md`](VERIFY_ET_PLAN.md) §4.

Safeguards:

- **A missed SMS broadcast is caught:** the agent also re-reads the SMS inbox every few minutes, and the backend dedupes by Telebirr transaction ID.
- **A spoofed SMS is caught:** a fake SMS has no matching balance increase, so it never funds an escrow.
- **Wrong amount or unknown sender:** the money is credited to `liability:unallocated_receipts` and goes to manual review.

**As built (3.5):**

- **Unique amount.** `DeviceDeposits.instructions` gives a waiting escrow its deposit **less** 1–99 centimes, unique among the wallet's unreleased amounts and not reused for 7 days after release, so a late payment for an old escrow never fits a new one. The platform absorbs the centimes (`expense:deposit_matching:telebirr:{wallet}`); the buyer never pays more than agreed. The buyer's number is the escrow's Telebirr refund destination; without one the device path is refused and the buyer pays by reference.
- **Balance delta.** A credit SMS counts only when the same device's `*127#` checks just before and just after it (by when they reached the backend) show a rise of at least the sum of **every** credit SMS that device reported between them. A spoofed SMS adds to the sum but not to the balance, so nothing in that window funds automatically. Payouts in the window lower the delta, which can only send a genuine credit to review. The windows are consecutive checks, so one rise never confirms credits in two windows. SMS-stated balances never count.
- **Recorded once.** Both paths claim the Telebirr transaction in `telebirr_receipts` before posting. Confirmed money that fits no escrow is posted Dr cash / Cr `liability:unallocated_receipts:telebirr:{wallet}` and alerted; the escrow it was probably for (the unique amount's, or the only waiting one from that sender) goes to `DEPOSIT_REVIEW`. If the buyer also submitted the reference, the claim allocates it instead (Dr unallocated / Cr buyer-held): a verified reference plus the balance delta funds at any amount and despite a verify-only pause. A capped or paused claim waits up to 10 minutes for that before review.
- **Residual risk.** A spoofed SMS in the same window as a real credit whose own SMS was lost can take that credit's money; the real credit then shows up unconfirmed and goes to an operator. Bounded by the window (≤ 30 minutes), the sender check and the per-escrow limit. Checking device credits through Verify.ET, as payouts are since 3.7, would close it; not built yet.

---

## 3. Payout flow (money out)

```
Backend (payout worker)                          Device
1. TX A: intent SUBMITTED, state PAYOUT_IN_FLIGHT,
   ledger Dr seller-owed / Cr payouts-in-flight      (commit first)
2. Build command {id, PAYOUT, to=09ZZ…, amount=4950.00,
   expires_at=+10min, nonce} and sign it with the backend key
                         ── long-poll ──►  3. Verify the signature, expiry, nonce (unused), and local limits
                                           4. Journal: STARTED  ← persisted BEFORE dialing
                                           5. Balance check → balance_before
                                           6. UssdExecutor: *127# → Send money → recipient →
                                              amount → PIN → confirm; capture each screen (redacted)
                                           7. Journal: USSD_DONE (+ final screen text)
                                           8. EvidenceCollector: wait ≤ 5 min for the debit SMS
                                              (txn ID, amount, recipient), then balance check → balance_after
                         ◄── signed result ── 9. Report SUCCEEDED / FAILED / UNKNOWN + evidence
10. SUCCEEDED → ledger Dr payouts-in-flight / Cr device_wallet (+ fee expense), state RELEASED,
    receipt to both parties with the Telebirr txn ID
    FAILED (definitive, e.g. "insufficient balance" or "invalid recipient" shown before the PIN step)
      → reverse the entries, state → RELEASE_PENDING
    UNKNOWN → PAYOUT_UNKNOWN → resolver (below)
```

### How the device classifies the result

| Evidence | Result |
|---|---|
| Debit SMS matching amount and recipient, **or** balance dropped by exactly amount + fee with no other activity | **SUCCEEDED** |
| USSD rejected the request *before the PIN was submitted* (bad number, low balance) | **FAILED**, safe to retry |
| PIN submitted, then timeout, dropped session, crash, reboot, or no SMS and an unclear balance | **UNKNOWN** |
| A USSD "success" screen with no SMS or balance confirmation | Pending only. Keep collecting evidence; this alone is never treated as success. |
| The debit-SMS transaction ID is verified through Verify.ET (amount, receiver = payout destination) | Independent corroboration of SUCCEEDED, from the provider's receipt rather than the phone. **Required** whenever a Verify.ET key is configured (3.7); a contradicting receipt pauses payouts and quarantines the phone. See [`VERIFY_ET_PLAN.md`](VERIFY_ET_PLAN.md) §5. |

### UNKNOWN resolver

The resolver never re-dials. It works through these steps in order:

1. Keep watching for a late debit SMS for up to 30 minutes. Verify any transaction ID it carries through Verify.ET.
2. Run a balance check and compare it with the expected balance computed from the journal.
3. Still unclear → raise an operator alert. The operator checks the Telebirr transaction history on the device screen and records the finding. Any retry needs a second operator's approval.

### Crash and reboot recovery on the device

- On startup, the agent finds every journal entry in `STARTED` or `USSD_DONE` that has no reported result.
- For each one it enters evidence-collection mode (step 8) and reports what it finds.
- **It never re-executes a command.**
- Command IDs are single-use: the device refuses any ID already in its journal.

---

## 4. Telebirr USSD Manager (internal Android app, Kotlin)

### Build stack: fully native, no cross-platform layer

**Use Kotlin and the Android SDK only. No Flutter, React Native or any WebView-based UI.** There are two reasons:

- Everything this app does is a native Android API: AccessibilityService, SMS receivers, the Keystore, foreground services, telephony and device policy. A cross-platform framework would still need native plugins for all of it.
- A cross-platform framework adds a second runtime, a JS or Dart bridge, and third-party plugins that all sit next to the PIN.

| Concern | Choice |
|---|---|
| Language / UI | Kotlin, Jetpack Compose. `minSdk 29` (Android 10), `targetSdk` current. |
| Persistence | The command journal is an append-only file. Each record is AES-256-GCM-encrypted under a Keystore key and fsync'd, with a torn tail cut off on replay (see [`DEVICE_API.md`](DEVICE_API.md)). Room with SQLCipher stays an option for richer local data (SMS, balances) in 3.3. |
| Networking | OkHttp. A `network_security_config` blocks cleartext and pins the backend certificate (with a backup pin). |
| Keys and secrets | Android Keystore, **StrongBox** where the hardware supports it. A non-exportable Ed25519/ECDSA device key. The PIN is wrapped with an AES-GCM key that requires recent user authentication (`setUserAuthenticationParameters`) or an unlocked device. |
| Device attestation | **Android Key Attestation** at enrolment **and on every launch** (see *Boot integrity gate* below). The backend verifies the certificate chain, a hardware-backed key, a locked bootloader (`deviceLocked = true`, `verifiedBootState = VERIFIED`) and the app signing certificate digest. Enrolment is refused otherwise. |
| App lock | `BiometricPrompt` (strong biometric or device credential) to open the UI |
| Screen protection | `FLAG_SECURE` on every window, which blocks screenshots, screen recording and display in the recents view |
| Manifest hardening | `allowBackup=false`, `dataExtractionRules` excluding everything, `debuggable=false`, minimal exported components (only the accessibility service and SMS receiver, each permission-guarded) |
| Integrity checks | Runtime root and hook checks (su binaries, Magisk, Frida/Xposed artifacts, debugger attached), plus signature self-check. Any failure → refuse commands and report. |
| Build | R8 minify and obfuscation; release APK signed with an offline key (APK Signature Scheme v3); Gradle dependency verification; reproducible build in CI |
| Dependencies | **AndroidX, OkHttp, Room and SQLCipher only.** No analytics, ads, Firebase or crash SDKs. Crash reports go to our own backend, redacted. |
| Distribution | Sideloaded internal APK, never on the Play Store. Updates come only as backend-announced versions verified against our signing certificate. |

### Boot integrity gate: checked on every launch, fails closed

The bootloader on the target phone is locked. The app proves that again **every time it starts**, and **denies all access** whenever it can't.

**When it runs**
- on cold start
- on every return to the foreground
- immediately before every command is executed
- every 15 minutes while the app is running

**Stage 1: local check.** No network is needed. All of these must pass before any UI beyond the "Access denied" screen is shown:

1. The app generates a fresh hardware-backed attestation key, using a random local challenge.
2. It parses the attestation extension (OID `1.3.6.1.4.1.11129.2.1.17`). It requires:
   - `RootOfTrust.deviceLocked == true`
   - `verifiedBootState == Verified`
   - `attestationSecurityLevel` of TEE or StrongBox, not Software
3. System properties must agree. These alone can be spoofed, so they are a supporting signal only:
   - `ro.boot.verifiedbootstate == green`
   - `ro.boot.flash.locked == 1`
   - `ro.boot.vbmeta.device_state == locked`
4. No root or hook indicators, no debugger attached, the app is not debuggable, and the APK signing certificate matches the pinned digest.

**Stage 2: remote check.** This is required before any money command.

1. The app asks the backend for a nonce and generates a new attestation key with that nonce as the challenge.
2. It sends the full certificate chain to the backend.
3. The backend:
   - verifies the chain up to Google's attestation root
   - checks Google's attestation revocation list
   - checks the nonce, `deviceLocked`, `verifiedBootState`, the security level, the app package name and the signing digest
   - checks the OS patch level against a minimum
4. If everything passes, the backend issues a signed **integrity ticket** valid for 15 minutes.
5. The backend issues no commands to a device that lacks a valid ticket. The app also refuses to execute a command without one.

**Fail-closed rules**
- Any exception, missing extension, parse error, timeout, or "unknown" result counts as a **failure**. There is no "allow on error" path.
- On failure the app locks to the "Access denied" screen and wipes its in-memory secrets. The PIN vault key is never unwrapped. It sends a `DEVICE_INTEGRITY_FAILED` event when it has a network connection, and the backend marks the device `QUARANTINED`.
- Leaving quarantine needs an operator action in the console **plus** a fresh passing attestation.
- Without a network connection, Stage 1 can still pass, but no command can execute because there is no ticket.

**Tests**
- Unit tests for the attestation parser, using recorded certificate chains: locked/verified, unlocked, software-level, and malformed.
- A test showing the gate denies access on every injected failure.
- Backend tests for chain verification and the replay of an old nonce.

### Components

| Component | Implementation |
|---|---|
| `DeviceAgentService` | Foreground service, starts on boot, exempt from battery optimisation. Holds a wake lock during USSD sessions. |
| `CommandClient` | OkHttp long-poll to `GET /device/v1/commands/next`. Every request is signed (Ed25519 key generated in Android Keystore at enrolment). The backend's public key is pinned for command verification, plus TLS certificate pinning. |
| `SmsReceiver` | `SMS_RECEIVED` broadcast filtered to the Telebirr sender ID, with a periodic inbox re-scan (`READ_SMS`) |
| `UssdExecutor` | **Primary:** `AccessibilityService` that reads the USSD dialog from the phone/dialer app and fills inputs and buttons step by step (the technique the former Hover SDK used). **Probe first:** `TelephonyManager.sendUssdRequest` works only for single-step codes such as balance checks. |
| `MenuScript` | The Telebirr menu tree as **data** (JSON: expected prompt regex → input), downloaded from the backend and versioned. Any unexpected prompt aborts the session before the PIN step, or marks UNKNOWN after it. |
| `Journal` | Append-only encrypted file (above). States: `RECEIVED → VERIFIED → STARTED → USSD_DONE → CONFIRMED → REPORTED`, or `→ REJECTED → REPORTED`. Replayed on every start; crash recovery never re-executes. |
| `Heartbeat` | Every 30 s: battery, charging state, signal strength, SIM state, last balance, app and menu-script version, queue depth |
| `PinVault` | PIN encrypted with a Keystore-backed key. It is decrypted only inside `UssdExecutor`, and never logged, sent or shown. |

Device API (all requests signed and timestamped, nonces single-use):

```
GET  /device/v1/commands/next           → signed command or 204 after 30 s
POST /device/v1/commands/{id}/ack       {state: VERIFIED|STARTED|USSD_DONE}
POST /device/v1/commands/{id}/result    {status, telebirr_txn_id, balance_before, balance_after,
                                          ussd_transcript_redacted, sms_raw}
POST /device/v1/events/sms              {raw, sender, received_at, sim_slot}
POST /device/v1/events/balance          {balance, observed_at, source: USSD|SMS}
POST /device/v1/heartbeat               {…}
```

---

## 5. Backend changes (small)

- **`DeviceGatewayProvider`** implements the existing `PaymentProvider` port:
  - `submit_payout` queues a device command.
  - `lookup` returns the latest evidence collected for that command.
  - deposits arrive through `device_inbox` instead of webhooks.
- **New tables:**
  - `devices`: id, public key, MSISDN, status, last heartbeat
  - `device_commands`: id, type, payload, signature, state, expires_at, `UNIQUE(payment_intent_id)`
  - `device_inbox`: SMS and balance events, `UNIQUE(device_id, telebirr_txn_id)`
  - `device_balance_observations`
- **Ledger account** `asset:provider:telebirr:{wallet_id}`. It is keyed by wallet, not by device, so that the device and Verify.ET act as evidence sources for the same wallet (VERIFY_ET_PLAN §3.1).
- **Continuous reconciliation:** every 15 minutes, and after every payout, compare the observed wallet balance with the ledger balance. A mismatch triggers an auto-pause and an alert.
- **Limits:**
  - maximum per payout
  - maximum per day (stay under the Telebirr tier limit)
  - maximum total held on the device
  - device offline for more than 2 minutes → payouts paused, and buyers are told deposits may be delayed
- **Operator console additions:**
  - device health panel
  - live journal view
  - DEPOSIT_REVIEW and PAYOUT_UNKNOWN queues
  - a "pause device" button

---

## 6. Device security (it is a hot wallet)

The device agent is an **internal-only app called "Telebirr USSD Manager"**:

- It is sideloaded as an APK signed with our own key. It never goes on the Play Store, and only the backend knows it exists.
- It runs on an **existing phone with no factory reset**.

Keeping the app internal stops outsiders from installing it. It does **not** protect the wallet. The PIN and SMS live on the phone, so **any other app on that phone holding Accessibility, SMS or screen-capture permission can read them.** Securing the phone is therefore the control that matters, and every step below works without a reset.

### Phone hardening (no reset)

1. **Dedicate it.** From now on the phone is used only for this. Nobody uses it as a daily phone and nobody carries it around.
2. **Remove what isn't needed.** Uninstall or disable every app that isn't required: social apps, browsers other than one, games, VPNs, "cleaner" or "booster" apps, remote-control apps.
3. **Audit dangerous permissions** and revoke them from everything except our app, the dialer and the SMS app:
   - Settings → Accessibility, or `adb shell settings get secure enabled_accessibility_services`
   - SMS permission holders, or `adb shell appops query-op READ_SMS allow`
   - Device admin apps, notification access, and "Display over other apps"
4. **Sign out of personal accounts.** Remove personal Google, Telegram and WhatsApp accounts. Optionally keep one dedicated Google account for updates only.
5. **Lock it down.**
   - Strong screen lock (6+ digit PIN), with the screen timeout kept short except while charging on the desk
   - SIM PIN on
   - "Install unknown apps" off for every app once our APK is installed
   - Developer options and USB debugging off outside maintenance windows
6. **Use App Pinning** (Settings → Security → App pinning) to keep the Manager in the foreground. This is built in and needs no Device Owner.
   - Optional, stronger kiosk mode without a reset: `dpm set-device-owner` works when **no accounts** are on the phone. Remove all accounts first; you can re-add one afterwards if needed.
7. **Android 13+ sideloading.** You must enable "Allow restricted settings" under App info before Android lets the Manager use Accessibility or SMS. Do this once, then turn off unknown-app installs again.
8. **Update** the OS and security patches before go-live, then freeze app updates during demos.

### Controls inside the Manager

- **App lock.** The operator needs a PIN or biometric to open the Manager UI, and the PIN vault is unlocked only for USSD execution.
- **Operator screens:**
  - live status (online, balance, signal, battery)
  - command queue and journal
  - current USSD session (redacted)
  - **Pause** (stops executing commands locally)
  - **Approve-on-device mode**: every payout waits for a tap on the phone before dialing. This is useful for demos and as the semi-automatic fallback.
- **Self-checks.** On start and every hour, the Manager checks that it is the only enabled Accessibility service, that no other app holds SMS permissions, and that the phone isn't rooted. If any check fails, it reports to the backend and refuses commands until an operator clears it.
- **Device-side checks.** The phone verifies the signature, expiry and nonce on every command, and enforces its own per-payout and daily limits. A compromised backend endpoint therefore still can't drain the wallet beyond those limits.

### Operational controls

- **Physical security.** Keep the phone in a locked location, always charging, with a power bank or UPS.
- **Low balance.** Total held never exceeds the cap, so the worst-case loss is bounded.
- **Two-person approval.** Payouts above a threshold need two operators before the backend signs the command.
- **Rotation and revocation.** Rotate keys on any suspicion. Revoking the device key in the console stops it immediately.

---

## 7. Implementation plan (≈ 8 weeks to a working demo)

### Week 1: Discovery on the real phone (do this first; it decides feasibility)

- [ ] Prepare the existing phone using §6 "Phone hardening (no reset)". Record its model, Android version and security patch level. Android 11+ is preferred; if it runs a heavily customised OS skin, test USSD automation on it early.
- [ ] Register the Telebirr wallet at the highest available KYC level and note its daily and balance limits.
- [ ] Manually record the full `*127#` menu tree for: balance, send money, transaction history. Note the prompts, timeouts and error texts.
- [ ] Collect 10+ real samples each of the **credit SMS, debit SMS and balance SMS**. Redact and store them as parser test fixtures. Confirm the official sender ID and which fields appear (txn ID, sender name/phone, masked or not, balance).
- [ ] Spike: can an AccessibilityService on this phone read the USSD dialog and enter text? Can `sendUssdRequest` run the balance check?
- [ ] **Go/no-go:** if automated USSD fails on this phone, try a second model. If that fails too, use the semi-automatic fallback (§8).

### Weeks 2–4: Backend core

This follows Phases 0–1 of the main plan, trimmed for the demo:

- [ ] ledger, state machine, timers, audit
- [ ] provider port
- [ ] `SimulatedProvider`

### Weeks 2–5: Device agent (in parallel)

- [ ] Enrolment and keys, signed long-poll client, heartbeat.
- [ ] SMS receiver and parser (driven by the fixtures), balance probe.
- [ ] Journal plus crash-recovery logic.
- [ ] UssdExecutor driven by the `MenuScript` JSON.

### Weeks 5–6: Integration

- [x] `DeviceGatewayProvider`, `device_inbox`, deposit matcher with unique amounts.
- [ ] Payout command flow, evidence classification, UNKNOWN resolver.
- [ ] Continuous balance reconciliation and auto-pause.
- [ ] Minimal operator console: queues, device health, pause.

### Weeks 7–8: UI, hardening, demo

- [ ] Buyer/seller web UI (or Telegram bot) for create, deposit instructions, confirm and dispute.
- [ ] **Pass criteria (from the original plan):**
  - 30 consecutive balance-check sessions with no corrupted state
  - 20 consecutive low-value payouts between team wallets
  - pull power or network mid-payout 5 times with zero duplicate payouts
  - every payout matched by a debit SMS or a balance delta
  - no PIN in any log, payload or database
- [ ] Rehearse the demo script.

### Demo script

1. Create a deal on screen.
2. The buyer sends Telebirr to the escrow number, and the escrow flips to **FUNDED** within seconds.
3. The seller marks delivered and the buyer confirms. The phone visibly runs the USSD payout, and the seller's phone receives the money with the Telebirr txn ID on the receipt.
4. A dispute leads to a refund.
5. **Safety demo:** turn on airplane mode mid-payout. The system shows `PAYOUT_UNKNOWN`, refuses to resend, and resolves from the late SMS or balance check once the phone reconnects.

---

## 8. Fallbacks if full automation fails on the device

| Problem | Fallback |
|---|---|
| The USSD dialog can't be automated on any tested phone | **Semi-automatic:** the agent pre-fills the recipient and amount, an operator enters the PIN and taps confirm, and evidence collection stays automatic. The demo still shows the full engine. |
| Android USSD is too unreliable | **GSM/LTE USB modem on a Linux box** using `AT+CUSD` for interactive USSD and `AT+CMGL` for SMS. Same device API and journal, headless and more deterministic. |
| SMS parsing is blocked or unreliable on the phone | **Deposit-by-reference** through Verify.ET (`VERIFY_ET_PLAN.md`). The device is then needed only for payouts and balance checks. |
| Wallet frozen | Switch to the standby wallet: re-enrol device 2 and move the remaining funds manually, recorded as a ledger transfer. |

---

## 9. Migration path after the demo

| Step | Change | Engine impact |
|---|---|---|
| 1 | Partner with Chapa, ArifPay or Telebirr and add their adapter next to the device adapter | None. A new adapter is registered in the router. |
| 2 | New deposits go to the gateway; the device handles only remaining payouts | Router config |
| 3 | Payouts move to the gateway or bank API | Router config |
| 4 | Retire the device and move any residual balance with a recorded transfer | One ledger transfer |

That migration story is the pitch to partners: **the hard part (the escrow engine, ledger, safety and reconciliation) is built and proven, and the payment rail is a plug-in.**
