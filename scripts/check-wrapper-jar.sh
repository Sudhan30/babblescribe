#!/usr/bin/env bash
# Stops unless gradle/wrapper/gradle-wrapper.jar is the expected file. ./gradlew runs that jar, and it is a binary that a
# review cannot read. CI runs this first in the `brand` job, and scripts/build-release.sh runs it before Gradle gets the signing key.
# On a wrapper upgrade, replace the value with Gradle's published wrapper JAR checksum (see CONTRIBUTING.md).
set -euo pipefail
cd "$(dirname "$0")/.."
expected=621008afc4f5d59357fcf06ffa644dd5aade5e091bdc363742710445f73cdaf8
echo "$expected  gradle/wrapper/gradle-wrapper.jar" | sha256sum --check --strict - ||
  { echo "gradle/wrapper/gradle-wrapper.jar is not the expected Gradle wrapper" >&2; exit 1; }
