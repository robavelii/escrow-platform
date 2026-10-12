# Telebirr USSD Manager

Internal native Android app (Kotlin, Jetpack Compose) that runs on the dedicated escrow phone. See `docs/DEVICE_GATEWAY_PLAN.md`.

This build contains only the **boot integrity gate**. USSD execution, SMS ingest and the backend command channel come in later PRs.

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
