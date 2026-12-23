# Releasing BabbleScribe

This page is for the owner. It covers the two release paths: a GitHub release (oss APK) and a Google Play upload (play bundle). Both are signed with the same release key, so a GitHub APK and a Play install can update each other.

Never paste a password into a shell history, a commit, a PR, or a chat. Keep the keystore and its password in your private secret storage and on your own machine only.

## The versionCode rule

`versionCode` in `app/build.gradle.kts` is one number for both channels. Play rejects a number it has already seen, and Android refuses to update to a lower one.

* Raise it for every release, whether it goes to GitHub, Play, or both.
* After every Play upload, add a row to the table below in the same PR that bumps the next version.
* `RELEASE_TAG=vX.Y.Z scripts/build-release.sh --bundle` reads the table and refuses to build when the current `versionCode` is not above the highest row.
* An empty table means nothing has been uploaded yet.

### Last Play upload

| versionCode | versionName | Date | Track |
|---|---|---|---|
| 48 | 0.30.0 | 2026-11-10 | internal |
| 61 | 0.33.2 | 2026-12-21 | production (submitted for review) |

## Signing inputs

Set these in your shell for the build. Read the password from your private secret storage at a hidden prompt, so it never appears in your history or on screen.

Use a separate shell for signing, run no other build in it and close it afterwards. Every command in that shell receives the password: `make test` there would pass it to an ordinary Gradle daemon, which stays running.

```
export BABBLESCRIBE_KEYSTORE=/path/to/release-keystore.p12
read -rs BABBLESCRIBE_KEYSTORE_PASSWORD; export BABBLESCRIBE_KEYSTORE_PASSWORD
```

Optional: `BABBLESCRIBE_KEY_ALIAS` if the alias is not the default. The build fails closed. A missing, wrong, or unreadable keystore stops the build instead of producing an unsigned file.

## Check the model pins (before either release)

Speech and speaker models download from Hugging Face files pinned by commit, size and SHA-256. The unit tests check the shape of those pins, not their values. This script checks the values against Hugging Face. It needs the network, so run it by hand and not in CI:

```
python3 -I scripts/check_model_pins.py
```

It prints one line per file and ends with `N files checked, 0 failed`. A failure means a pin and its commit disagree; fix the pin before you release. Run it again whenever a model pin changes.

## The weekly model check

`.github/workflows/model-freshness.yml` runs `scripts/check_model_defaults.py` every Monday and on demand (Actions, "Model freshness", Run workflow). You can run the same script by hand: `python3 -I scripts/check_model_defaults.py`. It reads `app/src/main/assets/model-defaults.json` (the ordered model ids of the four presets that have a second choice, see [ADR 0017](adr/0017-model-defaults.md)) and writes nothing: no file, no pull request, no pin. It uses no secret and its token is read only.

**What it covers, plainly.** Live checks for 2 of the 8 cloud services: OpenRouter and Deepgram, which publish a model list without a key.
* OpenRouter: it fails when an id in either OpenRouter list is missing from OpenRouter's public list, or when the first id (the default) has an expiration date within 30 days.
* Deepgram: it fails when no Nova 3 name is listed.
* The other six are covered only by `scripts/model-retirements.json`, a table you keep by hand: Groq, OpenAI, Gemini and Together need a key to list, and ElevenLabs and Sarvam have no list. OpenRouter also shows no shutdown date for some models whose upstream date is known, so the table covers those too. It fails when a preset default shuts down within 30 days and warns when a second choice does. Add a row only from a public page you read yourself, and put that page in the row's `source`. Rows whose date has passed stay, so the check keeps a case to prove itself on.
* It warns when `usage-prices.json` is more than 120 days old.
* The Groq entries of the asset were checked against Groq's public documentation, not with a key. When you change one, say in the pull request which check you made.

**Who hears about it.** A failed scheduled run emails whoever last changed the cron line in the workflow file. Change that line (for example the minute) to move the notice to yourself.

**The 60 day rule.** GitHub turns scheduled workflows off after 60 days with no repository activity. If the weekly run is missing from the Actions tab, open "Model freshness" and press "Enable workflow".

When it fails, the first thing to do is read the line that starts with `FAIL`. A new default goes into the asset and into `Connections.kt` together (the `speechModel` or `textModel` of the preset equals the first entry of its list, and `ModelDefaultsTest` checks it), in a release.

