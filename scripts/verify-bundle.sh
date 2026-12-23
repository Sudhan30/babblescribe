#!/usr/bin/env bash
set -euo pipefail
{ set +x; } 2>/dev/null # xtrace must never print the password
# Usage: scripts/verify-bundle.sh <bundle.aab> <play.apk>
# Checks a signed Play bundle: (1) the .aab itself is validly signed by the APK's certificate (scripts/check-aab-signed.sh),
# (2) its manifest and the resources of a universal APK built from it pass check_play_manifest.py --flavor play,
# (3) that universal APK has the same signing certificate digest as the APK.
# Needs jarsigner and keytool on PATH, BABBLESCRIBE_KEYSTORE, BABBLESCRIBE_KEYSTORE_PASSWORD, java on PATH (or JAVA_HOME), and ANDROID_HOME (for apksigner).
aab="${1:?usage: $0 <bundle.aab> <play.apk>}"
apk="${2:?usage: $0 <bundle.aab> <play.apk>}"
cd "$(dirname "$0")/.."
# Checked before any use of ./gradlew: its jar is a committed binary, and this script holds the signing key.
scripts/check-wrapper-jar.sh
: "${BABBLESCRIBE_KEYSTORE:?}" "${BABBLESCRIBE_KEYSTORE_PASSWORD:?}"
alias_name="${BABBLESCRIBE_KEY_ALIAS:-${BABBLEFLOW_KEY_ALIAS:-murmur}}" # brand-legacy: alias inside the existing release keystore, BABBLEFLOW_KEY_ALIAS as Gradle honours it
# bundletool 1.18.3 and its dependencies come from Gradle, so every jar is checked against gradle/verification-metadata.xml.
# The lookup needs no key, so Gradle gets none. --no-daemon: a daemon started here would outlive this script.
cp=$(env -u BABBLESCRIBE_KEYSTORE -u BABBLESCRIBE_KEYSTORE_PASSWORD \
  -u BABBLEFLOW_KEYSTORE -u BABBLEFLOW_KEYSTORE_PASSWORD `# brand-legacy` \
  -u MURMUR_KEYSTORE -u MURMUR_KEYSTORE_PASSWORD `# brand-legacy` \
  ./gradlew --no-daemon -q :app:printBundletoolClasspath | sed -n 's/^BUNDLETOOL_CLASSPATH=//p')
test -n "$cp" || { echo "could not resolve the bundletool classpath through Gradle" >&2; exit 1; }
bundletool() { java -cp "$cp" com.android.tools.build.bundletool.BundleToolMain "$@"; }
apksigner=$(command -v apksigner || ls "${ANDROID_HOME:-/nonexistent}"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1)
test -n "$apksigner" || { echo "apksigner not found. Set ANDROID_HOME." >&2; exit 1; }

aapt2=$(ls "$ANDROID_HOME"/build-tools/*/aapt2 2>/dev/null | sort -V | tail -1)
test -n "$aapt2" || { echo "aapt2 not found. Set ANDROID_HOME." >&2; exit 1; }

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
bundletool dump manifest --bundle="$aab" > "$work/AndroidManifest.xml"
# bundletool takes a password only as pass: (visible in the process list) or file:. Use a private file, removed on exit.
umask 077
printf '%s' "$BABBLESCRIBE_KEYSTORE_PASSWORD" > "$work/pass"
bundletool build-apks --bundle="$aab" --output="$work/universal.apks" --mode=universal --aapt2="$aapt2" \
  --ks="$BABBLESCRIBE_KEYSTORE" --ks-pass="file:$work/pass" --ks-key-alias="$alias_name" \
  --key-pass="file:$work/pass"
unzip -q -o "$work/universal.apks" universal.apk -d "$work"
python3 -I scripts/check_play_manifest.py --flavor play --manifest "$work/AndroidManifest.xml" --apk "$work/universal.apk"
digest() { "$apksigner" verify --print-certs "$1" | sed -n 's/^.*certificate SHA-256 digest: //p' | head -1; }
from_apk=$(digest "$apk")
from_aab=$(digest "$work/universal.apk")
test -n "$from_apk" && test -n "$from_aab" || { echo "could not read a signing certificate digest" >&2; exit 1; }
echo "APK certificate SHA-256:           $from_apk"
echo "AAB universal APK certificate:     $from_aab"
test "$from_apk" = "$from_aab" || { echo "certificate digests differ" >&2; exit 1; }
# bundletool re-signs its output, so the universal APK says nothing about the .aab. Check the .aab itself.
scripts/check-aab-signed.sh "$aab" "$from_apk"
echo "bundle verified"
