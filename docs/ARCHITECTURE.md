# Architecture

A short map of the app as it is. Code is named by symbol. Decisions live in the design document and the ADRs, which this page links and does not repeat:

* [Simple by default](designs/simple-by-default.md) and [ADR-0016](adr/0016-simple-by-default.md): two choices for speech and one Advanced door.
* [ADR-0017](adr/0017-model-defaults.md): the bundled model defaults and the refusal check.
* [ADR-0018](adr/0018-user-messages.md): how code outside the screens reports a message a person reads.

The app is a standalone Android client. It records or imports speech, turns it into text on the phone, on a paired server or with a cloud service the user connects, polishes the text, and keeps it as a note. No endpoint, address or key is compiled in.

---

## Screens and the router

`MainActivity` hosts the Compose app in `BabbleFlowApp.kt`, one `NavHost` that starts at Home.

* `Routes.kt` holds the routing table. `Routes.destinations` lists every destination with its title, its Back label, the screens under it, the bottom bar item that lights and any aliases. Add a screen there and nowhere else.
* The bottom bar has three items (`BarItem`): Home, Notes (route `history`) and Settings. The record button in the middle is not a destination.
* An outside caller may send a `screen` name. `Routes.resolve` maps old names to today's screens (for example `flow` opens the Speech step), and an unknown name opens Home. A note, a meeting view, a meeting note and Advanced are never reachable from outside.
* Settings is a status board (`SettingsBoard`): Speech, Polishing and Typing, then More and Advanced. Each step has its own screen: `SpeechSettingsScreen`, `PolishingSettingsScreen`, `TypingSettingsScreen`, `MoreSettingsScreen` and `AdvancedSettingsScreen`. `WritingSettingsScreen` is reached from Advanced.

### The Advanced door

Expert screens stay in the app and keep their routes, but only Advanced lists them: the speech flow (`FlowScreen`), the polishing flow (`PolishFlowScreen`), the speaker flow (`SpeakerFlowScreen`), models on this phone (`ModelsScreen`), connections (`ProvidersScreen`), My GPU server (`ServerScreen`), usage (`UsageScreen`) and writing. The Speech page offers three cards (`SpeechCard`: phone, cloud, server) chosen by the pure function `speechChoice` in `SpeechChoice.kt`, which reads no preferences so it can be ported.

---

## Speech, polishing and speaker flows

Each flow is an ordered list of steps (`FlowStep`) stored as JSON and read by a loader object.

| Flow | Stored model | Runs in | What it does |
| --- | --- | --- | --- |
| Speech | `SpeechFlow`, loaded by `SpeechFlows` | `FlowExecutor` | Walks the steps for each audio chunk and switches step on failure. Engines implement `SpeechEngine`. |
| Polishing | `PolishFlow`, loaded by `PolishFlows` | `PolishExecutor` | Sends text sections to the first eligible step. `WritingChoices` holds the separate writing connection. |
| Speaker | `SpeakerFlow`, loaded by `SpeakerFlows` | `SpeakerFlowExecutor` | Labels who spoke in a meeting. `SpeakerPack` is the optional on phone pack. |

`PhoneOnly` is "On this phone only", the strictest privacy level and the one place that decides it. While it is on, no cloud connection and no paired server is used for speech, polishing, rewrites, titles, Polished in, labels, voice commands or sync. The last layer is an interceptor on every user data HTTP client, and a source scan test enforces that no such client is built another way. The model download is the one exception: it fetches a public file and sends none of the user's words or audio. It differs from "Phone and my server only" (the `cloud_allowed` field of the speech flow), which refuses cloud connections but still allows the paired server and a connection on the user's own network. `PhoneOnly` overrides it while on. `RoutedSpeech` (in `StudioTranscription.kt`) is the speech step of a take: it builds a `FlowExecutor` from the saved flow.

Text the app rewrites passes guards that must match the paired server: `NegationRules`, `ScriptGuard` and `FaithfulCleanup`. See `AGENTS.md`, invariant 3.

