# Telebirr USSD Manager

Internal native Android app (Kotlin, Jetpack Compose) that runs on the dedicated escrow phone. See `docs/DEVICE_GATEWAY_PLAN.md`.

This build contains the **boot integrity gate** and the **command channel** components (enrolment, signed long-poll, ticket refresh, and the crash-safe journal; see [`docs/DEVICE_API.md`](../../docs/DEVICE_API.md)). USSD execution (3.4) and SMS ingest (3.3) come later. Until 3.4, every command is refused unexecuted.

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
- **A release build only opens when the phone's USB debugging is off.** Use debug builds and unit tests for development.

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
| `journal` | The append-only, AES-GCM-encrypted, fsync'd command journal |

Device API settings, as Gradle properties with **no defaults**. Without them, the app talks to nothing and executes nothing:

```bash
./gradlew assembleRelease \
  -PussdManager.signingCertSha256=<release cert SHA-256> \
  -PussdManager.apiBaseUrl=https://<backend>/ \
  -PussdManager.apiPins=sha256/<primary SPKI pin>,sha256/<backup SPKI pin> \
  -PussdManager.commandPublicKey=<base64 SPKI of the backend command key>
```
