#!/usr/bin/env bash
set -euo pipefail
{ set +x; } 2>/dev/null # xtrace must never print the keystore password
# Usage: scripts/build-release.sh [--play | --bundle]
# Default: the GitHub APK (oss flavor), artifacts/BabbleScribe-<version>.apk. Before it writes the SHA256SUMS file, the script
#           runs scripts/check_apk_signer.py and stops if the pinned release key did not sign the APK (needs apksigner:
#           on PATH or under ANDROID_HOME). A refused APK is deleted, and so is any older SHA256SUMS file of that name.
#           It then runs the full APK check, scripts/audit_apk.py with the pinned certificate (needs JAVA_HOME and the SDK
#           cmdline-tools), writes artifacts/BabbleScribe-<version>-audit.json and stops the same way when a check fails.
#           Only this path checks the pinned key. --play has no signer check at all. --bundle runs verify-bundle.sh, which
#           checks that the APK, the universal APK and the .aab agree with each other and the configured key, not the pin.
#           Before building, scripts/check_release_version.py checks that CHANGELOG.md has a heading for the versionName
#           and that the tag is v<versionName>. The GitHub APK and the Play bundle both need RELEASE_TAG=vX.Y.Z scripts/build-release.sh
#           and stop when it is empty; with a tag, a line left under "## Unreleased", a changed section of an already released
#           version, a heading in front of them that is not Unreleased or the new version, or an existing tag that does not
#           point at HEAD also stops it. Both release paths stop when git status shows an uncommitted or untracked change,
#           or an ignored file under app/src such as jniLibs (it would be compiled into the signed APK). --bundle runs the same
#           checks plus the Last Play upload table, with the same RELEASE_TAG, and the tag must already exist and point at HEAD
#           (--require-tag), so a bundle is never built from another commit than the tagged release. The script deletes
#           app/build/generated/legalAssets before it builds (an assets folder that Gradle never cleans). It ends by printing the
#           commit it built: pass that full SHA to gh release create --target. A legitimate edit of an already released changelog
#           section needs ALLOW_RELEASED_CHANGELOG_EDIT=<previous release tag>: see docs/RELEASING.md. The script then prints a
#           reminder after the built commit.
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
app_version=$(sed -n 's/.*versionName = "\([^"]*\)".*/\1/p' app/build.gradle.kts)
test -n "$app_version"
# An older APK check report of this version must not survive a run that stops early: it describes another APK.
if [ "$flavor" = oss ]; then rm -f "artifacts/BabbleScribe-$app_version-audit.json"; fi
# Before any build: the CHANGELOG heading for this versionName, and the tag (it must be v<versionName>). The GitHub APK
# requires RELEASE_TAG, and so does the Play bundle, so a forgotten version bump cannot build under the old version. The bundle
# also needs the tag to exist and point at HEAD (--require-tag), so it cannot come from another commit than the tagged release. The Last Play upload table is checked only for
# --bundle. --play is a test build and skips all of it.
if [ "$flavor" = oss ] || [ "$bundle" = 1 ]; then
  : "${RELEASE_TAG:?Set RELEASE_TAG=vX.Y.Z for a release build}"
  check_args=(--release --tag "$RELEASE_TAG")
  if [ "$bundle" = 0 ]; then check_args+=(--no-play-table); else check_args+=(--require-tag); fi
  python3 -I scripts/check_release_version.py "${check_args[@]}" --clean-tree
fi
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
# app/build/generated/legalAssets is an assets folder the Copy task never cleans, and git ignores it: a file left there would be
# packed into the signed APK. The checks above cannot see it, so remove the folder; Gradle writes it again.
rm -rf app/build/generated/legalAssets
# ./gradlew runs the committed wrapper jar with the password in its environment: check the jar first.
scripts/check-wrapper-jar.sh
# --no-daemon: a Gradle daemon would keep the keystore password in its environment after this script ends.
./gradlew --no-daemon "${tasks[@]}" --console=plain
mkdir -p artifacts
suffix=""
if [ "$flavor" = play ]; then suffix="-play"; fi
# Drop an older checksum file first: it must never sit next to a different APK.
rm -f "artifacts/BabbleScribe-$app_version$suffix-SHA256SUMS"
cp "app/build/outputs/apk/$flavor/release/app-$flavor-release.apk" "artifacts/BabbleScribe-$app_version$suffix.apk"
# Refuse a wrong signer before any checksum file exists: a checksum would make the wrong APK look released.
# Delete the refused APK too, so artifacts/ never looks like a release.
# Neither check needs the keystore, so neither gets its variables.
without_keys=(env -u BABBLESCRIBE_KEYSTORE -u BABBLESCRIBE_KEYSTORE_PASSWORD
  -u BABBLEFLOW_KEYSTORE -u BABBLEFLOW_KEYSTORE_PASSWORD # brand-legacy
  -u MURMUR_KEYSTORE -u MURMUR_KEYSTORE_PASSWORD) # brand-legacy
if [ "$flavor" = oss ]; then
  "${without_keys[@]}" python3 -I scripts/check_apk_signer.py "artifacts/BabbleScribe-$app_version.apk" || { rm -f "artifacts/BabbleScribe-$app_version.apk"; exit 1; }
  # The full APK check (scripts/audit_apk.py) with the pinned certificate. It needs JAVA_HOME and ANDROID_HOME.
  "${without_keys[@]}" python3 -I scripts/audit_apk.py --apk "artifacts/BabbleScribe-$app_version.apk" --flavor oss --pinned-certificate \
    --output "artifacts/BabbleScribe-$app_version-audit.json" || { rm -f "artifacts/BabbleScribe-$app_version.apk"; exit 1; }
fi
(cd artifacts && sha256sum "BabbleScribe-$app_version$suffix.apk") > "artifacts/BabbleScribe-$app_version$suffix-SHA256SUMS"
if [ "$bundle" = 1 ]; then
  cp "app/build/outputs/bundle/playRelease/app-play-release.aab" "artifacts/BabbleScribe-$app_version-play.aab"
  scripts/verify-bundle.sh "artifacts/BabbleScribe-$app_version-play.aab" "artifacts/BabbleScribe-$app_version-play.apk"
  (cd artifacts && sha256sum "BabbleScribe-$app_version-play.aab") >> "artifacts/BabbleScribe-$app_version-play-SHA256SUMS"
fi
# The release checks refused any change, so the build is this commit: show its full SHA for gh release create --target.
if [ "$flavor" = oss ] || [ "$bundle" = 1 ]; then echo "Built commit: $(git rev-parse HEAD)"; fi
if [ -n "${ALLOW_RELEASED_CHANGELOG_EDIT:-}" ]; then
  echo "released changelog edited under ALLOW_RELEASED_CHANGELOG_EDIT=$ALLOW_RELEASED_CHANGELOG_EDIT: the $app_version section must say what was corrected"
fi
