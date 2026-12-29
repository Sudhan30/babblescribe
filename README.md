<p align="center">
  <img src="branding/babblescribe-mark.svg" width="96" alt="BabbleScribe logo">
</p>

<h1 align="center">BabbleScribe</h1>

<p align="center"><b>Private voice typing for Android</b></p>

<p align="center">
  <a href="https://github.com/Sudhan30/babblescribe/releases/latest"><img src="https://img.shields.io/github/v/release/Sudhan30/babblescribe?include_prereleases" alt="Latest release"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/licence-Apache%202.0-blue" alt="Apache 2.0 licence"></a>
  <img src="https://img.shields.io/badge/Android-11%2B-3DDC84" alt="Android 11 or newer">
  <img src="https://img.shields.io/badge/tracking-none-brightgreen" alt="No tracking">
</p>

<p align="center">
  <a href="https://github.com/Sudhan30/babblescribe/releases/latest"><b>Download the APK</b></a>
  &nbsp;|&nbsp;
  <a href="https://play.google.com/store/apps/details?id=dev.sudharsana.babblescribe"><b>Google Play</b></a>
  &nbsp;|&nbsp;
  <a href="https://babblescribe.com">babblescribe.com</a>
</p>

<table align="center">
  <tr>
    <td align="center"><img src="docs/screenshots/readme/home.png" width="200" alt="BabbleScribe home"><br><sub>Home</sub></td>
    <td align="center"><img src="docs/screenshots/readme/notes.png" width="200" alt="Notes list"><br><sub>Notes</sub></td>
    <td align="center"><img src="docs/screenshots/readme/voice-keyboard.png" width="200" alt="Voice keyboard after inserting text"><br><sub>Voice keyboard</sub></td>
    <td align="center"><img src="docs/screenshots/readme/speech-flow.png" width="200" alt="Speech flow with three connected steps"><br><sub>Speech flow</sub></td>
  </tr>
</table>

<p align="center"><i>Screenshots are rendered from the app and use invented content.</i></p>

## Why BabbleScribe

* **Your speech stays where you choose.** On the phone, with a cloud key you own, or on your own server.
* **Nothing to sign up for.** No account and no server needed to start.
* **No ads and no analytics.** There is no developer-run server.
* **Open source.** Read the code, build it yourself and check what it does.

## Three ways to be heard

| Mode | Where your audio goes | What you need |
|---|---|---|
| **On this phone** | Nowhere. Offline models run on the phone. | A model download. No key or account. |
| **My cloud key** | To the provider you pick, using your own key. | An API key from that provider. |
| **My GPU server** | To your own server. | A server with an OpenAI-compatible speech API. |

## Features

**Dictate anywhere**
* Record inside BabbleScribe, use the optional voice keyboard (a keyboard with a microphone and no typing keys), or use the optional floating mic to insert text into the field you are typing in.

