#!/usr/bin/env bash
set -euo pipefail
# Usage: scripts/check-aab-signed.sh <bundle.aab> <expected-sha256-hex>
# Fails unless the .aab carries a valid jar signature whose certificate SHA-256 equals <expected-sha256-hex>
# (no colons, any case). bundletool re-signs what it builds, so this is the only check of the .aab's own signature.
aab="${1:?usage: $0 <bundle.aab> <expected-sha256-hex>}"
expected=$(tr -d ':' <<<"${2:?usage: $0 <bundle.aab> <expected-sha256-hex>}" | tr 'A-F' 'a-f')
out=$(jarsigner -verify "$aab" 2>&1) || { echo "the .aab signature does not verify" >&2; exit 1; }
grep -q '^jar verified' <<<"$out" || { echo "the .aab is unsigned or its signature is invalid" >&2; exit 1; }
actual=$(keytool -printcert -jarfile "$aab" | sed -n 's/^[[:space:]]*SHA256: //p' | head -1 | tr -d ':' | tr 'A-F' 'a-f')
test -n "$actual" || { echo "could not read the .aab signing certificate" >&2; exit 1; }
echo "AAB own signature certificate:     $actual"
test "$actual" = "$expected" || { echo "the .aab is signed by a different certificate than the APK" >&2; exit 1; }
