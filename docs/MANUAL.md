# Manual: testing end to end, and deploying

How to test every part of the platform on staging, step by step, and how each part is deployed. For what operators do
day to day, see [RUNBOOKS.md](RUNBOOKS.md); for the 20-minute live demo, [DEMO.md](DEMO.md).

> **State of staging (2026-10-26).** Sign-in, deals, joining, cancelling and the whole console work. **Funding does not
> yet**: staging has no receiving wallet, so every escrow stops at *waiting for the deposit*, and the web app says
> payments are not open. Real money capped at 5 ETB is the next step; what it needs is in
> [Real money on staging](#7-real-money-on-staging-5-etb). Everything after funding (delivery, release, disputes,
> refunds, payouts) is covered by the backend's tests and drills meanwhile.

## 1. The parts

| Part | Who uses it | Where |
|---|---|---|
| Customer web app (`apps/web`) | Buyers and sellers, on a phone or a computer; installs as an app (PWA) | `https://escrow-staging.rfh.et` |
| Keycloak (`infra/keycloak`, `identity/keycloak-phone-otp`) | Everyone signs in here: customers by phone and SMS code, operators by password and TOTP | `https://escrow-staging.rfh.et/auth` |
| Backend (`backend`): core-api, admin-api, device API | The apps and the payment phone | `/v1`, `/admin/v1`, `/device/v1` |
| Operator console (`apps/backoffice`) | Operators | `https://escrow-console-staging.rfh.et`, behind Cloudflare Access |
| Payment phone app (`apps/ussd-manager`) | The dedicated escrow phone: receives deposits, makes payouts | Android, sideloaded |
| Postgres primary and standby | The backend and Keycloak | On the server, never public |

Not built yet: the Telegram bot and Mini App (roadmap 4.6 part 2), and native Android and iOS customer apps (6.1, 6.2).
On a phone, customers use the web app.

## 2. Accounts you need

| Account | How to get it |
|---|---|
| **A customer** | Any Ethiopian mobile number (`09…` or `07…`). Sign in on the web app; the account is created at the first correct SMS code. To test a deal you need **two** customers, so two numbers (a buyer and a seller). |
| **An operator** | `ssh escrow-staging /opt/escrow/bin/keycloak-operator <username> [email]` creates one with a temporary password. Their email must also be allowed by the Cloudflare Access application `escrow-console-staging` (Zero Trust → Access → Applications → its policy). |
| **A second operator** | Anything that moves money needs a **second** operator to approve it (maker-checker). Create another with `keycloak-operator`. On staging the same person may hold both for testing; never in production. |
| **Keycloak admin** | `admin`, password `KEYCLOAK_ADMIN_PASSWORD` in `/opt/escrow/.env` on the server; only over an SSH tunnel (section 8). |
| **Server** | SSH as `ubuntu` with the deploy key; see infra/staging/README.md. |

## 3. Testing the customer web app

Use two phones (or a phone and a private browser window), one per customer. Write down what you expected and what
happened at each step.

### 3.1 Install and sign in

1. Open `https://escrow-staging.rfh.et` in Chrome on Android (or Safari on iPhone).
2. Install it: Chrome menu → *Add to Home screen* / *Install app*. It opens without the browser bar.
3. Tap the language switch: the app is in English or Amharic. The sign-in pages follow the choice.
4. *Sign in* → **Sign in with your phone** → your number, any way you type it (`0911 223344`, `+251911223344`).
5. An SMS arrives within a minute: *Your Escrow sign-in code is 123456. It expires in 5 minutes.* Enter it.
6. You are back in the app, signed in. The first time, your account was just created.

| Also check | Expect |
|---|---|
| A wrong code | *That code is not right*; still on the code page. 5 wrong codes: back to the number. |
| *Send a new code* at once | *Wait N seconds before asking for another code*: one code per number per minute. |
| A landline (`0111…`) or a foreign number | *Enter an Ethiopian mobile number*; no SMS. |
| More than 5 codes to one number in an hour | *Too many codes were sent to this number*. |
| Signing in again with the same number | The same account (same deals). |

### 3.2 A deal

| Step | Who | Do | Expect |
|---|---|---|---|
| 1 | Seller | *New offer*: I am the seller, a description, the amount (on staging at most 5 ETB once real money is on), who pays the fee, a delivery date, the inspection time, your Telebirr number | An **invite code** (`XXXXX-XXXXX`) with *Share* and *Copy*. The fee and what you will get are shown. |
| 2 | Buyer | *Join*, the code, your own Telebirr number | The escrow opens, state **Waiting for both to accept**, the seller already accepted. |
| 3 | Buyer | *Accept the terms* | **Waiting for the buyer's payment**. A *How to pay* card. |
| 4 | Buyer | Read *How to pay* | Now: *Payments for escrows are not open yet*. With real money on: send the shown amount (a few centimes under the deposit) to the escrow wallet from your own number, or send exactly the deposit and paste the SMS. |
| 5 | Either | Before paying: *Cancel* | **Cancelled**, for both. |

