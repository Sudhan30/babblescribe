# Contributing to BabbleScribe

Thanks for helping. Keep changes small and focused, and open an issue first for anything large.

## Build

You need:

* JDK 17 or newer (CI uses 21).
* The Android SDK with platform 37 (the build compiles against API level 37 with minor level 2) and build tools 36.0.0. The build pins no build tools version, so 36.0.0 is the default of the Android Gradle Plugin it uses.
* The checked-in Gradle wrapper (`./gradlew`).

Point the build at your SDK with a `local.properties` file in the repository root (it is ignored by version control), or set `ANDROID_HOME`:

```sh
echo "sdk.dir=/path/to/android-sdk" > local.properties
# or
export ANDROID_HOME=/path/to/android-sdk
export JAVA_HOME=/path/to/jdk-17
```

Build a debug APK:

```sh
./gradlew :app:assembleOssDebug   # the GitHub build
./gradlew :app:assemblePlayDebug  # the Google Play build
```

### Build flavors

One flavor dimension, `distribution`, with two flavors that share the application id, the release key and the version code (so they update each other):

* **`oss`** (the default, the GitHub APK) keeps the opt in for plain HTTP to a server on your own network, and personal voice.
* **`play`** (the Google Play build) connects over HTTPS only and hides personal voice. A saved `http://` connection is kept but marked "Needs HTTPS" and refused at request time. Its network security config forbids cleartext traffic.

The two gates are `BuildConfig.ALLOW_PLAIN_HTTP` and `BuildConfig.PERSONAL_VOICE`, read through `Distribution`. Code that differs by flavor goes in `src/oss` or `src/play`; every flavor must ship its own `res/xml/network_security_config.xml`. Tests for one flavor go in `src/testOss` or `src/testPlay`. A test that needs a plain HTTP server (MockWebServer) belongs in `src/testOss`, because the play build refuses plain HTTP.

## Test

Run the unit tests and lint before you open a pull request:

```sh
./gradlew :app:testOssDebugUnitTest :app:testPlayDebugUnitTest :app:lintOssDebug :app:lintPlayDebug
```

Add or update a unit test for every behaviour change. Fix the cause of a failing test rather than weakening the test.

## Look and layout checks

Four tests keep screens from looking unfinished. They run in the normal test task, so the full gate above covers them.

* **Layout audit** (`WholeAppLayoutAuditTest`): opens every screen and pop-up on a populated test phone at font scale 1.0, 1.15 and 2.0, in portrait and in a landscape window, and fails on text that is cut off, a word broken in the middle, or a control pushed off the side. Known problems that exist today are in `layout-audit-allowlist.json`, each with a reason.
* **Touch target sweep** (`TouchTargetSweepTest`): every control a finger can tap must be at least 48dp wide and tall. Known exceptions are in `touch-target-allowlist.json`.
* **Common task taps** (`CommonTaskTapsTest`): eight everyday tasks (change the speech model, turn polishing on, change the polishing style, transcribe a note again, pin, delete, copy, add a speech step) are counted in taps. A change must not add a tap; a PR that does needs the owner's approval, written beside the new number. To ask, comment on the pull request and mention the maintainer.
* **Wording** (`LanguageNeutralWordingTest`): counts English text written straight into Kotlin (`Text("...")`, `Section("...")`, dialog titles and so on) per file. A count may fall and never grow, and a screen a PR restyles must reach 0 in that PR, with the strings in `values/` and all eight locales.

**Both allow lists may only shrink.** Fix the layout or the control, delete its entry, and lower `ALLOWLIST_CEILING` in the test. Never add an entry to make a test pass. A new check must be proven able to fail: break the thing it guards, see the test fail, put it back, and say so in the PR.

**Keep the audit walk in step with the screens.** `AuditApp` (in the test sources) drives both audits, and the two allow lists name screens and rows. A PR that removes, merges or renames a screen or a settings row must do all of this in the same PR, or the audits quietly stop covering the changed screens:

