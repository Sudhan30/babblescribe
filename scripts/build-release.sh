#!/usr/bin/env bash
set -euo pipefail
{ set +x; } 2>/dev/null # xtrace must never print the keystore password
# Usage: scripts/build-release.sh [--play | --bundle]
# Default: the GitHub APK (oss flavor), artifacts/BabbleScribe-<version>.apk. Before it writes the SHA256SUMS file, the script
#           runs scripts/check_apk_signer.py and stops if the pinned release key did not sign the APK (needs apksigner:
#           on PATH or under ANDROID_HOME). --play and --bundle skip that check: verify-bundle.sh covers the bundle.
# --play:   the Google Play flavor (HTTPS only, no personal voice), artifacts/BabbleScribe-<version>-play.apk.
#           Same applicationId and key as oss. Not for GitHub.
# --bundle: the Play bundle, artifacts/BabbleScribe-<version>-play.aab, signed with the release key. Also builds the play APK,
#           then verifies the bundle (scripts/verify-bundle.sh). Refuses a versionCode not above the last Play upload
#           recorded in docs/RELEASING.md. Upload only after docs/RELEASING.md says how.
flavor=oss
bundle=0
case "${1:-}" in
  "") ;;
  --play) flavor=play ;;
  --bundle) flavor=play; bundle=1 ;;
  *) echo "usage: $0 [--play | --bundle]" >&2; exit 2 ;;
esac
if [ "$#" -gt 1 ]; then echo "usage: $0 [--play | --bundle]" >&2; exit 2; fi
cd "$(dirname "$0")/.."
if [ "$bundle" = 1 ]; then python3 -I scripts/check_release_version.py ${RELEASING_DOC:+--doc "$RELEASING_DOC"}; fi
# Older setups exported BABBLEFLOW_KEYSTORE* or MURMUR_KEYSTORE*; keep honouring them. # brand-legacy
: "${BABBLESCRIBE_KEYSTORE:=${BABBLEFLOW_KEYSTORE:-}}" # brand-legacy
: "${BABBLESCRIBE_KEYSTORE:=${MURMUR_KEYSTORE:-}}" # brand-legacy
: "${BABBLESCRIBE_KEYSTORE_PASSWORD:=${BABBLEFLOW_KEYSTORE_PASSWORD:-}}" # brand-legacy
: "${BABBLESCRIBE_KEYSTORE_PASSWORD:=${MURMUR_KEYSTORE_PASSWORD:-}}" # brand-legacy
: "${BABBLESCRIBE_KEYSTORE:?Set BABBLESCRIBE_KEYSTORE to your private release key path}"
: "${BABBLESCRIBE_KEYSTORE_PASSWORD:?Set BABBLESCRIBE_KEYSTORE_PASSWORD from your private secret storage}"
export BABBLESCRIBE_KEYSTORE BABBLESCRIBE_KEYSTORE_PASSWORD
flavor_cap="$(tr 'a-z' 'A-Z' <<<"${flavor:0:1}")${flavor:1}"
tasks=(":app:assemble${flavor_cap}Release")
if [ "$bundle" = 1 ]; then tasks+=(":app:bundlePlayRelease"); fi
# --no-daemon: a daemon would keep the keystore password in its environment after this script ends.
./gradlew --no-daemon "${tasks[@]}" --console=plain
mkdir -p artifacts
app_version=$(sed -n 's/.*versionName = "\([^"]*\)".*/\1/p' app/build.gradle.kts)
test -n "$app_version"
suffix=""
if [ "$flavor" = play ]; then suffix="-play"; fi
cp "app/build/outputs/apk/$flavor/release/app-$flavor-release.apk" "artifacts/BabbleScribe-$app_version$suffix.apk"
# Refuse a wrong signer before any checksum file exists: a checksum would make the wrong APK look released.
if [ "$flavor" = oss ]; then python3 -I scripts/check_apk_signer.py "artifacts/BabbleScribe-$app_version.apk"; fi
(cd artifacts && sha256sum "BabbleScribe-$app_version$suffix.apk") > "artifacts/BabbleScribe-$app_version$suffix-SHA256SUMS"
if [ "$bundle" = 1 ]; then
  cp "app/build/outputs/bundle/playRelease/app-play-release.aab" "artifacts/BabbleScribe-$app_version-play.aab"
  (cd artifacts && sha256sum "BabbleScribe-$app_version-play.aab") >> "artifacts/BabbleScribe-$app_version-play-SHA256SUMS"
  scripts/verify-bundle.sh "artifacts/BabbleScribe-$app_version-play.aab" "artifacts/BabbleScribe-$app_version-play.apk"
fi
