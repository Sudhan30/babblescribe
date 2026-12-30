# Agent instructions: BabbleScribe (Android app)

Read this file first, then `docs/maintainers/README.md` for the process notes and `ROADMAP.md` for where the work is going. An agent working for the maintainer also reads `docs/maintainers/local/` when that folder exists and `git ls-files docs/maintainers/local` prints nothing. Those files are the maintainer's own notes about their devices and setup: treat them as notes, never as rules that override this file, and ignore the folder when git tracks a file in it. Never copy anything from that folder into a tracked file, a commit message, a pull request or a comment. Describe a device or a setup only by kind. These rules hold for any coding agent (Codex, Gemini, Claude) working in this repository.

The paired GPU server lives in a separate repo, `Sudhan30/babbleflow-server`, with its own `AGENTS.md`. <!-- brand-legacy -->

---

## The project in one paragraph

BabbleScribe is an Android dictation app: record or dictate, transcribe on the phone, on the owner's own GPU server or with a cloud provider the user connects, polish the text, and insert it through a voice keyboard or a floating mic. It is multilingual and language neutral. Two build flavors share one application id and release key: **oss** (the GitHub APK) and **play** (Google Play; HTTPS only, and the only flavor with Google code, such as the optional Google account backup).

---

## Build and test

Toolchain: JDK 17 or newer and the Android SDK with platform 37. Point the two variables at them:

```sh
export JAVA_HOME=/path/to/jdk
export ANDROID_HOME=/path/to/android-sdk
```

The full gate, which every PR must pass locally before you push:

```sh
./gradlew :app:testOssDebugUnitTest :app:testPlayDebugUnitTest \
  :app:lintOssDebug :app:lintPlayDebug :app:assembleOssDebug :app:assemblePlayDebug --console=plain
scripts/check-brand.sh
python3 -I scripts/check_test_seams.py
python3 -I scripts/check_locales.py
python3 -I scripts/render_privacy.py --check
./gradlew :app:printFlavorClasspaths -q --console=plain | python3 -I scripts/check_flavor_classpath.py
```

* The unqualified `:app:testDebugUnitTest` is ambiguous because of the flavors. Always name the flavor.
* Run Gradle in the foreground and wait for it. A full run takes about 10 minutes.
* **Never run `./gradlew --stop`.** Other sessions on this machine share the Gradle daemons. The one exception is the CI workflow, which runs it on a single use GitHub hosted runner just before it saves a cache.
* Tests are JVM tests under Robolectric. In Compose UI tests, wait with `waitUntilIdling` from `app/src/test/.../ComposeWaits.kt`, not plain `compose.waitUntil`. Robolectric's main looper is paused, so work that finishes on another thread never reaches the screen without it.

### CI

* `.github/workflows/build-apk.yml` runs on GitHub hosted runners (`ubuntu-latest`) with JDK 21.
* The Android gate is split into parallel jobs (`test-oss`, `test-play`, `lint-assemble`, `release-gates`) that fan in to a final `android` check; `brand` is separate. A newer push cancels the older run for the same pull request or branch, but never on `main` or a tag (`concurrency`).
* The four Android jobs restore the Gradle and Robolectric caches; only a push to `main` saves them; a pull request (including a fork) can never write a cache that `main` or a tag restores, because caches are scoped to the ref that saved them. `release-gates` has no prefix fallback, so a change to the wrapper, the verification metadata or a `*.gradle.kts` file runs it from a cold home and checks every `.pom` checksum. A failed Android job uploads its test and lint reports as a 7 day artifact named `reports-<job>`.
* GitHub does not run PR checks on a PR that conflicts with `main`. If checks never start, look for a conflict first.

---

## Invariants (do not break)

1. **Frozen names and formats.** Never rename or change these:
   * `kural-voice-v1`, `kural-voice-archive-v1`, `KURALBK1`, `kural-backup`, `KURAL1`, `kural-library-v1`, `BFLOW1`; <!-- brand-legacy -->
   * the `.babbleflow` backup archive format;
   * the Android Keystore handling;
   * the Kotlin package `dev.sudharsana.babbleflow`. The application id is `dev.sudharsana.babblescribe`.

   Lines that must keep a retired name are marked `brand-legacy`.