**Speech**
* On-phone models: Parakeet, Whisper, Nemotron, Omnilingual, IndicConformer and Moonshine. They work offline and cover many languages, including English and Tamil. Speech models, speaker label files and the on-phone polishing model download from Hugging Face (each file pinned to one fixed version; Parakeet 110M comes from sherpa-onnx's GitHub releases) and never send your words. Every model keeps its own licence.
* Bring your own speech service: OpenAI, Groq, OpenRouter, ElevenLabs, Sarvam, Deepgram, Google Gemini (a free AI Studio key works), another compatible API, or your own server.

**Polishing**
* Optional punctuation, fewer filler words and light grammar, with a model on your phone or a connection you choose. Off until you turn on Polish my dictation in Settings, Polishing. A failure always keeps your raw transcript.

**Notes**
* Transcripts and original audio stay on the phone, encrypted, in the Notes tab. Search, edit, pin, share or export them, or use a private session.
* Insights show weekly words, recording time, streaks and goals, computed on the phone. Open them from the This week card on Home.

**Backup**
* Encrypted backup and restore to any location you pick, with a recovery key only you hold.

**Keys**
* API keys live in the Android Keystore. No analytics, no ads, no account.

## Get started

You do not need a server. Install BabbleScribe from [Google Play](https://play.google.com/store/apps/details?id=dev.sudharsana.babblescribe) or as an APK from GitHub. The two can carry different versions at a given time, so a new release may reach one before the other. The Google Play version connects over HTTPS only and does not show personal voice.

1. Install from [Google Play](https://play.google.com/store/apps/details?id=dev.sudharsana.babblescribe), or download the APK from [Releases](https://github.com/Sudhan30/babblescribe/releases/latest), [check the download](#check-the-download), then install it. Android 11 or newer on an ARM64 phone is required.
   <details>
   <summary>Coming from BabbleFlow?</summary> <!-- brand-legacy -->

   BabbleFlow is now BabbleScribe. It installs as a new app and does not share data with the old one, so move your notes first: in BabbleFlow open **Settings, Backup & restore** and tap **Create encrypted backup**, save the recovery key, then in BabbleScribe open **Settings, More, Backup & restore**, tap **Restore from backup file** and enter the key. Keep BabbleFlow installed until the restore finishes. <!-- brand-legacy -->

   </details>
2. Pick how speech is recognised:
   * **On this phone:** open **Settings, Advanced, Models on this phone**, tap **Download** on a model, then **Use**. The row then says **In use**. On first run, **On my phone** leads you there. No key or account is needed, and speech works offline afterwards.
   * **Your own cloud key:** pick **My cloud key** on first run, or open **Settings, Advanced, Connections**. Tap **Add a connection**, choose a service such as OpenAI, Groq, OpenRouter, ElevenLabs, Sarvam or Deepgram, then add its key. Guided setup helps: **Get a key** opens the provider's own key page in a browser panel over the app, **Paste key** fills in the key from your clipboard and checks it with that provider, and **Sign in with OpenRouter** gets an OpenRouter key without copying anything. Nothing is saved until you tap **Save**. Then open **Settings, Advanced, Speech flow**, tap **Add a connection**, pick that connection, choose a model and tap **Add to flow**. Your audio goes only to connections in the flow.
3. Tap the large record button in the bottom bar (or **Record a thought** on Home), speak, then tap it again to stop. You can also hold it and release to stop, slide up to lock the take, or slide left to discard it. A take started with a quick tap on the bottom bar's record button stops by itself after 15 seconds of silence, or after 30 minutes with no touch.
4. Optional: in **Settings, Typing, Voice keyboard**, turn on the voice keyboard in Android Settings, then switch to it like any other keyboard, from the keyboard switcher. It needs no Accessibility service.
5. Optional: in **Settings, More, Permissions & setup**, enable the Accessibility service to get the floating mic over other apps. It is not needed for recording inside BabbleScribe. See [PRIVACY.md](PRIVACY.md) for what it reads and never reads.

### Get updates

BabbleScribe does not check for updates by itself. If you installed it from Google Play, updates come through Google Play. New APKs appear on GitHub Releases. To hear about one:

* Open the [repository](https://github.com/Sudhan30/babblescribe), choose **Watch**, then **Custom**, and tick **Releases**. Then apply the choice with the button under the list. GitHub then tells you when a release is published.
* Or add the repository address, `https://github.com/Sudhan30/babblescribe`, to any app that watches GitHub releases.

Each new APK installs over the last one and keeps your notes and settings. Download it, [check it](#check-the-download), then open it to update. You do not uninstall first. If Android says the app cannot be installed or conflicts with the existing one, do not uninstall BabbleScribe to get past it. Treat it as a download signed with another key and check it below.

### Check the download

Run two checks on every APK before you install it. Each one proves something different.

1. **The download is complete and not damaged.** Save the APK and the `SHA256SUMS` file from the same release in one folder, then run:

   ```sh
   sha256sum -c BabbleScribe-<version>-SHA256SUMS
   ```

   It must print `OK` for the APK.

2. **The APK was signed with this project's release key.** This is the check that shows who signed it. `apksigner` comes with the Android SDK build tools. Run:

   ```sh
   apksigner verify --print-certs BabbleScribe-<version>.apk
   ```

   The line `certificate SHA-256 digest` must show this value, in lower case with no colons, the way `apksigner` prints it:

   ```text
   69f9a85e0077e008b0c8fe420fbbf650cb7c3f289fc1d3584ba0d6a9eeebaf05
   ```

   Other tools show the same fingerprint in upper case with colons:

   ```text
   69:F9:A8:5E:00:77:E0:08:B0:C8:FE:42:0F:BB:F6:50:CB:7C:3F:28:9F:C1:D3:58:4B:A0:D6:A9:EE:EB:AF:05
   ```

   If the command prints `DOES NOT VERIFY` or any error, shows no `certificate SHA-256 digest` line, or the value differs by even one character, do not install the APK. An APK signed with any other key is not from this project. See [SECURITY.md](SECURITY.md).

The first check alone does not prove who made the file, because anyone can publish a matching checksum with their own file. The second check does.

## Connect your own server

BabbleScribe works with any speech server that implements the OpenAI-compatible `POST /v1/audio/transcriptions` and `GET /v1/models` routes. In the app, open **Settings, Advanced, My GPU server**, enter the address and token (or paste a setup code), then test the connection.

Optional BabbleScribe extensions (capability discovery, text polishing and an encrypted recording library) are described in [docs/API.md](docs/API.md). A server without them still works for dictation.

## Build from source

You need JDK 17 or newer, the Android SDK (platform 37) and the checked-in Gradle wrapper.

```sh
echo "sdk.dir=$ANDROID_HOME" > local.properties
./gradlew :app:assembleOssDebug
./gradlew :app:testOssDebugUnitTest
```

The debug APK is written to `app/build/outputs/apk/oss/debug/`. There are two build flavors: `oss` (this APK, the default) and `play` (the Google Play build, which connects over HTTPS only and hides personal voice). See [CONTRIBUTING.md](CONTRIBUTING.md) for the full workflow and [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for how the app is put together. More guides: [providers](docs/PROVIDERS.md), [backup](docs/BACKUP.md), [API contract](docs/API.md), [notes history](docs/HISTORY.md) and [insights](docs/INSIGHTS.md). Release notes are in [CHANGELOG.md](CHANGELOG.md).

## Privacy

BabbleScribe has no analytics and no developer-run server. Audio or text leaves the phone only for a speech or text service you configure. Read the [privacy policy](PRIVACY.md).

## Contributing

Issues and pull requests are welcome. Read [CONTRIBUTING.md](CONTRIBUTING.md) first. To report a security problem, follow [SECURITY.md](SECURITY.md). Everyone taking part follows the [Code of Conduct](CODE_OF_CONDUCT.md). If something is unclear or broken, [open an issue](https://github.com/Sudhan30/babblescribe/issues).

## Licence and trademark

The code is licensed under the [Apache License 2.0](LICENSE). Upstream credits and third party notices are in [NOTICE](NOTICE). The BabbleScribe name and logo are not covered by that licence: see [TRADEMARK.md](TRADEMARK.md).

BabbleScribe is an independent project and is not affiliated with any other dictation product.

## Not affiliated

BabbleScribe is not affiliated with ElevenLabs, Sarvam, Deepgram, OpenAI, OpenRouter, Groq, Anthropic or Google.

## More screens

<table align="center">
  <tr>
    <td align="center"><img src="docs/screenshots/readme/first-run.png" width="180" alt="First run: choose how BabbleScribe hears you"><br><sub>First run</sub></td>
    <td align="center"><img src="docs/screenshots/readme/note.png" width="180" alt="Note detail with audio player"><br><sub>Note detail</sub></td>
    <td align="center"><img src="docs/screenshots/readme/home-dark.png" width="180" alt="Home, dark theme"><br><sub>Dark home</sub></td>
  </tr>
</table>
