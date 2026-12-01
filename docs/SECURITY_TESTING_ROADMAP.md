# Security and Testing Roadmap

Status: draft v1, 2026-10-13. This is the plan for finding what the build missed before any participant money moves. It turns the **G3 Technical** launch gate in [`IMPLEMENTATION_PLAN.md`](IMPLEMENTATION_PLAN.md) §8 into concrete, checkable work. The pre-go-live campaign is tracked in #25, which stays open until sign-off.

It has two tracks:

| Track | When | What |
|---|---|---|
| **A. Build-time gates** | Now, alongside [`ROADMAP.md`](ROADMAP.md) | Automated checks in CI, a security review on every risky PR, and security acceptance criteria added to each remaining roadmap item. The aim is that the pre-launch campaign finds little. |
| **B. Pre-go-live campaign** | When Phases 3 and 4 are merged and staging (5.1) runs | A fixed release candidate is threat-modelled, scanned, reviewed by hand, attacked, drilled, and then tested by an external firm. Go-live is signed off on its results. |

**No participant money moves until phase S11 is signed off.** This restates G3 and does not replace G0–G2 or G4.

Legend: ✅ done · 🔨 in progress · ⬜ not started · ⛔ blocked on owner input

---

## 1. What we protect

| Asset | Where it lives | Worst case if compromised |
|---|---|---|
| Funds in the escrow wallet | Telebirr wallet on the device SIM. The phone holds the PIN, so it is a hot wallet. | Wallet drained up to the device cap |
| Ledger and escrow state | PostgreSQL | Money created, lost or double-counted without detection |
| Audit trail and Merkle anchors | `audit_events`, WORM bucket | Tampering goes unnoticed |
| Command signing key | Backend secret store | Any payout to anyone, signed as genuine |
| Device key and integrity tickets | Android Keystore (StrongBox) on the phone; tickets issued by the backend | A rogue or compromised device accepted as trusted |
| Wallet PIN | PIN vault on the phone | Direct wallet theft, bypassing every backend control |
| Verify.ET API key | Secret store (`VERIFY_ET_API_KEY`) | Credit burn, or a channel for forged verification if combined with other flaws |
| Customer and operator identities | Keycloak | Account takeover, release without consent, single-operator money movement |
| Payout destinations | `payout_destinations`, locked at acceptance | Payouts redirected to an attacker |
| Ops controls | Limits, `payouts_paused`, maker-checker | Limits or kill switch bypassed during an attack |
| Personal data | Phone numbers, names, Fayda hash, SMS content, receipts | PDPP breach, fraud using leaked data |
| Release signing material | APK release keystore (offline), image signing key, CI secrets | Malicious APK or image accepted as ours |

**In scope:** backend (`core-api`, `admin-api`, workers, `devices`, `device-api`), the USSD Manager app **and the physical phone**, Keycloak, the PWA, the Telegram bot and Mini App, the back-office, PostgreSQL, Vault, Redis, edge and network, CI/CD, and our handling of every third-party input.

**Out of scope:** attacking Telebirr, Ethio telecom, Verify.ET or Cloudflare systems themselves. We only test how *we* handle what they send us. No testing ever touches the production wallet, the production SIM or real customer data.

---

## 2. Threat model

### 2.1 Adversaries

| ID | Adversary | Typical goal |
|---|---|---|
| T1 | Anonymous internet attacker | Find an exposed endpoint, misconfiguration or injection |
| T2 | Malicious customer: a buyer, a seller, or a colluding pair | Get goods without paying, get paid twice, fund without paying, release without consent |
| T3 | Malicious or phished operator | Move money alone, approve their own request, hide traces |
| T4 | Another app on the device phone | Read the PIN or SMS, overlay or drive the USSD dialog |
| T5 | Someone with physical access to the phone | Steal the wallet, extract keys, tamper with the journal |
| T6 | Network attacker (Wi-Fi, ISP, compromised CA) | Read or alter device and API traffic |
| T7 | A faulty or hostile third party: Verify.ET returning wrong data, a spoofed SMS, a changed USSD menu | Make the system believe a payment happened or went somewhere it did not |
| T8 | Supply chain: a dependency, GitHub Action, Docker image or build machine | Ship attacker code inside our build |
| T9 | Insider with database or infrastructure access | Edit balances or audit data directly |

### 2.2 Trust boundaries

```
 Internet ─┬─► Cloudflare ─► core-api ───────────────┐
           │      (WAF)       ▲ customer JWT          │
           │                  │ (Keycloak)            │
 Operators ┴─► Cloudflare Access ─► admin-api ────────┤      ┌──────────────┐
               (+ MFA JWT)        ▲ operator JWT + MFA├─────►│ PostgreSQL   │ ◄── T9
                                                      │      │ app ≠ migrator│
 Device phone ──(pinned TLS, signed requests,─► device-api ──┤      └──────────────┘
   ▲   ▲         integrity ticket)                     │
   │   └ T4 other apps, T5 physical                    ├─► Verify.ET  (T7: evidence, never instructions)
   │                                                   └─► Secret store (command key, API keys)
 Telebirr SMS / USSD  (T7: SMS can be spoofed, menus can change)
```

Every arrow into the backend is a boundary where input is untrusted until checked. The phone is a boundary in both directions: the backend does not fully trust the phone, and the phone does not trust anything it cannot verify with the built-in command key.