* Update `AuditApp.visits()` and `AuditApp.popups()`, including the English text of each tap that opens a row or a pop-up, and `AuditApp.newScreens()`.
* Delete the entries that no longer match from `layout-audit-allowlist.json` and `touch-target-allowlist.json`.
* Lower `ALLOWLIST_CEILING` in both `WholeAppLayoutAuditTest` and `TouchTargetSweepTest` to the new entry counts.
* Run both classes in both flavors. The layout audit has seven variants and the touch target sweep walks the app twice (normal text and the owner's font scale): `./gradlew :app:testOssDebugUnitTest --tests '*WholeAppLayoutAuditTest' --tests '*TouchTargetSweepTest' :app:testPlayDebugUnitTest --tests '*WholeAppLayoutAuditTest' --tests '*TouchTargetSweepTest'`. Repeat the filters after each task: Gradle applies `--tests` only to the task just before it.

**Font scale in tests.** A pop-up (a dialog or a bottom sheet) is its own window and does not see a font scale faked with `LocalDensity`. Set a real one with `@Config(fontScale = 1.15f)`.

### Review screenshots

`scripts/render_review.sh` draws the screens from a base commit (default `origin/main`) and from your checkout, then writes a page that shows them side by side:

```sh
scripts/render_review.sh                       # light and dark at 1.0, the owner's 1.15, and landscape
scripts/render_review.sh --family settings     # only the Settings screens
scripts/render_review.sh --configs "normalLight ownerFontScale" --no-before
```

The output is under `artifacts/review/` (`before/`, `after/` and `index.md`) and is never committed. A pop-up is drawn over its screen, and the clock is fixed, so two runs of the same code give the same pictures. Every run draws again, even a second run in the same checkout, and the script stops with a message when a config gives no picture. These are Robolectric renders, not phone evidence.

**Only the owner review set is committed.** When a screen family is ready for the owner to sign off, copy the pictures you want them to see from `artifacts/review/after/` into `docs/screenshots/finished-look/<family>/` (`settings`, `note`, `home`, `flows-firstrun-insights`), and nothing else from the render.

## Brand check

The product name is BabbleScribe. A script fails the build when a retired name appears in tracked files:

```sh
scripts/check-brand.sh
```

If a legacy name is genuinely needed (for example a frozen backup format), mark the line with `brand-legacy` or add the file to the allowlist in the script, and say why in your pull request.

## Commits and pull requests

* Use [Conventional Commits](https://www.conventionalcommits.org/): `feat`, `fix`, `docs`, `refactor`, `test`, `chore` or `ci`. Example: `fix(overlay): keep the mic visible after rotation`.
* Branch from `main` as `feat/<description>`, `fix/<description>`, `docs/<description>`, `ci/<description>` or `chore/<description>`. Do not push to `main`; open a pull request.
* Describe what changed and why, and how you tested it. Include screenshots for UI changes.
* Never commit keys, tokens, pairing files, signing material or private server addresses.
* The history before 0.33.3 is not published in this repository, so pull request numbers from before that release do not resolve here.

## Code of conduct and licence

Everyone taking part follows the [Code of Conduct](CODE_OF_CONDUCT.md). By contributing you agree that your contribution is licensed under the Apache License 2.0. The BabbleScribe name and logo stay covered by the [trademark policy](TRADEMARK.md).

## Dependencies and release builds

* Gradle verifies every dependency against `gradle/verification-metadata.xml`. Dependabot cannot regenerate that file, so it does not open Gradle version PRs. It still updates GitHub Actions.
* **Updating a dependency:**
  1. Bump the version by hand (in `app/build.gradle.kts` or `build.gradle.kts`).
  2. Regenerate the verification metadata from a fresh cache with no mirror or init script: `GRADLE_USER_HOME="$(mktemp -d)" ./gradlew --refresh-dependencies --write-verification-metadata sha256 :app:testOssDebugUnitTest :app:testPlayDebugUnitTest :app:lintOssDebug :app:lintPlayDebug :app:assembleOssDebug :app:assemblePlayDebug :app:assembleOssRelease :app:assemblePlayRelease :app:lintOssRelease :app:lintPlayRelease -PallowUnsignedRelease`. A warm cache hides missing `.pom` checksums.
  3. Review the diff of `gradle/verification-metadata.xml`. Expect new entries for the new version. A changed checksum for an existing artifact needs an explanation.
  4. Open a PR.
* **Upgrading the Gradle wrapper:** CI and `scripts/build-release.sh` stop when `gradle/wrapper/gradle-wrapper.jar` changes. In the same pull request, replace the value in `scripts/check-wrapper-jar.sh` with the wrapper JAR checksum that Gradle publishes for the new version at https://gradle.org/release-checksums/. Take it from that page, not from the file in your tree.
* A release build fails without a signing key. Use `scripts/build-release.sh` (the GitHub oss APK) or `scripts/build-release.sh --play` (the Play flavor APK, `-play` in its name), or pass `-PallowUnsignedRelease` to build an unsigned APK on purpose.

## Flavor classpath check

CI fails when the `oss` classpath holds Google Play services, Firebase, ML Kit or Transport, or when the `play` classpath holds a Google Play services module outside the allowlist in `scripts/check_flavor_classpath.py` (or any Firebase, Transport, Measurement or Ads module):

```sh
./gradlew :app:printFlavorClasspaths -q --console=plain | python3 -I scripts/check_flavor_classpath.py
```

Add play only libraries with `playImplementation`, never `implementation`.

## Release manifest check

CI pins the merged release manifest of both flavors against `play/manifest-allowlist.json`, and for `play` also fails if cleartext traffic is permitted:

```sh
./gradlew :app:processPlayReleaseMainManifest :app:processOssReleaseMainManifest -PallowUnsignedRelease
python3 -I scripts/check_play_manifest.py --flavor play
python3 -I scripts/check_play_manifest.py --flavor oss
```