---

## Connections

A `Connection` is one saved service with its key (`SecureKeyStorage` wraps the key with the Android Keystore). `Connections` loads them, `ConnectionPreset` describes each known service and its default models, and `ModelDefaults` holds the bundled preference lists. Guided setup is `GuidedSetup`, `GuidedKeyInbox` and `BrowserPanel`; a returning sign in lands on `ConnectReturnActivity`. `ServerConfig` and `PairSetup` handle the paired server. Cloud engines sit next to `SpeechEngine`, for example `OpenAiTranscriptionEngine` and `DeepgramSpeechEngine`. The server contract is in [API.md](API.md).

---

## The three controllers of one session

One `StudioController` is the single recording session of the app. `RecordingRuntime.get` creates it and holds it for the process. Three front ends drive it and none owns the microphone's lifetime:

1. **The Recorder.** `StudioScreen` observes it through `StudioViewModel`.
2. **The floating mic.** `DictationOverlayService`, an accessibility service, draws the bubble over other apps and inserts the text.
3. **The voice keyboard.** `VoiceKeyboardService` is an input method. `VoiceKeyboardSession` coordinates one take and `VoiceKeyboardPresence` says who owns a result. See [ADR-0001](adr/0001-voice-keyboard.md).

`RecordingService` is the foreground service that keeps a take alive. `AndroidStudioAudio` captures the audio. `AndroidDictationCleaner` runs automatic polishing after speech finishes.

---

## Notes and meetings

* `TranscriptRepository` (in `TranscriptHistory.kt`) is the encrypted note store. `HistoryScreen` lists notes, `NotePage` shows one and `NoteToolsSheet` holds its actions. `NotesIndex` (rows) and `rememberNotesIndex` (its host) feed the list.
* Insights (`InsightsScreen`) reads the same notes on the phone.
* Meetings have their own store, `MeetingStore`, with `MeetingScreen` to record and `MeetingViewScreen` to read. `MeetingPassService` and `MeetingPassWorker` run the speaker pass after a recording. See [ADR-0011](adr/0011-meeting-notes.md).
* Audio shared in from another app arrives through `ShareAudioActivity` and is processed by `ShareImportService`. See [ADR-0015](adr/0015-share-audio-in.md).
* Backup is `BackupScreen` and `BackupArchive`. Format details are in [BACKUP.md](BACKUP.md).

---

## The oss and play flavors

Two flavors share one application id and one release key.

* `app/src/main` holds almost everything.
* `app/src/oss` is the GitHub APK. It has stub versions of the flavor hooks: `flavorCloudBackup` returns nothing and `flavorReviewPrompt` never asks.
* `app/src/play` is Google Play. It refuses plain HTTP and is the only flavor with Google code: the optional Google account backup (`GoogleBackup`, `GoogleRestore`, `GoogleBackupAvailability`) and the review prompt (`PlayReviewPrompt`).

`scripts/check_flavor_classpath.py` enforces that Google code stays in play. Tests live in `app/src/test`, `app/src/testOss` and `app/src/testPlay`.

---

## Known limits and rules

* The processing wake lock (`ProcessingWakeLock`) is capped at 2 hours from when it is first taken and nothing renews it. A very long take processed on the phone can stall until the phone wakes: the words arrive late, not lost.
* If Android times the foreground service out (`RecordingService.onTimeout`), a take that is only processing carries on without it and is never cancelled. A take being recorded is stopped and its audio kept.
* Polishing ends as cleaned, empty, partial (some sections stay as spoken) or raw fallback (none polished). The last two offer Retry. `retryCleanup` reuses the raw text only, never repeats speech recognition and never overwrites text already delivered to the clipboard or a field.
* A private or ephemeral take that is processing shows a fixed notice body with secret lock screen visibility, so no words, field or language appear.
* `RecordingLease` allows one microphone owner at a time across the Recorder and the floating mic.