### 2.3 Abuse cases that must be proven impossible

These are the scenarios the whole campaign is organised around. Each one needs **automated tests that try the attack and fail**, and they are tagged so the suite can be run on its own (A5). Any working path to one of them is a **Critical** finding.

| ID | Abuse case | Main controls to attack |
|---|---|---|
| AC-01 | **Fund an escrow without paying**: forged SMS, forged device event, faked or replayed Verify.ET result, an old receipt, or someone else's payment to our wallet | Two-signal rule, receipt time window, receiver check, device signatures and tickets |
| AC-02 | **One payment funds two escrows**: reused reference, concurrent claims, or **the same Telebirr transfer arriving through the device SMS path for one escrow and as a reference claim for another** | `UNIQUE (provider, reference)`, `device_inbox` dedupe. Verify in 3.5 that one Telebirr transaction ID can fund at most one escrow **across all evidence sources**, not just within each table. |
| AC-03 | **Get paid twice**: concurrent releases, automatic retry of `UNKNOWN`, command replay, re-execution after a crash, a resolver that re-dials | One intent per escrow and kind, `SUBMITTED` before the call, single-use command IDs, the journal |
| AC-04 | **Redirect a payout**: change the destination after acceptance, alter the command, a man in the middle, USSD menu drift that types into the wrong field, an operator edit | Destination lock, command signature, pinning, menu-script abort rules, confirmation-screen check |
| AC-05 | **Release without the buyer's consent or before inspection ends**: state machine bypass, timer manipulation, acting on someone else's escrow | Single `transition()`, per-actor authorisation, timers as rows |
| AC-06 | **Read or act on someone else's agreement**: object-level authorisation bypass on any ID, Telegram identity spoofing | Ownership checks on every endpoint, `initData` verification |
| AC-07 | **Take over a customer or operator account**: OTP brute force, SIM swap, token theft, session fixation, MFA bypass | Keycloak policy, throttling, MFA claim checks in the backend |
| AC-08 | **One operator moves money alone**: approve own request, use two accounts, approve and then change the payload | `approved_by <> requested_by` in the database, approval bound to the stored payload |
| AC-09 | **Bypass limits or the kill switch**: split amounts, race daily limits, act between a pause being set and read | Limits and `payouts_paused` checked inside the money transaction |
| AC-10 | **Tamper with the ledger or audit trail without detection** | `REVOKE` on the app role, append-only triggers, per-entity hash chain, WORM anchors |
| AC-11 | **Run commands on a compromised phone, or enrol a rogue device** | Remote attestation, nonce single use, enrolment code, quarantine, ticket lifetime |
| AC-12 | **Steal the wallet PIN** from logs, memory, screen, backups, crash reports or another accessibility service | PIN vault, `FLAG_SECURE`, self-checks, no third-party SDKs |
| AC-13 | **Leak personal data** through logs, errors, over-fetching APIs, exports or third-party calls | Redaction, RFC 9457 errors without internals, reference-only Verify.ET calls |
| AC-14 | **Exhaust or deny**: OTP SMS pumping, **burning Verify.ET credits with junk references**, long-poll exhaustion, escrow spam | Rate limits per user, IP and phone; claim validation before any outbound call; credit alerts |
| AC-15 | **Ship a backdoored backend or APK** through the supply chain | Dependency verification, pinned actions, signed artifacts, reproducible APK build |

---

## 3. Standards, severity and findings

### 3.1 Baselines

| Component | Baseline |
|---|---|
| Backend, APIs, web apps | **OWASP ASVS 5.0 Level 2** everywhere. **Level 3** for money-moving, authentication, device and admin paths. |
| APIs | **OWASP API Security Top 10 (2023)**, mapped to tests in S5 |
| USSD Manager | **OWASP MASVS 2** including the RESILIENCE category, tested with **OWASP MASTG** |
| Code weaknesses | CWE Top 25 |
| Process | NIST SSDF (SP 800-218) as the reference for Track A |
| Legal and privacy | PDPP 1321/2024 and NBE directives, as interpreted by counsel under G0 |

### 3.2 Severity

Severity starts from CVSS v4.0 and is then raised by business impact. **Business impact overrides the score.**

| Severity | Meaning in this system | Go-live rule |
|---|---|---|
| **Critical** | Any working path to an abuse case in §2.3. Exposure of the PIN, command key or device key. Undetected ledger or audit tampering. Operator authentication bypass. | Must be fixed and retested |
| **High** | Access to another user's data, a maker-checker weakness needing an unusual precondition, a limit bypass, a privilege escalation, a stored XSS in the back-office | Must be fixed and retested |
| **Medium** | Defence-in-depth gaps, information leaks without direct impact, missing hardening | Fixed, or accepted in writing by the owner with a reason and an expiry date |
| **Low / Info** | Best-practice deviations | Tracked |

### 3.3 Handling findings

- Each finding becomes an issue labelled `security` and `sev:<level>`. The repository is private; keep exploit detail in the issue, not in PR titles or commit messages.
- **Every fix lands with a regression test that fails before the fix.** The test joins the security suite (A5).
- A finding is closed only after a retest by someone other than the person who fixed it, or by the external tester in S10.
- Accepted risks are listed in a `docs/security/RISK_REGISTER.md` with owner sign-off and a review date.

