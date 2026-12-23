#!/usr/bin/env bash
set -euo pipefail
{ set +x; } 2>/dev/null
# Builds a separate owner validation artifact. Never called by the normal release workflow.
cd "$(dirname "$0")/.."
if [ "$#" != 0 ]; then echo "usage: scripts/build-google-backup-validation.sh" >&2; exit 2; fi
: "${BABBLESCRIBE_KEYSTORE:?Set the existing private release keystore path}"
: "${BABBLESCRIBE_KEYSTORE_PASSWORD:?Set the release keystore password privately}"
# ./gradlew runs the committed wrapper jar with the password in its environment: check the jar first.
scripts/check-wrapper-jar.sh
./gradlew --no-daemon :app:assemblePlayOwnerValidation --console=plain
version=$(sed -n 's/.*versionName = "\([^"]*\)".*/\1/p' app/build.gradle.kts)
test -n "$version"
mkdir -p artifacts
apk="artifacts/BabbleScribe-$version-google-owner-validation.apk"
cp app/build/outputs/apk/play/ownerValidation/app-play-ownerValidation.apk "$apk"
python3 -I scripts/verify_google_validation_apk.py "$apk"
(cd artifacts && sha256sum "$(basename "$apk")") > "artifacts/BabbleScribe-$version-google-owner-validation-SHA256SUMS"
echo "Owner validation artifact built and verified. Keep it separate from ordinary releases."
