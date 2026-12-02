# BabbleScribe

Private voice typing.

<img src="docs/screenshots/home.png" width="200" alt="BabbleScribe home"> <img src="docs/screenshots/first-run.png" width="200" alt="First run: choose how BabbleScribe hears you"> <img src="docs/screenshots/history.png" width="200" alt="Notes"> <img src="docs/screenshots/floating-pill.png" width="200" alt="Floating mic states"> <img src="docs/screenshots/home-dark.png" width="200" alt="Home, dark theme">

*Screenshots are rendered from the app with synthetic test transcripts.*

## Features

* **Dictate anywhere.** Record inside BabbleScribe, use the optional voice keyboard (a keyboard with a microphone and no typing keys), or use the optional floating mic to insert text into the field you are typing in.
* **On-phone speech models.** Download Parakeet, Whisper, Nemotron, Omnilingual, IndicConformer or Moonshine models and dictate offline. Many languages are supported, including English and Tamil.
* **Bring your own speech service.** Use OpenAI, Groq, OpenRouter, ElevenLabs, Sarvam, Deepgram, Google Gemini (a free AI Studio key works), another compatible API, or your own server.
* **Optional text polishing.** Punctuation, fewer filler words and light grammar, using a text connection you choose. Off by default. A failure always keeps your raw transcript.
* **Encrypted notes.** Transcripts and original audio stay on the phone, encrypted, in the Notes tab. Search, edit, pin, share or export them, or use a private session.
* **Insights.** Weekly words, recording time, streaks and goals, computed on the phone. Open them from the This week card on Home.
* **Encrypted backup and restore** to any location you pick, with a recovery key only you hold.
* **Your keys stay yours.** API keys live in the Android Keystore. No analytics, no ads, no account.

## Get started

You do not need a server.

1. Download the APK from [Releases](https://github.com/Sudhan30/babblescribe/releases/latest) and install it. Android 11 or newer on an ARM64 phone is required. To check the download, run `sha256sum -c BabbleScribe-<version>-SHA256SUMS` next to the APK from the same release.
   **Coming from BabbleFlow?** BabbleFlow is now BabbleScribe. It installs as a new app and does not share data with the old one, so move your notes first: in BabbleFlow open **Settings, Backup & restore** and tap **Create encrypted backup**, save the recovery key, then in BabbleScribe open **Settings, More, Backup & restore**, tap **Restore from backup file** and enter the key. Keep BabbleFlow installed until the restore finishes. <!-- brand-legacy -->
2. Pick how speech is recognised:
   * **On this phone:** open **Settings, Speech, Models on this phone**, tap **Download** on a model, then **Use**. The row then says **In use**. On first run, **On my phone** leads you there. No key or account is needed, and speech works offline afterwards.
   * **Your own cloud key:** pick **My cloud key** on first run, or open **Settings, More, Connections**. Tap **Add a connection**, choose a service such as OpenAI, Groq, OpenRouter, ElevenLabs, Sarvam or Deepgram, then add its key. Guided setup helps: **Get a key** opens the provider's own key page in a browser panel over the app, **Paste key** fills in the key from your clipboard and checks it with that provider, and **Sign in with OpenRouter** gets an OpenRouter key without copying anything. Nothing is saved until you tap **Save**. Then open **Settings, Speech, Speech flow**, tap **Add a connection**, pick that connection, choose a model and tap **Add to flow**. Your audio goes only to connections in the flow.
3. Tap the large record button in the bottom bar (or **Record a thought** on Home), speak, then tap it again to stop. You can also hold it and release to stop, slide up to lock the take, or slide left to discard it.
4. Optional: in **Settings, Typing, Voice keyboard**, turn on the voice keyboard in Android Settings, then switch to it like any other keyboard, from the keyboard switcher. It needs no Accessibility service.
5. Optional: in **Settings, More, Permissions & setup**, enable the Accessibility service to get the floating mic over other apps. It is not needed for recording inside BabbleScribe. See [PRIVACY.md](PRIVACY.md) for what it reads and never reads.

## Connect your own server

BabbleScribe works with any speech server that implements the OpenAI-compatible `POST /v1/audio/transcriptions` and `GET /v1/models` routes. In the app, open **Settings, More, GPU server**, enter the address and token (or paste a setup code), then test the connection.

Optional BabbleScribe extensions (capability discovery, text polishing and an encrypted recording library) are described in [docs/API.md](docs/API.md). A server without them still works for dictation.

## Build from source

You need JDK 17 or newer, the Android SDK (platform 37) and the checked-in Gradle wrapper.

```sh
echo "sdk.dir=$ANDROID_HOME" > local.properties
./gradlew :app:assembleOssDebug
./gradlew :app:testOssDebugUnitTest
```

The debug APK is written to `app/build/outputs/apk/oss/debug/`. There are two build flavors: `oss` (this APK, the default) and `play` (the Google Play build, which connects over HTTPS only and hides personal voice). See [CONTRIBUTING.md](CONTRIBUTING.md). See [CONTRIBUTING.md](CONTRIBUTING.md) for the full workflow and [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for how the app is put together. More guides: [providers](docs/PROVIDERS.md), [backup](docs/BACKUP.md), [API contract](docs/API.md), [notes history](docs/HISTORY.md) and [insights](docs/INSIGHTS.md). Release notes are in [CHANGELOG.md](CHANGELOG.md).

## Privacy

BabbleScribe has no analytics and no developer-run server. Audio or text leaves the phone only for a speech or text service you configure. Read the [privacy policy](PRIVACY.md).

## Licence and trademark

The code is licensed under the [Apache License 2.0](LICENSE). Upstream credits and third party notices are in [NOTICE](NOTICE). The BabbleScribe name and logo are not covered by that licence: see [TRADEMARK.md](TRADEMARK.md). To report a security issue, see [SECURITY.md](SECURITY.md). Everyone taking part follows the [Code of Conduct](CODE_OF_CONDUCT.md).

BabbleScribe is an independent project and is not affiliated with any other dictation product.

## Not affiliated

BabbleScribe is not affiliated with ElevenLabs, Sarvam, Deepgram, OpenAI, OpenRouter, Groq, Anthropic or Google.