---

## 4. Track A: build-time gates (start now)

Each item is a PR, following [`CONTRIBUTING.md`](../CONTRIBUTING.md). They do not block the feature roadmap. Most can be slotted between feature PRs.

| # | PR | Acceptance criteria | Status |
|---|---|---|---|
| A1 | `ci: secret scanning` | gitleaks runs on every PR and fails on a finding. One full-history scan (gitleaks or trufflehog) over every branch is run once and its result recorded. Enable GitHub push protection if the plan includes it for private repos. | ⬜ |
| A2 | `ci: static analysis` | Semgrep (OSS rules `p/kotlin`, `p/java`, `p/secrets`, `p/owasp-top-ten`) on both modules, failing on errors. **Project rules** as custom Semgrep rules: no `Double`/`Float`/`BigDecimal` arithmetic in domain packages; no SQL string concatenation; no logging of values named like `pin`, `msisdn`, `phone`, `ticket`, `apiKey`, `otp`; nothing but `transition()` writes `escrows.state`. detekt with its security-relevant rules. CodeQL `security-extended` if GitHub Advanced Security is available for this private repo. | ⬜ |
| A3 | `build: dependency verification, lockfiles and SBOM` | Gradle dependency verification metadata (checksums and signatures) and lockfiles in both modules (IMPLEMENTATION_PLAN §7, DEVICE_GATEWAY_PLAN §4). A CycloneDX SBOM per build. OSV-Scanner fails the build on a High or Critical vulnerability; any suppression needs a reason and an expiry date. | ⬜ |
| A4 | `ci: harden GitHub Actions and branch protection` | Every action is pinned to a full commit SHA (Dependabot keeps them updated). zizmor runs on the workflows. Workflows default to `permissions: {}` and grant per job. No `pull_request_target`. `main` requires green checks and a CODEOWNERS review, and forbids force-push. | ⬜ |
| A5 | `test: security regression suite` | A `@Tag("security")` JUnit suite in the backend and a matching suite in the app. Each abuse case AC-01…AC-15 has at least one test that tries the attack and asserts it fails. CI runs it as its own step so its status is visible. Existing tests that already cover an abuse case are tagged, not duplicated. | ⬜ |
| A6 | `ci: Android release security checks` | Extend `scripts/verify-release-apk.sh` with an allowlist of exported components and permissions, signature schemes v2 and v3, no cleartext, `debuggable=false` and the minimum SDK. Run MobSF static analysis on the release APK and fail on High. A reproducible-build check compares two clean builds. | ⬜ |
| A7 | `ci: container and infrastructure scanning` | Ships with 5.1. Trivy scans images and IaC (Terraform, Helm, Compose) and fails on High. Images are non-root and minimal (distroless or similar), signed with cosign, and the signature is verified at deploy. | ⬜ (with 5.1) |
| A8 | `ci: API contract security checks` | Ships with 4.2. Redocly rules additionally require: a security requirement on every operation (only the enrolment calls are allowlisted as unauthenticated), `maxLength` and `pattern` on every string, `additionalProperties: false` on request bodies, money as a minor-units string. Schemathesis fuzzes every operation nightly against the app on Testcontainers and fails on any 5xx or schema violation. | ⬜ (with 4.2) |
| A9 | `docs: security review routine and PR checklist` | The PR template gains a **Security** section: which abuse cases the change touches, and whether a security review ran. Rule: every PR touching money, auth, devices, crypto, SQL migrations or the app's manifest gets a security review of its diff (§9) before review is requested, and the result is summarised in the PR. | ⬜ |
| A10 | `docs: security policy and threat model` | `SECURITY.md` (how to report, what is in scope). This document's §2 becomes the living threat model and is updated by any PR that adds a boundary, an external integration or a new kind of evidence. | ⬜ |

### 4.1 Security acceptance criteria for the remaining roadmap items

