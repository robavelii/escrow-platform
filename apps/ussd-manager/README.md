# Telebirr USSD Manager

Internal native Android app (Kotlin, Jetpack Compose) that runs on the dedicated escrow phone. See `docs/DEVICE_GATEWAY_PLAN.md`.

This build contains the **boot integrity gate**, the **command channel** (enrolment, signed long-poll, ticket refresh, the crash-safe journal; see [`docs/DEVICE_API.md`](../../docs/DEVICE_API.md)), **Telebirr SMS ingest**, the **USSD executor** (3.4), which runs PAYOUT commands through `*127#` from a signed menu script, and the **gateway** that runs them all once the phone is enrolled.

## Gateway

Once the integrity gate passes, the main screen offers **enrolment**: in the console, Devices → *Issue enrolment code*, then type the code here within 30 minutes. The phone creates its hardware device key, attested over the enrolment challenge; the backend checks the attestation (the release signing certificate, package and boot state) and the code. Then the **gateway** starts: a foreground service (`gateway/AndroidGateway.kt`, not exported) with one thread ticking `GatewayLoop`, so no two USSD sessions overlap:

1. **Integrity** again every 15 minutes. A failure is reported (`events/integrity-failed`, which quarantines the device) and stops the gateway for good.
2. **SMS** from the outbox is posted.
3. **Balance**: after a credit SMS, and at least every 15 minutes, a `*127#` balance check, posted as `events/balance` (`USSD`). Device deposits fund only on a balance delta. It runs only once the BALANCE_CHECK flow's closing screen, with `(?<balance>…)`, is recorded in the menu script; until then nothing is posted and such deposits wait for an operator.
4. **Menu script**: fetched when there is none and hourly; only a newer one signed by the command key is installed.
5. **Commands**: one long poll, then the command, through the journal.

After a reboot the gateway waits for someone to open the app (the PIN vault needs the phone unlocked). Start and Stop are on the main screen.

## Integrity gate

The gate runs on every launch, on every return to the foreground and every 15 minutes. **Any failure, error or missing signal denies access.** There is no override.

| Check | Denies when |
|---|---|
| `key-attestation` | A fresh hardware-attested key shows the bootloader unlocked, verified boot not `VERIFIED`, software-only attestation, or a challenge mismatch |
| `boot-properties` | `ro.boot.verifiedbootstate` is not `green`, or the lock properties say unlocked or are absent |
| `root-and-hooks` | su or Magisk/KernelSU artifacts are found, the build has test-keys, or Frida/Xposed/LSPosed/Zygisk is mapped into the process |
| `runtime` | A debugger is attached, the app is debuggable, or USB debugging is on |
| `signing-certificate` | The APK is not signed by exactly the pinned release certificate |

Consequences:

- **Debug builds always show "Access denied"**, because they are debuggable and unpinned. That is intended.
- **A release build only opens when the phone's USB debugging is off.** Use debug builds and unit tests for development, and the `adbTest` build below for testing on a phone.

### The `adbTest` build (on-device testing over USB)

`./gradlew assembleAdbTest` builds a minified, non-debuggable release in which **USB debugging does not fail the gate** and failed checks are shown on screen, so it can be installed and driven over `adb`. Every other check is unchanged. It is never a production build:

- Its application id is `et.escrow.ussdmanager.adbtest`. The backend's attestation policy pins `et.escrow.ussdmanager` and the release signing certificate, so it can never enrol.
- It installs next to the real app and shows a "TEST BUILD" banner.
- `scripts/verify-release-apk.sh` rejects it, and CI only builds `assembleRelease`.

Sign it with a separate test key, never the release key, and pin that key's certificate when building it.

## Commands

```bash
./gradlew testDebugUnitTest             # JVM unit tests (parser, checks, gate)
./gradlew ktlintCheck lintDebug lintRelease
./gradlew assembleRelease               # minified, unsigned release APK
scripts/verify-release-apk.sh           # asserts manifest hardening on the release APK
```

Signing a release with the certificate pin:

```bash
./gradlew assembleRelease -PussdManager.signingCertSha256=<sha256 of the release cert, lowercase hex>
```

The signing keystore never enters the repository.

## Command channel

| Package | What |
|---|---|
| `device` | The device key and attestation keys in Android Keystore (EC P-256, StrongBox when available) |
| `api` | `DeviceApi` (OkHttp, TLS pinned on top of the system CAs) and `RequestSigner` (signed requests) |
| `command` | `CommandVerifier` (command-key signature, device, expiry, single use, payload), `TicketManager` (re-attests before the 15-minute ticket runs out; locks after a failed attestation), `CommandProcessor` (journal → ack → execute → report, plus crash recovery) |
| `journal` | `SealedLog`: append-only, AES-GCM-encrypted, fsync'd records. Holds the command journal and the SMS outbox. |
| `sms` | `TelebirrSmsParser`: sender `127` only, driven by the redacted fixtures in `fixtures/telebirr-sms`. Also `SmsReceiver` (live, guarded by `BROADCAST_SMS`), `InboxScanner` (re-reads the last 3 days to catch missed broadcasts), `SmsIngest`/`SmsOutbox` (once per transaction, encrypted at rest) and `SmsUploader` |

## USSD payouts

| Package | What |
|---|---|
| `ussd` | `MenuScript` (the `*127#` menu as data, in [`menu-scripts/`](menu-scripts/README.md)) and `MenuScriptStore` (installs only scripts signed by the command key, newer versions only, re-verified on load). `FlowRunner` walks a flow over a `UssdDriver`. `UssdCommandExecutor` runs PAYOUT commands with it. `AccessibilityUssdDriver` and `UssdAccessibilityService` read and answer the phone app's USSD dialog. `PinVault` holds the PIN under its own Keystore key, which needs the phone unlocked. |

**How a payout runs:**
- **Before dialling:** it refuses (FAILED, nothing dialled) when the command names a different script version, another accessibility service is on, or no PIN is stored.
- **Before the PIN:** both confirmation screens must show exactly the command's recipient and amount. Any difference or unexpected screen cancels the session (FAILED).
- **After the PIN:** anything unexpected is UNKNOWN.
- **Success** needs the matching debit SMS. The closing popup is not proof, and is dismissed after being read.

**Phone setup:**
1. Store the PIN on the main screen; it shows only after the integrity gate passes.
2. Turn on "USSD Manager payouts" in Settings → Accessibility, and nothing else there. On Android 13+, enable "Allow restricted settings" in App info first.
3. Grant the phone-call permission (`CALL_PHONE`).
4. Make the **Telebirr SIM the default calling SIM**. If Android asks which SIM to use, no USSD screen appears and the session is cancelled before anything is answered.

The `adbTest` build adds a dry run over adb that walks a flow up to the PIN prompt and cancels (see [`menu-scripts/README.md`](menu-scripts/README.md)). `scripts/ussd-recorder.py` records the real menu when Telebirr changes it.

SMS ingest needs `RECEIVE_SMS` and `READ_SMS`. The app asks for them only after the integrity gate passes. On Android 13+ for a sideloaded APK, first enable "Allow restricted settings" in App info.

Device API settings, as Gradle properties with **no defaults**. Without them, the app talks to nothing and executes nothing:

```bash
./gradlew assembleRelease \
  -PussdManager.signingCertSha256=<release cert SHA-256> \
  -PussdManager.apiBaseUrl=https://<backend>/ \
  -PussdManager.apiPins=sha256/<primary SPKI pin>,sha256/<backup SPKI pin> \
  -PussdManager.commandPublicKey=<base64 SPKI of the backend command key>
```
