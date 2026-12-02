# Security policy

## Report a vulnerability privately

Use GitHub private vulnerability reporting: open the **Security** tab of https://github.com/Sudhan30/babblescribe and choose **Report a vulnerability**. Do not open a public issue or pull request for a security problem.

Include the app version, Android version, steps to reproduce and the impact you expect. This is a volunteer project, so there is no guaranteed response time, but reports are taken seriously and fixes are credited if you want credit.

## Scope

**In scope:** the BabbleScribe Android app in this repository, including its storage of keys, history and audio, its backup files, its Accessibility service, its input method (voice keyboard) and its network clients.

**Out of scope:** third party services you connect the app to (cloud speech and text connections, Google Drive), servers run by other people, the Android operating system, and attacks that need a rooted or already compromised phone.

## Security model

BabbleScribe is a **single owner client**. One person uses one install. The app has no user accounts, no sign in and no developer run backend.

* API keys and pairing tokens are encrypted with keys held in the Android Keystore. They leave the phone only as the authorisation header sent to the service you configured.
* Transcript history and original audio are encrypted on the device. Android backup of app data is disabled.
* Exported backups are encrypted with a separate recovery key that only the owner holds.
* The Accessibility service never reads password fields and does not send screen content anywhere. Voice commands, when you turn them on, send the current text of the focused field to the text connection you chose, and only that field. See [PRIVACY.md](PRIVACY.md).
* The voice keyboard refuses password fields, treats no-personalised-learning fields as private, never uses the clipboard, and never logs or displays dictated text.
* Redirects are not followed when a key is attached, and plain HTTP needs a deliberate opt-in.

See [PRIVACY.md](PRIVACY.md) for the full description of data handling.

## Supported versions

Only the latest release receives security fixes.