These are added to the acceptance criteria of each [`ROADMAP.md`](ROADMAP.md) item. The tests go into the security suite (A5). Items 3.2 and 3.3 merged before this document existed ([#23](https://github.com/robavelii/escrow-platform/commit/930f36059822), [#24](https://github.com/robavelii/escrow-platform/commit/7f1420355252)): their rows are checked against the merged code, and any missing test is added under A5.

| Item | Security tests that must be in the PR |
|---|---|
| **3.2** command channel (merged, check) | The app rejects a command, and executes nothing, on: wrong signing key, signature over different bytes, wrong `deviceId`, expired, `issuedAt` more than 60 s in the future, a replayed `id` **after an app restart**, an unknown type, a malformed payload, and a missing ticket. A connection with a certificate matching neither pin fails; the backup pin works. **The canonical request text is checked against shared test vectors** that the backend (3.5) must also pass, so the two sides cannot drift. Journal: a torn last record and a power cut at each state recover as the table in DEVICE_API.md says, with zero re-executions. No PIN, MSISDN, ticket or key material appears in logcat during the test run. |
| **3.3** SMS parser (merged, check) | A parser fuzz test (jqwik, or Jazzer for coverage-guided fuzzing) with random, very long, Amharic, mixed-script and control-character input never crashes and never yields a partially filled result. An SMS from any other sender ID is dropped. A backend test shows an SMS without a matching balance delta never funds. |
| **3.4** USSD executor | Any unexpected prompt aborts **before** the PIN step, and becomes `UNKNOWN` after it. **Before entering the PIN, the recipient and amount on the confirmation screen are compared with the command, character for character, and any difference aborts.** Menu scripts are **signed with the command key** and version-pinned, and an unsigned or altered script is refused (the plan currently only says they are downloaded). The executor refuses to run if any other accessibility service is enabled. The PIN never appears in accessibility event logs, journal records, crash reports or the redacted transcript. |
| **3.5** device gateway provider | Every device endpoint enforces the signature, timestamp window, nonce single use and ticket; tests cover each rejection. **One Telebirr transaction ID funds at most one escrow across the device path and the reference-claim path** (AC-02). The enrolment code is single-use, short-lived, bound to the issuing operator, and rate-limited. A command is issued only to a device holding a valid ticket at issue time. Unauthenticated device routes **must not share the idempotency filter's single `ANONYMOUS` scope** (`api/Idempotency.kt`): scope them by device or challenge, or exclude them. Per-device rate limits exist. |
| **3.6** reconciliation | A mismatch pauses payouts and verify-only funding within one cycle. A single operator cannot clear the pause; clearing it is maker-checker. A test where the device reports a balance that hides a discrepancy shows the independent Verify.ET or operator signal still trips the pause. |
| **3.7** payout evidence | A missing receipt is never treated as non-execution. A receipt whose receiver is not the locked destination never marks SUCCEEDED. The resolver has no code path that dials. |
| **4.1** identity | Tokens with `alg: none`, a wrong key, wrong `iss`, wrong `aud`, expired or not-yet-valid are rejected. Operator endpoints check the **MFA claim in the backend**, not only in Keycloak. OTP is throttled per phone, per IP and globally, with a lockout. Refresh tokens rotate and reuse revokes the family. Redirect URIs are exact, PKCE is required, and implicit flow is off. |
| **4.2** API contracts | A8 is in place. Every 4xx and 5xx returns problem+json without stack traces, SQL or class names. |
| **4.3** core API | **An object-level authorisation test for every endpoint and every ID parameter**, with two users: user B gets 404 on everything of user A. Mass-assignment tests: a client cannot set state, amount after acceptance, fee, or payout destination. Rate limits per user and IP. Idempotency keys cannot replay another user's response. Only the extracted reference leaves the backend. |
| **4.4** admin API | Every endpoint rejects: no operator role, no MFA claim, no Cloudflare Access JWT, **and a forged or wrong-audience Access JWT** (verify the signature and `aud` of `Cf-Access-Jwt-Assertion`, not just its presence). The origin refuses connections that bypass Cloudflare. Maker cannot be checker. Every action writes an audit event. No endpoint writes ledger or audit tables. |
| **4.5** back-office | User-controlled text (descriptions, names, SMS content, references) is rendered safely, with a strict CSP and no `dangerouslySetInnerHTML`. `frame-ancestors 'none'`. No tokens in `localStorage`. Idle session timeout. |
| **4.6** web and Telegram | Mini App `initData` is verified by HMAC with the bot token, and `auth_date` freshness is checked. The bot webhook checks `X-Telegram-Bot-Api-Secret-Token`. Strict CSP and security headers. The service worker never caches authenticated API responses. |
| **4.7** Verify Checkout | Webhook HMAC verification, a 300 s timestamp tolerance, replay dedupe on the event ID, and confirmation by `GET` before any posting. Tests for each, including an out-of-order and a contradicted webhook. |
| **5.1** staging | Only 443 is reachable from the internet. The database, Redis and Vault are private. Staging has its own secrets and runs on **simulated money only**. The runtime uses the `app` database role; the `migrator` credentials are not present in the runtime environment. |
| **5.2** drills | The security drills in S8 run as part of the chaos programme. |

---

## 5. Track B: pre-go-live campaign

### Entry criteria

- Phases 3 and 4 of ROADMAP.md are merged, except items marked optional or later.
- Staging (5.1) runs a production-shaped configuration on simulated money.
- Track A gates A1–A9 are green.
- A **release candidate tag** (`rc-1`) is cut. The campaign tests that fixed commit. Fixes land as normal PRs; each closes its finding with a retest on the next RC.

### Overview

| Phase | Name | Estimate | Can run in parallel with |
|---|---|---|---|
| S1 | Threat model refresh and attack-surface inventory | 1 week | — |
| S2 | Automated deep scan | 3–4 days | S1 (second half) |
| S3 | Manual secure code review | 2 weeks | S4 |
| S4 | Business logic, concurrency and money-integrity attacks | 1–2 weeks | S3 |
| S5 | API, web and identity penetration test (internal) | 1–2 weeks | S6 |
| S6 | Device and mobile assessment | 1–2 weeks | S5 |
| S7 | Infrastructure, network and supply chain | 1 week | S5, S6 |
| S8 | Detection, response and resilience drills | 1 week | — |
| S9 | Privacy and compliance review | throughout | all |
| S10 | External penetration test and retest | 3–4 weeks | — |
| S11 | Go-live readiness and sign-off | 1 week | — |

Roughly 8–11 weeks with one developer, less with overlap. S10 is booked early, because good firms have lead times.

---

### S1. Threat model refresh and attack-surface inventory

**Goal:** know exactly what can be attacked before attacking it.

- [ ] Update §2 against the code as built, not as planned. Record each deviation from the plans.
- [ ] **Endpoint inventory** generated from the three OpenAPI specs **and** from the running app (actuator mappings on staging). Any route in the app but not in a spec is a finding.
- [ ] Inventory of exported Android components, permissions, and every place the app reads external input (SMS, accessibility events, network, intents).
- [ ] Inventory of every background job and what it can change.
- [ ] Inventory of every outbound integration, its credentials, scopes and egress rule.
- [ ] Data-flow diagram for money, for personal data and for keys.
- [ ] A STRIDE pass per trust boundary in §2.2.

**Exit:** the inventories are committed under `docs/security/`. Every endpoint and component is mapped to the S3–S7 activities that cover it.

### S2. Automated deep scan

**Goal:** clear the cheap findings before people spend time.

- [ ] **Claude Security full-codebase scan** at `high` (§9) on `rc-1`. Each finding is verified independently, and the SARIF output is kept.
- [ ] Semgrep with full rule packs, plus the custom project rules (A2).
- [ ] CodeQL `security-extended`, if available.
- [ ] Dependency audit: OSV-Scanner on both modules and every web app; review transitive dependencies of BouncyCastle, OkHttp, Jackson and Spring for known issues.
- [ ] Secrets: full-history scan of every branch and tag.
- [ ] MobSF static and Android lint on the release APK. jadx review of what R8 left readable.
- [ ] Trivy on every image and IaC file.

**Exit:** every result is triaged to true positive (an issue), false positive (a suppression with a reason) or accepted risk.

### S3. Manual secure code review

**Goal:** find the flaws scanners cannot see. Reviewed by risk area with these checklists. Two reviewers on ledger, payments and devices.

**Ledger and database**
- [ ] The runtime connects only as `app`. A test on staging uses `has_table_privilege` to prove `app` cannot `UPDATE`, `DELETE` or `TRUNCATE` ledger, audit or idempotency tables, cannot `ALTER TABLE … DISABLE TRIGGER`, and cannot set `session_replication_role`.
- [ ] No `SECURITY DEFINER` function without `SET search_path`. No dynamic SQL inside triggers built from row data.
- [ ] Every SQL statement binds parameters. A grep for string building around SQL comes back empty, or every hit is reviewed.
- [ ] Money: sums use overflow-checked arithmetic. Zero and negative amounts, `Long.MAX_VALUE` and currency mismatches are rejected. Fee splitting in basis points always sums back exactly to the whole.
- [ ] Migrations: forward-only, no data-destroying statements, and locking impact reviewed.

**Escrow state machine and timers**
- [ ] Only `transition()` writes `escrows.state`, proven by an architecture test, not just a grep.
- [ ] Every transition checks **who** is acting, not only whether the state change is legal.
- [ ] Timers and disputes, timers and releases, and cancel during funding each leave exactly one outcome.
- [ ] Deadlines are computed in UTC. Ethiopian calendar and EAT (UTC+3) are display concerns only.
- [ ] Accepting binds to a hash of the terms the user saw, so a change between view and accept is refused.

**Payments, idempotency and the inbox**
- [ ] `SUBMITTED` is committed before every provider call. No code path retries `UNKNOWN`. The resolver only looks up.
- [ ] Inbox dedupe keys cannot collide across providers or devices.
- [ ] The idempotency request hash covers method, path and body. Keys are scoped to the caller, and unauthenticated routes do not share one scope (see 3.5 in §4.1).
- [ ] Deposit matcher: each VERIFY_ET_PLAN §4 check exists and fails closed. **Reference normalisation accepts a strict ASCII allowlist only**, so Unicode look-alikes, zero-width characters or full-width digits cannot create a "different" reference for the same receipt and slip past `UNIQUE`.
- [ ] Masked-receiver matching is reviewed against every masking pattern seen in real responses.
- [ ] Verify.ET responses are parsed strictly: unknown fields ignored, missing fields fail, types checked, and nothing is used as an instruction.

**Devices and attestation**
- [ ] The chain verifies link by link up to a pinned Google root. The root set is current (track Google's attestation root changes).
- [ ] The revocation status list is fetched and cached; when it is stale beyond a set age, the check **fails closed**.
- [ ] The attestation extension is read from the **leaf** only. Both attestation and keymaster security levels are TEE or StrongBox.
- [ ] The challenge is compared in constant time and is single-use. A replay test exists.
- [ ] The package name and signing digest in `attestationApplicationId` match. The patch level meets the minimum.
- [ ] The attested key's algorithm and purpose match the device key. The `verifiedBootKey` is recorded at enrolment, and a different value later quarantines the device.
- [ ] Tickets are signed, short-lived, bound to the device ID and key, and revoked **immediately** on quarantine.
- [ ] **Fuzz both ASN.1 parsers** (the backend's BouncyCastle path and the app's own `Der.kt`) with Jazzer or jqwik: no crash, hang or acceptance of malformed input.

**Cryptography and keys**
- [ ] Only `SecureRandom` for nonces, IDs and codes. HMAC and nonce comparisons are constant-time.
- [ ] Signatures are verified over the exact received bytes. JSON parsing of signed payloads **rejects duplicate keys** (Jackson `STRICT_DUPLICATE_DETECTION`, and the equivalent in the app), so the verified bytes and the parsed object cannot disagree.
- [ ] The command key never leaves the secret store, or signing happens through a transit or KMS API. A rotation path exists, including a **backup command key and backup TLS pin already built into the app**, since rotating either otherwise needs an app update.

**Logging, errors and configuration**
- [ ] No PIN, OTP, token, ticket, key, full MSISDN or SMS body in any log line. Proven by the log scan in S9, not just by review.
- [ ] Errors are problem+json without internals (`include-stacktrace: never` is already set).
- [ ] Actuator exposes only `health` and `info`, `info` reveals nothing sensitive, and in production management runs on a separate, private port.
- [ ] The app refuses to start without each required secret: no secret has a default.
- [ ] Swagger UI and API docs are off in production.

**Exit:** each checklist is completed with evidence (a test, a query result or a code reference), and the findings are filed.

### S4. Business logic, concurrency and money-integrity attacks

**Goal:** break the money rules on a running system. This is the most important phase for an escrow.

Run against staging and against Testcontainers. Concurrency attacks use a Kotlin coroutine harness, k6, or Burp's parallel request sending, and fire requests within the same millisecond.

| Scenario | Expected result |
|---|---|
| 50 parallel releases on one escrow | One payout intent |
| Release, dispute and inspection timer all at once | Exactly one outcome |
| 20 claims of one reference across 2 escrows | One `ACCEPTED` |
| One Telebirr transfer reported by the device for escrow X and claimed by reference for escrow Y (AC-02) | One escrow funded; the other goes to review |
| 10 parallel payouts, each under the daily limit but together over it | The limit holds |
| Kill switch flipped during a payout batch | No payout submitted after the flag commits |
| Payout destination change racing a release | The release uses the locked destination, or is refused |
| Same idempotency key, concurrently, with the same body and with a different body | One execution, then a replay; or a 422 |
| Escrow amount, fee and split at 1 centime, at the per-escrow limit and at `Long` boundaries | Correct rejections; sums exact |
| Application node clocks skewed by ±5 minutes | No early release, no accepted stale receipt |
| Database failover in the middle of `transition()` and in the middle of a payout | No lost or duplicated effect |
| Reconciliation with an injected 1-centime discrepancy | Auto-pause and an alert |

- [ ] **Model-based fuzzing:** a jqwik stateful test drives the public API with honest and adversarial actors in random order, with fault injection (Toxiproxy for network faults). After every run the oracle checks: ledger balanced, Σ assets = Σ liabilities + equity, no escrow funded twice, no payout without evidence, and the audit chain verifies.
- [ ] Simulate a month of seeded activity with attacks mixed in; reconciliation reports zero unexplained differences.

**Exit:** every scenario has an automated test in the security suite and passes.

### S5. API, web and identity penetration test (internal)

**Goal:** attack the system as T1, T2 and T3 would, from outside.

Tools: Burp Suite, OWASP ZAP (authenticated automation), Schemathesis, jwt_tool, ffuf, nuclei, testssl.sh.

- [ ] **OWASP API Top 10 mapping**, each with a test against every endpoint:
  - API1 object-level authorisation: every ID, with two customers and with a customer against operator routes
  - API2 authentication: token handling, OTP flow, refresh, logout
  - API3 property-level authorisation: mass assignment and over-exposed response fields
  - API4 resource consumption: payload sizes, pagination limits, long-poll limits, OTP and Verify.ET cost abuse (AC-14)
  - API5 function-level authorisation: customer to admin, operator without MFA, device routes from a browser
  - API6 sensitive business flows: escrow spam, claim spam, automated creation
  - API7 SSRF: any URL a user supplies, for example a pasted receipt link, is never fetched by the backend
  - API8 misconfiguration: headers, CORS, TLS, verbose errors, actuator, Swagger in production
  - API9 inventory: hidden, old or undocumented routes found with ffuf compared against S1's inventory
  - API10 unsafe consumption: Verify.ET and Telegram inputs treated as untrusted
- [ ] **Keycloak review:** realm settings, token lifetimes, brute-force detection, required actions, exact redirect URIs, client secrets, disabled unused flows, admin console not public, MFA enrolment cannot be skipped by operators.
- [ ] **Back-office:** reach the origin directly, bypassing Cloudflare Access. Present a forged Access JWT. Stored XSS through every customer-controlled field displayed to operators. CSRF. Clickjacking.
- [ ] **Customer web and Mini App:** XSS, CSP, forged `initData`, a replayed old `initData`, deep-link parameter abuse, cache and service worker leaks.
- [ ] **Account takeover:** OTP brute force and enumeration, SMS pumping cost, session handling after a phone number changes hands (SIM recycling).

**Exit:** each test case is recorded with its result. Findings are filed.

### S6. Device and mobile assessment

**Goal:** attack the USSD Manager and the phone as T4, T5 and T6 would.

**Use a separate, rooted test phone and a test SIM with no real money. Never the production phone or wallet.** Production-phone checks are read-only audits.

Tools: MobSF, jadx, apktool, Frida, objection, drozer, adb, Burp.

- [ ] **MASVS walk-through:** STORAGE, CRYPTO, AUTH, NETWORK, PLATFORM, CODE, RESILIENCE and PRIVACY, using the matching MASTG tests.
- [ ] **Bypass the local integrity gate with Frida on the rooted phone.** The expected result is that the *backend* still refuses a ticket, so a bypassed local gate gains nothing. The server-side attestation is the control under test.
- [ ] Bypass TLS pinning on the test phone, then try to alter, replay or reorder requests. Request signatures and nonces must still stop every change.
- [ ] Forged, replayed, expired and cross-device commands, sent directly to the app.
- [ ] Journal tampering on the rooted phone (edit, delete, reorder records) leads to refusal and a report, never a re-execution.
- [ ] **Power-cut drill:** cut power at each journal state, five times each, and confirm zero duplicate payouts (DEVICE_GATEWAY_PLAN §7 pass criteria).
- [ ] **Hostile co-resident app:** install a test APK holding an accessibility service, an overlay and SMS read permission. The Manager's self-check must refuse to run commands.
- [ ] A spoofed SMS from another sender, and one injected through the emulator, never becomes evidence.
- [ ] USSD menu mutation: an extra prompt, changed wording, or a different recipient echoed on the confirmation screen aborts the session.
- [ ] Look for the PIN and keys in heap dumps, logcat, screenshots and recents (`FLAG_SECURE`), backups, and crash output.
- [ ] Probe exported components and intents with drozer.
- [ ] **Stolen-phone drill:** revoke the device in the console and measure how long until commands stop. SIM removal and SIM swap are detected and reported.
- [ ] **Production phone audit (read-only):** confirm every DEVICE_GATEWAY_PLAN §6 hardening step with the listed `adb` and settings checks. Record the output as evidence.

**Exit:** the MASVS checklist is completed with evidence. The drills pass.

### S7. Infrastructure, network and supply chain

- [ ] An external port scan of staging and production addresses shows only 443.
- [ ] testssl.sh shows modern TLS only and correct HSTS. Security headers are present.
- [ ] PostgreSQL: TLS required, `scram-sha-256`, a tight `pg_hba`, `pgaudit` on, superuser not reachable from the app network.
- [ ] Vault policies are least privilege, with the audit device on. Redis requires authentication and is private.
- [ ] Containers run as non-root with a read-only root filesystem, no added capabilities and a seccomp profile. On Kubernetes: NetworkPolicies, RBAC review, kube-bench, and secrets encrypted at rest.
- [ ] **Egress allowlist test:** from each workload, a request to a host that is not allowlisted fails.
- [ ] Backups are encrypted and a restore drill passes. **Attempt to delete or overwrite a WORM anchor object; it must fail.**
- [ ] Cloudflare: WAF rules, the origin accepts only Cloudflare (authenticated origin pulls or an IP allowlist), DNS has CAA records and no dangling entries.
- [ ] CI/CD: who can deploy, environment secrets scoped per environment, release keystore offline with a tested backup, cosign verification enforced at deploy.

### S8. Detection, response and resilience drills

**Goal:** prove that attacks are *noticed* and that the team can *respond*.

- [ ] **Purple-team pass:** for each detection below, trigger it on staging and confirm the alert arrives within its time target:
  - a burst of bad device signatures, an attestation failure, a quarantine
  - a kill-switch flip, a reconciliation mismatch, an auto-pause
  - a maker-checker violation attempt, operator login from a new location
  - OTP abuse, spikes in 401 and 403 responses
  - an audit-chain verification failure, a missing hourly Merkle anchor
  - a database login by an unexpected role
- [ ] **Tabletop exercises**, each with a written runbook afterwards:
  1. The device phone is stolen.
  2. The command signing key may have leaked.
  3. The Verify.ET API key leaked.
  4. An operator account is phished.
  5. The ledger and wallet balance disagree.
  6. The Telebirr wallet is frozen (DEVICE_GATEWAY_PLAN §8).
  7. OTP SMS pumping is draining the budget.
  8. A critical CVE lands in a core dependency.
- [ ] **Key rotation drills:** command key, device key revocation, Verify.ET key, database credentials, Keycloak signing keys, TLS certificate with the pin rollover.
- [ ] Kill-switch drill and the chaos drills of ROADMAP 5.2: primary failover, worker killed mid-payout, provider egress cut, Redis wiped. Each leaves money state correct.

### S9. Privacy and compliance review

- [ ] Data inventory: every field of personal data, why it is held, where, for how long, and who can read it.
- [ ] Retention jobs exist and run, including for Verify.ET payloads.
- [ ] **Log scan:** after the full test suite and the S4–S6 activities, scan all staging logs, traces and error reports for phone-number patterns (`2519…`, `09…`), PINs, tokens and SMS bodies. Expected: zero hits.
- [ ] Data residency and processors (Verify.ET, Cloudflare, hosting) are confirmed against counsel's G0 opinion. The privacy notice names the processors.
- [ ] Access to personal data in the back-office is role-limited and audited.
- [ ] Risk and AML rules from the plan fire on test patterns: velocity, structuring, circular buyer and seller pairs.

### S10. External penetration test and retest

**Goal:** an independent team finds what we could not. Required by G3.

- [ ] Book early. Choose a firm with mobile and fintech experience; in-country presence helps with data-residency questions.
- [ ] **Grey-box scope:** source access, this document, the S1 inventories and the S3–S8 results. Everything in §1 is in scope, including the device app on the firm's own test phone.
- [ ] Provide: two customers, a maker and a checker operator, a device enrolment code, staging on simulated money, and a contact for urgent findings.
- [ ] **Rules of engagement:** no testing against Telebirr, Ethio telecom or Verify.ET production; no real wallet or SIM; no social engineering of staff unless agreed in writing.
- [ ] Ask explicitly for business-logic testing of AC-01 to AC-15, not just a scanner run.
- [ ] Fix, then have the firm retest every Critical and High. Keep the final report and retest letter as G3 evidence.

### S11. Go-live readiness and sign-off

All of these must be true. The owner signs the record in `docs/security/GO_LIVE_SIGNOFF.md`.

- [ ] Zero open Critical or High findings. Every Medium is fixed or accepted with an expiry date.
- [ ] The security suite (A5) is green on the release commit, and every Track A gate is green.
- [ ] S4 scenarios, S6 drills and S8 drills passed on the release candidate.
- [ ] The external retest letter is received.
- [ ] Runbooks exist for every tabletop scenario, on-call is staffed, and two operators are trained (G4).
- [ ] An internal real-money dry run of at most 100 ETB with the team's own funds passes end to end, including the airplane-mode `UNKNOWN` demo, with reconciliation clean afterwards.
- [ ] The cohort ramp (3–10 → 50 → 500 → 5,000 users) has written security stop conditions: any reconciliation difference, any unexplained `UNKNOWN`, or any Critical finding pauses the ramp.

---

## 6. After go-live

- Track A stays on for every PR.
- Monthly: dependency review, operator access review, and a check that alerts still fire (one synthetic trigger each).
- Quarterly: a Claude Security full-codebase scan and a threat model review.
- Yearly: an external penetration test, as IMPLEMENTATION_PLAN §7 requires.
- **A new threat model and a scoped test before any new rail goes live** (Chapa, Telebirr API, a bank) and before any new client (the native apps of Phase 6).
- A private bug bounty or invited-researcher programme once the platform has run stably with real users.
- After any incident: a blameless review, a regression test, and an update to this document.

---

## 7. Tooling

| Tool | Purpose | Where | Cost |
|---|---|---|---|
| Claude Code `/security-review`, `/code-review` | Review of a branch's diff | A9, every risky PR | Included |
| Claude Security plugin | Full-codebase and diff scans with independent verification, SARIF output | A9, S2, quarterly | Included (install, see §8) |
| security-guidance plugin | Warnings and diff review while code is written | Track A | Included (install, see §8) |
| Semgrep (OSS) | SAST with custom project rules | A2, S2 | Free |
| CodeQL | Deep SAST for Kotlin and Java | A2, S2 | Needs GitHub Advanced Security on a private repo |
| detekt | Kotlin static analysis | A2 | Free |
| gitleaks, trufflehog | Secret scanning | A1, S2 | Free |
| OSV-Scanner, CycloneDX | Vulnerable dependencies, SBOM | A3, S2 | Free |
| zizmor | GitHub Actions security | A4 | Free |
| jqwik, Jazzer | Property-based, stateful and coverage-guided fuzzing | A5, S3, S4 | Free |
| Testcontainers, Toxiproxy | Real databases and injected network faults | S4 | Free |
| k6 | Concurrency and load | S4, 5.2 | Free |
| Schemathesis | API fuzzing from the OpenAPI specs | A8, S5 | Free |
| OWASP ZAP | Authenticated dynamic scanning | S5 | Free |
| Burp Suite | Manual API and web testing, parallel requests | S4, S5 | Community free; Pro recommended |
| jwt_tool, ffuf, nuclei, testssl.sh, nmap | Token attacks, route discovery, misconfiguration, TLS, ports | S5, S7 | Free |
| MobSF, jadx, apktool | Android static analysis | A6, S2, S6 | Free |
| Frida, objection, drozer | Android dynamic testing | S6 | Free (needs a rooted test phone) |
| Trivy, Checkov, kube-bench | Images, IaC, Kubernetes | A7, S7 | Free |

---

## 8. Claude Code setup for this work

Available in every session now:

- **`/security-review`**: a security review of the current branch's pending changes.
- **`/code-review`**: a correctness review of a diff or PR, at a chosen effort.

Recommended installs, all from the official marketplace (`claude-plugins-official`, already registered here):

| Plugin | Why | Install |
|---|---|---|
| **claude-security** (Anthropic) | Full-codebase and diff scans by a team of agents: it builds a threat model, hunts, and verifies each finding independently before reporting. Writes Markdown, JSONL and SARIF reports. Used for S2, the A9 routine and quarterly scans. | `/plugin install claude-security@claude-plugins-official` |
| **security-guidance** (Anthropic) | Pattern warnings on edits, an LLM review of each turn's diff, and an agentic review on `git commit` that traces data flow across files. Useful during Track A while features are still being written. | `/plugin install security-guidance@claude-plugins-official` |
| **semgrep** | Runs Semgrep from inside the session, matching the CI gate in A2 | `/plugin install semgrep@claude-plugins-official` |
| **42crunch-api-security-testing** (optional, after 4.2) | Audits the OpenAPI specs against the OWASP API Top 10 | `/plugin install 42crunch-api-security-testing@claude-plugins-official` |

Commercial dynamic scanners (StackHawk, NightVision) are also in the marketplace. OWASP ZAP covers the same need for free.

Run `/reload-plugins` after installing.
