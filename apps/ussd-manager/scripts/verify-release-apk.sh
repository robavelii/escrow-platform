#!/usr/bin/env bash
# Asserts security properties of the merged release manifest that unit tests cannot see.
set -euo pipefail

APK="${1:-app/build/outputs/apk/release/app-release-unsigned.apk}"
AAPT2="$(ls -d "${ANDROID_HOME:?ANDROID_HOME must be set}"/build-tools/*/aapt2 | sort -V | tail -1)"
MANIFEST="$("$AAPT2" dump xmltree "$APK" --file AndroidManifest.xml)"
fail=0

expect() {
  if ! grep -qE "$1" <<<"$MANIFEST"; then echo "FAIL: $2"; fail=1; else echo "ok:   $2"; fi
}
forbid() {
  if grep -qE "$1" <<<"$MANIFEST"; then echo "FAIL: $2"; fail=1; else echo "ok:   $2"; fi
}

# The production package: the backend's attestation pins it, and the adbTest build (which allows USB debugging) has
# its own id, so it can never be shipped as a release.
expect 'package="et\.escrow\.ussdmanager"( |$)' "the production package, not a test build"
expect 'allowBackup\(0x01010280\)=false' "backups disabled"
expect 'usesCleartextTraffic\(0x010104ec\)=false' "cleartext traffic disabled"
forbid 'debuggable\(0x0101000f\)=true' "release build is not debuggable"
forbid 'testOnly' "not a test-only build"

# Exactly two exported components: the launcher activity, and the SMS receiver that only the system may call.
exported=$(grep -c 'exported(0x01010010)=true' <<<"$MANIFEST" || true)
if [[ "$exported" != "2" ]]; then echo "FAIL: expected 2 exported components, found $exported"; fail=1; else echo "ok:   only the launcher activity and the SMS receiver are exported"; fi
expect 'permission\(0x01010006\)="android.permission.BROADCAST_SMS"' "the SMS receiver requires BROADCAST_SMS"
# The USSD accessibility service is not exported and only the system can bind it.
expect 'permission\(0x01010006\)="android.permission.BIND_ACCESSIBILITY_SERVICE"' "the USSD accessibility service requires BIND_ACCESSIBILITY_SERVICE"

exit "$fail"
