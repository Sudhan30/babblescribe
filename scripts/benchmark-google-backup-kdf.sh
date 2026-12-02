#!/usr/bin/env bash
# Times the Google backup key derivation (Argon2id parameter set A1) on a connected phone. ADR-008 section 4:
# 3 s or less on the owner's phone, 6 s or less on a low end phone.
# Usage: scripts/benchmark-google-backup-kdf.sh   (one device on adb; installs the play debug APK)
set -euo pipefail
cd "$(dirname "$0")/.."
./gradlew :app:assemblePlayDebug --console=plain
adb install -r app/build/outputs/apk/play/debug/app-play-debug.apk
apk=$(adb shell pm path dev.sudharsana.babblescribe | head -n 1 | cut -d: -f2 | tr -d '\r')
adb shell "CLASSPATH=$apk app_process /system/bin dev.sudharsana.babbleflow.GoogleBackupBenchmark"