Other things to try: a code already used, or mistyped (refused); the seller joining their own offer (refused); an
escrow left unpaid for 24 hours after both accepted (it expires by itself).

### 3.3 After funding (once real money is on)

| Step | Who | Do | Expect |
|---|---|---|---|
| 6 | Buyer | Pay as shown | Within about a minute (phone deposits) or a few minutes (by reference): **Paid, waiting for delivery**. |
| 7 | Seller | *I delivered the item* | **Delivered**: the buyer's inspection time starts. |
| 8 | Buyer | *I received it, release the money*, confirm | **Paying the seller**, then **Done, the seller was paid**; the seller's Telebirr receives it. |
| 9 | Buyer (another deal) | After paying: *There is a problem*, a reason | **Disputed**; nothing moves until operators decide (section 4). |
| 10 | Nobody | Leave a delivered deal past its inspection time | It releases to the seller by itself. |

## 4. Testing the operator console

1. Open `https://escrow-console-staging.rfh.et`. Cloudflare asks for your email and sends a PIN; enter it.
2. *Sign in* (Keycloak): your username and temporary password, then a new password, then scan the TOTP QR code with an
   authenticator app and enter its code. Every later sign-in asks for the TOTP code again.
3. Walk the pages:

| Page | Try | Expect |
|---|---|---|
| UNKNOWN payouts, Deposit review, Disputes, Unallocated receipts, Returns | Open each | Empty on a fresh staging; each lists what needs a decision once deals run. |
| An escrow (from a queue) | Ledger, history | Every movement balanced; every step with who did it. |
| Approvals | Request anything as operator A | Operator A cannot approve their own request; operator B can (*Approve* with a note, or *Reject*). |
| Controls | *Make safe now* on `payouts_paused` | Paused at once. *Request* to un-pause needs operator B. |
| Controls | *Lower now* on a limit | Lowered at once by one operator. Raising it is a request for operator B. |
| Alerts | Acknowledge one | Needs a note saying what was done. |
| Devices | *Issue enrolment code* | A code `XXXX-XXXX-XXXX`, shown once, valid 30 minutes. A fourth unused one is refused. |
| Verify.ET lookup | A real Telebirr transaction number | Refused while `verify_et_enabled` is off (its default); turning it on is a request for operator B. |

A dispute (from 3.3 step 9): Disputes → the escrow → *Resolve dispute*, release or refund, with the reasoning. Operator B
approves on Approvals; the money then goes to the winner.

## 5. Testing the payment phone app

Two APKs are built for staging, signed with keys kept outside the repository (`~/.escrow-keys` on the machine that
built them):

| APK | Installs on | Can do |
|---|---|---|
| `escrow-ussd-manager-adbtest-staging.apk` (`et.escrow.ussdmanager.adbtest`, "TEST BUILD") | Any Android phone, USB debugging allowed | Shows each integrity check and why it failed; a USSD dry run that stops before the PIN. **Never enrols**: the backend pins the production package. |
| `escrow-ussd-manager-staging-release.apk` (`et.escrow.ussdmanager`) | Only a phone with a **locked bootloader, verified boot, not rooted, USB debugging off** (the Pixel 7a) | Everything: enrolment, the gateway, payouts once the device gateway is on. |

### 5.1 The test build, on any phone

1. Copy the APK to the phone and open it (allow installing from this source). On Android 13+: App info → *Allow
   restricted settings*, for SMS and accessibility.
2. Open **USSD Manager**: a "TEST BUILD" banner, then *Device integrity verified* or *Access denied* with the checks
   that failed. On an ordinary phone some fail (an unlocked bootloader, a non-green verified boot): that is the gate
   working.
3. If the gate passes: grant SMS and phone permissions, store a PIN, and turn on *USSD Manager payouts* in Settings →
   Accessibility. The dry run is described in `apps/ussd-manager/menu-scripts/README.md`.

### 5.2 The release build, on the payment phone

1. Settings → Developer options → **USB debugging off** (the gate refuses otherwise). Install the APK.
2. Open the app: *Device integrity verified*. Grant SMS, phone and notification permissions.
3. **Enrol.** In the console, Devices → *Issue enrolment code*. On the phone, type the code and a name, *Enrol this
   phone*. Expect *Enrolled. The gateway is starting.* and, in the console, the phone on Devices: ACTIVE, ticket valid,
   last poll within a minute.
4. **Payout setup** (only matters once the device gateway is on): store the Telebirr PIN; Settings → Accessibility →
   *USSD Manager payouts* on, and no other accessibility service; the Telebirr SIM as the default calling SIM.
5. Leave the app; the notification *Escrow payment phone* stays, and the console's *last poll* keeps updating.

| Also check | Expect |
|---|---|
| A wrong or expired code | *The code is wrong, used or expired.* |
| The release APK on a rooted or unlocked phone | *Access denied*; it cannot enrol. |
| Stop, then Start, on the app's screen | Polling stops, then resumes, in the console. |
| An SMS from 127 (a real Telebirr transaction) | Reaches the backend within half a minute. |