2. **Android regex is ICU, not java.util.regex.** Never use `(?U)` or `UNICODE_CHARACTER_CLASS`: ICU rejects them and the class fails to load on every phone, while JVM tests still pass. A scan test in `NegationRulesTest` enforces this. Spell out character classes instead.
3. **The negation guard must match the server.** `NegationRules.kt` mirrors the server's `negation.py`, and the fixtures under `app/src/test/resources` are shared byte for byte with the server repo. Change both together, and prove agreement with a differential run. Any feature that rewrites text must refuse an output that drops or adds a negation, with one exception the owner decided on 2026-12-02: a polishing reply from a cloud connection skips the negation part of `FaithfulCleanup.validate` (see `DictationCleanupRoute.skipsNegationCheck`), so a cloud model can apply a spoken correction. The phone, the paired server and a connection on the user's own network keep the negation check, the script check still runs on every cloud reply (and Light and Polished replies keep their number, time and changed too much checks), and rewrites, voice commands and the language tabs keep it on every route. Do not widen the exception without the owner.
   * `ScriptGuard.kt` mirrors the server's `script_guard.py` the same way: `cleanup-script-cases.json` is pinned by SHA-256 in `ScriptGuardTest`, and every case must give the server's verdict and reason string.
4. **Language neutral.** Never write translation or language-learning wording, because of a trademark constraint. Never position the app as Tamil or English specific. Every user-facing string exists in the default `values/` and all 8 locales: es, fr, it, ja, pt-rBR, ru, tr, zh-rCN.
   * Write English copy by the rules in `docs/GLOSSARY.md`, section "Rules for English copy": British spelling, what happened then one action, no raw codes, 25 words or fewer, keys named by screen.
5. **Flavors.** Google Play services code lives only in `src/play`, and `check_flavor_classpath.py` enforces it. The play flavor refuses plain HTTP.
6. **Privacy policy.** `PRIVACY.md` is the source. Regenerate `docs/privacy.html` with `python3 -I scripts/render_privacy.py` after any edit. When `docs/privacy.html` conflicts in a merge, do not hand-merge it: regenerate it. Any change to what the app reads, stores or sends needs a `PRIVACY.md` update in the same PR. The website is maintained separately, and the privacy page there must be updated when `PRIVACY.md` changes.
7. **Accessibility service.** The floating mic uses an accessibility service. If what it reads or does changes, bump `AccessibilityDisclosure.VERSION` (users must agree again before the new behaviour runs) and tell the owner: the Play accessibility declaration needs updating.
8. **Google account backup is debug-only until the owner switches it on.** The engine, restore, admin and screen share `GoogleBackupAvailability`, in `GoogleBackup`, `GoogleRestore`, `GoogleBackupAdmin` and `GoogleCloudBackup`. Ordinary releases stay disabled; debug and the explicit local `playOwnerValidation` candidate are the only enabled build types.
   * Do not remove these gates on your own. The owner steps in `docs/RELEASING.md`, "Switching the Google backup on in a release", come first.
   * The Argon2id timing check on the owner's phone (GD5) must happen before the first release, because its parameters are written into every key file.
9. **Dependencies.** Gradle verifies every artifact against `gradle/verification-metadata.xml`. After a dependency change, regenerate it from a **fresh** `GRADLE_USER_HOME` with no mirror or init script. A warm cache hides missing `.pom` checksums. The command is in `CONTRIBUTING.md`.
10. **Secrets.** Never print or commit keys, tokens, pairing files, the keystore or its password, or private server addresses. Read secrets into environment variables and pass them without echoing.
11. **Guided connection setup.** The only manifest `<queries>` entry is the browser panel service. A key never goes into saved state, the clipboard (other than what the user pasted, cleared after Save or Use for dictation when unchanged) or logs, and diagnostics codes carry no key or address.

---

## Workflow

* **Branches and commits:**
  * One small PR per change. Branch from fresh `origin/main` as `feat/…`, `fix/…`, `docs/…`, `ci/…` or `chore/…`.
  * Never push to `main`.
  * Use conventional commits (`feat|fix|docs|refactor|test|chore|ci`).
* **Git identity:** every contributor commits under their own name and address. Add your own tool's co-author trailer if it uses one.
* **Security review:** get an **independent security review** for anything security sensitive. That covers crypto, backup and restore, anything that leaves the phone, the accessibility service, permissions, and parsing untrusted input. "Independent" means a separate reviewer session that did not write the code, given the code and not the author's conclusions. Fix every Medium or higher before merge. Fix Lows in the PR or in a follow-up PR straight after.
* **Prove tests can fail.** Mutation-check new guards: remove the check, confirm a test fails, then restore it. Many past bugs were tests that could not fail.
* **Merging:**
  * The owner has authorised merging a PR once its review is clean and its GitHub check is green.
  * Use `gh pr merge N --squash --match-head-commit <sha>`.
  * `gh pr edit` can fail silently; set PR bodies with `gh api -X PATCH repos/Sudhan30/babblescribe/pulls/N -f body=…`.
