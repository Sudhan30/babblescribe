#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
./gradlew :app:assembleOssDebug :app:testOssDebugUnitTest :app:lintOssDebug --console=plain
mkdir -p artifacts
app_version=$(sed -n 's/.*versionName = "\([^"]*\)".*/\1/p' app/build.gradle.kts)
test -n "$app_version"
cp app/build/outputs/apk/oss/debug/app-oss-debug.apk "artifacts/BabbleScribe-$app_version-debug.apk"
(cd artifacts && sha256sum "BabbleScribe-$app_version-debug.apk") > "artifacts/BabbleScribe-$app_version-debug-SHA256SUMS"
