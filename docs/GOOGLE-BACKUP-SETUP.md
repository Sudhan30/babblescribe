# Google backup setup, 5 November 2026

The owner requested Google account sign in and backup in the app. The GitHub OSS APK contains no Google libraries and returns no CloudBackup implementation, so the section is absent. The Play flavor contains Google account connection, but the backup, restore and administration engines remain behind the four debug gates. A release APK with Google libraries can show Connect Google account; this alone does not activate backing up.

## Cloud setup completed

A dedicated project, `babblescribe-backup-17903576`, named BabbleScribe, was created on 5 November 2026. The Drive API, `drive.googleapis.com`, is enabled and was verified through the Cloud CLI. The default CLI project was not changed. No billing account, service account, key or developer operated storage service was added. Keep this project for the life of the app because its hidden Drive folder belongs to it.

The available browser is signed out of Google Cloud. The owner reported completing Android OAuth client registration on 5 November. Audience publishing, a real account connection and the phone checks still need verification. No Google client secret or client ID belongs in the APK for this authorization API.

## Registration values

Open [Google Auth Platform for BabbleScribe](https://console.cloud.google.com/auth/overview?project=babblescribe-backup-17903576).

1. Create the app branding as BabbleScribe, with the owner's chosen support and developer contact email.
2. Select External audience. During setup, add the owner's account as a test user if the app remains in Testing. Finish the production publishing requirements in `docs/RELEASING.md` before wider distribution.
3. Add only `https://www.googleapis.com/auth/drive.appdata` to Data access.
4. Create an Android OAuth client with package `dev.sudharsana.babblescribe` and the release certificate SHA-1 `38:4C:B7:96:F9:10:62:30:9A:F8:76:4C:6D:2A:CF:4B:45:1A:C5:FF`.
5. Keep the same project and signing key for subsequent builds. Do not send a client secret to the coding agent.

The privacy contact email and the live privacy page still need completion as described in `docs/RELEASING.md`. The Cloud project being ready is not proof that Google sign in has succeeded.

## Phone checks still required

`AGENTS.md` says: "Do not remove these gates on your own. The owner steps in docs/RELEASING.md, Switching the Google backup on in a release, come first."

The owner initially confirmed that registration and phone checks were incomplete, then reported creating the Android OAuth client. No phone check has been accepted yet. Before activation, validate the account connection with the release package and certificate; GD5 Argon2id timing on the owner's phone and a lower end phone; GD3 backup and restore including interrupted recordings; GD4 scheduled backup; and clipboard clearing. No physical phone is connected in this session. Do not claim those checks passed based on JVM tests, emulator work or successful compilation.

The guards now share GoogleBackupAvailability. A separate owner validation candidate is described in `docs/GOOGLE-BACKUP-VALIDATION.md`; ordinary release remains disabled. After the checks, activate the shared policy in a reviewed PR, update its release regressions, remove the debug notice, and complete the privacy and Play declarations. See `docs/RELEASING.md` for the full order.

Google's setup references: [Android authorization](https://developer.android.com/identity/authorization) and [Create access credentials](https://developers.google.com/workspace/guides/create-credentials).