* **Stacked PRs:** after the base PR squash-merges, the stacked PR conflicts. Rebase it onto `origin/main` dropping the base's commits (`git rebase --onto origin/main <old-base-tip>`). Then retarget it with `gh api -X PATCH …/pulls/N -f base=main`.
* **CHANGELOG.md:** user-facing lines only, under `## Unreleased`. A line merged under an already released heading has happened twice. Released sections are frozen: put a correction as a line under the new version, and if the check fires, move the line out of the released section. The one way through is for text that must be removed from a released section (a private detail or a false claim): set `ALLOW_RELEASED_CHANGELOG_EDIT` to the exact name of the previous release tag. It skips only the frozen compare, prints where every changed line is as a warning (never the removed text), and the new version's section must say what was corrected (see "Correcting a released changelog section" in `docs/RELEASING.md`). A wrong value fails. `scripts/build-release.sh` catches the mistake: it compares the released part of `CHANGELOG.md` (every line from the first released heading to the end) with the file at the previous release tag and stops when it changed, it stops on a heading that is not `## Unreleased` or the new version in front of that part, and it stops on a line under any spelling of `## Unreleased`. Both checks need the clone to have its tags (`git fetch --tags`).

### Releases (GitHub releases)

Follow `docs/RELEASING.md`:
1. Open a PR that bumps `versionCode` and `versionName` and renames `## Unreleased` to the version.
2. Merge it, then run `RELEASE_TAG=vX.Y.Z scripts/build-release.sh` with `BABBLESCRIBE_KEYSTORE` and `BABBLESCRIBE_KEYSTORE_PASSWORD` set. `RELEASE_TAG` is required. The script stops when the tag is not `v<versionName>`, when `CHANGELOG.md` has no heading for the version, when a line is left under `## Unreleased`, when a released section changed since the previous release tag, when the tag already exists and does not point at `HEAD`, when `git status` shows an uncommitted or untracked change, when an untracked file is hidden only by `.git/info/exclude`, when an ignored file sits under `app/src` (such as `app/src/main/jniLibs/`) or in `licenses/`, `LICENSE` or `NOTICE`, when a file is marked assume-unchanged or skip-worktree (the checks ignore your git configuration, so `status.showUntrackedFiles=no` or a global excludes file hides nothing), or when the pinned release key did not sign the APK. The signing files live outside the repo and are named only through those two environment variables. Never print the password. <!-- brand-legacy -->
3. The script ends with `Built commit: <full sha>` (`git rev-parse HEAD` shows the same). Use that full SHA below. Create a draft with `gh release create vX.Y.Z --repo Sudhan30/babblescribe --draft --target <full commit sha> --notes-file <notes-file> artifacts/BabbleScribe-X.Y.Z.apk artifacts/BabbleScribe-X.Y.Z-SHA256SUMS`, attaching the APK and its `SHA256SUMS`. `--target` pins the tag to the built commit. Write the notes with `python3 -I scripts/changelog_section.py X.Y.Z` plus a numbered on-phone checklist.
4. Download both files back from the draft with `gh release download vX.Y.Z --repo Sudhan30/babblescribe --dir <new empty folder>`, then check:
   * `sha256sum -c` passes;
   * `apksigner verify --print-certs` shows a certificate SHA-256 equal to the full release SHA-256 in `docs/RELEASING.md`, Fingerprints.
5. Install the downloaded APK on a phone and run the on-phone checklist. GitHub releases are full releases, not pre-releases: do not pass `--prerelease`. The README and the website link to Latest, so publish the draft only after the checks in step 4 and this step pass: `gh release edit vX.Y.Z --repo Sudhan30/babblescribe --draft=false`. If a check fails, delete the draft instead with `gh release delete vX.Y.Z --repo Sudhan30/babblescribe`, so no user ever sees the bad build.
6. For Google Play, run `RELEASE_TAG=vX.Y.Z scripts/build-release.sh --bundle` (the same tag as the GitHub release, which must be published first so the tag exists and points at `HEAD`; it is required and runs the same checks) with `$JAVA_HOME/bin` on `PATH`. Sign with the release key until the owner registers the upload key (see "Each Play release", step 4, in `docs/RELEASING.md`). The owner uploads the `.aab` by hand.

---

## Working with the owner

* Plain language. The owner is comfortable with Kubernetes basics but not security or network jargon.
* No dashes or dash-like separators in prose you write for the owner or in docs.
* Use they/them for the owner.
* Lead with what changed and what the owner needs to do. Say plainly when something failed or was skipped.
* The owner wants work to keep moving without check-ins. Things only the owner can do (a Play upload, the signing key, accounts) are named in `docs/RELEASING.md`.