## 6. Testing the API directly

| Check | How |
|---|---|
| Health | `curl https://escrow-staging.rfh.et/actuator/health` → `{"status":"UP"}` |
| The contracts | `https://escrow-staging.rfh.et/swagger-ui/index.html` (core-api and device-api) |
| No token | `curl https://escrow-staging.rfh.et/v1/me` → 401 `unauthenticated` |
| admin-api without Cloudflare | `curl https://escrow-staging.rfh.et/admin/v1/me` → 404: admin-api is only on the console's host |

## 7. Real money on staging (5 ETB)

Not on yet. To turn it on, in this order:

1. **The escrow wallet**: its Telebirr number and holder name in `/opt/escrow/backend.env`
   (`PAYMENTS_TELEBIRR_WALLET_ID=main`, `PAYMENTS_TELEBIRR_WALLET_MSISDN`, `PAYMENTS_TELEBIRR_WALLET_NAME`).
2. **The cap**: in the console, *Lower now* on `ESCROW_AMOUNT_MAX` to 5 ETB, `DAILY_PAYOUT_MAX` to e.g. 50 ETB; and
   `PAYMENTS_DEVICE_GATEWAY_MAX_PAYOUT=5.00` in `backend.env`.
3. **The payment phone enrolled** (5.2), and assigned to the wallet: `ASSIGN_PAYOUT_DEVICE` (two operators).
4. **The balance check**: record the `*127#` balance flow's closing screen into the menu script (`menu-scripts/README.md`),
   so phone deposits can be corroborated.
5. **Payouts through the phone**: `PAYMENTS_DEVICE_GATEWAY_ENABLED=true` and `PAYMENTS_SIMULATED_ENABLED=false`, then
   restart the backend. Deposits by reference also need `verify_et_enabled` on (two operators).

Keep the wallet's own balance small: it is all the money staging can lose.

## 8. Deploying

| What | How | When |
|---|---|---|
| **Backend** | Automatic: every push to `main` that touches `backend/` builds, tests, and deploys the jar (`.github/workflows/backend.yml`, `infra/staging/receive-deploy`; rolls back if not ready in 4 minutes). By hand: `infra/staging/deploy.sh`. | Every merge |
| **Web app and console** | `infra/staging/deploy-apps.sh` (both, or `web` / `console`): builds for staging and swaps them in on the server. Not in CI yet. | After changing `apps/web` or `apps/backoffice` |
| **Server side** (compose, Caddy sites, scripts, Keycloak, its provider, Postgres config) | `infra/staging/setup-server.sh`; safe to rerun. | After changing `infra/staging`, `infra/keycloak`, `identity/` |
| **Keycloak realm** | The realm file is imported once. A later change: make it in Keycloak too (admin over the tunnel: `ssh -N -L 8180:127.0.0.1:8180 escrow-staging`, then `http://localhost:8180/auth/admin`). | Rarely |
| **Secrets** | On the server only, never in the repo: `/opt/escrow/.env` (generated), `backend.env` (Verify.ET, Access, device pins), `keycloak.env` (AfroMessage). Add one without it reaching shell history: infra/staging/README.md. Restart what reads it. | When a key changes |
| **Cloudflare** | `escrow-staging.rfh.et`: `A` record, DNS only. `escrow-console-staging.rfh.et`: `A` record, proxied, behind the Access application `escrow-console-staging`. Zone SSL mode: Full. | Once |
| **Payment phone APKs** | `cd apps/ussd-manager && ./gradlew assembleRelease` with the four `-PussdManager.*` properties (the README), then `apksigner` with the staging release key, then `scripts/verify-release-apk.sh`. The certificate's SHA-256 goes in `DEVICES_ATTESTATION_SIGNING_CERT_SHA256` and the command key's private half in `DEVICES_COMMAND_KEY_PRIVATE_KEY`. | After changing the app |
| **Database** | Failover, rebuild, backups and point-in-time restore: infra/staging/README.md, "Database". | When needed |

After any deploy: `drills/verify.sql` against the database returns nothing (drills/README.md).

## 9. When something is wrong

| Symptom | Look at |
|---|---|
| No sign-in SMS | `ssh escrow-staging 'cd /opt/escrow && docker compose logs keycloak \| grep phone-otp'`: AfroMessage's refusal is logged (never the code). |
| The web app signs in but every page fails | The backend's issuer: `IDENTITY_ISSUER_URI` in `backend.env`, and `docker compose logs backend`. |
| The console says *access required* | Cloudflare Access: your email in the policy; open the console through `escrow-console-staging.rfh.et`, not the server's IP. |
| The phone says *Waiting for a ticket* | The console's Devices page: QUARANTINED, and why. |
| Anything about money | Pause payouts first (Controls → *Make safe now*), then RUNBOOKS.md. |