## GitHub release (oss APK)

A GitHub release is a full release, not a pre-release: do not pass `--prerelease`. The README and the website link to the Latest release, so the new APK reaches users the moment you publish. That is why you create the release as a draft first, check the files you uploaded, and publish only when every check passes. A maintainer of the repository can download the assets of a draft.

1. Raise `versionCode` and `versionName`. In `CHANGELOG.md`, rename `## Unreleased` to `## <version>: <short title>`, so no line stays under Unreleased. Merge the PR and update your local `main`.
2. Run `RELEASE_TAG=vX.Y.Z make release` (or `RELEASE_TAG=vX.Y.Z scripts/build-release.sh`). `RELEASE_TAG` is required: without it the script stops before it builds. Before it builds, `scripts/check_release_version.py` checks that the tag equals `v<versionName>`, that `CHANGELOG.md` has a heading for that version with text under it, and that no line is left under `## Unreleased` (in any spelling of that heading). It also compares the released part of `CHANGELOG.md`, every line from the first released heading to the end, with the file at the previous release tag, which `git fetch --tags` must have brought into your clone. Released sections are frozen: a line merged under a version that is already out, a heading placed between released sections, or any other change there stops the build, and so does a `##` heading in front of them that is not `## Unreleased` or the new version. Put a correction as a line under the new version. If the check fires because a line was merged under a released heading by mistake, move the line out of the released section and release again. If a released section must change on purpose, see "Correcting a released changelog section" below. The script also stops when the tag already exists and does not point at `HEAD`, when `git status` shows an uncommitted or untracked change, when an untracked file exists that the repository's own `.gitignore` files do not ignore (so a line in your `.git/info/exclude` or in your global excludes file hides nothing: remove the file, or the line), when an ignored file sits in a place the build packs (`app/src`, for example `app/src/main/jniLibs/`, and `licenses/`, `LICENSE` and `NOTICE`, which are copied into the APK assets), and when a file is marked `assume-unchanged` or `skip-worktree` (git status cannot show edits to it), because any of these would be compiled into the signed APK while the tag shows a commit without it. These git checks read the tree with their own settings: your git configuration (for example `status.showUntrackedFiles=no` or a global excludes file) and variables such as `GIT_DIR` do not change what they see. The script also deletes `app/build/generated/legalAssets` before it builds, because Gradle never cleans that assets folder and git ignores it. A wrong tag, a missing heading, a leftover line, a changed released section or a dirty tree stops the build.
3. This writes `artifacts/BabbleScribe-<version>.apk` and `artifacts/BabbleScribe-<version>-SHA256SUMS`. Before it writes the checksum file, `scripts/check_apk_signer.py` refuses an APK whose certificate SHA-256 is not the full value under Fingerprints below, and deletes that APK. It then runs the full APK check, `scripts/audit_apk.py --pinned-certificate` (manifest, exported components, package visibility, packaged files and native libraries), writes `artifacts/BabbleScribe-<version>-audit.json`, and on a failed check prints its name, deletes the APK and stops. The check needs `JAVA_HOME`, `ANDROID_HOME` with the command line tools, and `readelf`. It also stops when an SDK tool fails or prints nothing, when the network security config, the file paths or either backup rules file has a second variant (such as `res/xml-v31/`), when the accessibility config has a second variant, and when native code (any file that starts with the ELF magic) is anywhere but `lib/arm64-v8a/*.so`. A security switch such as `exported`, `debuggable`, `allowBackup` or `cleartextTrafficPermitted` is off only when its value is the literal `false` (or it is absent and Android's default is off), and only the FileProvider may grant URI access. Neither this check nor the signer check gets the keystore variables, and the script removes the older `-audit.json` of the version before it starts. CI runs the same checks on the unsigned APKs of both flavors with `--no-signature`, which does not check the certificate and says so. A new exported component, permission or `<queries>` entry needs `play/manifest-allowlist.json` (or, for `<queries>`, `EXPECTED_QUERIES` in the script) updated in the same PR. The script ends with `Built commit: <full sha>` (`git rev-parse HEAD` in the same tree shows the same). Copy that full SHA for step 5.
4. Write the release notes into a file outside `artifacts/`. `python3 -I scripts/changelog_section.py X.Y.Z > <notes-file>` prints the changelog section for the version. Add a numbered on-phone checklist to it.
5. Create a draft release on the public repository, naming it each time, and attach the APK and the checksum file. `--target` pins the tag to the commit you built, so a PR that merges meanwhile cannot move it: `gh release create vX.Y.Z --repo Sudhan30/babblescribe --draft --target <full commit sha> --notes-file <notes-file> artifacts/BabbleScribe-X.Y.Z.apk artifacts/BabbleScribe-X.Y.Z-SHA256SUMS`.
6. Download both files back from the draft into a new empty folder: `gh release download vX.Y.Z --repo Sudhan30/babblescribe --dir <new empty folder>`.
7. Run `sha256sum -c BabbleScribe-<version>-SHA256SUMS` there. It must print `OK`.
8. Run `apksigner verify --print-certs` on the downloaded APK. The certificate SHA-256 must equal the full value under Fingerprints below and match the one in your private secret storage. Do not compare only the first few bytes.
9. Install the downloaded APK on a phone and walk through the on-phone checklist from the notes.
10. Only when steps 7 to 9 pass, publish the draft: `gh release edit vX.Y.Z --repo Sudhan30/babblescribe --draft=false`. If a check fails, delete the draft with `gh release delete vX.Y.Z --repo Sudhan30/babblescribe` so no user ever sees the bad build.
11. Do not commit anything from `artifacts/`.

### Correcting a released changelog section

Use this only to remove or fix text that is already in a released section and must not stay there: a private detail (a path, a host name or an address, which this repository forbids in any file) or a claim that is false. Do not use it to add a line, to move a line that landed under a released heading by mistake (move it instead), to reword for style, or to make a failing release go through. A new correction line under the new version never needs it.

1. Make the edit in a reviewed pull request, and add a line under the new version that tells readers what was corrected (the script cannot check that, so the reviewer does).
2. Build with `ALLOW_RELEASED_CHANGELOG_EDIT=<previous release tag>` set, for example `ALLOW_RELEASED_CHANGELOG_EDIT=v0.33.3 RELEASE_TAG=v0.34.0 make release`. The value must be the exact name of the previous release tag, the highest `vX.Y.Z` tag below the new version, which the failing check prints. A different value fails the check.
3. With the right value, only the frozen compare is skipped. The script prints where every changed line is as a warning: `-` with the old line number and the section for a removed line, `+` with the new line number, the section and the new text for an added one. It never prints the text that was removed, because that text is what you are taking out (the same holds for the error of the plain compare, which names the section and the line number only). Read the removed text with `git diff <previous release tag> -- CHANGELOG.md` in your own terminal when you need it. The warning repeats that the new version's section must tell readers what was corrected, and after `Built commit:` the script prints `released changelog edited under ALLOW_RELEASED_CHANGELOG_EDIT=<tag>` as a last reminder. The tag, heading, leftover line, stray heading and tree checks still run.
4. The variable matters for one release only. It names the previous tag, and from the next release on the previous tag holds the corrected file, so the compare passes with no variable set. Set it again for the Play bundle of the same version, which runs the same checks.

## Google Play (play bundle)

### One time setup, before the first upload to any track

This choice is final once a bundle reaches any track (ADR 0007, section 7).

1. **App signing key.** In Play Console, under App signing, choose "Use a different key". Export the existing release key with Google's PEPK tool and upload the encrypted file. This makes Play sign installs with the same key as GitHub APKs.
2. **Upload key.** Create a separate upload key. This is the key that signs the bundle you send to Play. Google can reset a lost upload key. It cannot reset the app signing key, which is why the two are separate.

   Create it on your own machine, never in the repo:

   ```
   keytool -genkeypair -v -keystore babblescribe-upload.p12 -storetype PKCS12 \
     -alias upload -keyalg RSA -keysize 3072 -validity 10000
   ```

   Pick a long random password and keep it in your private secret storage. Then export the certificate and register it in Play Console:

   ```
   keytool -export -rfc -keystore babblescribe-upload.p12 -alias upload -file upload_certificate.pem
   ```

3. **Back it up.** The PEPK output is encrypted to Google, so it is not a backup. Back up the original `.p12` files instead:
   * Release key: attach the original release `.p12` to an item in your private secret storage and keep its password in the same item.
   * Upload key: attach `babblescribe-upload.p12` to an item named "BabbleScribe Play upload key" in your private secret storage and keep its password in that item.
   * Test each backup: download the attachment to an empty folder and run `keytool -list -keystore <file>.p12`. It asks for the password at a prompt. Never put the password on the command line. Then delete the downloaded copy.
   * Do this before you upload anything.

### Each Play release

1. Raise `versionCode` above the last row in the table above.
2. Run `RELEASE_TAG=vX.Y.Z make bundle` (or `RELEASE_TAG=vX.Y.Z scripts/build-release.sh --bundle`), with the same tag as the GitHub release of that version, after that release is published, so the tag exists in your clone (`git fetch --tags`). `RELEASE_TAG` is required here too: without it the script stops before it builds. The bundle runs the same checks as the GitHub APK before it builds (the tag, the changelog heading, no line under `## Unreleased`, the frozen released part, a clean tree), plus the Last Play upload table, and it also needs the tag to exist and point at `HEAD`, so a bundle is never built from another commit than the tagged release. For a release that goes to Play only, create the tag on the commit you will build first (`git tag vX.Y.Z HEAD`). It builds the play APK and bundle, then verifies the bundle:
   * the `.aab` itself carries a valid signature (`jarsigner -verify`) from the same certificate as the play APK
   * the bundle manifest, and the resources of a universal APK built from it, pass `scripts/check_play_manifest.py --flavor play`
   * a universal APK built from the bundle has the same signing certificate digest as the play APK (bundletool signs that APK with your key, so it only proves the bundle contents build to the right app)
3. Gradle runs with `--no-daemon`, and the bundletool classpath lookup gets no signing variables, so no Gradle daemon keeps the password. This does not cover the Kotlin compiler daemon. It is a separate process, shared by the builds on the machine, that inherits the environment of the build that starts it and can stay running afterwards. Run no other Gradle build during a signed build. The output is `artifacts/BabbleScribe-<version>-play.aab` and a checksum line in `artifacts/BabbleScribe-<version>-play-SHA256SUMS`.
4. Which key signs: the build signs with whatever `BABBLESCRIBE_KEYSTORE` points at. For a Play upload, point it at the upload keystore (and set `BABBLESCRIBE_KEY_ALIAS=upload`) once the upload key is registered. The play APK in the same run uses that key too, so the digest check still compares like with like. Before the upload key exists, build with the release key: that proves the signed bundle and the GitHub APK carry the same certificate.
5. Upload the `.aab` to the track in Play Console. When `AccessibilityDisclosure.VERSION` changed since the last Play upload (it is 5 from 0.35.0), paste the new text from `docs/PLAY-ACCESSIBILITY-DECLARATION.md` into the accessibility declaration in Play Console with this release.
6. Add a row to the "Last Play upload" table in a PR.
7. Delete the `.aab` from `artifacts/`.

### Play steps for the release that switches on Share audio in and guided setup

Do these in Play Console, after the Share audio in device gate in `docs/maintainers/device-checks.md` has passed and before you upload. The exact texts are in `docs/play-meeting-declarations.md`, last section.

1. **Data sync declaration.** Add the shared file sentence from ADR 0007's 2026-11-25 amendment to the existing Data sync text. The types do not change, so no new permission is needed.
2. **Review video.** Add a share, Start, progress notification and saved note to the Data sync clip.
3. **Data safety.** Re-read the audio answer: audio files the user shares are the same "Audio: Voice or sound recordings", collected, optional, not shared. No new data type.
4. **Exported components.** The new share entry and the Use as connection key menu item are exported. Both are in `play/manifest-allowlist.json`. Answer any Console question about them from the same file.
5. **Guided setup.** Browser panel: one `<queries>` entry, so answer a package visibility question with the text in that file. Clipboard: read only when the user taps Paste key.
6. **Privacy page.** Redeploy the site so `https://babblescribe.com/privacy/` carries the new text on the day of the release.
7. **Switch on the entry.** Only after every step of the Share audio in device gate in `docs/maintainers/device-checks.md` passes, set `share_audio_enabled` to `true` in a release PR. Leave it false for any release that is built before the gate.

## Google account backup: owner setup (ADR 0008)

The Google account backup needs one Google Cloud project and an Android OAuth client. Until they exist the Connect button cannot finish: Google answers with a developer error, and the app shows "Could not connect the Google account." Keep **one Cloud project for the life of the app**: the hidden Drive folder belongs to the project, and a new project would orphan every backup.

1. **Project.** In the Google Cloud console create a project named BabbleScribe. Enable the Google Drive API for it.
2. **Google Auth Platform.** Audience: External. Branding: app name BabbleScribe, a support email, the home page, and the privacy URL `https://babblescribe.com/privacy/`. Add `sudharsana.dev` as an authorized domain and verify it in Search Console. A logo is optional and may trigger brand verification.
3. **Data access.** Add exactly one scope: `https://www.googleapis.com/auth/drive.appdata`. It is a non sensitive scope, so no scope verification and no security assessment is needed. Remove any other scope.
4. **Publish.** Set the publishing status to **In production**. In Testing status grants expire after 7 days and only 100 test users are allowed.
5. **Android OAuth client (release).** Credentials, Create credentials, OAuth client ID, Android. Package name `dev.sudharsana.babblescribe`. SHA-1 certificate fingerprint: the release key below. One client covers GitHub installs and Play installs, because Play app signing uses the same key (ADR 0007).
6. **Android OAuth client (debug).** A second Android client with the same package name and the debug keystore's SHA-1 below, for development builds.
7. **No client ID goes in the app.** The authorization API finds the client from the package name and the signing certificate. Nothing needs to be added to the source or to a secret.
8. Update the Play Data safety form and the site privacy page when ADR 0008 PRs G4 and G9 ship (ADR 0008 section 8).

### Play Data safety and Console notes for the Google account backup (ADR 0008 section 8)

Draft answers; the confidence in brackets is the ADR's, and the Console help text read at filing time decides.

* **Backup contents:** end to end encrypted with a key only the user holds; ADR-007 already treats file backups to a storage provider as exempt on that basis, so add no data types for them [medium]. If the Console text does not support the exemption, declare "Files and docs: collected, optional, app functionality, not shared".
* **Account email:** the app does not transmit it, but it comes through Google's sign-in SDK, which Play counts as collection. Declare "Personal info, Email address: collected, optional, app functionality and account management, not shared" [low; check Google's published data disclosure for `play-services-auth` at the pinned version].
* **Data in transit** is encrypted (Drive is HTTPS only). **Deletion** is available: point to the "Deleting your data" section of the privacy policy, which now lists Delete backups from Google, Disconnect and Delete all history.
* **Account deletion policy:** the app creates no account; it uses storage the user owns, so Play's account deletion requirement should not apply [medium]. Delete backups from Google and Disconnect cover it in the app anyway.
* **Privacy policy URL** on the OAuth consent screen and in the Console: `https://babblescribe.com/privacy/`. Rebuild and redeploy the site Worker (`python3 -I scripts/build_site.py`, then deploy `site/dist/worker.js`; the privacy page is generated from `PRIVACY.md`) **when the Google backup is offered in a release**, not before: the page now describes it as available.
* **Not yet offered:** the backup screens are debug only. GD3 (1 GB of recordings, kill and reboot), GD4 (overnight schedule), GD5 (Argon2id time on the owner's phone) and the clipboard check below must pass before the debug gate is removed.

### Play Data safety note for the in-app rating prompt (Play build)

The app sends nothing itself: the Play review library only talks to the Play Store app on the phone, and Google handles the prompt and any review. Likely Console answer: "App activity: Other user generated content" is not collected by the developer, because the review goes to Google Play, not to the developer's servers. The owner confirms against the Console help text at filing time. The privacy policy section "Rating prompt (Google Play version only)" covers it.

### Device checks before the backup is offered to users (ADR 0008)

* **Copy password in the background (Android 10 and later).** Turn on backup, tap Copy password, switch to another app, wait 70 seconds, come back. The clipboard must be empty (paste somewhere to see). Repeat, but copy something else while away: that clip must stay. Also close the dialog right after copying: the clipboard must be empty at once.
* **Recordings, GD3.** 1 GB of recordings over Wi-Fi; kill the app and reboot mid upload; it resumes and commits; restore on a second device and play the audio.
* **Argon2id time, GD5.** Time the password check on the owner's phone; it must stay inside the budget in ADR 0008 section 11.

### Switching the Google backup on in a release (owner steps, in this order)

All code for G0 to G10 is merged. GoogleBackupAvailability keeps ordinary releases disabled. The separate local owner validation candidate in `docs/GOOGLE-BACKUP-VALIDATION.md` is for the phone checks, after bounded owner authorization; it is not the normal release. Wider activation needs the steps below.

1. **Cloud project and OAuth client** (section above, steps 1 to 8): one project, Drive API, scope `drive.appdata` only, an Android client for the release SHA-1, the app in **In production** so the consent screen shows no test user limit. Confirm Connect works on a release build installed from Play internal testing (not only a debug build).
2. **GD5, Argon2id timing.** Time the password check on your phone and on the lowest phone you can borrow; it must stay inside the budget in ADR 0008 section 11. If it does not, change the Argon2id parameter set in `BackupPassword.kt` **before** the first release with backup, because the parameters are stored in every key file and an existing file keeps its own until the password is changed.
3. **GD3, GD4 and the clipboard check** (device checks above). GD1 and GD2 must have passed on the build you will ship.
4. **Remove the debug gate.** `GoogleBackupAvailability` decides whether backup is offered in `GoogleCloudBackup.kt` (the `backupOffered` argument and the running flow), `GoogleBackup.kt`, `GoogleRestore.kt` and `GoogleBackupAdmin.kt` (their `offered` defaults). Activate the existing shared policy together for all four so a release never has backing up without restoring, and remove the red "Debug build only: backing up is not in releases until restore is." line at the top of the backup section in `CloudBackupSection.kt`. Update the compiled ordinary release capability and engine refusal tests for the accepted activation; do not leave one engine on a different gate.
5. **Play Data safety** form: fill it as in the Console notes above (account email declared; backup contents exempt as end to end encrypted, with the fallback wording if the Console text disagrees). Connections and flows add no data type: they are provider names and https addresses the user entered, inside the same end to end encrypted backup, and never keys. Do this before the release goes to production, not after.
6. **Privacy text and site page.** `PRIVACY.md` ("Google account backup", what a backup holds) already names connections and flows (names, https addresses, models, never keys); read it once more against the shipped build. Rebuild and redeploy the site Worker (`python3 -I scripts/build_site.py`) so `https://babblescribe.com/privacy/` carries the new text on the same day the release is published, and check that URL matches the one on the OAuth consent screen and in the Console.
7. **Release.** Follow the sections above. Tell testers that "Connections and flows" is a separate, off by default choice: it saves names and https addresses only, never keys, and a restore leaves every restored step waiting for their OK.
8. **After release.** Watch for the developer error "Could not connect the Google account." (wrong SHA-1 or package in the client) and for the first real backup and restore on a Play installed build.

### Fingerprints (public values)

* **Release key** (app signing key for GitHub and Play installs; upload key not needed, Play re-signs with this one):
  * SHA-1 `38:4C:B7:96:F9:10:62:30:9A:F8:76:4C:6D:2A:CF:4B:45:1A:C5:FF`
  * SHA-256 `69:F9:A8:5E:00:77:E0:08:B0:C8:FE:42:0F:BB:F6:50:CB:7C:3F:28:9F:C1:D3:58:4B:A0:D6:A9:EE:EB:AF:05`
  * Read from the signed 0.20.0 release APK with `apksigner verify --print-certs`, because the keystore itself is only on the owner's machine. To read it from the keystore: `keytool -list -v -keystore "$BABBLESCRIBE_KEYSTORE" -storepass:env BABBLESCRIBE_KEYSTORE_PASSWORD` (the password stays in the environment, never on the command line). The SHA-256 is the value pinned in `scripts/build_site.py` as `APP_CERT_SHA256`, which `scripts/check_apk_signer.py` compares in full.
* **Debug keystore** (`~/.android/debug.keystore`, alias `androiddebugkey`; the same file on any machine that has not replaced it):
  * SHA-1 `B4:95:F9:FF:64:26:50:45:DF:03:E8:47:62:8C:45:97:7D:F9:D5:44`
  * SHA-256 `14:FD:85:CC:36:37:70:5E:A1:D1:C4:63:B1:3B:29:E7:06:A4:4D:E9:A7:F4:48:E0:2C:0C:52:CB:70:22:94:A8`
  * Another computer has its own debug keystore. Run `keytool -list -v -keystore ~/.android/debug.keystore -storepass:env KSP` with `KSP` set in the environment, and register that SHA-1 as well.

### Android developer verification

The owner must check before 2027 whether the package `dev.sudharsana.babblescribe` is registered for Android developer verification with the release key above. This page records no status because none has been confirmed.
