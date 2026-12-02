# Google backup owner validation

The owner requested Google account sign in and backup setup on 5 November 2026 and reported creating the Android OAuth client. The dedicated project is `babblescribe-backup-17903576`. Google account authorization still needs a real phone check. A successful local build or a registered client is not proof of account connection, completed backup or successful restore.

## Separate validation build

`playOwnerValidation` is based on the release build. It is nondebuggable, shrunk, signed with the existing release certificate and keeps the application ID and data formats. Its version name ends in `owner-validation`; the Settings backup section identifies it as Owner validation. It uses the Play flavor, which requires HTTPS connections and excludes personal voice.

`GoogleBackupAvailability` is the shared gate for backup, restore, administration, UI availability and worker observation. It permits debug builds and this explicit validation build. Ordinary release builds have `OWNER_BACKUP_VALIDATION=false` and remain disabled. The predicate also refuses a true validation flag under the release build type. Old work left queued by a validation install is refused by the ordinary release engine.

The validation build updates the same installed app and uses its existing private data. This is not a second sandbox app. Keep its artifact separate from normal release publication. Preparing the candidate does not establish the phone acceptance gates or authorize wider activation. The current debug only policy in `AGENTS.md` requires bounded owner authorization before an enabled validation APK is delivered or installed; ordinary activation still follows `docs/RELEASING.md`.

## Build and verify

Use the existing private release keystore and password through environment variables, without printing them:

```sh
scripts/build-google-backup-validation.sh
```

The script invokes a separate build task and verifies the APK certificate, package, validation version suffix, nondebuggable flag, minimum Android version, ARM64 payload, ZIP integrity, Google authorization code and validation timing entry point. Signer identity comes only from actual certificate digest fields, with an exact set match. Labels and certificate subject text cannot substitute for identity fields. Signing verification is attached to the actual flavor prebuild tasks as well as ordinary releases.

The regular release script and CI publication do not build or publish this artifact. The owner validation source has no new dependency, Android permission or exported component. Its Robolectric UI test registers a host only in the test package manager; that host is absent from the signed APK.

## Phone order

1. After bounded validation authorization, install the signed owner validation APK over the current app. Keep the app data.
2. Open Settings, More, Backup & restore. Tap Check backup password speed first. It derives from a public fixture, never your password, notes, audio or account data. It retains only the median timing in memory and wipes the fixture array and derived keys. The median of five warmed runs must be at most 3 seconds on the owner's phone. Initial key setup is disabled in the UI and refused by the backend until that check passes. After restarting the app, repeat the check before initial setup.
3. Connect Google account and complete Google's consent screen. Use the same package and release certificate as the registered Android OAuth client. Confirm that the account displayed is the one selected.
4. Turn on backup with a strong backup password and record the recovery information as the app explains. Notes, earlier versions and settings are included by default. Choose Recordings if audio should be included; connections and flows are optional and never include keys.
5. Perform the clipboard, interrupted upload, restore on a second device and scheduled backup checks in `docs/RELEASING.md`. Check the lower end phone's GD5 budget separately. Do not replace live acceptance with the fixture or JVM results.

For an already installed, verified candidate, the optional command line timing helper is also available:

```sh
python3 scripts/benchmark-google-backup-validation.py --serial PHONE_SERIAL
```

It verifies the installed APK and runs only the validation timing entry point. It refuses emulators for acceptance and does not install, clear or modify app data. Use `--budget-ms 6000` for the lower end phone. This command line timing does not mark the app's in-memory check as passed; use the on-phone button before key setup.

## Wider activation remains separate

Complete Google audience publishing, privacy contact and the live privacy page, Play declarations and all phone checks first. Then change the shared ordinary release policy in a reviewed PR and update its release refusal tests. Do not repurpose `BuildConfig.DEBUG`, remove restore protection independently of backup, or publish this validation APK as the normal user release.

## Source verification

The independent source review is clean. All six mutations were detected and restored: ordinary release build type refusal, the initial setup timing guard, the setup button timing guard, the signing prebuild dependency, certificate subject spoofing and package label spoofing. The full local gate passed with 2,250 OSS and 2,280 Play tests, both debug builds and lint. OSS has one existing skip; Play has that existing skip plus three tests that run against their explicit release or owner variant instead. The actual ordinary release checks pass all three targeted tests; the owner variant passes all five targeted policy, setup and UI tests. Owner variant lint and all 93 Python script tests pass, with two existing Python skips. Flavor, branding, locale, test seam and regenerated privacy checks pass. Signed APK inspection and phone acceptance are recorded separately.
