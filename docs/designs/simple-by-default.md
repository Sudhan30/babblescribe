# Simple by default: two choices and one Advanced door

*   **Author:** written for the owner, who delegated the detailed design
*   **Status:** Accepted (2026-12-09). The owner chose the concept "two choices, one door" on 2026-12-08 and delegated the detailed decisions. No code starts before the pull request that carries this document is merged.
*   **Date:** 2026-12-09
*   **Decisions:** [ADR-0016](../adr/0016-simple-by-default.md) (the Speech choice, placement, consent, the Advanced door, first run) and [ADR-0017](../adr/0017-model-defaults.md) (model defaults). They amend [ADR-0002](../adr/0002-speech-flow.md) (one writer, order added and the consent words) and build on [ADR-0009](../adr/0009-polishing-styles.md) (the four polishing styles).
*   **Brief:** a brief kept outside the repo, with the rulings on the first draft, on the review round, on the second verify and on the third verify. Every decision in them is restated here.
*   **Checked against:** `main` at 649a117, version 0.33.3, and again at 445b813 and at 1ef482b for the two review rounds of 2026-12-09, at 040db7f for the claims the last polish changed, and at bcce3af, the `main` merged for the last correction of the third verify.

A file name with no folder is in the app's main Kotlin source folder, and a test file is in the matching unit test folder. `strings.xml` means `app/src/main/res/values/strings.xml`. A line number is evidence from the first of those commits, not an address to rely on.

--------------------------------------------------------------------------------

## Overview

**The problem, in the owner's terms.** The app works, but its settings and its speech flows are too complex for a new user, and they will not carry over to an iOS app. One level under Settings a first time user meets about 22 screens and 185 controls. Adding a cloud key after phone setup takes 10 taps and 6 decisions, and then dictation still runs on the phone, because the new service joins the flow behind it.

**The answer, in five sentences.**

1.  BabbleScribe keeps its engines, its three flows and every stored format exactly as they are, and puts two plain choices on top of them.
2.  Settings, Speech asks one question, "How should BabbleScribe hear you?", with three cards: On my phone, My cloud key, My GPU server. One pure function works out the marked card from the stored speech flow every time, so nothing new is stored.
3.  Settings, Polishing is one page: the "Polish my dictation" switch, the four styles under it, and one action when the chosen style has nowhere to run.
4.  The way chosen on a card goes first, and every other service is switched off and never deleted. A service is chosen with one confirm that names it, nothing is saved before that confirm, and the cloud and server paths return by themselves.
5.  Every expert screen stays as it is, behind one Advanced row at the bottom of the Settings board.

This is a door, not a mode. Nothing switches between a simple and an expert app, and every screen keeps working for everyone.

## Goals

*   **G1. Five ideas are enough.** A new user sets up speech and polishing without having to know what a flow, a step, a connection, a provider, a Model ID, an endpoint or a fallback is.
*   **G2. One answer to "where does my speech run".** Every screen that says it reads one function, and that function has a table test.
*   **G3. The card that was tapped is the card that is marked.** A service chosen on the simple path hears the next dictation.
*   **G4. Nothing new is stored.** An update writes nothing. A downgrade is safe.
*   **G5. Nothing in use is removed.** Every expert screen keeps working, one tap further away. Every old screen name still opens a screen.
*   **G6. One confirm per company.** No audio reaches a new company without one explicit confirm that names it, and nothing is saved before it.
*   **G7. A cloud key after phone setup takes 6 taps and 4 decisions,** counted the way today's 10 taps and 6 decisions are counted.
*   **G8. All nine languages.** Every new or changed string ships in the default language and the eight others in the same pull request. No allow list of the layout or touch target audits grows.
*   **G9. Ready for iOS.** The platform neutral parts are written so the future iOS app can use them as its spec.

## Non-Goals

*   **No new features.** This design moves and renames. It adds no capability, with one exception that the brief decides and the owner approves with this document: the one tap that replaces a refused model (slice S8, [ADR-0017](../adr/0017-model-defaults.md)).
*   **No change to where a dictation goes at run time.** `SpeechFlows.resolve` and the order in which `FlowExecutor` tries steps are not touched. The one change near a run is ADR-0017's strict check for a refused model, which also makes a failure name its step.
*   **No change to a stored format** or to any frozen name in `AGENTS.md`.
*   **Not in this design:** the Backup and restore screen, the Typing page, a three way privacy choice, named presets, a default polishing style that is on, width caps for tablets, renaming "My GPU server".
*   **`cloud_allowed` in backups.** It is not in a backup today (`RoutingBackup.kt:16-18`). Adding it, with a restore that can only tighten, is a separate small fix listed under Follow ups.

## The ideas a user holds

| # | Idea | Its one name | Where |
|---|---|---|---|
| 1 | Where your voice becomes text | **Speech**: On my phone, My cloud key or My GPU server | Settings, Speech and first run |
| 2 | How your words come out | **Polishing**: on or off, then Remove fillers only, Light polish, Polished or Custom | Settings, Polishing. First run asks only on or off |
| 3 | The one privacy promise | **On this phone only** | The Settings board, Home and the voice keyboard, unchanged |
| 4 | Everything you said | **Notes** | The bottom bar, unchanged |
| 5 | Dictating in other apps | **Typing**: the voice keyboard and the floating mic | Settings, Typing, unchanged. Android only |

**Handled for the user on the simple path, so nobody has to understand it:**

| Thing | What the app does |
|---|---|
| Languages | "Detect automatically" unless the user picks languages |
| Order | The chosen service goes first. A This phone step stays behind it as the backup |
| Model | The app's default model for that service ([ADR-0017](../adr/0017-model-defaults.md)). No model id is shown |
| Language of a step | Automatic, which means the step follows the Languages row. Only a step that was given its own language in Advanced ignores that row |

**Words that stay behind Advanced:** flow, step, connection, provider, Model ID, endpoint, fallback.

*   **On the guided screens** (the service list, the key form, the confirm and the server code dialog) no sentence may use one of them. Two things are allowed there: "connection" as the noun for a saved service, and the name of an Advanced screen given as a path, such as "Advanced, Speech flow". Slices S5 and S7 each add a test that scans the strings their screens use.
*   **On the other simple pages** a few existing texts still carry such words. They are listed under Follow ups.

--------------------------------------------------------------------------------

## The Speech choice function

One pure function answers "where does speech run, and which card says so". It is the test table for Android and the spec for iOS.

### Where it lives

*   **New file `SpeechChoice.kt`.** Plain Kotlin. It imports nothing from `android` or `androidx`, reads no preference and no file, and takes everything as arguments. It may use the plain data classes `SpeechFlow` and `FlowStep` and the two pure helpers named below.
*   **Its names.** The function is `speechChoice(input: SpeechChoiceInput): SpeechChoiceOutput`, with the enums `StepClass`, `SpeechCard`, `SpeechStatus` and `BackupAction`. The class name `SpeechChoice` is already taken by the choice of Transcribe again (`StudioTranscription.kt:6`), so no new type carries it. The file keeps the name `SpeechChoice.kt`.
*   **One reader, `SpeechFlows.choice(c, language = null, privateSession = false)`,** in `SpeechFlow.kt`, gathers the inputs and calls it. No screen works out E, the card, `runs` or the status by itself. A screen may add only what it alone shows: the words for the last dictation, through `stepStatus`, and the progress of a download.
*   **It never reads** `speech_choice`, `speech_choice_pending` or the legacy mirror (`use_local`, `selected_speech_profile`, `server_*`). First run and the cards keep writing those keys, so an older version still starts correctly after a downgrade.

### Inputs

| Input | Meaning | Read by `SpeechFlows.choice` from |
|---|---|---|
| `flow` | The stored speech flow: steps in order (target, enabled, held, model, language, the private session flag) and `cloud_allowed` | `SpeechFlows.load` (`SpeechFlow.kt:127`) |
| `phoneOnly` | On this phone only is on | `PhoneOnly.isOn` (`PhoneOnly.kt:82`) |
| class of a step | `PHONE`, `PAIRED_SERVER`, `OWN_NETWORK`, `CLOUD`, or `MISSING` when its connection is gone | The rule of `PreviewRoute.of` (`SpeechPreview.kt:6-21`), with `MISSING` for a connection that is gone, where that rule says cloud today |
| can run, per step | A phone step: its model is installed and `phoneSupported` is true. Any other step: its profile is valid with its stored key. With On this phone only, a phone step can run when any phone model is installed, as `phoneOnlyFlow` lets it follow one (`SpeechFlow.kt:178-186`) | `SpeechFlows.stepCanRun` (`SpeechFlow.kt:259-270`) and `NativeEngine.abiSupported` |
| name, per step | A phone step: the name of the model it names, installed or not. Any other step: the connection's name. Empty when no model is chosen or the connection is gone | `speechStepName` (`SettingsScreen.kt:83-87`), extended to name a chosen model that is not on the phone yet |
| `phoneReady` | A phone model is ready for the automatic last resort | The rule of `SpeechFlows.phoneModelAvailable` (`SpeechFlow.kt:164-168`) |
| `phoneSupported` | The phone engine can run on this device | `NativeEngine.abiSupported` |

**The reader never waits for the engine.** A take asks `nativeAvailable`, which waits on the calling thread until the native library has loaded (`NativeEngine.kt:18-25`). `homeState` runs during composition and the voice keyboard reads when its panel opens, both on the main thread. So the reader asks `NativeEngine.abiSupported` wherever a take asks `nativeAvailable`. The two answers are the same on every device the app ships a library for.

**The language each reader passes.** With the two language setting on, a take is captured for one language, and the model of a phone step and the last resort depend on it.

| Reader | `language` |
|---|---|
| The board, the Speech page, Permissions and setup, the Home chip | The language used last (`pair.last`), as the board does today (`SettingsScreen.kt:104-105`) |
| Home "ready" | Asked once for each of the two languages. Ready needs `runs` for both |
| The Recorder status line and its badge | The language its toggle shows, for both, taken once in the Recorder. Amended 2026-12-10 (the owner delegated the decision): the line read the language used last, so after a flip of the toggle it could name the phone while the take went to a cloud service. The line and the badge now read with the same two inputs, the language the toggle shows and the Private session switch, and the remembered line is keyed on both, so a flip changes it at once. The board, Home and the other readers keep the language used last |
| Every reader while the setting is off | none |

The function itself knows nothing about languages. The step language filters and the model language rule of `stepCanRun` decide "can run".

**Private sessions.** Only the Recorder passes `privateSession`, while its Private session switch is on, and it passes it for its route badge and for its status line. Every other reader describes an ordinary dictation. A private session reading changes only `runs`, `runsName` and `runsClass`. The card, the status, `phoneBackup` and `backupAction` are worked out as for an ordinary dictation. For that reading, `runs` passes over a step that sits out private sessions. Amended 2026-12-10 (decided on 2026-12-10, the owner delegated the decision): the status line of the Recorder reads with the flag too, so the name and the badge on one screen agree, and it is keyed on the switch so it changes when the switch does. Before, only the badge passed the flag and the line could name a service that would not get the audio. Amended 2026-12-10 (the owner delegated the decision): a private reading with nothing that can run names no step. When the switch is on and no step can take the dictation (row 31a), the line does not fall back to the first step of the flow, which may be a service that sits out private sessions. It shows the words the Recorder already has for nothing being ready for speech, "Choose a speech connection". When the first step is the phone, which never sits out a private session (a flow of this phone only with no model installed, for example), the line shows "Choose an offline model" and opens Models, as it does with the switch off. With the switch off the fallback to the first step stays.

### The rule

Build the effective list **E** the way a take does. The function calls `PhoneOnly.restrict` (with its argument given) and `withLastResort` instead of copying them, so it cannot drift from them.

1.  Start as `SpeechFlows.effective` does (`SpeechFlow.kt:171-172`): with On this phone only, `PhoneOnly.restrict(flow, on = true)` (`PhoneOnly.kt:106-110`), which keeps the active phone steps and counts an empty result as one phone step. Otherwise `withLastResort(flow, phoneReady)` (`SpeechFlow.kt:83-85`), which adds one phone step at the end when the stored flow has two or more active steps, a phone model is ready and no phone step is stored.
2.  Keep the active steps (switched on and not held), in order, as `resolve` does (`SpeechFlow.kt:391`).
3.  Drop `MISSING` steps. `resolve` drops them too.
4.  With the stored `cloud_allowed` false, drop `CLOUD` steps. `PAIRED_SERVER` and `OWN_NETWORK` stay. This is the `cloud_off` filter (`FlowExecutor.kt:427`).

The order matters: the last resort is decided on the stored flow, before anything is dropped (rows 15b and 19c). Whether a step can run never changes E. It only changes `runs` and the status.

| E | Marked card |
|---|---|
| only `PHONE` steps | On my phone |
| first is `CLOUD`, every later step is `PHONE` | My cloud key, with the connection's name |
| first is `PAIRED_SERVER`, every later step is `PHONE` | My GPU server |
| anything else: the phone first with a service behind it, two or more services, two steps of one service, an own network server first | none: the mixed state |
| empty | none |

### Outputs

| Output | Value |
|---|---|
| `card` | `PHONE`, `CLOUD`, `SERVER` or none |
| `first`, `firstName`, `firstClass` | The first step of E, its name and its class. None and empty when E is empty |
| `runs`, `runsName`, `runsClass` | The first step of E that can run now, with its name and class: the step the next dictation starts on. None when no step can run. The step carries its id, model and language, so the voice keyboard's language tag needs no second read |
| `more` | The size of E minus one, for the words "and 2 more" |
| `phone`, `phoneName`, `phoneRuns` | The first phone step of E, the name of its model and whether it can run. None when E holds no phone step |
| `phoneBackup` | True only when `card` is `CLOUD` or `SERVER` and a `PHONE` step that can run now sits after the first step of E. The last resort step counts |
| `backupAction` | `ADD` or `NONE`: whether a marked cloud or server card offers "Add this phone as a backup". See "The backup line and its action" |
| `status` | See below |
| `lockedByPhoneOnly` | `phoneOnly` |
| `cloudOff` | The stored `cloud_allowed` is false, so the cloud card cannot be chosen |
| `heldStep`, `heldNames` | Some stored step is switched on and held, and the names of those steps |
| `privateSkip` | The first step of E sits out private sessions |
| `phoneSupported` | The input, handed on, so a page can draw the phone card as unavailable |

| `status`, the first row that applies | When |
|---|---|
| `NEEDS_OK` | E is empty, and at least one stored step is switched on, and every step that is switched on is held |
| `NOTHING_RUNS` | E is empty for any other reason |
| `READY` | The first step of E can run |
| `PHONE_UNSUPPORTED` | The first step of E is a phone step, it cannot run, and `phoneSupported` is false |
| `NEEDS_MODEL` | The first step of E is a phone step and it cannot run. `firstName` tells the two cases apart: it is empty when no model is chosen, and it names the model when one is chosen and is not on the phone yet |
| `NEEDS_KEY` | The first step of E is a service or a server and it cannot run: its key is missing or its profile is not valid |

`runs` exists because readiness never changes E: when the first step cannot run, the take starts on the next one, and the Recorder badge must name the step that really gets the audio.

### The table

Shorthand for a stored flow, in order: `P` a This phone step, `C` a cloud service step (`A` and `B` when there are two), `S` the paired server step, `O` a step on a server on the user's own network, `M` a step whose connection is gone. `+` means the step can run now and `-` means it cannot. `(off)` is switched off and `(held)` is held. `lr` is the automatic last resort phone step, which is never stored.

Unless a row says otherwise: On this phone only is off, `cloud_allowed` is true, the phone engine can run on the device, and no phone model is ready except where the flow holds `P+`.

The last column names a page state. Each state is drawn under Screens.

| # | Stored state | E | What a dictation does | Marked card | Name shown | `runs` | `phoneBackup` | `status` and flags | The Speech page shows |
|---|---|---|---|---|---|---|---|---|---|
| 1 | Fresh install: `[P-]`, no `model_name`, no `speech_choice` | `[P-]` | Fails: "No speech model chosen. Download one in Models, or pick another connection." | On my phone | none | none | no | `NEEDS_MODEL` | phone needs a model |
| 2 | `[P+]` | `[P+]` | Runs on this phone | On my phone | the model | `PHONE` | no | `READY` | phone ready |
| 2b | `[P+, C (off)]`: where a tap on On my phone leaves a flow that held a service | `[P+]` | Runs on this phone. The service is stored and gets nothing | On my phone | the model | `PHONE` | no | `READY` | phone ready |
| 3a | `[P-]`: `model_name` is blank | `[P-]` | Fails: the row 1 sentence | On my phone | none | none | no | `NEEDS_MODEL` | phone needs a model |
| 3b | `[P-]`: a model is chosen and is not on the phone. Also the state right after a tap on On my phone, which stores a suggested model and downloads nothing | `[P-]` | Fails: "Speech model missing or deleted. Download it in Models, or pick another connection." | On my phone | the model | none | no | `NEEDS_MODEL` | phone needs a download |
| 4 | `[C+, P+]` | `[C+, P+]` | The service. If it fails, this phone | My cloud key | the service | `CLOUD` | yes | `READY` | cloud with backup |
| 5 | `[C+, P-]` | `[C+, P-]` | The service. If it fails the take fails, because the phone step is dropped | My cloud key | the service | `CLOUD` | no | `READY` | cloud alone |
| 6 | `[C+]`, no phone model | `[C+]` | The service. Nothing takes over | My cloud key | the service | `CLOUD` | no | `READY` | cloud alone |
| 6b | `[C+]`, a phone model ready | `[C+]`: one active step, so no last resort | The service. Nothing takes over | My cloud key | the service | `CLOUD` | no | `READY` | cloud alone, with the backup action |
| 7 | `[S+, P+]` | `[S+, P+]` | The server. If it fails, this phone | My GPU server | the server | `PAIRED_SERVER` | yes | `READY` | server with backup |
| 7b | `[S+, P-]`: where a server set up in first run starts | `[S+, P-]` | The server. If it fails the take fails | My GPU server | the server | `PAIRED_SERVER` | no | `READY` | server alone |
| 8 | `[S+]` | `[S+]` | The server. Nothing takes over | My GPU server | the server | `PAIRED_SERVER` | no | `READY` | server alone |
| 8b | `[S+]`, a phone model ready | `[S+]`: one active step, so no last resort | The server. Nothing takes over | My GPU server | the server | `PAIRED_SERVER` | no | `READY` | server alone, with the backup action |
| 9a | `[C+, S+]`, no phone model | `[C+, S+]` | The service, then the server | none | the service | `CLOUD` | no | `READY` | mixed: "(service) and 1 more" |
| 9b | `[S+, C+]`, a phone model ready | `[S+, C+, lr]` | The server, then the service, then this phone | none | the server | `PAIRED_SERVER` | no | `READY` | mixed: "(server) and 2 more" |
| 10 | `[A+, B+]`, a phone model ready | `[A+, B+, lr]` | A, then B, then this phone | none | A | `CLOUD` | no | `READY` | mixed: "A and 2 more" |
| 11 | `[P+, C+]` | `[P+, C+]` | This phone. The service only if the phone fails | none | the model | `PHONE` | no | `READY` | mixed: "On my phone and 1 more" |
| 12 | `[P-, C+]` | `[P-, C+]` | The service, because the phone step is dropped | none | the model, or none when no model is chosen | `CLOUD` | no | `NEEDS_MODEL` | mixed: "On my phone and 1 more", with the phone's problem line |
| 13a | On this phone only on, any stored flow, a phone model installed | `[P+]`: the stored active phone steps, or one implied step | This phone only, on an installed model | On my phone | the model | `PHONE` | no | `READY`, `lockedByPhoneOnly` | phone ready, locked |
| 13b | On this phone only on, no phone model installed | `[P-]` | Fails: "On this phone only is on, but no speech model is installed here. Download the recommended model to dictate." | On my phone | none | none | no | `NEEDS_MODEL`, `lockedByPhoneOnly` | phone needs a model, locked |
| 14 | `cloud_allowed` false, `[C+, P+]` | `[P+]` | The service is skipped. This phone runs | On my phone | the model | `PHONE` | no | `READY`, `cloudOff` | phone ready, cloud off |
| 15a | `cloud_allowed` false, `[S+, C+]`, no phone model | `[S+]` | The server. The service is skipped | My GPU server | the server | `PAIRED_SERVER` | no | `READY`, `cloudOff` | server alone, cloud off |
| 15b | `cloud_allowed` false, `[S+, C+]`, a phone model ready | `[S+, lr]` | The server, then this phone. The service is skipped | My GPU server | the server | `PAIRED_SERVER` | yes | `READY`, `cloudOff` | server with backup, cloud off |
| 16 | `cloud_allowed` false, `[C+]` | `[]` | Fails: "Phone and my server only is on, and no step in your flow stays on this phone or your server." | none | none | none | no | `NOTHING_RUNS`, `cloudOff` | nothing runs, cloud off |
| 17 | `cloud_allowed` false, `[O+, P+]` | `[O+, P+]` | The own network server, whose address is proved private on every call. Then this phone | none | the server | `OWN_NETWORK` | no | `READY`, `cloudOff` | mixed: "(server) and 1 more", cloud off |
| 18 | `[O+]` | `[O+]` | The own network server | none | the server | `OWN_NETWORK` | no | `READY` | mixed: "(server)" |
| 19a | `[M, P+]` | `[P+]` | The missing step is dropped and shows as a setup row in the note's trace. This phone runs | On my phone | the model | `PHONE` | no | `READY` | phone ready |
| 19b | `[M]` | `[]` | Fails: "Choose a speech connection in Connections" | none | none | none | no | `NOTHING_RUNS` | nothing runs |
| 19c | `[M, C+]`, a phone model ready | `[C+, lr]`: two stored steps are active, so the last resort joins before the missing step is dropped | The missing step is dropped. The service, then this phone | My cloud key | the service | `CLOUD` | yes | `READY` | cloud with backup |
| 20 | `[C (held), P+]` | `[P+]` | The held step is skipped. This phone runs | On my phone | the model | `PHONE` | no | `READY`, `heldStep` | phone ready, held |
| 21a | Every step that is switched on is held: `[C (held)]` | `[]` | Fails: the sentence of `SpeechFlows.HELD_FLOW`, which begins "Your speech flow needs your OK." | none | none | none | no | `NEEDS_OK`, `heldStep` | held, no card marked |
| 21b | Every step switched off by a direct edit: `[C (off), P (off)]` | `[]` | Fails: "Choose a speech connection in Connections" | none | none | none | no | `NOTHING_RUNS` | nothing runs |
| 22 | An empty flow `[]`, left by a legacy setup with no connection | `[]` | Fails: "Choose a speech connection in Connections" | none | none | none | no | `NOTHING_RUNS` | nothing runs |
| 23 | `[A (off), B+, P+]` | `[B+, P+]` | B. If it fails, this phone | My cloud key | B | `CLOUD` | yes | `READY` | cloud with backup |
| 24 | A service is saved but not in the flow: `[P+]`, `speech_choice` is `cloud` or `server` | `[P+]` | Runs on this phone | On my phone | the model | `PHONE` | no | `READY` | phone ready |
| 25a | `speech_flow_v2` cannot be read, holds a version 1 body or says version 3. A phone model is installed | read as `[P+]`, cloud allowed | Runs on this phone | On my phone | the model | `PHONE` | no | `READY` | phone ready |
| 25b | The same, with no phone model | read as `[P-]` | Fails: the row 1 sentence | On my phone | none | none | no | `NEEDS_MODEL` | phone needs a model |
| 26 | Upgraded install: `[C+, P+]`, `speech_choice` absent | `[C+, P+]` | The service. If it fails, this phone | My cloud key | the service | `CLOUD` | yes | `READY` | cloud with backup |
| 27a | The phone engine cannot run on this device: `[P-]` | `[P-]` | Fails: the row 1 sentence | On my phone | none | none | no | `PHONE_UNSUPPORTED` | phone unsupported |
| 27b | The same device: `[C+, P-]` | `[C+, P-]` | The service. Nothing takes over | My cloud key | the service | `CLOUD` | no | `READY` | cloud alone, and the phone card unavailable |
| 28 | `[C-, P+]`: the service has no key | `[C-, P+]` | The service is dropped as a setup row. This phone runs | My cloud key | the service | `PHONE` | yes | `NEEDS_KEY` | cloud with backup, the status row says "Key missing" |
| 29 | `[C-]` | `[C-]` | Fails with the first problem `resolve` meets, for most services "Enter an API key, or explicitly allow a keyless local server" | My cloud key | the service | none | no | `NEEDS_KEY` | cloud alone, the status row says "Key missing" |
| 29b | `[S-]`: the server's token is missing or its profile is not valid | `[S-]` | Fails with the first problem `resolve` meets | My GPU server | the server | none | no | `NEEDS_KEY` | server alone, the status row says "Key missing" or "Needs setup" |
| 30 | `[A+, A+, P+]`: two steps of one service, each with its own model | `[A+, A+, P+]` | A, then A with its other model, then this phone | none | A | `CLOUD` | no | `READY` | mixed: "A and 2 more" |
| 31a | `[C+]`, and the step sits out private sessions, as every new Google Gemini step does | `[C+]` | The service. A private session fails: "No step in your flow can take this recording." | My cloud key | the service | `CLOUD`, and none for a private session | no | `READY`, `privateSkip` | cloud alone, with the private sessions line |
| 31b | `[C+, P+]`, and the first step sits out private sessions | `[C+, P+]` | The service. A private session runs on this phone | My cloud key | the service | `CLOUD`, and `PHONE` for a private session | yes | `READY`, `privateSkip` | cloud with backup, with the private sessions line |

**Notes on the table.**

*   Rows 1 to 27 are the stored states found in the code. Rows 28 to 31 are added so that `NEEDS_KEY`, two steps of one service and a step that sits out private sessions each have a case.
*   **Row 21 is split.** A flow whose steps are all switched off has nothing waiting for an OK, so 21b is `NOTHING_RUNS`, not `NEEDS_OK`.
*   **Rows 14 and 16 change what the user is told.** Today Home and the Recorder name the cloud service in both, because `stepCanRun` ignores `cloud_allowed` (`SpeechFlow.kt:259-270`). In row 14 the phone does the work, and in row 16 every take fails.
*   **Row 24 changes.** Today Home points at Connections while the Recorder badge says On phone (`FirstRun.kt:128-139`).
*   **Row 26 changes.** Today the Speech page says "Not chosen yet" whatever the flow holds (`FirstRun.kt:143`).
*   **Row 25.** `SpeakerFlows.cloudAllowed` reads an unreadable flow as cloud off (`SpeakerFlow.kt:233-238`). That reader is not changed here.
*   **Row 30 stays mixed.** Two models of one service is an order that only Advanced can make, and the card rule counts every later step that is not this phone. A tap on My cloud key offers that service, when it is one of the listed ones, with no key asked, and one confirm leaves its first step on and switches the other off.
*   **Rows 9b and 10 keep their phone net on a simple choice.** `useFirst` stores a This phone step when the automatic last resort applied. See its contract.
*   **Row 2b** is the state a tap on On my phone leaves when a service was in use. Its step is stored, switched off, with its consent stamp, its model and its language.
*   **`backupAction` is `ADD` in rows 6b and 8b only.** Row 8b is the server's twin of row 6b, so the state "server alone, with the backup action" is a test case too. In every other row it is `NONE`: no cloud or server card is marked, the phone already is the backup, the status is not `READY`, no phone model is ready, or the phone engine cannot run.

### Who reads it

Every place that tells the user where speech runs reads `SpeechFlows.choice`. Words come from existing strings wherever one fits.

| Surface | Today | After |
|---|---|---|
| Settings board, Speech line (`settingsSummary`, `SettingsScreen.kt:89-163`) | `firstRunnable`, `use_local` | See "The Settings board" |
| Speech page | `FirstRun.summary`, `flowSummary` | See "The Speech page" |
| Home "ready" and its setup step (`homeState`, `HomeScreen.kt:141-187`) | `firstRunnable`, `FirstRun.phoneRoute` | Ready when `runs` is set, whatever `status` says. With two languages, when it is set for both. When it is not set: `NEEDS_MODEL` asks for a speech model, On this phone only with no model keeps its download step, and every other case asks to choose, with the existing "Choose a speech connection" words |
| Home speech chip | name of the first runnable step, else the mirror | `runsName`, else `firstName`, else the existing "No speech model" or "No speech connection" |
| Home chip target and Recorder status segment target | Models or Connections, by `FirstRun.phoneRoute` | Models when the step it names is the phone. Otherwise Connections in S3a, and the Speech page from S3b |
| Recorder status line (`StudioScreen.kt:201-213`) | `firstRunnable`, `use_local` | The same name as the Home chip, read with the Private session switch as the badge is, so while it is on the line names the step that gets the audio. Amended 2026-12-10 (decided on 2026-12-10, the owner delegated the decision): it is keyed on the switch. When no step can run for a private session (row 31a) it names no step and shows the Recorder's words for nothing being ready ("Choose a speech connection"), and the badge draws none. Before, it named the first step of the flow. Amended 2026-12-10 (the owner delegated the decision): the line and the badge read the language the toggle shows (see Languages), and with the switch off and nothing able to run the line still names the first step of the flow. A private reading whose first step is the phone shows "Choose an offline model", not "Choose a speech connection" |
| Recorder route badge (`SpeechPreview.read`, `SpeechPreview.kt:35-36`) | class of the first runnable step, ignoring `cloud_allowed` | Class of `runs`, read with the language the toggle shows and with the Private session switch. Today's words (`routeBadgeText`, `StudioScreen.kt:497-502`): "On phone", "My GPU server", "Your server" for an own network server, "Cloud". No badge when nothing can run, as today |
| Voice keyboard language tag | `SpeechPreview.read` | The language of `runs`, so it follows the step a take really starts on |
| Permissions and setup progress (`setupProgress`, `SetupScreen.kt:58-72`) | `use_local`, `primaryProfile` | Speech is done when `runs` is set. Its button opens Models when the step it names is the phone, else the Speech page |
| Advanced row "Models on this phone" (`speechModels`) | `use_local`, `firstRunnable` | The model line when `phoneRuns` is true, so a phone that is the backup reads as in use. The needs a model words when E holds a phone step that cannot run. "Not in use · (name) handles speech" only when E holds no phone step and E is not empty. When E is empty (rows 16, 19b, 21a, 21b, 22) it shows the words of the Speech choice for that state: "Not set up", or "Needs your OK" in row 21a. Amended 2026-12-10 (decided on 2026-12-10, the owner delegated the decision): before, the empty case read "Not in use · a speech connection handles speech" although nothing handled speech. |
| Advanced row "Connections" (`providers`) | `use_local`, `firstRunnable` | The same line, fed by `runs` |

Not changed: the share sheet and Transcribe again, which already read `SpeechFlows.effective` and `resolve`, the missing model markers of the language switch, and the "In use" marker of the Models screen, which still reads `use_local` (see Follow ups).

--------------------------------------------------------------------------------

## What each tap writes

A tap on a card only chooses. Details are reached from the status row under the marked card.

| Tap | What happens | What is written |
|---|---|---|
| On my phone, not marked | The "Use only this phone?" dialog when a step that is switched on would be switched off, naming each. Then `SpeechFlows.useFirst` for the phone, then `FirstRun.choose`. When the phone step cannot run after the choice (`phoneRuns` is false), Models opens. On a device that cannot run the phone engine the card is unavailable | `speech_flow_v2`: the This phone steps first and every other step switched off, none deleted. Then `speech_choice` = `phone`, `use_local` = true, and `model_name` when none was chosen |
| My cloud key, not marked | The guided cloud path. Nothing is written until "Use for dictation" | On the confirm: the connection and its key, then `speech_flow_v2` through `SpeechFlows.useFirst`, then `speech_choice` = `cloud` |
| My GPU server, not marked | The guided server path. Nothing is written until "Use for dictation" | On the confirm: the paired server and its token, then `SpeechFlows.useFirst`, then `speech_choice` = `server` |
| A marked card | Nothing. The card is already the choice | Nothing |
| A card that is locked or off | Nothing. The card says why | Nothing |
| Status row, phone | Opens Models | Nothing |
| Status row, cloud: "Change", from S5 | Opens the guided service list | Nothing until a confirm |
| Status row, server | Opens My GPU server | Nothing |
| "Add this phone as a backup", shown only when it is one tap | `SpeechFlows.usePhone` | `speech_flow_v2`: the phone step joins after the service, or is switched on in place. Either way it follows the model chosen in Models |
| The mixed row, the held notice | Opens Speech flow | Nothing |
| Languages | The existing Dictation languages dialog | As today |

### Functions reused as they are

Each was read in the code. The design depends on the side effects listed. Three of them change, each only in the way its row names: `FirstRun.choose`, `SpeechFlows.save` and `stepStatus`.

| Function | Signature | What it stores and does |
|---|---|---|
| `FirstRun.choose` | `fun choose(prefs: SharedPreferences, choice: FirstRunChoice, locale: Locale = Locale.getDefault()): String` (`FirstRun.kt:94-106`) | Phone: stores `speech_choice`, removes `speech_choice_pending`, sets `use_local`, and stores a suggested `model_name` only when none in the catalog is chosen. It downloads nothing. Cloud and server: it only notes the choice as pending. Returns the route to open. From S3b its phone branch no longer touches the flow: its call of `selectPhone` goes |
| `FirstRun.completeSaved` | `fun completeSaved(prefs: SharedPreferences, choice: FirstRunChoice): Boolean` (`FirstRun.kt:113-117`) | Finishes a pending cloud or server choice: stores `speech_choice` and removes `speech_choice_pending`. Connections calls it when a connection that can transcribe is saved (`ProvidersScreen.kt:150`), and My GPU server when the server is saved (`ServerScreen.kt:125`). From S5 only two links of first run lead there: the "Another service or server" row and "Enter the address by hand" |
| `SpeechFlows.usePhone` | `fun usePhone(c: Context)` (`SpeechFlow.kt:243-256`) | With no phone step: adds one at the end, or first when no other step is active. With one: switches the first phone step on and releases it in place, and never moves it. It also clears that step's own model, so the step follows the model chosen in Models, or gives it that model's name when a second phone step with no model of its own would clash with it (`SpeechFlowWipeTest`, "using a phone model switches a pinned phone step to follow the choice"). So the backup action works for a phone step that names a missing model, and it changes a step that named its own model. It never removes or reorders another step, and it does not check that a model is installed. It saves through `save`, so it throws when `save` refuses the flow |
| `SpeechFlows.save` | `fun save(c: Context, requested: SpeechFlow)` (`SpeechFlow.kt:188-208`) | Validates every step. Checks the model, the language and the key of the first active step only. Writes `speech_flow_v2` with `apply()`, then the legacy mirror, which can still throw after the flow is stored. It refuses a flow that holds a step whose connection is gone (`SpeechFlow.kt:198`). From S1 it no longer writes the caller's copy of `cloud_allowed` (see `setCloudAllowed`), and it gains the checked mode that `useFirst` uses |
| `SpeechFlows.addToFlow` | `fun addToFlow(c: Context, connectionId: String, model: String, language: String = "auto", now: Long = System.currentTimeMillis())` (`SpeechFlow.kt:292-307`) | The Advanced way to add a step. Unchanged: it adds at the end, or first when every other step is a phone step that cannot run |
| `SpeechFlows.freshStep`, `addedSkipInPrivate` | (`SpeechFlow.kt:313-328`) | A new Gemini step, and a held Gemini step that is released, sit out private sessions. A step that is already in the flow and not held keeps its own choice |
| `Connections.save` | `fun save(c: Context, connection: Connection, key: String): Boolean` (`Connections.kt:303-336`) | Validates first. One checked `commit()` for the record, then the key into its encrypted slot, so a key write that fails leaves a record with no key. A changed address holds every step of the connection in all three flows and clears the writing choice. Its answer says whether steps were held. A failure is a throw, never an answer |
| `Connections.pairServer` | `fun pairServer(c: Context, name: String, address: String, token: String, allowHttp: Boolean, model: String, language: String, allowNoKey: Boolean = false): Boolean` (`Connections.kt:354-367`) | Validates first, saves the paired server and its token through `save`, never adds a step. A first stored step of the server takes the model and the language it is given. Its answer says whether the caller should offer a consent sheet. A failure is a throw |
| `flowSummary` | `internal fun flowSummary(c: Context, flow: SpeechFlow, connections: List<Connection>, phoneAvailable: Boolean): String` (`SpeechFlow.kt:104-112`) | Reads only: "Flow · A, then B, then this phone" from the stored steps that are on, plus the last resort. It does not know `cloud_allowed` |
| `stepStatus` | `internal fun stepStatus(...)` (`FlowScreen.kt:94-116`) | Reads only. The status words of a step, including what its last dictation met. S8 adds one case: a last dictation that met a setup problem reads "Needs setup" |
| `PhoneOnly.set` | `fun set(c: Context, on: Boolean)` (`PhoneOnly.kt:85-97`) | Unchanged. The board switch |

### New: `SpeechFlows.useFirst`

The one way a simple choice places a step, for all three cards.

```kotlin
fun useFirst(c: Context, target: String, model: String = "", language: String = "auto", now: Long = System.currentTimeMillis())
```

`target` is a connection's id, or `PHONE_TARGET` for the phone card.

| Part | Contract |
|---|---|
| Reads | `load(c)`, so the routing migration has run, and the saved connections |
| The caller passes | For the phone: the target alone. For a cloud service: the app's default model (`defaultModel(connection, Task.SPEECH)`) and the language "auto". For the paired server: the model and the language of its setup code. With no setup code in memory, a blank model and "auto", so the step uses the server's default model, as `speechProfile` does (`SpeechFlow.kt:118-119`). The model and the language are ignored when the connection already has a step |
| Refuses, by throwing, with nothing written | For a connection only. It does not exist. It cannot transcribe (`supports(Task.SPEECH)` is false). `model` is blank, the connection is not the paired server and it has no step yet. The chosen step is not valid with its stored key: this last case throws a named exception, `StepNotReady`, so the confirm can say that the service needs setup |
| First, for a connection | Its first stored step, when there is one: moved first, switched on, released, stamped `now`. It keeps its own id, model and language. Otherwise a new step from `freshStep(connection, target, model, language, now)`. Whether it sits out private sessions is what `addedSkipInPrivate` answers for that step. Behind it, every stored This phone step, in stored order, each exactly as it is. When none is stored and the automatic last resort applied to the stored flow, one new This phone step, so the phone net that was there stays |
| First, for the phone | Every stored This phone step, in stored order. The first is switched on and released, and keeps its model and its language. The others are exactly as they are. When none is stored, one new This phone step |
| Then | Every other stored step, in stored order, with `enabled = false`. `held`, the consent stamp, the model and the language are not changed. None is deleted. A second step of the chosen connection is one of them |
| The one exception | A step whose connection no longer exists is dropped. `save` refuses any flow that holds one, such a step can never run, and `SpeechFlows.dropTarget` already prunes them |
| Writes | Through `SpeechFlows.save`, in a checked mode that only this caller uses: the same validation, then the flow text with one checked `commit()`, then the legacy mirror as best effort. A refused commit writes the previous text back and throws. A mirror that fails is written again by the next save and never fails the choice |
| Returns | Nothing. When it returns, the flow is stored. Every failure is a throw, and after a throw the stored flow is what it was |
| Never touches | `cloud_allowed`, `on_empty`, `phone_only`, `model_name`, the connections, any key, the polishing flow, the speaker flow, `speech_choice` |

After it, every active step is the chosen service or this phone, so the card that was tapped is the card that is marked.

**Why one function for the three cards.** The rule is one rule: the switched off steps, the dropped step and the checked write are the same for the phone card and for a service, and a sibling for the phone would be a second place to get them wrong.

**`SpeechFlows.selectPhone` goes.** It replaced the steps with one This phone step, so every other step was deleted with its consent stamp (`SpeechFlow.kt:418-421`). Its two calls go with it in S3b: the one in the phone branch of `FirstRun.choose` (`FirstRun.kt:99`) and the one in the confirm of the "Use only this phone?" dialog (`FirstRun.kt:181`). The phone card calls `useFirst` in their place.

**One reader gives the names.** New `SpeechFlows.switchedOffBy(c, target): List<String>` reads only. It answers the names of the saved connections, other than the target, that have a step whose switch is on. Those are the steps `useFirst` switches off. The dialog of the phone card and the confirm of a service both show these names. A step whose connection is gone is not named: it is dropped, and it could never run. This reader replaces `FirstRun.providersLostByPhone`, which named every step that is not the phone (`FirstRun.kt:159-164`).

**Why the others are switched off and not kept as backups.** The card names one service. A second company that receives audio when the first fails is exactly what a new user cannot see. An expert who wants several services in order uses Advanced, Speech flow, where `addToFlow` keeps adding at the end.

**Why keeping the consent stamps is safe.** A step that is switched off gets no audio, and the security review found no simple action that switches one back on without a confirm that names its service. The phone card and the backup action switch on only a This phone step. A service step comes back only through its own confirm, which stamps it afresh, or by its own switch in Advanced, Speech flow.

**Why the checked mode.** Today's `save` stores the flow and then writes the mirror, and the mirror encrypts the key again (`SpeechFlow.kt:206-207`, `218-219`). If that last write failed, the caller would be told "it failed" while the chosen service was already first and would hear the next dictation. With a checked commit and a best effort mirror, a throw always means "not stored".

### New: `SpeechFlows.joinPosition`

```kotlin
internal fun joinPosition(c: Context, connectionId: String, model: String, language: String = "auto"): Int
```

The position, counted from 1, that `addToFlow` will give the step: the place of the held step it would release, else 1 when every other step is a phone step that cannot run, else the count of other steps plus 1. `addToFlow` uses the same function for its own placement, so the two cannot disagree. The consent sheet in Advanced reads it for its step number, which fixes the wrong number at `FlowScreen.kt:509-511`.

`SpeechFlows.joinsAsFirstActive(c, connectionId, model, language): Boolean` answers whether the step would be the first active step of the flow `addToFlow` stores: no step above its place is switched on and not held. It reads the same placement function, so the body and the number cannot disagree with the place. The sheet takes its body from it (see "The consent words"), not from `joinPosition == 1`.

### New: `SpeechFlows.setCloudAllowed`

```kotlin
fun setCloudAllowed(c: Context, allowed: Boolean): Boolean
```

It changes only `cloud_allowed` inside `speech_flow_v2`, and from S1 it is the only code that does. It answers true when the value is stored.

1.  Run `RoutingMigration.ensure` (`RoutingMigration.kt:38`). If it returns false, change nothing and answer false. The default flow is never written over legacy keys that the migration has not turned into a flow yet.
2.  Read the stored text.
    *   Missing, after a migration that worked: write the default flow, one This phone step, with the new value.
    *   Present and readable as version 2: set the one field in the stored JSON and leave every other field as it is. No step is validated, so a step with a missing key, a held step or a removed connection cannot block the switch in either direction.
    *   Present and not readable as version 2: change nothing and answer false.
3.  Write with `commit()`. A refused commit has already changed what the running app reads, so write the previous text back and answer false. The switch then shows what every reader sees.

**`save` carries the stored value over.** Every `SpeechFlows.save` writes a whole flow, and today that includes the caller's own copy of `cloud_allowed` (`SpeechFlow.kt:206`). A writer that read the flow before the switch was turned on would turn it back off: the Speech flow screen with its remembered flow, a restore on its worker thread, `Connections.pairServer`, `usePhone`. So from S1 `save` reads the stored `cloud_allowed` again inside its own write and stores that, whatever the caller's copy says. The setter and `save` run under one lock. With no stored flow, `save` writes the default, cloud allowed.

*   The Advanced switch shows "Could not save the change on this phone. Try again." (`l10n_fin_c_bk_save_change`) on false and stays where it was.
*   The setter runs on the main thread, like every other flow edit.
*   A take that is already running keeps the route it captured when it started, as today. A shared file asks again before every attempt (`StickyPolicy.cloudAllowedNow`).
*   Two edits of the steps themselves can still overwrite each other, for example a restore and a tap on the Speech flow screen at the same moment. That exists today and is accepted. It can no longer change this switch.
*   The setter never touches `phone_only`, a step, a consent stamp or the mirror. `SpeakerFlows.cloudAllowed` reads the same field, so speaker labels follow with no change.

### The consent words

| Where | Title | Body | Buttons |
|---|---|---|---|
| Simple path | "Use (name) for dictation?" | The first body below | "Use for dictation", "Not now" |
| Advanced, the step will be the first active step (no step above its place is switched on and not held) | "(name) joins your flow as step (n)" (`flowscr_join_title`), with n from `joinPosition`: 1, or a later number when only switched off or held steps sit above | The first body below | "Add to flow", and "Save without adding" or "Not now", as today |
| Advanced, a step above its place is switched on and not held | "(name) joins your flow as step (n)", with n from `joinPosition` | Today's body: "When the steps above can't take a dictation, your audio goes to (name) (host). Their terms apply." and its two variants | As today |

| The first body | Words |
|---|---|
| A cloud service | "When you dictate, your audio goes to (name) (host). Their terms apply." |
| The paired server or a server on the user's own network | "When you dictate, your audio goes to (name) (host), your own server." |
| Google Gemini | "When you dictate, your audio goes to (name) (host) with your own Google key. Their terms apply." |

Amended 2026-12-10: the first body follows who gets the audio, not the list position. The Advanced sheet shows it when the new step will be the first active step of the flow, which includes a step placed behind steps that are all switched off or held, and the number still comes from `joinPosition`. A step placed behind an active step keeps today's body, also when that step cannot run right now (a missing key), because it can run again without a new consent. Reason: a sheet that calls a service a backup while it receives every dictation understates what the person agrees to. Decided on 2026-12-10 (the owner delegated the decision).

The simple sheet also shows up to three more lines. The Advanced sheet keeps today's.

| Line | Shown | Words |
|---|---|---|
| The data use chip | as today, from `DataUse.chip` | Today's words, with one simple variant. A service that passes audio on to other companies (OpenRouter today) reads "Depends on the model you pick" in Advanced. On the simple sheet the app picks the model, so the chip reads new `use_chip_passes_on` "%1$s passes what you send to the company that runs the model. That company's terms apply too." |
| Private sessions | Google Gemini only, as today | One of two simple lines, chosen by the same `addedSkipInPrivate` call that `useFirst` makes. New `speech_use_private_skip` "Private sessions are not sent to this service. You can change that in Advanced, Speech flow." when the step will sit out private sessions. New `speech_use_private_use` "Private sessions are sent to this service. You can change that in Advanced, Speech flow." when a step that is already in the flow allows them |
| What is switched off | only when the choice switches something off | New `speech_use_switches_off` "BabbleScribe will stop using %1$s for speech. You can turn it back on in Advanced, Speech flow." with the names from `SpeechFlows.switchedOffBy`. The chosen connection is never named. It is the one sentence for this: the "Use only this phone?" dialog shows the same string |

### Nothing is saved before the confirm

Until "Use for dictation" the chosen service, its key or the setup code live in memory only. "Not now", Back and a swipe write nothing. The confirm then runs in this order:

1.  **Check the two privacy switches again, at the tap.** The voice keyboard can turn On this phone only on while a sheet is open. With it on, the confirm writes nothing and shows reused `share_sheet_block_phone_only` "On this phone only is on". With Phone and my server only on, a cloud service is refused the same way, with the words of `speech_cloud_off_line`. This holds for all three ways into the confirm: a new key, a saved service and a server.
2.  **Remember, in memory, what the tap is about to replace:** the stored record of that id and its stored key or token, if any.
3.  **Write the connection and its key.** A new service: `Connections.save` with a record built from the preset. Its address is the preset's. Its name is the preset's title, made unique with `uniqueName` as the editor does today (`ProvidersScreen.kt:206`), because `save` refuses a name that another connection holds. A saved service that is given a new key: `Connections.save` with its stored record unchanged and the new key. A new pairing: `Connections.pairServer`. A saved service that keeps its key, and a server that is already paired, skip this step.
4.  **`SpeechFlows.useFirst`.**
5.  **If step 3 or step 4 throws, put step 3 back.** A connection that did not exist before is removed with its key by a new `Connections.discard`. A cloud service that existed gets its previous key written back, through `Connections.save` so the mirror follows, or its key slot cleared when it had none. A paired server that existed gets its remembered record and its remembered token written back together, also by `Connections.discard`. An old token is never written onto a new address. The sheet stays open with reused `flowscr_err_add` "Could not add it".
6.  **Only after step 4 has returned:** store `speech_choice` through a new `FirstRun.finish(prefs, choice)`, which also removes `speech_choice_pending`. Clear the clipboard if it still holds the pasted key (`SensitiveClip.clearIfUnchanged`). End the browser panel session (`BrowserPanel.endSession`).

The writes are not one transaction. Step 5 and the checked mode of `useFirst` are what keep the promise: success is decided by what is stored, and "Could not add it" is never shown for a service that is in fact first.

**`Connections.discard`** is internal and undoes only what this tap wrote.

```kotlin
internal fun discard(c: Context, written: Connection, writtenKey: String, before: Connection? = null, beforeKey: String = ""): Boolean
```

*   It acts only when the stored record equals `written` and the key slot holds `writtenKey` or nothing. A connection that this tap did not write is never touched.
*   **With no `before`, it deletes.** It refuses when a step of the speech, polishing or speaker flow, the writing choice or the legacy mirror (`selected_speech_profile`) names the id. It clears the key slot first and removes the record second.
*   **With `before`, the remembered record and token of the paired server, it puts both back.** It clears the key slot first, writes the remembered record second and its token third. It does not go through `Connections.save`, which validates and would refuse a record that was not usable: the code dialog shows only for such a record.
*   A death between two of these writes leaves a record with no key, which Connections shows and can delete. It never leaves a key that no screen can remove, or a token on an address it was not given for.
*   It works for the paired server, whose id the usage rule always counts as in use (`connectionUsage`), because it reads the stores itself. It validates no flow.

**What the undo cannot put back.** When a setup code gives the paired server a new address, step 3 holds every step of the server in the three flows and clears the writing choice, as any change of address does (`Connections.kt:312-323`), and `pairServer` gives the server's first speech step the model and the language of the code. A failed confirm leaves these as they are. Each is on the safe side: a held step gets nothing until the user agrees again.

**Step 4 can refuse a flow that every other edit accepted.** `save` checks the model, the language and the key of the first active step only, and the step sheet does not run a service's own model check (`StepSheet.kt:93-100`). A stored step that was never first can therefore fail only when it is moved first. `useFirst` then throws `StepNotReady`, and the sheet adds reused `flow_reason_setup` "%1$s needs setup" under "Could not add it". The model is changed in Advanced, Speech flow.

**What is stored if the app dies in the middle.**

| The app dies | Stored | What the user finds |
|---|---|---|
| before step 3 | nothing | the state before the tap |
| inside step 3, after the record and before the key | a new service with no key | the list offers it and asks for the key again |
| between steps 3 and 4 | the service and its key, and no step for it | table row 24: the old card stays marked, and the list offers the service with no key asked |
| inside step 4 | the old flow or the new one, never a mix | one commit |
| after step 4 | the service is first. `speech_choice` may be missing, which no reader of the function notices. The clipboard may still hold the pasted key | the choice took effect. The browser panel session ends by its own 15 minute limit |

In first run, a death after step 3 means the next launch opens Home and not the chooser, because `FirstRun.needed` is false once a speech service is saved (`FirstRun.kt:76-77`). The Speech page then shows the state as it is.

### The backup line and its action

Shown under the status row of a marked cloud or server card.

| When | `backupAction` | Shows | A tap |
|---|---|---|---|
| `phoneBackup` is true | `NONE` | "If (name) cannot answer, this phone takes over." | none |
| `phoneBackup` is false, `status` is `READY`, `phoneReady` is true, the phone engine can run here, and no This phone step is stored ahead of the marked step | `ADD` | "Add this phone as a backup" | `SpeechFlows.usePhone` |
| Otherwise | `NONE` | nothing | none |

*   **Only when it is one tap.** The action needs `phoneReady`: a phone model is ready. While none is ready nothing is offered. The phone becomes the backup by itself once a model is chosen in Models, where choosing one calls `usePhone` (`ModelsScreen.kt:145-153`).
*   **Only when it can work.** `usePhone` saves through `SpeechFlows.save`, which throws while the first active step has no valid key (`SpeechFlow.kt:203-205`), so the status must be `READY`. It also never moves a phone step, so a switched off phone step stored ahead of the service would end up first. That shape only comes from Speech flow, and the action is not offered there.
*   **A failed tap is caught.** `save` can still refuse the flow, for example one that holds a step whose connection is gone. The page then shows reused `flowscr_err_add` "Could not add it". Models makes the same call with no guard today (`ModelsScreen.kt:151`), and S3b guards it there too, because a tap handler must not throw.

**A known effect.** With a backup, the first step gets the short deadline of ADR-0002: connect in 5 s for a cloud service or 2.5 s for a server, then 8 s plus 0.5 s for each second of audio (`FlowExecutor.kt:177-178`, `371-374`). Alone it has 190 s. A slow start moves to the phone sooner.

--------------------------------------------------------------------------------

## Screens

Every string below is either **reused**, with its key and its English text today, or **new**, with the key it gets. Three lists at the end of this part give the new, the rewritten and the deleted strings.

### The Settings board

```text
Settings
  Privacy
    [switch] On this phone only
             Keep your voice and words on this phone
             Learn more
  From voice to words
    Speech      Parakeet 110M · on this phone · Detect automatically
    Polishing   Polishing is off
    Typing      Voice keyboard off, floating mic off

    More
    Advanced    Speech and polishing order, services, models and writing
```

*   **Order:** `SettingsBoard.steps` becomes `[speech, polishing, typing, more, advanced]` (`SettingsScreen.kt:227`). Writing leaves the board.
*   **Two groups.** Speech, Polishing and Typing stay under "From voice to words" (`settings_board_title`). More and Advanced sit in a second group with no heading.
*   **The privacy switch** and its Learn more are unchanged (`SettingsScreen.kt:199-208`).
*   **Advanced** has its own badge, the neutral tone with the `Tune` icon, because one icon per row is tested (`SettingsFinishedLookTest.kt:62`). It has no status line. Its line is one fixed helper.

| Row | Title | Line |
|---|---|---|
| Speech | reused `routes_title_speech` "Speech" | The Speech line below, then " · " and the languages, joined as today (`SettingsScreen.kt:154`) |
| Polishing | reused `routes_title_polishing` "Polishing" | Unchanged: "Polishing is off", the style summary, or "Paused while On this phone only is on" |
| Typing | reused `routes_title_typing` "Typing" | Unchanged |
| More | reused `routes_title_more` "More" | none, as today |
| Advanced | reused `settings_more_advanced_title` "Advanced" | new `settings_board_advanced_helper` "Speech and polishing order, services, models and writing" |

| State from the function | The Speech line |
|---|---|
| On my phone, `READY` | reused `settings_speech_on_phone` "%1$s · on this phone" with the model's name |
| On my phone, `READY`, On this phone only on | reused `settings_speech_on_phone_only` "%1$s · on this phone only" |
| On my phone, `NEEDS_MODEL`, no model chosen | reused `settings_speech_model_none` "No model chosen yet" |
| On my phone, `NEEDS_MODEL`, a model chosen that is not on the phone | The model's name, then " · " and reused `phone_status_needs_model` "Download needed" |
| On my phone, `PHONE_UNSUPPORTED` | reused `phone_speech_unsupported_short` "Not supported on this device" |
| My cloud key, `READY` | reused `settings_speech_choice_cloud` "My cloud key", then " · " and the service's name |
| My GPU server, `READY` | reused `settings_speech_choice_server` "My GPU server" |
| My cloud key or My GPU server, `NEEDS_KEY` | reused `flow_reason_setup` "%1$s needs setup" with the name |
| Mixed | The title of the mixed row, below. When `status` is not `READY`, the problem words of this table for the first step follow it |
| `NEEDS_OK` | reused `settings_speech_choice_needs_ok` "Needs your OK" |
| `NOTHING_RUNS` | reused `settings_writing_not_set` "Not set up" |

### The Speech page

One question, the three cards as a check list, then the rows that depend on the state, then Languages. The page takes the notes list as an argument, so the status row can say what the last dictation met.

**Phone ready** (table rows 2, 2b, 19a, 20, 24, 25a):

```text
Speech
  How should BabbleScribe hear you?

  [x] On my phone
      Your audio stays on this phone. Works offline after one download of about 100 MB.
      Models on this phone                                  >
      Parakeet 110M · on this phone
  [ ] My cloud key
      Use your own OpenAI, Groq or similar key. Your audio goes to that company, under its terms.
  [ ] My GPU server
      Pair a GPU server with a setup code. Your audio goes to that server.

  Languages                                                 >
  Detect automatically
```

| Part | String |
|---|---|
| The question, a heading | reused `first_run_title` "How should BabbleScribe hear you?" |
| Card titles | reused `settings_speech_choice_phone` "On my phone", `settings_speech_choice_cloud` "My cloud key", `settings_speech_choice_server` "My GPU server" |
| Card lines, the same as in first run | reused `first_run_phone_line` "Your audio stays on this phone. Works offline after one download of about %1$d MB.", `first_run_cloud_line` "Use your own OpenAI, Groq or similar key. Your audio goes to that company, under its terms.", `first_run_server_line` "Pair a GPU server with a setup code. Your audio goes to that server." |
| Languages row | reused `settings_speech_languages_title` "Languages", with "Detect automatically" (`settings_speech_languages_auto`) or the chosen languages. It opens the existing dialog, unchanged |

The other states change only the block under the question. Each sketch shows the lines that differ, and the table after it gives the strings.

```text
Phone needs a model                                    rows 1, 3a, 25b
  [x] On my phone
      Your audio stays on this phone. Works offline after one download of about 100 MB.
      Models on this phone                                  >
      (!) No model chosen yet

Phone needs a download                                 row 3b
      Models on this phone                                  >
      (!) Parakeet 110M · Download needed

Cloud with backup                                      rows 4, 19c, 23, 26, 28, 31b
  [x] My cloud key
      Use your own OpenAI, Groq or similar key. Your audio goes to that company, under its terms.
      OpenRouter                                       Change
      Ready
      If OpenRouter cannot answer, this phone takes over.

Cloud alone                                            rows 5, 6, 6b, 27b, 29, 31a
  [x] My cloud key
      Use your own OpenAI, Groq or similar key. Your audio goes to that company, under its terms.
      OpenRouter                                       Change
      Ready
      [Add this phone as a backup]                     row 6b only

Server with backup                                     rows 7, 15b
  [x] My GPU server
      Pair a GPU server with a setup code. Your audio goes to that server.
      Paired · Whisper large v3                             >
      Ready
      If My GPU server cannot answer, this phone takes over.

Server alone                                           rows 7b, 8, 8b, 15a, 29b
  [x] My GPU server
      Pair a GPU server with a setup code. Your audio goes to that server.
      Paired · Whisper large v3                             >
      Ready
      [Add this phone as a backup]                     row 8b only

Mixed                                                  rows 9a to 12, 17, 18, 30
  [ ] On my phone
  [ ] My cloud key
  [ ] My GPU server
  OpenRouter and 2 more                                     >
  Flow · OpenRouter, then Groq, then this phone

Nothing runs                                           rows 16, 19b, 21b, 22
  How should BabbleScribe hear you?
  (!) Nothing can take a dictation right now. Choose one of these.
  [ ] On my phone
  [ ] My cloud key
  [ ] My GPU server

Held, added under the cards                            rows 20, 21a
  Needs your OK                                             >
  Waiting for your OK: OpenRouter

Locked by On this phone only                           rows 13a, 13b
  [x] On my phone
  [ ] My cloud key                                     unavailable
      Your voice and words stay on this phone
  [ ] My GPU server                                    unavailable
      Your voice and words stay on this phone

Cloud off                                              rows 14 to 17
  [ ] My cloud key                                     unavailable
      Off while Phone and my server only is on. Change it in Advanced.

Phone unsupported                                      rows 27a, 27b
  [x] On my phone                                      unavailable
      Phone models are not supported on this device. Use a cloud connection or your own server.

Private sessions, from S5                              rows 31a, 31b
      Google Gemini                                    Change
      Ready
      Private sessions are not sent to this service. You can change that in Advanced, Speech flow.
```

| Page state | Table rows | What the page shows |
|---|---|---|
| **Phone needs a model** | 1, 3a, 25b | On my phone is marked. Its status row reads "Models on this phone" over "No model chosen yet" (reused `settings_speech_model_none`), drawn as a problem. It opens Models |
| **Phone needs a download** | 3b | The same row, over the model's name (`firstName`) with reused `phone_status_needs_model` "Download needed". While that model downloads, the page reads the download's progress and shows reused `phone_model_downloading` "Downloading %1$d%%" in its place |
| **Phone unsupported** | 27a, 27b | On a device where `phoneSupported` is false, On my phone is drawn as unavailable, marked or not, and a tap does nothing. Its line is reused `phone_speech_unsupported` "Phone models are not supported on this device. Use a cloud connection or your own server." It has no status row |
| **Cloud with backup** | 4, 19c, 23, 26, 28, 31b | My cloud key is marked. Status row: the service's name over its status words. From S5 it carries "Change" (reused `tt_change`). Under it: new `speech_backup_line` "If %1$s cannot answer, this phone takes over." |
| **Cloud alone** | 5, 6, 6b, 27b, 29, 31a | The same, without the sentence. Where `backupAction` is `ADD`, which is row 6b, the button new `speech_backup_add` "Add this phone as a backup" shows in its place. A tap that fails shows reused `flowscr_err_add` "Could not add it" under it |
| **Server with backup** | 7, 15b | My GPU server is marked. Status row: reused `settings_more_server_paired` "Paired · %1$s" with the friendly name of the model of `first`, or of the server's default model when the step names none, over its status words. It opens My GPU server. Under it: the backup sentence |
| **Server alone** | 7b, 8, 8b, 15a, 29b | The same, without the sentence. Where `backupAction` is `ADD`, which is row 8b, the button shows in its place, and a tap that fails shows "Could not add it" under it, as under a marked cloud service |
| **Mixed** | 9a, 9b, 10, 11, 12, 17, 18, 30 | No card is marked. Under the cards, one row: the mixed title over the line of `flowSummary`, for example "Flow · OpenRouter, then Groq, then this phone". It opens Speech flow. When `status` is not `READY`, a problem line under the row gives the words of the board's Speech line for the first step. In row 12 that is "No model chosen yet" or the model's name with "Download needed" |
| **Nothing runs** | 16, 19b, 21b, 22 | No card is marked. Under the question, a problem line: new `speech_nothing_runs` "Nothing can take a dictation right now. Choose one of these." |
| **Held** | 20, 21a | Added to any state: a row titled reused `settings_speech_choice_needs_ok` "Needs your OK" over new `speech_held_line` "Waiting for your OK: %1$s" with `heldNames`. It opens Speech flow. In row 21a it is the only extra row |
| **Private sessions**, from S5 | 31a, 31b | Added under the status row of a marked service when `privateSkip` is true: the line `speech_use_private_skip`, which the confirm of S5 brings |
| **Locked** | 13a, 13b | Added to a phone state: My cloud key and My GPU server are unavailable, and each line is replaced by reused `po_stays` "Your voice and words stay on this phone" |
| **Cloud off** | 14, 15a, 15b, 16, 17 | Added to any state: My cloud key is unavailable, and its line is replaced by new `speech_cloud_off_line` "Off while Phone and my server only is on. Change it in Advanced." When On this phone only is also on, the locked line wins |

| Detail | Rule |
|---|---|
| The mixed title | E has one step: its name. More: reused `settings_speech_choice_more` "%1$s and %2$d more" with the first name and `more`. A phone step first reads reused `settings_speech_choice_phone` "On my phone" as its name |
| The mixed second line | `flowSummary` lists the stored steps that are on. With Phone and my server only on, it can list a cloud step that E leaves out. The title says what runs |
| Status words of a service or the server | `stepStatus` of `first`, which the page calls as the Speech flow screen does for a row: reused `flowscr_status_ready` "Ready", `flowscr_status_key_missing` "Key missing", `flowscr_status_needs_setup` "Needs setup", `flowscr_status_unreachable` "Unreachable last time", `flowscr_status_key_rejected` "Key rejected last time", `flowscr_status_used_up` "Allowance used up last time". From S8, "Needs setup" also shows when the last dictation met a setup problem at that step |
| Status row, phone | reused `settings_speech_models_title` "Models on this phone", over reused `settings_speech_on_phone` or, with On this phone only, `settings_speech_on_phone_only` |
| A marked card | A check icon. The card carries the selected state, so TalkBack says it is selected. A tap does nothing |
| An unavailable card | Drawn quiet, not a button, with its reason as the state TalkBack reads, as the first run phone card does today (`FirstRun.kt:228-232`) |
| "Use only this phone?" | Today's dialog, shown when `SpeechFlows.switchedOffBy` names at least one connection: reused `first_run_phone_only_title` "Use only this phone?" and `first_run_phone_only_confirm` "Use only this phone". Its body is the one sentence, `speech_use_switches_off`, in place of `first_run_phone_only_body`, which goes. Its confirm switches the named services off and deletes none. A choice that cannot be stored shows reused `l10n_fin_c_bk_save_change` "Could not save the change on this phone. Try again." |

**Gone from this page:** "Change how speech is recognised", "Models on this phone" as a standing row, "Speech flow" and "Speaker labels" (`SpeechSettingsScreen.kt:23-27`). The first is replaced by the cards. The others have their standing row on Advanced. "Speaker labels" leaves in S2. The other three leave in S3b, with the cards, the status row, the mixed row and the held notice that replace them.

### The guided cloud path

The same three screens serve the Speech page and first run. Only what happens after the confirm differs, and first run has one more row on the list.

**1. The service list.** A bottom sheet (`ChoiceListDialog`), titled reused `settings_speech_choice_cloud` "My cloud key". Swiping it away, Back or a tap outside only closes it.

```text
My cloud key
  (o) OpenRouter          the service in use, marked
  ( ) Groq                a saved service
  ( ) OpenAI
  ( ) ElevenLabs
  ( ) Sarvam
  ( ) Together
  ( ) Deepgram
  ( ) Google Gemini
  Another service or server                      first run only
```

| Rows, in this order | Listed when | A tap |
|---|---|---|
| Saved services, in saved order | The connection was made from one of the services to add, its address is still that service's own, and it can transcribe. "Its own" means the same origin as the preset (`connectionOrigin`), or for Deepgram one of Deepgram's own hosts over HTTPS, the hosts `KeyCheck` allows | The marked one: the key form, to give a new key. Another one with a stored key: straight to the confirm, so its key is not asked again. One with no stored key: the key form |
| Services to add, in the order of `CONNECTION_PRESETS` (`Connections.kt:131-186`) | The preset can transcribe, is not local, has a fixed address and a default speech model, and no saved service above was made from it | The key form for a new connection |
| "Another service or server" (new `speech_other_service`), in first run only | always | It does what the cloud card does today: it notes the choice as pending, opens Connections and leaves first run. See "The cloud and server paths return by themselves". In Settings the list has no such row, because Advanced is there |

*   **A saved service is used as it is stored.** The form and the confirm take its record unchanged: its id, name, address and switches. Only the key can change, and the confirm names the host of the stored address. So a Deepgram connection on a regional host keeps that host, nothing is held and the writing choice stays.
*   **Every other saved connection stays in Advanced:** one on a custom address, one on the user's own network, one with no preset. A key form built from a preset must never be shown for it.
*   **A row is marked** only when the My cloud key card is marked and its service is on this list.
*   **Today that gives eight services to add:** OpenRouter, Groq, OpenAI, ElevenLabs, Sarvam, Together, Deepgram, Google Gemini. Ollama, the local Whisper server, "My GPU / compatible speech server" and the three custom presets stay off this list. They are added in Advanced, Connections, which the last row of the list opens in first run. So is a second account of a service that is already saved.

**2. The key form.** A full screen form titled with the service's name.

*   **In S5 and S6** it is today's connection editor in a mode for this path: its button reads reused `l10n_su_g_continue` "Continue", nothing is saved, and Name and Base URL are shown and cannot be edited. An edited address would hold the connection's steps and clear the writing choice on save (`Connections.kt:316-323`), and the undo could not put that back.
*   **From S7** it shows only this:

```text
OpenRouter
  Use an OpenRouter key. OpenRouter runs many models, and their prices differ a lot.

  API key  [..............................]  (show)
  [Get a key from OpenRouter]
  [Paste key]
  [Sign in with OpenRouter]
  Pasted sk-or-…a1f3
  Key works

  [Continue]
```

| Part | String |
|---|---|
| The note under the title | The preset's note, through `PresetNotes.text`, shown only when it uses no word that stays behind Advanced. S7 rewords the two notes that do (see Rewritten strings). The eight notes are listed under First run |
| Key field, masked, password keyboard, show toggle | reused `prv_api_key` "API key" |
| Buttons | reused `get_key_from` "Get a key from %1$s", `paste_key` "Paste key", `sign_in_with_openrouter` "Sign in with OpenRouter" (OpenRouter only, where the build offers it) |
| Lines, a fixed list | reused `paste_key_pasted` "Pasted %1$s", `paste_key_check_anyway` "Check anyway", `paste_key_empty` "The clipboard has no key to paste.", `key_shape_looks_like` "This looks like a %1$s key", `key_shape_mismatch` "This does not look like a %1$s key", `paste_key_nothing_sent` "Nothing was sent. Tap Check anyway to check it.", `paste_key_other_address` "The address is not the one %1$s uses, so the key was not checked. Tap Check anyway to check it.", `prv_connecting` "Connecting…", `key_check_works` "Key works", `key_check_rejected` (rewritten in S7), `key_check_could_not` "Could not check the key", `key_check_phone_only` "Not checked: On this phone only is on", `paste_key_again` "Paste your key again. Android closed BabbleScribe while you were away, and keys are never kept for that.", `sign_in_again` "Sign in again. Android closed BabbleScribe while you were away, and nothing from sign in is kept for that.", `sign_in_failed` "Sign in did not finish. You can paste a key instead." |
| The one button | reused `l10n_su_g_continue` "Continue". It writes nothing. It hands the connection, the key and the stamp of the pasted clipboard item to the confirm, in memory |

*   **Continue is enabled** when the key field is not blank and no key check is running. A rejected key does not disable it: the check is advice, as it is beside Save today. A service with no key check (Sarvam) enables it as soon as a key is there. The confirm then validates through `Connections.save`.
*   **Not on this form:** Name, Base URL, Test connection, the sample test and its model field, Advanced network settings, the intro paragraph and Learn more. The rules that protect the key are under Privacy.
*   **A key check shows its headline only.** The editor adds the service's own words in brackets after the headline (`keyCheckLine`, `ProvidersScreen.kt:577-578`), and those words can be an English sentence of `KeyCheck`, such as "Could not reach the provider." On this form the result is the headline alone, and a check that throws shows `key_check_could_not`, never the text of the exception. So every line the form can show is in the fixed list above, and `GuidedWordsTest` scans that list. The separate task that moves the detail sentences of the key check into resources may add the detail back later, if the sentences pass the word rule.

**3. The confirm.** A centred dialog, like every consent screen (`EditorialDialog`).

```text
Use OpenRouter for dictation?

When you dictate, your audio goes to OpenRouter (openrouter.ai). Their terms apply.
[ OpenRouter passes what you send to the company that runs the model. That company's terms apply too. ]
BabbleScribe will stop using Groq for speech. You can turn it back on in Advanced, Speech flow.

                                        Not now    Use for dictation
```

| Part | String |
|---|---|
| Title | new `speech_use_title` "Use %1$s for dictation?" |
| Body and the three lines under it | see "The consent words" |
| Buttons | new `speech_use_confirm` "Use for dictation", reused `flowscr_join_dismiss_not_now` "Not now" |
| On a refusal or a failed save | reused `share_sheet_block_phone_only`, `speech_cloud_off_line`, `flowscr_err_add` "Could not add it" and `flow_reason_setup`, as "Nothing is saved before the confirm" says |

"Not now" closes the whole path and returns to where it started. Nothing was written, and the key is dropped from memory.

**What the path keeps, and where.** `MainActivity` sets no `configChanges`, so a rotation builds the screens again.

| What | Kept in | After a rotation, or when Android closes the app |
|---|---|---|
| The stage (list, key form or confirm), the preset's title or the connection's id, the id of the form | saved state | restored |
| The key, the stamp of the pasted clipboard item, the previous key or token remembered in step 2 of the confirm, a setup code | memory only | gone |

*   **A confirm that comes back without its key returns to the key form,** which shows the `paste_key_again` line. A blank key is never saved. A saved service that keeps its key needs none and stays on the confirm. A server confirm that comes back without its code returns to the code dialog. A server that is already paired needs no code and stays on the confirm, as a saved service that keeps its key does.
*   **Every way out ends the setup:** "Not now", Back, a swipe, a tap outside, a move to another screen through an outside intent, and the path leaving the screen for any reason other than a rotation. Each calls `BrowserPanel.endSession`, which takes "Use as connection key" out of the text menu, and drops the key, the previous key and the code. Today only Save and closing the editor do that (`ProvidersScreen.kt:407`, `:455-457`).
*   **Sign in that returns after a rotation, while the app is still alive:** the key arrives in the restored form, because the form's id is saved state and the inbox hands the key to the form with that id (`ProvidersScreen.kt:237`, `:352-355`).
*   **Sign in that returns after Android closed the app:** the form shows the `sign_in_again` line and nothing was stored.

### The guided server path

| Step | Shows | String |
|---|---|---|
| 1, only when no server is paired | A dialog with one hidden field and one text button under it | reused `l10n_srv_paste_title` "Private setup code", `l10n_srv_paste_hidden` "The code is hidden as you paste it.", `l10n_srv_paste_field` "Paste complete setup JSON", `l10n_srv_import_code` "Import code". A bad code: reused `l10n_srv_invalid_code` "Invalid setup code. Copy the whole code again." A code with a plain HTTP address in the Play build: new `server_code_https_only` "This version of BabbleScribe connects over HTTPS only. Use a setup code with an https:// address." The text button: new `server_code_by_hand` "Enter the address by hand" |
| 2 | The confirm above, with the server's name and host and the own server body | "Use My GPU server for dictation?" |

*   **"Import code" reads the code into memory** (`ServerConfig.fromJson`) and saves nothing. The address, the token, the model and the language all come from the code. The name is "My GPU server", as on the My GPU server screen.
*   **The two switches of `pairServer` are set as that screen sets them.** Plain HTTP is allowed only when the code asks for it and the build allows it (`Distribution.allowPlainHttp && cfg.allowHttp`, `ServerScreen.kt:155`). A server with no token is never accepted on this path (`allowNoKey` stays false).
*   **The HTTPS line is a resource here.** Today the dialog shows `Distribution.HTTPS_ONLY`, an English constant, for that refusal (`ServerScreen.kt:163`). The guided dialog shows `server_code_https_only` in its place. `ServerScreen.kt` is not touched.
*   **Paired means usable.** A server counts as paired when its record exists and is valid with its stored token, the same check as "can run". Then the card goes straight to the confirm, with no setup code in memory: `useFirst` gets a blank model and "auto", so a new step uses the server's default model, and a step the server already has keeps its own. In every other case the code dialog shows, as with no server. The paired server is never in a backup, so a restore brings none.
*   **Pairing by a typed address and token stays reachable.** Under the code field there is one text button, "Enter the address by hand". In Settings it opens the existing My GPU server screen, which pairs from a typed address and token as today (`ServerScreen.kt:196-204`). In first run it does what the server card does today: it opens that screen, and setup goes on at the Polishing stage once the server is saved. See "The cloud and server paths return by themselves". It is a way out of the path like any other, so a code that was pasted is dropped from memory. Nothing that works in first run today is lost.
*   **A field that was revealed is hidden again when the app goes to the background,** as on the key form.
*   Where Android asks for it, the confirm first asks for access to the local network, as the My GPU server screen does on Save (`ServerScreen.kt:138-144`).

### The Polishing page

One page. The body of today's Polishing style screen (`PolishStyleContent`, `PolishStyleScreen.kt:157-215`) moves onto it. The first sketch shows every part in order, in the state "on, and Light polish has nowhere to run, case b".

```text
Polishing
  [switch on] Polish my dictation
              Turn off to keep your words as you said them

  Polishing style
    Remove fillers only
      Takes out hesitation sounds such as um and uh. Every other word stays as recognised. Runs on this phone.
    Light polish                                  Default  [x]
      Punctuation, capitals and fewer fillers. Keeps your wording.
    Polished
      Smoother sentences and grammar. Keeps your meaning and facts.
    Custom
      Your own instructions, such as make it bullet points. Results are checked less strictly.

  Light polish has nowhere to run yet, so your words are kept as you said them.
  [Polish with OpenRouter]

  Try it on a sample
  Learn more
```

| # | Part, top to bottom | Shown | String |
|---|---|---|---|
| 1 | The switch | always | reused `settings_polishing_switch_title` "Polish my dictation", with `polishing_switch_summary` "Turn off to keep your words as you said them" or `polishing_switch_summary_off` "Off. Your words are kept as you said them." |
| 2 | Held notice, a row that opens Polishing flow | a step that is switched on is held | reused `settings_polishing_held` "A polishing connection changed its address. Open the Polishing flow and tap the step to confirm it." The row is the way there |
| 3 | The four styles | always | heading reused `l10n_set_style_title` "Polishing style". Names reused `l10n_fin_c_style_fillers` "Remove fillers only", `l10n_fin_c_style_light` "Light polish", `l10n_fin_c_style_polished` "Polished", `l10n_fin_c_style_custom` "Custom". Descriptions reused `lo_style_desc_fillers`, `lo_style_desc_light`, `lo_style_desc_polished`, `lo_style_desc_custom`, with no line limit. Also reused: `l10n_set_style_default` "Default" and `l10n_set_style_selected` "Selected" |
| 4 | The Custom editor | Custom is chosen | unchanged (`PolishStyleScreen.kt:188-212`) |
| 5 | Status lines | when true | reused `lo_paired_no_polished` "Your GPU server does not have Polished yet. It uses Light polish until it is updated.", `lo_paired_no_custom` "Your GPU server cannot follow a custom style yet. Your original words are kept until it is updated.", `polish_style_phone_light_only` "On this phone, %1$s only polishes as Light, so %2$s runs as Light.", `lo_custom_attention` "Your custom style needs attention", and `settings_polishing_paused` "Paused while On this phone only is on". `polish_style_phone_custom_light` is rewritten, and shows only when no later step can run Custom: with a service behind the phone step, the phone refuses Custom and the service runs it (`PolishExecutor.kt:241-242`). While the model a This phone step names is downloading or being checked, the progress line follows that model: its name with reused `phone_model_downloading` "Downloading %1$d%%" or `phone_model_checking` "Checking". In first run that is the model the dialog was handed. It cannot be found with `LocalPhoneModel.choose` alone, which honours a step's own model only once that model is installed, so on a phone that can run both models it answers the larger one while the smaller one downloads. With no download running, the line names the model `LocalPhoneModel.choose` picks, the one the dialog offers, with reused `phone_status_needs_model` "Download needed" when it is not on the phone |
| 6 | The hint and the one action | see below | hint: `lo_style_needs_connection`, rewritten |
| 7 | The Remove fillers only note | that style is chosen | reused `lo_style_fillers_on_phone` "With Remove fillers only, dictation sends nothing, so it needs no polishing connection. Suggest title, Fix punctuation and Polish send the note only when you tap them, to the connection they name." |
| 8 | Try it on a sample | always | `SamplePanel`, with its two refusals mapped, see below |
| 9 | Learn more | always | reused `settings_polishing_learn_more`, the paragraph that begins "Only the transcript goes to the connections in your polishing flow, in the order you set" |

The states, each with the lines that differ:

```text
Off                                   the stored style stays marked, no hint
  [switch off] Polish my dictation
               Off. Your words are kept as you said them.

On and running                        no hint
  [switch on]  Polish my dictation
               Turn off to keep your words as you said them

Nowhere to run, case a as a standing hint, and case c
  Light polish has nowhere to run yet, so your words are kept as you said them.
  [Polish on this phone]

Nowhere to run, case b
  Light polish has nowhere to run yet, so your words are kept as you said them.
  [Polish with OpenRouter]

Nowhere to run, case d
  Custom has nowhere to run yet, so your words are kept as you said them.
  [Open Polishing flow]

Declined, after the switch was tapped  the switch is off and the hint stays
  [switch off] Polish my dictation
               Off. Your words are kept as you said them.
  Light polish has nowhere to run yet, so your words are kept as you said them.
  [Polish with OpenRouter]

Held                                  a row under the switch
  A polishing connection changed its address. Open the Polishing flow and tap the step to confirm it.    >

Remove fillers only                   no hint, one note under the styles
  With Remove fillers only, dictation sends nothing, so it needs no polishing connection. Suggest title,
  Fix punctuation and Polish send the note only when you tap them, to the connection they name.

Paused by On this phone only          a status line
  Paused while On this phone only is on

The phone model is still downloading  a status line
  Gemma 4 E2B · Downloading 42%
```

**Gone from this page:** the "Polishing style" row and the standing "Polishing flow" row (`PolishingSettingsScreen.kt:47-53`), both in S4. The notice "Polishing is off. Turn on Polish my dictation in Settings, Polishing to use a style." is not shown as a status, because the switch is on the same page.

**The sample panel says nothing twice.** Its plan still answers with that same sentence while the switch is off, and with the hint sentence when no step can run the style (`PolishSample.plan`, which S4 does not touch). The page maps the two: for the first it shows reused `settings_polishing_off` "Polishing is off", and for the second it shows nothing, because the hint above already says it. In both, Try it stays off.

**When a style has nowhere to run.** The style is not Remove fillers only, and the polishing flow has no step that is switched on, not held and able to run it. Light polish and Polished can run on any such step. On a phone model that only does Light, Polished runs as Light, and the existing line says so. Custom cannot run on a This phone step, where the run refuses and keeps the original words (`AutomaticCleanup.kt:496`), so for Custom only a service or the server counts. A This phone step whose model is downloading or being checked counts as somewhere to run: the page shows its progress line and no hint, and offers no second download. The step's own model is the one that counts, not the one `LocalPhoneModel.choose` would pick.

**With On this phone only on,** only case a is offered, because case b sends words to a service and case c may start a download. When case a does not apply, the page shows `settings_polishing_paused` in place of the hint, and the switch stays as it was.

**The hint and the action show** when a style has nowhere to run and either the switch is on, or the user just tried to turn it on and declined. The action is the first that applies:

| Case | Applies when | The user sees | The tap | What is stored |
|---|---|---|---|---|
| a | Light polish or Polished, and a polishing model is already on this phone | When the switch started it: nothing to tap. As a standing hint: the button reused `phone_dialog_title` "Polish on this phone" | The step is added with no dialog | `PolishFlows.addPhone(c, modelId, enable = true)` (`PolishFlow.kt:150-154`). No prompt, because nothing leaves the phone |
| b | The first step of the speech E is a service or the server that can also polish, a default text model is known or it is the paired server, and neither privacy switch forbids it | button new `polish_with` "Polish with %1$s" | opens the consent sheet `AddToPolishFlowDialog` (`PolishFlowScreen.kt:312-340`) in its simple look, with `defaultModel(connection, Task.POLISH)` | On "Use for polishing": `PolishFlows.addToFlow`, then `PolishFlows.setEnabled(c, true)` when the switch started it. On "Not now": nothing |
| c | Light polish or Polished, and this phone can run a polishing model | button reused `phone_dialog_title` "Polish on this phone" | opens the existing `AddPhoneStepDialog` (`PhoneModelUi.kt:145-177`) | On its confirm: `PolishFlows.addPhone(c, modelId, enable = true)`, and the download starts when the dialog said so. On Cancel: nothing |
| d | Otherwise | button reused `polish_style_open_flow` "Open Polishing flow" | opens Polishing flow | nothing |

| The switch is tapped | Result |
|---|---|
| Off | `setPolishing(c, false)`, as today |
| On, and the style has somewhere to run | `setPolishing(c, true)`, as today (`PolishFlowScreen.kt:42-50`) |
| On, and the style has nowhere to run | The action above runs at once. Case a turns the switch on. In cases b and c it turns on when the user confirms. If the user declines, and in case d, it stays off and the hint with its button stays |
| A style is chosen while the switch is on, and it has nowhere to run | The style is stored, as today. The hint and its button show. Nothing else is written until the button is tapped |
| The page opens in that state | The hint and its button show. Opening a page never writes |

So the switch keeps today's rule, never on with nothing to run, but it no longer answers with a bare refusal.

**The simple look of the consent sheet.** On this page the sheet uses simple words. The Advanced screen keeps today's title and buttons.

| Part | Simple page | Advanced, as today |
|---|---|---|
| Title | new `polish_use_title` "Use %1$s for polishing?" | `polishscr_join_title` "%1$s joins your polishing flow as step %2$d" |
| Body | reused `polishscr_consent_first` "When polishing runs, your words go to %1$s (%2$s). Their terms apply." | that sentence, or the "steps above" one |
| Chip | `DataUse.chip`, with the simple variant `use_chip_passes_on` | `DataUse.chip` |
| Buttons | new `polish_use_confirm` "Use for polishing", reused `flowscr_join_dismiss_not_now` "Not now" | "Add to flow", and "Save without adding" or "Not now" |

**Three details the code forces.**

*   `AddToPolishFlowDialog` adds the step and does not turn polishing on (`PolishFlow.kt:141-147`), so case b turns it on after the tap.
*   The sheet calls one `onDone` for the confirm and for "Not now" (`PolishFlowScreen.kt:324-327`). S4 gives it a second callback that fires only on the confirm, and the simple look. That is the only change to `PolishFlowScreen.kt`.
*   The Polishing flow screen adds its own phone step without `addPhone` (`PolishFlowScreen.kt:251-257`). That is not changed.

### The Advanced page

A new route `advanced`: parent Settings, the bottom bar shown with Settings lit, title reused `settings_more_advanced_title` "Advanced", Back label new `routes_back_advanced` "advanced". Every row opens today's screen, unchanged.

| Group, a heading | Row | Summary line | Opens |
|---|---|---|---|
| reused `routes_title_speech` "Speech" | reused `settings_speech_flow_title` "Speech flow" | `flowSummary`, for example "Flow · OpenRouter, then this phone" | `flow` |
| | reused `settings_speech_models_title` "Models on this phone" | "Parakeet 110M · on this phone", "No model chosen yet", reused `settings_speech_not_in_use` "Not in use · %1$s handles speech", or, when nothing runs, reused `settings_writing_not_set` "Not set up" or `settings_speech_choice_needs_ok` "Needs your OK" | `models` |
| | reused `settings_speech_speakers_title` "Speaker labels" | `speakerFlowSummary`, for example "Speakers · Not set up yet" | `speaker-flow` |
| | switch reused `settings_more_speed_title` "Speed up on-phone processing" | reused `settings_more_speed_summary` | nothing. It writes `speed_on_phone`, as today |
| | switch reused `flowscr_phone_only_title` "Phone and my server only" | reused `flowscr_phone_only_body`, with today's two notes under it (`FlowScreen.kt:231-244`) | nothing. It calls `SpeechFlows.setCloudAllowed` |
| reused `routes_title_polishing` "Polishing" | reused `settings_polishing_flow_title` "Polishing flow" | `polishFlowSummary`, or reused `settings_polishing_flow_fillers` "Not used for dictation" | `polish-flow` |
| reused `routes_title_writing` "Writing" | reused `routes_title_writing` "Writing" | `writingSummary`, for example "Not set up" | `writing` |
| reused `settings_more_setup_title` "Connections and setup" | reused `settings_more_connections_title` "Connections" | reused `settings_more_connections_summary`, for example "On this phone · Polishing on" | `providers` |
| | reused `settings_more_server_title` "My GPU server" | "Paired · Whisper large v3" or "Not paired · use a private setup code" | `server` |
| | reused `settings_more_usage_title` "Usage" | reused `settings_more_usage_summary` "Calls, time and cost per connection · stays on this phone" | `usage` |
| | reused `routes_title_personal_voice` "Personal voice", only in builds that have it, as today | reused `personal_voice_summary` | `personal-voice` |

The Speech flow screen loses its switch and shows the state as one read only line where the switch was, with the three lines the Speaker labels screen already uses (`SpeakerFlowScreen.kt:103-107`). Two of them are rewritten to point at Advanced.

### The More page

```text
More
  Your data
    Save notes in history, Export notes, Delete all notes, Learn more
    Backup & restore
  Permissions & setup
  Appearance
    System   Light   Dark
  About
    BabbleScribe, Privacy, Privacy policy, Export diagnostics, Licences, Model licences
```

| Kept | Gone to Advanced |
|---|---|
| "Your data" with its history block and "Backup & restore". "Permissions & setup", now in a group with no heading. "Appearance". "About" | Usage (`MoreSettingsScreen.kt:34`), My GPU server and Personal voice (`:36-42`), Connections (`:46`), and the "Advanced" section with its one switch (`:54-57`) |

### New strings

Twenty five keys, each in all nine languages.

| # | Key | English | Slice |
|---|---|---|---|
| 1 | `flowscr_join_body_first` | When you dictate, your audio goes to %1$s (%2$s). Their terms apply. | S1 |
| 2 | `flowscr_join_body_first_private` | When you dictate, your audio goes to %1$s (%2$s), your own server. | S1 |
| 3 | `flowscr_join_body_first_gemini` | When you dictate, your audio goes to %1$s (%2$s) with your own Google key. Their terms apply. | S1 |
| 4 | `routes_back_advanced` | advanced | S2 |
| 5 | `settings_board_advanced_helper` | Speech and polishing order, services, models and writing | S2 |
| 6 | `speech_cloud_off_line` | Off while Phone and my server only is on. Change it in Advanced. | S3b |
| 7 | `speech_backup_line` | If %1$s cannot answer, this phone takes over. | S3b |
| 8 | `speech_backup_add` | Add this phone as a backup | S3b |
| 9 | `speech_held_line` | Waiting for your OK: %1$s | S3b |
| 10 | `speech_nothing_runs` | Nothing can take a dictation right now. Choose one of these. | S3b |
| 11 | `speech_use_switches_off` | BabbleScribe will stop using %1$s for speech. You can turn it back on in Advanced, Speech flow. | S3b |
| 12 | `polish_with` | Polish with %1$s | S4 |
| 13 | `polish_use_title` | Use %1$s for polishing? | S4 |
| 14 | `polish_use_confirm` | Use for polishing | S4 |
| 15 | `use_chip_passes_on` | %1$s passes what you send to the company that runs the model. That company's terms apply too. | S4 |
| 16 | `speech_use_title` | Use %1$s for dictation? | S5 |
| 17 | `speech_use_confirm` | Use for dictation | S5 |
| 18 | `speech_use_private_skip` | Private sessions are not sent to this service. You can change that in Advanced, Speech flow. | S5 |
| 19 | `speech_use_private_use` | Private sessions are sent to this service. You can change that in Advanced, Speech flow. | S5 |
| 20 | `speech_other_service` | Another service or server | S5 |
| 21 | `server_code_https_only` | This version of BabbleScribe connects over HTTPS only. Use a setup code with an https:// address. | S5 |
| 22 | `server_code_by_hand` | Enter the address by hand | S5 |
| 23 | `setup_polish_later` | You can turn polishing on later in Settings, Polishing. | S6 |
| 24 | `model_refused_notice` | %1$s did not accept the model BabbleScribe asked for. | S8 |
| 25 | `model_refused_use` | Use %1$s | S8 |

### Rewritten strings

Eleven keys. The key stays and the words change, in all nine languages.

| Key | Today | After | Slice |
|---|---|---|---|
| `speakerscr_gate_on` | "Phone and my server only is on, so cloud steps are skipped. Change it in the Speech flow." | "Phone and my server only is on, so cloud steps are skipped. Change it in Advanced." | S2 |
| `speakerscr_gate_off` | "Phone and my server only is off, so cloud steps may run. Change it in the Speech flow." | "Phone and my server only is off, so cloud steps may run. Change it in Advanced." | S2 |
| `personal_voice_sample_empty` | "Approve a sample of your voice in Settings, Personal voice, first." | "Approve a sample of your voice in Settings, Advanced, Personal voice, first." | S2 |
| `personal_voice_queued` | "Speech queued. Open Settings, Personal voice, to listen or export." | "Speech queued. Open Settings, Advanced, Personal voice, to listen or export." | S2 |
| `setup_polish_no_writing` | "... Set them up any time in Settings, Writing." | "... Set them up any time in Settings, Advanced, Writing." It is deleted in S6 | S2 |
| `lo_style_needs_connection` | "%1$s needs a polishing connection. Choose one in Polishing flow." | "%1$s has nowhere to run yet, so your words are kept as you said them." | S4 |
| `polish_style_phone_custom_light` | "On this phone, %1$s cannot follow custom instructions, so Custom runs as Light." | "On this phone, %1$s cannot follow custom instructions, so with Custom your original words are kept." | S4 |
| `l10n_su_g_pr_body` | "Read the sentence aloud. The words appear below. This practice is not saved and nothing leaves this phone." | "Say any short sentence. The words appear below. This practice is not saved and nothing leaves this phone." | S6 |
| `key_check_rejected` | "Key rejected by the provider" | "The service rejected this key" | S7 |
| `preset_note_openrouter` | "Use an OpenRouter key. Each step picks its own model; the model list is filtered to the task. Prices differ a lot." | "Use an OpenRouter key. OpenRouter runs many models, and their prices differ a lot." | S7 |
| `preset_note_openai` | "Use an OpenAI API key. whisper-1 and the gpt-4o transcribe models still work until OpenAI shuts them down on 2027-02-26; type one of them in the Model ID field to keep using it." | "Use an OpenAI API key. whisper-1 and the gpt-4o transcribe models still work until OpenAI shuts them down on 2027-02-26. To keep using one of them, choose it in Advanced, Speech flow." | S7 |

The three S7 rows are the strings on the key form that use a word that stays behind Advanced. S7 ships these words, or better ones that pass the same word rule.

One hint that is a Kotlin constant and not a resource also changes in S4: `StudioText.EDIT_STYLE_HINT` goes from "Edit your style in Settings › Polishing › Polishing style" to "Edit your style in Settings › Polishing" (`StudioTranscription.kt:133`).

### Deleted strings

Thirty keys go, each from all nine files. Each was checked to have no other use in the main source.

| Slice | Keys | Why |
|---|---|---|
| S3a | `settings_speech_choice_none`, `settings_speech_connection`, `home_step_pair_server`, `home_head_pair` | "Not chosen yet" is never true again. The board line no longer says "speech connection". Home's "Pair a GPU server" step folds into its "Choose a speech connection" step, because the function does not tell the two apart |
| S3b | `settings_speech_change_title`, `routes_title_welcome`, `routes_back_welcome`, `first_run_phone_only_body`, `first_run_removed_connection` | The row and the chooser route are replaced by the cards. The body of "Use only this phone?" becomes the one sentence, and its reader names no removed connection any more |
| S4 | `settings_polishing_style_title`, `routes_title_polish_style`, `routes_back_polish_style` | The row and the style route are replaced by the page |
| S6 | `l10n_su_g_stage_polish`, `l10n_su_g_quote`, `l10n_su_p_style`, `l10n_su_p_style_off`, `l10n_su_p_style_light_d`, `l10n_su_p_style_polished_d`, `l10n_su_p_recommended_paren`, `l10n_su_p_recommended_dot`, `l10n_su_p_phone_light`, `l10n_su_p_polish_phone`, `l10n_su_p_other_model`, `l10n_su_p_choose_model`, `l10n_su_p_nothing_sent`, `l10n_su_p_writing_tools`, `setup_polish_no_writing`, `setup_polish_writing_uses`, `setup_polish_writing_removed`, `setup_polish_stays_off` | The first run polishing stage becomes one switch, and the fixed practice sentence goes |

The two pull requests that touched these keys have both merged: one fixed the first run microphone and download failure sentences, and one gave each polishing style one name and removed `l10n_su_p_style_light` and `l10n_su_p_style_polished`. S6 deletes the keys above as they stand. Its count stays 18 with the stage of one switch, which keeps the three first run strings it shows: `l10n_su_p_head`, `l10n_su_p_body` and `l10n_su_p_keep_going`.

--------------------------------------------------------------------------------

## First run and the guided paths

### Stages

The six stages stay. From the second stage on, the header keeps reading "Step N of M · title" (`l10n_su_g_step_of`). The chooser has no such header, today and after.

| Stage, with its header title | Shows | Stores | Moves on by |
|---|---|---|---|
| Choice, "Speech recognition" | The question, "Pick one to start. You can change it any time in Settings." (`first_run_subtitle`) and the three shared cards. The two languages row is gone from here. On a fresh install no card is marked. A card is marked only when the function marks it and `speech_choice` names the same choice, which is the case after a confirm in this run | Nothing, with the one exception the Speech page has too: when a step that is switched on would be switched off, On my phone first shows "Use only this phone?", and its confirm runs `SpeechFlows.useFirst` for the phone | A tap on a card. On my phone goes to the Model stage. The other two open a guided path. In first run a marked card is still a button: a tap on a marked My cloud key or My GPU server goes on to Polishing with no new key and no new confirm |
| Model, "Speech model". Phone path only | Unchanged: "Get a speech model", the facts, the download, the two languages row, "Choose a different model" | Once the model is on the phone and this stage shows, and again on Continue, `GuidedSetup.activate` (`GuidedSetup.kt:112-120`, called at `:224-226` and `:284`): `model_name`, `use_local`, the phone step through `usePhone`, then `speech_choice` = `phone`. `usePhone` touches no other step. A service confirmed earlier in this run is switched off at the Choice stage, by the confirm of the dialog, and not here | Continue |
| Polishing, "Polishing" (reused `l10n_su_p_head`; the header said "Polishing and writing") | The heading of today, the one line that says what polishing does (`l10n_su_p_head` "Polishing", `l10n_su_p_body` "After you speak, BabbleScribe can remove fillers like "um", fix punctuation and capitals, and keep your meaning."), and the "Polish my dictation" switch, off. No styles, no Custom editor and no sample. See "Polishing in first run" | Only what the user taps. The switch starts off, and Continue writes nothing | Continue |
| Microphone | Unchanged | The Android permission | Continue or Skip |
| Practice. Phone path only | "Try your first dictation" with the rewritten body. No fixed sentence | nothing: the take is never saved | Continue, Try again or Skip |
| Floating mic | Unchanged | "Not now" marks it skipped | Finish |

| Path | Stages | M in the header |
|---|---|---|
| Phone | Choice, Model, Polishing, Microphone, Practice, Floating mic | 6 |
| Cloud | Choice, then the guided cloud path, then Polishing, Microphone, Floating mic | 4 |
| Server | Choice, then the guided server path, then Polishing, Microphone, Floating mic | 4 |

**The path is worked out, not remembered.** It is the four step path whenever the first step of E is not the phone (`firstClass`), and the six step path otherwise. So a rotation on the Polishing stage keeps "Step 2 of 4". The stage itself is saved state, as today. One case stays remembered, as today: a run that left through "Another service or server" or "Enter the address by hand" comes back on the four step path once the choice is finished, also when the saved connection or server has not joined the flow yet.

### Setup goes on while the speech model downloads

Amended 2026-12-21: decided on 2026-12-21 (the owner delegated the decision). It replaces, where they differ, the Model, Practice and Floating mic rows of the stage table above.

*   **Continue at once.** Once a download has started, the Model stage offers Continue beside Cancel, with the line "You can keep going. The download continues in the background." Continue runs `GuidedSetup.activate` before the model is on the phone, so the phone route is used the moment it lands, also when setup is over or the app is closed. After that, the Model stage for the same model keeps a Continue when the download failed, was cancelled or lacks space, so Back never leads to a dead end. The download stays with `ModelDownloader` and its host job, under the same mobile data and storage rules.
*   **Back never cancels.** Back only moves back. Cancelling is its own button, on the Model stage and on the progress line.
*   **One quiet line** under the header of Polishing, Microphone and the last step shows progress with Cancel, or what stopped the download with one Retry. On the cloud key and GPU server paths it shows only a download that runs or broke.
*   **Practice is the only step that waits.** Until the model is ready it shows the same state and one way on, "Skip practice", which goes to the last stage, so the floating mic and the voice keyboard are always offered. It becomes usable by itself when the download ends, and says that the model is ready. "Not now" on the last stage ends setup on Home.
*   **Home** says the model is still downloading (its button opens Models) or that the download stopped (its button retries it and opens Models, which shows why a download failed). Home then hides the "No speech model" chip, and the empty notes line says notes appear once you can dictate. A take started meanwhile says the model is still downloading, in the app, the voice keyboard and the floating mic, also with two dictation languages set. It names the chosen model's download, or any download when two languages or On this phone only let another model serve.
*   **Leaving for another service** without saving it returns to the chooser, although the phone choice is already stored.
*   **The last stage** ("Other apps", "Dictate in other apps") offers the floating mic and the voice keyboard, both optional, each with one line that holds on every phone: the keyboard is reached with the keyboard button. Nothing starts the microphone.
*   **Restore.** The stage and the chosen model are saved state. The download state comes from the downloader. A new process that knows only the pending entry reads it as paused, with Retry. Nothing new is stored.

### The cloud and server paths return by themselves

*   **Today** the cloud card stores `speech_choice_pending`, opens Connections and leaves first run (`BabbleFlowApp.kt:281-284`). The user adds a connection, confirms a model sheet and a consent sheet, and then has to press Back to find setup again. The server card does the same through My GPU server.
*   **After**, the card opens the guided path over the chooser. On "Use for dictation" the writes of "Nothing is saved before the confirm" run, with `speech_choice` = `cloud` or `server`, and setup goes on to Polishing as "Step 2 of 4". "Not now", Back or a closed sheet return to the chooser with nothing stored.
*   **No Connections screen and no model sheet** for the eight listed services. The app uses `defaultModel(connection, Task.SPEECH)` and never shows a model id.
*   **One row still leaves first run.** The service list of first run ends with "Another service or server", for a person whose engine is a local or a custom server. It does what the cloud card does today: it notes the choice as pending, opens Connections and leaves first run. Once a connection that can transcribe is saved there, the save alone finishes the choice (`FirstRun.completeSaved`, `ProvidersScreen.kt:150`), whether or not the connection has joined the flow yet. Connections then offers its own model sheet and consent sheet, and Back lands on the Polishing stage, all as today. In Settings the list has no such row, because Advanced is there.
*   **One button of the server step leaves it too.** "Enter the address by hand", under the code field, is for a person who pairs with a typed address and token. It does what the server card does today: it notes the choice as pending, opens My GPU server and leaves first run. Once the server is saved there, the save alone finishes the choice (`FirstRun.completeSaved`, `ServerScreen.kt:125`), whether or not the server has joined the flow yet. The screen offers its own consent sheet, and Back lands on the Polishing stage, all as today. So nothing that works in first run today is lost.
*   **Back from Polishing** on these two paths returns to the chooser, as today (`GuidedSetup.kt:262`). The service stays set up and its card is marked. A tap on it goes on to Polishing again. A tap on On my phone asks "Use only this phone?", which names the service, and then switches it off, exactly as on the Speech page. Its step stays stored.
*   **The two privacy switches.** While On this phone only is on, the cloud and server cards are unavailable, as on the Speech page. While Phone and my server only is on, the cloud card is unavailable. Each confirm checks both again at the tap.
*   **In the code** the `viaProvider` flag of `FirstRunFlow` becomes the worked out path. The `leftForRoute` wiring in `BabbleFlowApp.kt:89-94` stays only for the two links that leave first run: the "Another service or server" row and "Enter the address by hand".

### The services on the simple cloud list

The default model is the one the confirm stores. It is never shown. The note is shown on the key form.

| Service | Default speech model | Key check | Its existing note |
|---|---|---|---|
| OpenRouter | `openai/whisper-large-v3` | yes, and Sign in with OpenRouter where the build offers it | "Use an OpenRouter key. Each step picks its own model; the model list is filtered to the task. Prices differ a lot." Rewritten in S7 |
| Groq | `whisper-large-v3` | yes | "Very fast speech and text. Use a Groq API key." |
| OpenAI | `gpt-transcribe` | yes | "Use an OpenAI API key. whisper-1 and the gpt-4o transcribe models still work until OpenAI shuts them down on 2027-02-26; type one of them in the Model ID field to keep using it." Rewritten in S7 |
| ElevenLabs | `scribe_v2` | yes | "Use an ElevenLabs API key with speech to text access. The free plan includes about 30 minutes a month. Dictionary words are not sent, since ElevenLabs charges 20% more for them." |
| Sarvam | `saaras:v4` | none exists | "Use a Sarvam API key. Built for Indian languages, including code mixed speech. Long dictations are sent in pieces of at most 30 seconds. Sarvam may use your audio to improve its models unless you opt out in your Sarvam account settings." |
| Together | `openai/whisper-large-v3` | yes | "Use a Together API key." |
| Deepgram | `nova-3` | yes | "Use a Deepgram API key. Fast, and covers about 55 languages. Each request opts out of Deepgram's model training, so Deepgram keeps no audio or text after it answers. Deepgram may price requests that opt out differently, so check your Deepgram invoice." |
| Google Gemini | `gemini-3.5-flash-lite` | yes | "Use a Google AI Studio API key for speech and for polishing. A free key works, within Google's free limits. On Google's free tier, Google may use what you send (audio and words) to improve its products, and people may review it. Do not use a free key for private recordings." |

A new Gemini step sits out private sessions, as today (`SpeechFlow.kt:313-314`).

### The plain key form and its rules

It ships in its own slice, S7, with an independent security review.

| Rule | How it is kept |
|---|---|
| Only the key is asked | The form holds the key field, Paste key, Get a key, sign in where offered, the key check result and Continue |
| A key goes only to the service's own host | A new service takes the preset's name, made unique as the editor does, and the preset's address. A saved service keeps its stored name and address. Neither can be edited on the form. The confirm refuses a record whose origin differs from the stored one. `KeyCheck` pins the host, the port and the path of the preset and follows no redirect (`KeyCheck.kt:85-110`) |
| The key lives in memory only until the confirm | It is held in plain `remember`, never in saved state, a route argument or a log (`AGENTS.md`, invariant 11). After a rotation, or when Android closes the app, the form comes back without it and shows the `paste_key_again` line |
| A revealed key is hidden again when the app goes to the background | The show toggle is switched off when the activity stops. Screenshots are allowed in this app by an owner decision (`BabbleFlowApp` clears `FLAG_SECURE`), and Android keeps a picture of the last screen for its list of recent apps |
| The clipboard rule stays | Paste reads the clipboard only on the tap. After the confirm the app clears the clipboard only if it still holds that same item |
| A key that does not look like the service's key is not sent by itself | As today: it waits for "Check anyway" (`ProvidersScreen.kt:296-341`) |
| Nothing is sent while On this phone only is on | The cards are unavailable. `KeyCheck` answers first with "Not checked: On this phone only is on" (`KeyCheck.kt:94`), sign in refuses, and the confirm refuses with "On this phone only is on" |
| The text menu action keeps working | "Use as connection key" fills this form through the same inbox, from the same browser only, for fifteen minutes, and leaves the menu on every way out of the path |
| No word that stays behind Advanced | The form shows fixed strings only: the lines of its table, its buttons and a preset's note. A key check shows its headline alone, so no sentence of `KeyCheck` and no text of an exception reaches the form. `GuidedWordsTest` scans that fixed list. A preset's note that fails the scan is not shown until it is reworded |

### Polishing in first run

*   **It is one switch, and it is off until the user turns it on.** The stage shows the heading, one line that says what polishing does, and the "Polish my dictation" switch, drawn as on the Polishing page with its state line. No styles, no Custom editor, no sample and no Learn more. The style is the stored one, which is Light polish, the default, until the person picks another in Settings, Polishing. Today the stage shows Light preselected while nothing is stored and polishing stays off (`SetupPolishStep.kt:91-95`, `101-106`). The new stage shows what is true.
*   **The one switch rule now reads: declared once, shown on the Polishing page and on the first run stage.** The owner decided on 2026-11-23 that "Polish my dictation" is one switch on one screen. The stage draws the composable that `PolishingSettingsScreen.kt` declares, so the switch is still declared once, and `PolishSwitchOnePlaceTest` still proves that. S6 updates the two comments that say otherwise, the one above `PolishingSettingsScreen` and the class comment of that test, and adds a case that the stage shows the switch exactly once. Three more texts say the switch lives on the Polishing page: the 2026-11-23 amendment in `docs/designs/settings-and-routing.md`, the comment on `setPolishing` in `PolishFlowScreen.kt` and a comment in `PolishFlowScreenTest.kt`. They stay as they are, because the switch is still declared on the Polishing page.
*   **Turning the switch on runs the one action of the Polishing page for that style,** at once. With a polishing model on the phone it turns on with no dialog (case a). A cloud user gets the consent sheet "Use (name) for polishing?" (case b). A phone user gets the existing dialog, which names the model and the size of its download (case c).
*   **First run keeps today's pick of the phone model.** With the first run flag, the dialog of case c is handed the model the stage recommends today, `setupRecommendedModel`: the fastest model this phone can run, which is the smaller download today. "Choose another model" leaves first run, and other models are in Advanced, Models. The Polishing page in Settings keeps what its dialog does today: it offers the model that `LocalPhoneModel.choose` picks, which with no polishing model on the phone is the largest one the phone's memory allows.
*   **First run shows no action button, ever.** With the first run flag the stage has one control, the switch. After a decline the switch stays off and the later line shows, with no button of case b or c. A second tap on the switch opens the same dialog again.
*   **If the person declines, the switch stays off,** and one line says so: new `setup_polish_later` "You can turn polishing on later in Settings, Polishing." It is text only, with no link. A tap shows the same line when nothing can be offered: case d, and On this phone only with no polishing model on the phone.
*   **The later line shows only after a tap that could not turn the switch on.** A fresh stage shows the switch and its one line, and no later line. `SetupPolishStageTest` pins both.
*   **A held notice is text only here.** The Polishing page draws it as a row that opens Polishing flow. First run must not open a Settings screen (`FirstRunJourneyTest`), so the stage shows the same words, `settings_polishing_held`, with no row.
*   **While the phone model downloads** the stage shows the page's progress line for it, which names the model the dialog was handed (`setupRecommendedModel`) and its progress, also on a phone that could run a larger one, and reused `l10n_su_p_keep_going` "You can keep going. The download continues in the background."
*   **The Writing tools paragraph goes.** Writing is behind Advanced and is not one of the five ideas.
*   **Why polishing does not default to on.** The public statement that text cleanup is off by default stays true. Remove fillers only can delete real words when the language of a take was not detected, because some hesitation sounds are words in other languages (`FillerPass.kt:8-10`).

### Practice and the two languages row

*   **Practice.** The fixed English sentence `GuidedSetup.PRACTICE_SENTENCE` (`GuidedSetup.kt:98`, shown at `:544`) goes. The stage asks for any short sentence, in the phone's language.
*   **The two languages row** ("I dictate in two languages") leaves the chooser (`FirstRun.kt:219`). It stays on the Model stage (`GuidedSetup.kt:442`), where it steers which model is offered, on Permissions and setup (`SetupScreen.kt:202`), and as the switch inside Settings, Speech, Languages. Today it can start downloads before a way is chosen. This amends D5 of [language-toggle.md](language-toggle.md).
*   **The literals guard.** `GuidedSetup.kt` and `SetupPolishStep.kt` join `UserVisibleLiteralsGuardTest`. The English `title` field of `SetupStage` goes, because the screens read the resources, and `SetupStyle` goes with the styles of the stage.

--------------------------------------------------------------------------------

## Entry points outside Settings

Parents of every moved route stay `[settings]`, so Back from a cold link goes to the Settings board and the route table test does not change for them.

| Sender | Where | Opens today | Opens after | Slice |
|---|---|---|---|---|
| Board rows | `SettingsScreen.kt:214` | speech, polishing, writing, typing, more | speech, polishing, typing, more, advanced | S2 |
| Speech page, "Change how speech is recognised" | `SpeechSettingsScreen.kt:23` | `welcome` | the row is gone: the cards are on the page | S3b |
| Speech page, "Models on this phone" | `SpeechSettingsScreen.kt:24` | `models` | the Advanced row from S2. On the Speech page the standing row stays until S3b, when the status row of the marked phone card replaces it | S2, S3b |
| Speech page, "Speech flow" | `SpeechSettingsScreen.kt:26` | `flow` | the Advanced row from S2. On the Speech page the standing row stays until S3b, when the mixed row and the held notice replace it | S2, S3b |
| Speech page, "Speaker labels" | `SpeechSettingsScreen.kt:27` | `speaker-flow` | the Advanced row | S2 |
| Languages dialog, a language with no model | `SpeechSettingsScreen.kt:30`, `HomeScreen.kt:209`, `PreferenceDialogs.kt:164` | `models` for that language | same | none |
| Polishing page, "Polishing style" | `PolishingSettingsScreen.kt:47` | `polish-style` | the row is gone: the styles are on the page | S4 |
| Polishing page, "Polishing flow" | `PolishingSettingsScreen.kt:52` | `polish-flow` | the Advanced row from S2. On the Polishing page the standing row stays until S4, when the held notice and case d replace it | S2, S4 |
| Polishing style, "Open Polishing flow" | `PolishStyleScreen.kt:298` | `polish-flow` | case d of the one action | S4 |
| Typing, "Snippets" | `TypingSettingsScreen.kt:64` | `snippets` | same | none |
| More: Usage, My GPU server, Personal voice, Connections | `MoreSettingsScreen.kt:34`, `:36`, `:40`, `:46` | `usage`, `server`, `personal-voice`, `providers` | the Advanced rows | S2 |
| More: Backup & restore, Permissions & setup, Model licences, Licences | `MoreSettingsScreen.kt:35`, `:47`, `:65`, `:69` | `backup`, `setup`, `model-licences`, `licences` | same | none |
| Home step "Choose a speech model" | `HomeScreen.kt:216` | `models` | same | none |
| Home step "Choose a speech connection" | `HomeScreen.kt:217` | `providers` | `speech` | S3b |
| Home step "Pair a GPU server" | `HomeScreen.kt:218` | `server` | the step folds into the one above in S3a, so it opens `providers` until S3b and `speech` after | S3a, S3b |
| Home step under On this phone only | `HomeScreen.kt:211`, `:220` | starts the recommended download, then `models` | same | none |
| Home speech chip | `HomeScreen.kt:224` | `models` or `providers`, by `FirstRun.phoneRoute` | `models` when the step it names is the phone, else `providers` in S3a and `speech` from S3b | S3a, S3b |
| Home polishing chip, Home "other apps" | `HomeScreen.kt:226`, `:233` | `polishing`, `setup` | same | none |
| Recorder status segment | `StudioScreen.kt:223` | `models` or `providers` | `models` when the step it names is the phone, else `providers` in S3a and `speech` from S3b | S3a, S3b |
| Recorder, a language with no model | `StudioScreen.kt:246` | `models` for that language | same | none |
| Recorder, "Edit your polishing style" | `StudioScreen.kt:718` | `polish-style` | `polishing` | S4 |
| Speech flow, Speaker labels, Polishing flow: the This phone step | `FlowScreen.kt:262`, `SpeakerFlowScreen.kt:124`, `:134`, `PolishFlowScreen.kt:200` | `models` | same | none |
| Models, "Use it for polishing" | `ModelsPolishing.kt:239` | `polish-flow` | same | none |
| My GPU server, "Manage all connections" | `ServerScreen.kt:260` | `providers` | same | none |
| Permissions and setup, the speech step | `SetupScreen.kt:75`, `:119` | `models` or `speech`, by `use_local` | the same two, by the function | S3a |
| First run, On my phone | `GuidedSetup.kt:277` | the Model stage | same | none |
| First run, My cloud key | `FirstRun.kt:50`, `BabbleFlowApp.kt:281-284` | `providers`, leaving first run | the guided cloud path, inside first run | S5 |
| First run, My GPU server | `FirstRun.kt:51` | `server`, leaving first run | the guided server path, inside first run | S5 |
| First run, "Another service or server" on the service list | new | | `providers`, leaving first run as the cloud card does today | S5 |
| The guided server step, "Enter the address by hand" | new | | `server`. In first run it leaves first run, as the server card does today | S5 |
| The chooser opened from Settings | `BabbleFlowApp.kt:237-243` | `models`, `providers` or `server` | the route is gone. Until S5 the cards do what it did | S3b, S5 |
| Floating mic error, "Settings", on a configuration error | `OverlayErrors.kt:121`, sent at `DictationOverlayService.kt:1527` | `providers` | `speech` | S3b |
| Floating mic error, "Models" | `OverlayErrors.kt:119-120` | `models` for the language | same | none |
| Voice keyboard, a language with no model | `VoiceKeyboardService.kt:91` | `models` for the language | same | none |
| Voice keyboard settings entry | `MainActivity.kt:34` | `typing` | same | none |
| Model download notices | `ModelDownloadHost.kt:88-89`, used at `LocalPolishDownloads.kt:174`, `:199`, `:210` | `models` | same | none |
| Share, "history is off" notice | `ShareAudioActivity.kt:121` | `more` | same | none |
| Outside names `welcome`, `flow`, `speaker-flow` | `Routes.kt:125` | `speech` | same. From S3b the Speech page links to Speech flow only in the mixed and held states and never to Speaker labels, so such a link can land where nothing leads on to the screen it once named. That screen is two taps away, under Advanced | none |
| Outside names `polish-style`, `polish-flow` | `Routes.kt:126` | `polishing` | same. From S4 the page links to Polishing flow only from the held notice and case d | none |
| Outside names `providers`, `server`, `usage`, `models`, `writing`, `personal-voice` | `Routes.kt:103-127` | their own screens | same | none |
| Outside name `advanced` | none | unknown, so Home | unknown, so Home. The route is for the app's own navigation only | S2 |

**Two names stop being screens of their own.** `welcome` and `polish-style` are today both a destination and an alias (`Routes.kt:119`, `:121`, `:125-126`). Their destination rows go, in S3b and S4, and so do the constants `Routes.WELCOME` and `Routes.POLISH_STYLE`, because `RoutesTableTest` requires every `Routes` constant to be a destination. Each name stays as a plain alias string of its step page, and `resolveInternal` now gives the step page for it, so an old name opens the page that replaced its screen from inside and outside the app. No old name opens Advanced.

**`advanced` is never an outside name.** `MainActivity` is exported, and a new intent moves the running app to the screen it names (`MainActivity.kt:25-29`). The Advanced page holds the Phone and my server only switch, and no outside sender needs the page. So `Routes` leaves `advanced` out of the names an outside caller may send, as it does for a note (`Routes.kt:133-138`), and `RoutesTableTest` asserts that an outside `advanced` is unknown and opens Home.

**Text that names a path.** Strings that name a moved path are in the rewritten list. Strings that name an expert screen by its own name, such as "Fix it in Connections" or "Download it in Models", stay true and are not changed.

--------------------------------------------------------------------------------

## The one row rule, restated

**Before.** Goal 5 of [settings-and-routing.md](settings-and-routing.md) says each setting is reached from one status board row, and [finished-look.md](finished-look.md) keeps "each route reached exactly once". With cards and an Advanced page, both a simple page and Advanced can lead to the same screen, so the rule needs a new form.

**The rule now.**

1.  Every expert screen has exactly one standing row, and it is on the Advanced page.
2.  A simple page may open an expert screen only from the state it shows: the status row of a marked card, the mixed row, a held notice, the last fallback of the polishing action, or "Enter the address by hand" under the code field of the guided server step, which opens My GPU server. One more link is allowed, in first run only: the "Another service or server" row of the service list, which opens Connections.

| Kind | Which |
|---|---|
| Expert screens | Speech flow, Models on this phone, Speaker labels, Polishing flow, Writing, Connections, My GPU server, Usage, Personal voice |
| Simple pages | The Settings board, Speech, Polishing, Typing, More, and from S5 the guided paths |
| Sub screens of a simple page, one row each, as today | Snippets on Typing. Backup & restore, Permissions & setup, Licences and Model licences on More |

**The allowed links, by file and by slice.** A file opens each route from one place, through one local function when several states use it, so the test can count. The number is how often `navigate(Routes.NAME)` appears in the file.

| File | After S2 | After S3b | After S4 | After S5 |
|---|---|---|---|---|
| `SpeechSettingsScreen.kt` | `WELCOME` 1, `MODELS` 1, `FLOW` 1: today's three rows | `MODELS` 1: the status row of the marked phone card, and after choosing On my phone when the phone step cannot run after the choice. `FLOW` 1: the mixed row and the held notice. `SERVER` 1: the status row of the marked server card, and the server card. `PROVIDERS` 1: the cloud card | the same | `MODELS` 1, `FLOW` 1, `SERVER` 1: the status row only |
| `PolishingSettingsScreen.kt` with the page body in `PolishStyleScreen.kt` | `POLISH_STYLE` 1 and `POLISH_FLOW` 1 in the first, `POLISH_FLOW` 1 in the second: as today | the same | `POLISH_FLOW` 1 in all: the held notice and case d | the same |
| `MoreSettingsScreen.kt` | no expert route | the same | the same | the same |
| `SettingsScreen.kt` | only `navigate(step)` | the same | the same | the same |
| `FirstRun.kt`, `GuidedSetup.kt`, `SetupPolishStep.kt` | none | none | none | none |
| `GuidedSpeech.kt`, from S5 | | | | `PROVIDERS` 1: the "Another service or server" row of first run. `SERVER` 1: "Enter the address by hand" under the code field |

The `server` and `providers` links of the two cards exist from S3b until S5 only, while the cards still do what the chooser does today. The Languages dialog keeps its one `Routes.models(` link for a language with no model in every column.

### How `SettingsStatusBoardTest` changes

| Test today | Change |
|---|---|
| `the board lists the steps in the order a recording travels, under On this phone only` (`SettingsStatusBoardTest.kt:39-46`) | Expects `[speech, polishing, typing, more, advanced]` |
| `every step is a destination under Settings and none repeats` (`:59-65`) | `advanced` is checked with `resolveInternal`, because it is not an outside name |
| `the summary lines follow the stored choices` (`:67-82`) | The Writing line is no longer a board line and is asserted through `summary.writing` only. Adds: the Advanced line is the helper, and the More line is still null |
| `each screen under a step is reached from exactly one row` (`:92-104`) | Replaced by the four tests below |

| New test | Asserts |
|---|---|
| `every expert screen has exactly one standing row, on the Advanced page` | In `AdvancedSettingsScreen.kt`, each of `FLOW`, `MODELS`, `SPEAKER_FLOW`, `POLISH_FLOW`, `WRITING`, `PROVIDERS`, `SERVER`, `USAGE` and `PERSONAL_VOICE` is opened exactly once, and the file opens nothing else |
| `a simple page opens an expert screen only from the allowed list` | For each simple page file, the exact count of `navigate(Routes.NAME)` for every expert constant equals a table inside the test, which is the column of the slice above. Each slice edits that table in its own pull request. It also counts `Routes.models(`. A `navigate(` whose argument is not a `Routes` constant or `Routes.models(` fails, so a route passed through a variable cannot hide. The one exception is the board's `navigate(step)`, whose steps the first test pins |
| `each sub screen of a simple page has one row` | Today's count of exactly one, for `SNIPPETS`, `BACKUP`, `SETUP`, `MODEL_LICENCES` and `LICENCES` |
| `the test sees every file that opens an expert screen` | Every main source file that holds `navigate(Routes.` with an expert constant is on one of the test's lists: a simple page, Advanced, an expert screen, or a sender outside Settings from the entry point table, such as `HomeScreen.kt`. Each file on the last two lists is pinned to the count it has. So a link added to a page body, to the shared cards or to first run cannot go unseen |

Mutation checks for the pull request: add a second `navigate(Routes.FLOW)` to the Advanced page, add a second `navigate(Routes.FLOW)` to the Speech page, add `navigate(Routes.POLISH_FLOW)` to `SetupPolishStep.kt`, and remove a row from Advanced. Each must fail a test.

--------------------------------------------------------------------------------

## Model defaults

The rule and its reasons are in [ADR-0017](../adr/0017-model-defaults.md). This part only states what the screens show.

| Where | What the user sees |
|---|---|
| The guided cloud path | No model id, no model list, no request for a list. The confirm stores `defaultModel(connection, Task.SPEECH)`, which stays a pure function and returns the preset's fixed id. A test pins that id to the first entry of the preset's list in the bundled asset |
| "Polish with (name)" | The same for text: `defaultModel(connection, Task.POLISH)` |
| A service refuses the model of a step, by the strict check | One notice that names the service: new `model_refused_notice` "%1$s did not accept the model BabbleScribe asked for." With exactly one action |
| The one action, when the app knows another model for that service | new `model_refused_use` "Use %1$s", with the friendly name of the first model the app lists for that service that is not the refused one. For OpenRouter and Groq the list is the bundled one. For every other service it is the one default, so a step that kept an older model is offered today's default. The tap changes the model of that one step, through `SpeechFlows.updateStep` or `PolishFlows.updateStep`. It needs no new consent, because the service does not change |
| The one action, when it knows none | reused `rerun_choose_model` "Choose a model", which opens that step's sheet with its list of models already asked for, as a tap on the sheet's own button does. Nobody has to type an id |
| Anything that is not a refused model by the strict check | Today's words, unchanged. A "maximum context length" error is not a refused model |
| The switch notice and the note's trace | reused `flow_reason_setup` "%1$s needs setup" and `trace_fail_bad_request` "setup problem" |

Nothing is switched without the tap.

**Where the notice shows.** A refused model that no other step could cover is a failed take, so the notice shows where a failed take shows its message today.

| Surface | The sentence | The one action |
|---|---|---|
| The Recorder | in place of "Speech settings need attention. Check the connection, model and language." | A button beside Retry. The path is the tap, then Retry, which sends the kept audio again |
| The floating mic's error | in place of "Your speech settings need attention." | Its one button that opens the app. The app then shows the sentence and the action in one dialog |
| The voice keyboard panel | the same | The same, through "Open BabbleScribe" |
| A polishing step | the line a take already shows when polishing kept the original words | A row on the Recorder, beside "Retry polishing" |

*   **The flag and the step travel in memory.** `SpeechOutcome.Failed` carries `modelHint` and gains the id of the step that failed. `SpeechFailed` and `StudioFailure` carry both on. Nothing about a refusal is stored, and no trace code is added.
*   **The floating mic and the keyboard change no setting themselves.** They hand the step's id to the app in memory, the way a note's id is handed over today (`OpenNote`), never in the intent.
*   **The Speech page offers no such action.** A stored trace cannot tell a refused model from any other setup problem. Its status row shows the `stepStatus` words, and from S8 a last dictation that met a setup problem at that step reads "Needs setup" where it reads "Ready" today (`FlowScreen.kt:110-114`).
*   **A limit.** When this phone took over, the take worked, so there is no failed take to carry the action. The switch notice says "(name) needs setup" once, the Speech page then says "Needs setup", and the model is changed in Advanced, Speech flow.

--------------------------------------------------------------------------------

## Stored data

### Nothing new is stored

| Value | Key | Written by this design | New |
|---|---|---|---|
| The speech flow | `speech_flow_v2` | `useFirst`, `setCloudAllowed`, and today's `save`, `usePhone`, `addToFlow`. `selectPhone` goes | no. A switched off step is today's `enabled = false` |
| The legacy mirror | `use_local`, `selected_speech_profile`, `server_*` | `SpeechFlows.save`, as today | no |
| The first run choice | `speech_choice`, `speech_choice_pending` | `FirstRun.choose`, `FirstRun.completeSaved`, `GuidedSetup.activate`, and the new `FirstRun.finish` | no. Still written, never read by the function |
| Connections and keys | `connections`, the encrypted key slots | `Connections.save` and `pairServer` on the confirm, and `Connections.discard` when the confirm is undone | no |
| The polishing flow and style | `polish_flow`, `use_post_processing`, `polish_style`, `polish_custom_prompt` | `PolishFlows.addPhone`, `addToFlow`, `setEnabled`, `PolishStyles.save`, as today | no |
| The marked card, the status, the backup line | none | computed on every read | nothing is stored |
| A refused model | none | carried in memory with the failed take | nothing is stored |
| A "simple mode" flag | none | none | none exists |

### What is written when

An update to the version with this design writes nothing, and opening a page writes nothing. Every write follows a tap, and "What each tap writes" lists them. The one write that can still happen without a tap is today's routing migration, `RoutingMigration.ensure`, which runs once on an install that predates flows. It is not new.

### Upgrade from 0.33.3

No stored value is converted. Each stored shape is read as the table says.

| Stored by 0.33.3 | Table row | The Speech page after the update | What the user notices |
|---|---|---|---|
| The phone only, with a model | 2 | On my phone is marked | The page is shorter. The expert rows are behind Advanced |
| The phone first, then a cloud key added later. The usual shape, because `addToFlow` adds at the end | 11 | No card is marked. "On my phone and 1 more" | The page now says plainly that the phone answers first. A tap on My cloud key offers the saved service with no key asked, and one confirm puts it first |
| A cloud service first, then the phone | 4, 26 | My cloud key is marked, with the backup sentence | "Not chosen yet" is gone |
| A cloud service only | 6, 6b | My cloud key is marked. When a phone model is ready, "Add this phone as a backup" shows | A new one tap action, only where it is one tap |
| The paired server, with or without the phone | 7, 7b, 8, 8b | My GPU server is marked, with the backup sentence when this phone can take over. With the server alone and a phone model ready, "Add this phone as a backup" shows | "Not chosen yet" is gone. The same one tap action, only where it is one tap |
| A connection on a custom public address first | 4, 6 | My cloud key is marked, with the connection's name | "Change" lists the eight services and marks none. The connection itself is edited in Advanced, Connections |
| Two or more services, two models of one service, or an own network server first | 9a, 9b, 10, 17, 18, 30 | No card is marked. The mixed row opens Speech flow | Nothing changes until a card is tapped. Order, consent stamps and held steps stay |
| Phone and my server only on | 14 to 17 | The card for what really runs is marked. My cloud key is unavailable and says why | Home and the Recorder stop naming a service that is skipped |
| Steps held after a restore or an address change | 20, 21a | The held notice opens Speech flow | The same OK as today, one tap from the page |
| On this phone only on | 13a, 13b | On my phone is marked. The other two cards are unavailable | The stored flow is untouched and returns when the switch goes off |
| Polishing on with a step | none | The switch is on and the stored style is marked | The style list is on the page |
| Polishing on with no step that can run | none | The hint and the one action | A way forward, where there was only a notice |
| The Writing connection, Usage, Speaker labels, My GPU server | none | Not on this page | One tap deeper, under Advanced |

**A tap on a card deletes nothing after the update.** Whichever card is tapped, the other services are switched off and stay stored, each with its model and its consent stamp. In 0.33.3 a tap on On my phone deleted them. They stay listed in Advanced, Speech flow.

An upgrade test loads flows as 0.33.3 stored them and proves three things: the stored text is byte for byte the same after the function has read it and the pages have been drawn, `SpeechFlows.resolve` gives the same steps before and after, and each fixture gets the card this table names.

### Downgrade

*   A flow written by `useFirst` is an ordinary version 2 flow. An older version shows its switched off steps as "Off" in Speech flow.
*   `SpeechFlows.save` still writes the legacy mirror, and the cards still write `speech_choice`, so an older version starts correctly.
*   `advanced` is never an outside name, so a link from outside opens Home in this version and in an older one (`Routes.kt:151-154`).

### Backups

*   No new key goes into a backup. Connections and steps travel as today, without keys, switches or `cloud_allowed` (`RoutingBackup.kt:16-18`).
*   A step that a simple choice switched off is in the backup as a step. A restore only adds: every restored step joins the flow the phone already has, held (`RoutingBackup.kt:237`), so no service gets audio until the user agrees again. A newly set up phone has its own phone step, so the Speech page shows On my phone, with its needs a model words until a model is there, and the held notice (table row 20).
*   The paired server is never in a backup. It is paired again on the new phone.
*   A restored service has no key. On the simple list it opens the key form first.

--------------------------------------------------------------------------------

## Privacy

### What changes in `PRIVACY.md`

| Line today | Says | Change | Slice |
|---|---|---|---|
| 24 | "Settings, Usage shows it, and Clear usage record deletes it." | "Settings, Advanced, Usage" | S2 |
| 46 | "Both are in Settings, GPU server" | "Settings, Advanced, My GPU server" | S2 |
| 131 | "Settings, Usage, Clear usage record deletes it." | "Settings, Advanced, Usage" | S2 |
| 46, 70, 103, 110, 130 | Paths to Backup and restore, Export diagnostics, Delete all notes and Your data | none. Those rows stay on More | none |
| 33 | On this phone only is "on Home, in Settings and on the voice keyboard" | none | none |
| 37 | "Audio goes only to the connections in your flow, in the order you set." | It stays true: a switched off step gets nothing, and the tap that chooses a card sets the order. One sentence is added: choosing a card in Settings, Speech switches the other services off, they and their keys stay on the phone, and Settings, Advanced, Connections removes them. S3b adds it for On my phone, and S5 widens it to the two service cards | S3b, S5 |
| 48 | Sign in with OpenRouter: "nothing is saved until you tap Save" | adds the guided path: nothing is saved until Save, or Use for dictation | S5 |
| 49 | "Paste key in the connection editor", and the clipboard sentence that ends at "After you tap Save" | adds the key form and Use for dictation | S5, S7 |
| 49 | "Use as connection key" is removed from the menu "when you tap Save, close the editor, after fifteen minutes" | also names Use for dictation, Not now and leaving the setup | S5 |

`docs/privacy.html` is rendered again in the same pull request, and `python3 -I scripts/render_privacy.py --check` must pass.

Nothing the app reads, stores or sends is new. The app sends no new kind of request. What changes is which service hears a dictation first, and that is decided by a confirm that names the service.

### What leaves the phone on each path

| Path | During setup | After the confirm |
|---|---|---|
| On my phone | Nothing of the user's. A model download fetches a public file with no key, no audio and no words | No audio and no words leave the phone |
| My cloud key | The key, only to that service's own host, when the key check runs. For OpenRouter sign in, one exchange with OpenRouter. The key page opens in the browser panel, which is the browser's request. No audio, no words, no model list request | Audio of a dictation goes to that service, with the key. If it cannot answer and this phone is the backup, the audio stays on the phone |
| My GPU server | Nothing. The setup code is read on the phone | Audio goes to the user's own server, with the pairing token |
| Any path, On this phone only on | The cloud and server cards cannot be chosen. No request is made | Nothing leaves the phone |
| Polishing, case a or c | Nothing of the user's. Case c may download a public model file | Words stay on the phone |
| Polishing, case b | Nothing | After its own consent, the words of a dictation go to that service |

### The rules that protect a key

They are today's rules, and the guided path adds no exception. They are written once, under "The plain key form and its rules" and "What the path keeps, and where". In short:

*   A key is stored only in its encrypted slot, and only by the confirm. Before that it lives in memory only.
*   It is sent only to the pinned host of its service, never through a redirect.
*   A key or a setup code that was revealed is hidden again when the app goes to the background, and a setup code is never echoed in a message.
*   Every way out of a guided path ends the browser panel session and drops the key from memory.
*   S5 and S7 each get an independent security review, because they change where a key sits in memory and when it is written.

--------------------------------------------------------------------------------

## The seven everyday tasks, before and after

Taps are counted from the Settings board until the result shows, except task a, which starts at first launch. Typing and pasting text are not taps. A decision is a point where the person must choose between options or agree to something. The "before" numbers are counted from the code at the first commit named at the top.

| # | Task | Before | After |
|---|---|---|---|
| a | Fresh install to the first dictation, on the phone | 10 taps in the app: the card, Download, Continue, Continue, Allow microphone, Continue, Start recording, Stop, Continue, Not now. 4 decisions: the way, a polishing style that stores nothing, the microphone, the floating mic | 10 taps. 4 decisions: the way, polishing on or off, the microphone, the floating mic. The polishing stage shows what is true, and the practice asks for any sentence |
| b | Use a cloud key for speech, after phone setup | 10 taps: Speech, Change how speech is recognised, My cloud key, Add a connection, the service, Paste key, Save connection, Next, Add to flow, and Back to see the Speech page. 6 decisions: the way, the service, the key, the model, the language code, the consent. The service then sits behind the phone, so 4 more taps to move it up: Speech, Speech flow, the step's menu, Move up | 6 taps: Speech, My cloud key, the service, Paste key, Continue, Use for dictation. 4 decisions: the way, the service, the key, the consent. The model and the language code are no longer asked. It goes first |
| c | Change the speech model of the service in use | 4 taps: Speech, Speech flow, the step, Save | 4 taps: Advanced, Speech flow, the step, Save |
| d | Turn polishing on and make it stronger | On with a step: 2 taps. On with nothing set up: refused with a message, then 5 taps and a download for the phone, or 7 taps for a saved cloud service. A stronger style: 3 taps | On with a step: 2 taps. On with nothing set up: 2 taps when a polishing model is on the phone (case a), 3 in cases b and c (Polishing, the switch, the confirm). In case d the way still leads through Polishing flow, as today. A stronger style: 2 taps |
| e | Make this phone the backup of a service | 3 taps, and knowing the rule: Speech, Speech flow, This phone under Add | With a phone model ready, 2 taps: Speech, Add this phone as a backup. None at all after task b from a phone setup, because the phone step stays behind the service. While no phone model is ready the page offers nothing, and the phone becomes the backup once a model is chosen in Models |
| f | Change the dictation language | 4 taps: Speech, Languages, the language, Save | 4 taps, the same dialog |
| g | Find out why a dictation failed | 3 taps to the list of recent dictations: Speech, Speech flow, the row | 3 taps: Advanced, Speech flow, the row. The floating mic's Settings button now opens the Speech page, whose status row says what the last dictation met |

Task b is 6 taps and 4 decisions, counted the way today's 10 taps and 6 decisions are counted: every tap from the Settings board until the Speech page shows the choice, and giving the key as a decision.

**First run on the other two paths.** Counted the same way, from first launch.

| Path | Before | After |
|---|---|---|
| A cloud key | 12 taps: My cloud key, Add a connection, the service, Paste key, Save connection, Next, Add to flow, Back, Continue, Allow microphone, Continue, Not now. 9 decisions: the way, the service, the key, the model, the language code, the consent, a polishing style, the microphone, the floating mic | 9 taps: My cloud key, the service, Paste key, Continue, Use for dictation, Continue, Allow microphone, Continue, Not now. 7 decisions: the way, the service, the key, the consent, polishing on or off, the microphone, the floating mic |
| My GPU server | 10 taps: My GPU server, Paste setup code, Import code, Save and use my GPU server, Add to flow, Back, Continue, Allow microphone, Continue, Not now. 6 decisions: the way, the code, the consent, a polishing style, the microphone, the floating mic | 7 taps: My GPU server, Import code, Use for dictation, Continue, Allow microphone, Continue, Not now. 6 decisions, the same six |

The two journey tests of S5 pin the "after" taps as ceilings: 9 and 7.

--------------------------------------------------------------------------------

## Slices

Eight slices, twelve pull requests: S3 is two and S8 is four. Each is small enough to review in one sitting. Amended 2026-12-10 (decided on 2026-12-10, the owner delegated the decision): the line read "nine pull requests" with S8 as one.

| Slice | What | Role | Needs |
|---|---|---|---|
| S1 | The consent sheet names the real position and has the "first" words. `useFirst`, for all three cards. The `cloud_allowed` setter | flows | this design merged |
| S2 | The Advanced route and page, the board order, Writing off the board, More trimmed, rows moved, the rule test rewritten, the `PRIVACY.md` paths | ui | S1, for the setter |
| S3a | `SpeechChoice.kt` with its table test, and every reader switched to it | flows | this design merged |
| S3b | The Speech page, with the phone card on the one placement rule | ui | S2, S3a |
| S4 | The Polishing page | ui | S2 |
| S5 | The guided cloud and server paths that return, from the Speech page and from first run | flows, security review | S1, S3b |
| S6 | First run: the polishing stage as one switch, the practice prompt, the two languages row | ui | S4, S5 |
| S7 | The plain key form | flows, security review | S5 |
| S8 | Model defaults: the asset, the strict refusal check and the one tap, the weekly job | flows and CI, security review | this design merged |

S8 is built as four pull requests: the bundled defaults file with its reader and the weekly check; the strict refusal check carried to the take's failure; the polishing path; the notice with its one tap. The fourth merges after S3b. Amended 2026-12-10 (decided on 2026-12-10, the owner delegated the decision): S8 was one pull request.

**The order.** The slices merge one at a time: S1, S3a, S2, S3b, S4, S5, S6, S7. Amended 2026-12-10 (decided on 2026-12-10, the owner delegated the decision): the order was S1, S2, S3a. Neither S2 nor S3a needs the other, and S2 is built on a `main` that already has S3a, so the two never sit open against the same base. The rest of the order stands. The Needs column is the least a slice needs to build. It does not mean that two slices may be open against the same base: S2 and S3a both edit `SettingsScreen.kt` and `SpeechSettingsScreen.kt`, and S3b and S4 edit the same lines of `Routes.kt`, `BabbleFlowApp.kt`, `RoutesTableTest`, `SettingsFinishedLookTest` and `AuditApp`. S8 is separate work, built as four pull requests (see the sentence under the table). Its fourth merges after S3b, because it also edits `FlowScreen.kt`, `OverlayErrors.kt` and `Routes.kt`.

**Releases.** After every slice `main` can ship, with one exception: nothing is released between S3b and S5. In that window a tap on My cloud key still does what the chooser does today, so the tapped card is not the marked card. S4 merges inside the window.

**Rules for every slice.**

*   The full gate of `AGENTS.md` passes before the push.
*   Every new, rewritten or deleted string changes in `values/` and all eight other languages in the same pull request. `python3 -I scripts/check_locales.py` passes.
*   No allow list of the layout or touch target audits grows. A new surface is fixed, not listed.
*   Every new guard is checked by mutation: remove the check, see a test fail, put it back. The pull request says which.
*   One user facing line under `## Unreleased` in `CHANGELOG.md`.
*   A slice edits only the main source files it names, and never a file under "must not touch".
*   A slice may change any test that pins behaviour it changes, and the pull request names each one. The lists below come from a search of the tests for what each slice changes: the row texts, the test tags, the `Routes` constants, the rewritten and deleted string keys and the changed signatures. The same search at the start of a slice is what counts.

### S1: the consent position, `useFirst`, the `cloud_allowed` setter

| | |
|---|---|
| Changes | `SpeechFlow.kt`: `joinPosition`, `useFirst` with the checked mode of `save`, `switchedOffBy`, `setCloudAllowed`, `save` carrying the stored `cloud_allowed` over under the setter's lock, and `addToFlow` placing through `joinPosition`. `FlowScreen.kt`: `AddToFlowDialog` takes its number from `joinPosition` and chooses the first body when the step will be the first active step (`joinsAsFirstActive`, amended 2026-12-10; it was position 1), `joinBodyRes` gains the three first variants, and the switch at the top calls `setCloudAllowed` and shows the failure line. Nine `strings.xml` files: 3 new |
| Must not touch | `FlowExecutor.kt`, `PhoneOnly.kt`, `RoutingMigration.kt`, `RoutingBackup.kt`, `Connections.kt`, `Routes.kt`, and every screen but `FlowScreen.kt` |
| Tests added | `SpeechFlowUseFirstTest`: the chosen step is first; phone steps keep their order and state; every other step is switched off and none is deleted, a second step of the chosen connection among them; a held step stays held; an existing step of the connection is moved, switched on, released and stamped, and keeps its id, model and language; a new Gemini step sits out private sessions and an existing one keeps its own choice; a step whose connection is gone is dropped; a flow that had the automatic last resort gains a This phone step; a chosen step that is not valid throws `StepNotReady` and the stored text is unchanged; a refused commit throws and a later read gives the old flow; a mirror that fails does not fail the call; `cloud_allowed` and `on_empty` do not change. For the phone: the This phone steps go first, the first is switched on and released, one is added when none is stored, and every service step is switched off with its consent stamp, its model and its language unchanged, and none is deleted. `switchedOffBy` names exactly the connections whose step `useFirst` then switches from on to off, never the target and never a connection that is gone. `CloudAllowedSetterTest`: it turns on with a missing key on the first cloud step and with a step whose connection is gone; with legacy keys and no flow it migrates first; when the migration fails nothing is written and it answers false; an unreadable stored value is left as it is; after a refused `commit()` it answers false and `SpeechFlows.load(c).cloudAllowed` is the old value; every other field of the stored JSON is byte for byte the same; a flow copied before the switch and saved after it leaves the switch as the setter put it. `JoinPositionTest`: the number equals the index `addToFlow` then produces, for an end placement, a first placement behind phone steps that cannot run, and a held step in place; `joinsAsFirstActive` is true behind a held step (number 2), behind a switched off step (number 2) and behind phone steps that cannot run (number 1), false behind an active step with a missing key (number 2) and behind a phone step that can run, and is judged by the steps left above a held step's place or an existing step's end place. `CloudAllowedSetterTest` also: with the flow removed after a migration that worked, it stores the default This phone flow with the asked value, in both directions. `FlowScreenTest` (Amended 2026-12-10): the sheet for each first body variant (a cloud service, your own server, Google Gemini) after [A held], then add B: step 2 with the first body; after [A switched off]: the same; after [A active with a missing key]: step 2 with today's body; after two active steps: step 3 with today's body; behind phone steps that cannot run: step 1 with the first body |
| Tests changed | `DeepgramConsentTest`, `SarvamConsentTest`, `GeminiConsentTest`: on their fresh flow the title now says step 1 and the body is the first body (today they pin "the steps above" for a step that lands first, `DeepgramConsentTest.kt:27-28`). `FlowScreenTest`: "Gamma joins your flow as step 3" (`:112`) and the held step in place (`:180`) keep their text; `theSwitchAtTheTopStoresPhoneAndMyServerOnly` runs through the setter and gains a case with a step whose key is missing. `LabelsAndWordingTest` (`:52-53`) follows the new `joinBodyRes`. `SpeechFlowWipeTest`, "a server added behind an installed phone model stays second", stays green: it now documents the Advanced way. Every test that turns Phone and my server only on by saving a flow with `cloudAllowed = false` calls the setter instead. A search finds the field set in 23 test files |
| Acceptance | A step added in Speech flow shows the number it really gets. A step that will be the first active step reads "When you dictate", whatever its number. Phone and my server only can be turned on and off while a step has no key, and no other save can turn it back. No screen calls `useFirst` yet |
| Depends on | this design merged |

### S2: the Advanced door

| | |
|---|---|
| Changes | `Routes.kt`: the constant `ADVANCED` and its row (title `settings_more_advanced_title`, Back label `routes_back_advanced`, parent Settings, Settings lit, bar shown), kept out of the outside names. `BabbleFlowApp.kt`: one `composable`. New `AdvancedSettingsScreen.kt`. `SettingsScreen.kt`: the steps, the badge, the helper line, the second group. `MoreSettingsScreen.kt`: four rows and the Advanced section leave. `SpeechSettingsScreen.kt`: the Speaker labels row leaves. `FlowScreen.kt`: the switch becomes the read only line. Strings: 2 new, 5 rewritten. `PRIVACY.md` lines 24, 46 and 131, and `docs/privacy.html` rendered again. `README.md` and `docs/PROVIDERS.md`: the paths to Models, Connections, My GPU server and Usage. `docs/GLOSSARY.md` already holds "Advanced", "service" and "backup", added with this design |
| Stays until its replacement lands | "Models on this phone" and "Speech flow" on the Speech page, until S3b. "Polishing flow" on the Polishing page, until S4. Until then each of those three screens has two standing rows, and the rule test lists them |
| Must not touch | `SpeechFlow.kt`, `FlowExecutor.kt`, `PolishFlow.kt`, `Connections.kt`, and the bodies of the expert screens: `ProvidersScreen.kt`, `ServerScreen.kt`, `UsageScreen.kt`, `PersonalVoiceScreen.kt`, `WritingSettingsScreen.kt`, `ModelsScreen.kt`, `SpeakerFlowScreen.kt`, `PolishFlowScreen.kt` |
| Tests added | `AdvancedSettingsScreenTest`: every row opens its route; the two switches write; a failed setter shows the line and leaves the switch; the Personal voice row shows only in a build that has it; the page has no English literal. `MovedPathWordingTest`: in each of the nine languages, no string names a moved screen by its old path. The test builds each old path from that language's own titles, "Settings, (screen)", and fails where it is not "Settings, Advanced, (screen)" |
| Tests changed | `SettingsStatusBoardTest`: rewritten as "The one row rule" says, with the S2 column. `SettingsFinishedLookTest` and `SettingsLocalisedScreensTest`: Advanced joins `show`, the file list and the Russian loop. `RoutesTableTest`: `advanced` joins the steps map, the parents list and the bar set, and a new case asserts that an outside `advanced` is unknown. `AuditApp`: `advanced` is visited, the visit to `speaker-flow` starts from it, and `advanced` joins `newScreens`. `AppUiTest` and `EditorialUiTest`: the board no longer shows Writing, and My GPU server, Connections and Writing are reached through Advanced. `SetupPolishStepTest`: "the writing text names the connection or points to settings" follows the rewritten `setup_polish_no_writing`. `FlowScreenTest`: the two switch tests move to `AdvancedSettingsScreenTest`, and the screen shows the line. `UserVisibleLiteralsGuardTest`: the new file joins `scanned`. `SettingsScreenshotTest` and `SettingsReviewShotsTest`: the board, More and Advanced. `FirstRunJourneyTest`: green |
| Acceptance | The board reads Speech, Polishing, Typing, More, Advanced. Every expert screen opens from Advanced exactly as before. Every old outside name opens the screen it opened before. Back from a cold link to Connections goes to the board. The layout and touch target audits pass on `advanced` at font scale 2.0 with no new entry |
| Depends on | S1 |

### S3a: the function and its readers

| | |
|---|---|
| Changes | New `SpeechChoice.kt`. `SpeechFlow.kt`: `SpeechFlows.choice`. `SettingsScreen.kt`: `settingsSummary` for the Speech line, `speechModels`, `providers`, and `speechStepName` naming a model that is not installed. `HomeScreen.kt`: `homeState`, the chip target, and the "Pair a GPU server" step folded into "Choose a speech connection". `StudioScreen.kt`: the status line name and its target. `SpeechPreview.kt`: `read`, with the language of `runs` and the private session flag. `SetupScreen.kt`: `setupProgress`. `SpeechSettingsScreen.kt`: the summary of "Change how speech is recognised" reads the function and shows the card's title, or the mixed title. `FirstRun.kt`: `summary` and both `phoneRoute` functions go. Strings: 4 deleted |
| Targets in this slice | The Home chip and the Recorder segment open Models when the step they name is the phone, else Connections. The folded Home step opens Connections. S3b points the last two at the Speech page |
| Must not touch | `FlowExecutor.kt`, `PhoneOnly.kt`, and the write side of `SpeechFlow.kt`: `save`, `addToFlow`, `usePhone`, `selectPhone`, `useFirst` |
| Tests added | `SpeechChoiceTableTest`: one case per row of the table, named by its row number, asserting every output: the card, `first`, `runs`, `phone`, `more`, `phoneBackup`, `backupAction`, the status, `heldNames`, `privateSkip` and the flags. Rows 31a and 31b are read a second time as a private session, and only `runs`, `runsName` and `runsClass` differ. `SpeechChoiceAgreementTest`: for each row, the steps of E that can run are the steps that `SpeechFlows.resolve` gives for `SpeechFlows.effective` and that `StepFilters.skip` lets through, in the same order. No step of E can run exactly when `resolve` throws or `StepFilters.skip` rejects every step it returns. Mutation: remove the `cloud_allowed` filter and a row must fail, and add the last resort after the drops and row 15b must fail. `SpeechChoicePurityTest`: `SpeechChoice.kt` imports nothing from `android` or `androidx`. `SpeechChoiceUpgradeTest`: fixtures of flows as 0.33.3 stored them, beside `app/src/test/resources/prefs/v0_14_mix.xml`; the stored text is unchanged after a read, `SpeechFlows.resolve` gives the same steps before and after, and each fixture gets its card. A test that `SpeechFlows.choice` never calls `nativeAvailable`. The Recorder status line, amended 2026-12-10 (the owner delegated the decision): for a phone step limited to one language with a cloud step behind it, the line names the step the badge describes in each language of the pair, before and after a flip of the toggle (`StudioUiTest`, and `recorderStatusRoute` in `SpeechChoiceReadersFollowUpTest`); row 31a read as a private session names no step, and the same flow with the switch off names the first step |
| Tests changed | `SettingsSummaryTest` and `SettingsStatusAccuracyTest` (the Speech line). `SpeechFlowWipeTest`: "the settings summary reads the real flow", "a held or switched off step does not make Home ready", "a step whose key is missing does not make Home ready". `FirstRunTest`: "the phone route is derived from the saved choice, so a mirror reset cannot flip Home" is rewritten against the function, and the "Not chosen yet" case goes. `HomeRecordCtaTest`: `noSpeechConnectionKeepsThePairServerCta` expects "Choose a speech connection". `FirstRunUiTest`: `settingsReopensTheChooserAndAChoiceReplacesIt` stays green, because the row's summary is the card's title, "On my phone". `HomePairReadyTest`, `FlowEdgeCasesTest`, `ProvidersFirstRunTest`, `PhoneOnlyGateTest`, `VoiceKeyboardSetupTest` and `SetupFlowFixesTest`, where they read `homeState`, `phoneRoute` or `setupProgress`. `LabelsAndWordingTest`, `KeyboardLanguageTextTest`, `LanguageToggleTest` and the Recorder badge tests, where they build a `SpeechPreview`. `SettingsScreenshotTest`, where it shows the Home step |
| Acceptance | With Phone and my server only on and a cloud service before the phone, Home, the Recorder and Settings all say the phone. With a cloud only flow under that switch, Home is not ready. An upgraded install no longer reads "Not chosen yet". Nothing is written by a read |
| Depends on | this design merged |

### S3b: the Speech page

| | |
|---|---|
| Changes | `SpeechSettingsScreen.kt`: the page, which now takes the notes list. Its three old rows leave. `FirstRun.kt`: the three cards become a shared `SpeechChoiceCards`, and `ChoiceCard` gains the marked and the unavailable look. The phone card asks `SpeechFlows.switchedOffBy` for its dialog, then calls `SpeechFlows.useFirst` for the phone and then `FirstRun.choose`, whose phone branch no longer touches the flow. `providersLostByPhone` goes. `SpeechFlow.kt`: `selectPhone` is deleted, and nothing else changes there. `ModelsScreen.kt`: `activate` catches a failed `usePhone` and shows `flowscr_err_add` as a problem. `HomeScreen.kt`, `StudioScreen.kt`, `OverlayErrors.kt`: the targets of the entry point table. `Routes.kt` and `BabbleFlowApp.kt`: the `welcome` row, its constant and its `composable` go, and the alias stays. Strings: 6 new, 5 deleted. `PRIVACY.md` line 37, and `docs/privacy.html` rendered again |
| Must not touch | `SpeechFlow.kt` beyond deleting `selectPhone`, `SpeechChoice.kt`, `FlowExecutor.kt`, `Connections.kt`, `ProvidersScreen.kt`, `ServerScreen.kt`, `GuidedSetup.kt`, and the rest of `ModelsScreen.kt` |
| Until S5 | A tap on My cloud key or My GPU server does what the chooser does today: `FirstRun.choose`, then Connections or My GPU server opens. A service added that way still lands behind the phone, as today, and the page then shows the mixed row. The cards open those two screens with `Routes` constants, not with the route `FirstRun.choose` returns, so the rule test can see them. The status row of a marked service has no "Change" yet. Nothing is released in this state |
| Tests added | `SpeechSettingsScreenTest`: one case per page state of the table; the marked card has the selected state; an unavailable card is not a button and reads its reason, the phone card on a device without the phone engine among them; the backup action shows only where `backupAction` is `ADD`, and a tap whose `usePhone` throws shows "Could not add it"; "Use only this phone?" shows only when a step that is switched on would be switched off, names each, deletes no step and writes what the table says; a phone choice that cannot be stored shows "Could not save the change on this phone. Try again." and writes nothing else. A Models case: choosing a model while `usePhone` throws shows "Could not add it" and the screen stays up. Each guard is mutation checked |
| Tests changed | `FirstRunUiTest`: `settingsReopensTheChooserAndAChoiceReplacesIt` is rewritten for the cards. The three tests that pin the wipe change. `phoneChoiceWithOtherProvidersAsksFirstAndNamesThem` reads the one sentence and then finds the service step stored and switched off, where it expects only the phone step today. `SpeechFlowWipeTest`, "the phone choice names what it would remove and asks nothing of a phone only flow", is rewritten for `switchedOffBy` and `useFirst`, because `providersLostByPhone` and `selectPhone` go. In the oss `SpeechFlowTest`, "first run phone choice collapses a stored multi step flow" becomes a test that `FirstRun.choose` leaves the flow alone. `FirstRunTest`: "the chooser route is known and sits under settings" and "each choice opens its own screen". `RoutesTableTest`: `welcome` leaves the shared names, the internal names, the titles and the parents, and still opens `speech`. `SettingsStatusBoardTest`: the S3b column. `SettingsFinishedLookTest`: the Speech page now has exactly one heading, the question. `AuditApp`: the `welcome` visit goes, the visits to `flow` and `models` start from Advanced, and the Speech page states and its dialog are visited. `CommonTaskTapsTest`: tasks 1 and 8 start at `settings-step-advanced`, at the same ceilings, 4 and 5. `AppUiTest` and `EditorialUiTest`: "Models on this phone" is reached from the status row of the marked phone card. `OverlayErrorsTest` and `ScreenSendersTest`: `speech` in place of `providers`. `FirstRunJourneyTest`: the literal "Change how speech is recognised" in `assertNoSettings` becomes "Advanced". `HomeScreenshotTest`, `SettingsScreenshotTest`, `SettingsReviewShotsTest`, `DesignReviewWordingTest`, `UnsupportedDeviceTest`, `PairSetupTest` |
| Acceptance | Every row of the table shows the page state it names. A tap on On my phone deletes no step: a service that was in use is still listed in Advanced, Speech flow, switched off, with its model. TalkBack reads the question as a heading, the marked card as selected and an unavailable card with its reason. The floating mic's Settings button, the Home step and the Recorder segment open the page. The audits pass on every state at font scale 2.0 |
| Depends on | S2, S3a |

### S4: the Polishing page

| | |
|---|---|
| Changes | `PolishingSettingsScreen.kt`: the page. It takes the private session flag, as the style screen does today: in a private session the Custom text and the sample stay out of saved state, and the sample follows the private session rule. Its two old rows leave. The switch, its one action with the hint, and the progress line of a running download are declared together there, as one shared composable, so that S6 reuses it in first run without touching `PolishStyleScreen.kt`. This is about where they are declared: the order of the page stays as its table gives it. `PolishStyleScreen.kt`: `PolishStyleContent` becomes the page body, with the other statuses of the table and the mapped sample refusals; `PolishStyleScreen` goes; the line limit on descriptions goes (`:174`). `PolishFlowScreen.kt`: `AddToPolishFlowDialog` gains the simple look and a callback that fires only on the confirm, and nothing else. `Routes.kt` and `BabbleFlowApp.kt`: the `polish-style` row, its constant and its `composable` go, and the alias stays. `StudioScreen.kt`: "Edit your polishing style" opens `polishing`. `StudioTranscription.kt`: the hint constant. `docs/PROVIDERS.md`: the path. Strings: 4 new, 2 rewritten, 3 deleted |
| Must not touch | `PolishFlow.kt`, `AutomaticCleanup.kt`, `PolishExecutor.kt`, `PhoneModelUi.kt`, and the rest of `PolishFlowScreen.kt` |
| Tests added | `PolishingPageActionTest`: each of the four cases; opening the page writes nothing; the switch turned on with nowhere to run runs the action; a declined consent leaves the switch off and the hint visible; case b turns polishing on after "Use for polishing" and not after "Not now"; the simple sheet has the simple title and buttons and the Advanced sheet keeps today's; case a writes with no prompt; nothing is written on a dismissed dialog; Custom with only a This phone step counts as nowhere to run; a This phone step whose model is downloading shows its progress and no hint; on a phone that could run a larger model, a running download of the model of `setupRecommendedModel` shows that model's name and its progress, no hint and no second download; with On this phone only on, only case a is offered and the paused line shows otherwise; the sample shows "Polishing is off" while the switch is off and never repeats the hint; the Custom line is hidden when a later step can run Custom |
| Tests changed | `CommonTaskTapsTest`: task 3 is `settings-step-polishing` then `polish-style-polished`, and its ceiling goes from 3 to 2, with the table in its comment. `ConnectionScreensTest`: the Custom on the phone words and the status action. `PolishStyleScreenTest`: the hint, "the screen is a route under Settings with a title", the style row tests and the `settings_polishing_flow_fillers` line, which leaves the page with its row. `PolishStylesHistoryTest` (`:169`, `:184`): the hint. `PolishFlowScreenTest`: "the switch with no step says to choose a model and stays off" becomes the one action. `ProvidersSaveAtOnceTest`: "the Polishing step opens the Polishing flow". `AppUiTest`: Polishing flow is reached through Advanced. `CardInsetTest` and `EditorialUiTest`: `Routes.POLISH_STYLE` is gone. `PolishSwitchOnePlaceTest`: green, the switch is still declared once. `PolishSampleScreenTest`. `HomeScreenshotTest`, where it taps "Polishing style". `SettingsFinishedLookTest`: the Polishing page has the style and sample headings and none that repeats the page title. `SettingsStatusBoardTest`: the S4 column. `RoutesTableTest`: `polish-style`, as `welcome` in S3b. `AuditApp`: the `polish-style` visit goes and the `polish-flow` visit starts from Advanced. `layout-audit-allowlist.json`: its five `polish-style` entries are deleted and `ALLOWLIST_CEILING` goes from 44 to 39 (`WholeAppLayoutAuditTest.kt:88`). The same faults must not appear on `polishing` |
| Acceptance | The four styles are one tap from the board row. Turning polishing on never ends in a bare refusal. The page says what Custom does on a phone model. `polish-style` opens the page from inside and outside the app |
| Depends on | S2 |

### S5: the guided paths

| | |
|---|---|
| Changes | New `GuidedSpeech.kt`: the service list, with its "Another service or server" row in first run only, the confirm, the server code dialog with its "Enter the address by hand" button, the confirm's writes and its undo, and the rules of "What the path keeps, and where". `SpeechSettingsScreen.kt`: the cards and "Change" open the paths, and the private sessions line. `GuidedSetup.kt`: `FirstRunFlow` opens the paths, goes on to Polishing and works out its path from the function. `BabbleFlowApp.kt`: the `leftForRoute` wiring stays only for the two links that leave first run, the "Another service or server" row and "Enter the address by hand". `FirstRun.kt`: `finish`. `Connections.kt`: `discard`, which removes a record this tap created, or puts a paired server's remembered record and token back. `ProvidersScreen.kt`: `ConnectionEditor` gains the mode for this path: the button reads "Continue", nothing is saved, Name and Base URL cannot be edited, and the connection, the key and the clipboard stamp are handed back in memory. Strings: 7 new, and the confirm reuses `speech_use_switches_off` of S3b. `PRIVACY.md` lines 37, 48 and 49, and `docs/privacy.html` rendered again. `AGENTS.md`, invariant 11: "cleared after Save" also names the confirm |
| Must not touch | `FlowExecutor.kt`, `KeyCheck.kt`, `SecureKeyStorage.kt`, `OpenRouterSignIn.kt`, `ConnectReturnActivity.kt`, `KeyFromTextMenuActivity.kt`, `ServerScreen.kt`, the manifest |
| Tests added | `GuidedCloudPathTest`: a new service ends as `[chosen, this phone]` with every other service switched off; "Not now", Back and a swipe at each stage leave the connections, the key slots and the flow byte for byte unchanged, and each ends the browser panel session; a saved service is offered first and its key is not asked; the marked service asks for a new key; a new key for a Deepgram connection on a regional host keeps its host, holds nothing and keeps the writing choice; a custom connection is not on the list; a new service whose preset title another connection already holds is saved under the title made unique, and the confirm succeeds; the list of first run ends with "Another service or server", which opens Connections, and the list of Settings has no such row; an existing Gemini step that allows private sessions shows the "are sent" line; with the test key store (`FakeAndroidKeyStore`) failing after the record commit, the record is discarded and the sheet says "Could not add it"; with it failing inside the mirror, the choice succeeds and no error shows; a `StepNotReady` shows "needs setup"; `discard` refuses a connection this tap did not write; a rotation at each stage keeps the stage, and a confirm restored without its key returns to the key form; leaving the path for another screen ends the session. `GuidedServerPathTest`: the same for a setup code, with the HTTPS line in the Play build and a revealed code hidden again when the activity stops; a failed confirm for a server that had a record puts the remembered record and its token back together, and never leaves the old token on the new address; a server that is already paired and has no step gets a step with a blank model, which runs the server's default; a rotation on the confirm of a server that is already paired stays on the confirm, with no code asked; under the code field, "Enter the address by hand" opens My GPU server, and in Settings it writes nothing; in first run it notes the choice as pending, and once a server is saved on that screen Back lands on the Polishing stage as "Step 2 of 4". `FirstRunCloudJourneyTest`: the cloud path reaches Home with no Settings route visited, no Back and at most 9 taps; after a confirm, Back and On my phone, the dialog names the service, its step is still stored and switched off, and the header total changes only at the chooser; a rotation on the Polishing stage keeps "Step 2 of 4". A server journey with at most 7 taps. `GuidedPhoneOnlyTest`: with On this phone only on, the seams count zero calls on the whole path (`GuidedKeyChecks.run`, the sign in start and the model list read), and the confirm refuses on all three ways in; with Phone and my server only on, the cloud confirm refuses. Each guard is mutation checked. `GuidedWordsTest`: no string these screens use holds a word that stays behind Advanced. `CommonTaskTapsTest`: a new task 9, a cloud key after phone setup, with a preset connection and a ceiling of 6 |
| Tests changed | `FirstRunUiTest`: `myCloudKeyOpensProviders`, `backingOutOfConnectionsWithoutSavingShowsTheChooserAgain`, `myOwnServerOpensPairing`, and the end of `backFromTheModelStepReturnsToTheChooserWithNothingStored`, which taps My cloud key and expects Connections. `FirstRunProviderContinuesTest`: all four cases, with no manual Back, and "back from polishing returns to the chooser" now finds the card marked. `ProvidersFirstRunTest`: the cases that drive first run through Connections move to the "Another service or server" row. `GuidedSetupProviderPathTest`: green. `GuidedSetupUiTest` and `FloatingMicStepTest` in the oss tests: the new signature of `FirstRunFlow`. `GuidedConnectEditorTest`, `OpenRouterSignInTest`, `KeyFromTextMenuSecurityTest`: the editor's mode for this path. `SettingsStatusBoardTest`: the S5 column, and `GuidedSpeech.kt` joins the simple page files. `AuditApp`: the list, the confirm and the code dialog are visited |
| Acceptance | From the Speech page and from first run, a cloud key ends in use and first, with one confirm. Nothing is stored before it. Setup continues by itself. A server can still be paired from a typed address and token, from Settings and from first run. Task b takes 6 taps and 4 decisions, counted the way today's 10 taps and 6 decisions are counted |
| Security review | Independent, before merge: where the key sits between the form and the confirm, the order of the writes and the undo, every way out of the path, both privacy switches at the confirm, the sign in return after a rotation and after Android closed the app |
| Depends on | S1, S3b |

### S6: first run

| | |
|---|---|
| Changes | `SetupPolishStep.kt`: the stage becomes the heading, the one line and the one switch. `SetupStyle`, the phone model row with its chooser, the Writing text and the helpers of `SetupPolish` that only they use go. `setupRecommendedModel` stays, because the stage still hands its model to the dialog of case c. `PolishingSettingsScreen.kt`: the shared composable that S4 declares there, with the switch, its one action and the progress line of a running download, gains a first run flag. With the flag, the action button never shows, the later line takes the place of the hint and shows only after a tap that could not turn the switch on, the dialog of case c gets the model of `setupRecommendedModel`, and the held notice is text. The comment above `PolishingSettingsScreen`, which says the switch lives only there, is updated to the rule as it now reads. `PolishStyleScreen.kt` is not touched. `GuidedSetup.kt`: the stage title, the practice card and `PRACTICE_SENTENCE` go, and the English `title` field of `SetupStage` goes. `FirstRun.kt:219`: the two languages row leaves the chooser. Strings: 1 new, 1 rewritten, 18 deleted |
| Must not touch | `PolishStyleScreen.kt`, `PolishFlow.kt`, `SpeechFlow.kt`, `PairSetup.kt`, `SetupScreen.kt`, the microphone and floating mic stages |
| Tests added | `SetupPolishStageTest`: the switch starts off on a fresh install; Continue writes nothing; no style, no Custom editor, no sample and no Learn more show; turning the switch on turns polishing on with no dialog when a polishing model is on the phone, opens "Use (name) for polishing?" for a cloud user and the phone dialog for a phone user; that dialog names the model of `setupRecommendedModel`, also on a phone that could run a larger one; a fresh stage shows the switch and its one line, and no later line; a decline leaves the switch off and shows the later line and no button, and a second tap on the switch opens the same dialog again; a tap in case d, and one with On this phone only on and no polishing model on the phone, leave the switch off and show the later line and no button; a held step shows its notice as text, with no row and no link; a running download shows its progress and Continue stays available; on a phone that could run a larger model, a running download of the model of `setupRecommendedModel` shows that model's name and its progress, no hint and no second download |
| Tests changed | `SetupPolishStepTest`: the cases that pin the old stage are rewritten or go. Those that go with the styles: "light and polished write the style and off writes none", "off disables the flow and light or polished turn it back on", "picking a style on an empty flow does not switch the flow on", "the first radio reads the flow and the saved style", "the first run names the styles with the shared strings" and the two "polished" cases about the Light note. Those that go with the model row and the Writing text: "the writing text names the connection or points to settings", "the screen shows the step, the model row and the writing text", "the buttons report their taps", "a phone that fits no model shows the reason and no model block", and the cases of the helpers that only that row uses. The cases of `setupRecommendedModel` stay, because first run still offers that model: "the recommended model is the fastest one the phone memory and ABI allow" and "setup asks LocalPolishChoice, so a model that skipped the language is passed over", and with them "storage never removes the recommendation". "setup has six stages with the polish step between model and microphone" reads the new title, and "a running download shows progress and Continue stays available" reads the progress line. The `addPhone` cases stay. `SetupFlowFixesTest`: its four cases of the old stage go, the two about Continue and the two about the stays off line. `PolishSwitchOnePlaceTest`: its cases stay green, because the stage calls the composable that `PolishingSettingsScreen.kt` declares. Its class comment, which says no other screen repeats the switch, is updated to the rule as it now reads, and it gains a case: the first run stage shows the switch exactly once. `GuidedSetupTest` and `GuidedSetupUiTest` in the oss tests: the constant. `UserVisibleLiteralsGuardTest`: `GuidedSetup.kt` and `SetupPolishStep.kt` join `scanned`, and `allowed` may only shrink. `PairSetupTest`: the chooser no longer hosts the row. `FirstRunJourneyTest`: its polishing step reads the tag `setup-style-light`, which goes, so it reads the switch instead. `GuidedSetupProviderPathTest`: green. `AuditApp`: the first run visits |
| Acceptance | On a fresh install the polishing stage shows one switch, off, with one line and no later line, and stores nothing on Continue. No style is shown. A tap that could not turn the switch on leaves it off and says where polishing can be turned on later. A phone user is offered the phone model that first run recommends today. The practice asks for any sentence, in the phone's language. The chooser has three cards and nothing else |
| Depends on | S4, S5 |

### S7: the plain key form

| | |
|---|---|
| Changes | `ProvidersScreen.kt`: the plain form, built on the editor's own key functions (`applyKeyText`, `pasteKey`, `checkPastedKey`, `signIn`, `keyForRequest`), with no second copy of them, with the show toggle switched off when the activity stops, and with a key check that shows its headline only. `GuidedSpeech.kt`: uses it. `PRIVACY.md` line 49 and `docs/privacy.html`. Strings: 3 rewritten |
| Must not touch | `KeyCheck.kt`, `KeyCleaner.kt`, `SecureKeyStorage.kt`, `SensitiveClip.kt`, `BrowserPanel.kt`, `OpenRouterSignIn.kt`, `GuidedKeyInbox.kt`, the manifest. The expert editor looks and behaves as before, apart from the three reworded strings |
| Tests added | `PlainKeyFormTest`: only the listed controls exist; the name and the address cannot be edited; a key check goes to the service's own host and nowhere else; the key is not in saved state, and after a recreation the field is empty and the form says so; a revealed key is hidden again when the activity stops; the clipboard is cleared after the confirm only when it still holds the pasted item; a key of the wrong shape is not sent without "Check anyway"; On this phone only sends nothing; Continue is enabled by a key and not by a check result; a key check result shows its headline with nothing in brackets, and a check that throws shows "Could not check the key". `GuidedWordsTest` gains the fixed list of the form's lines and the eight notes |
| Tests changed | `GuidedConnectEditorTest` and `AddProviderEditorTest`: green, the expert editor is unchanged. `KeyFromTextMenuSecurityTest` and `OpenRouterSignInTest`: green against the form. `PresetNotesTest`: the two reworded notes. `AuditApp`: the form is a visited surface, beside `connection-editor-guided` |
| Acceptance | The guided path shows the key and nothing else. No path lets a key reach a host that is not the service's own |
| Security review | Independent, before merge |
| Depends on | S5 |

### S8: model defaults

The decisions and the file names are in [ADR-0017](../adr/0017-model-defaults.md). This table is what a coder needs to start.

| | |
|---|---|
| Changes | A new bundled asset with the four preference lists, beside `app/src/main/assets/usage-prices.json`, and the reader of it. The ADR's working names are `model-defaults.json` for the asset, `ModelRefusal` for the check, `model-freshness.yml` for the workflow and `check_model_defaults.py` for the script. One shared strict check that replaces `mentionsModel` in `OpenAiTranscriptionEngine.kt` and is called from `GeminiSpeechEngine.kt`, `DeepgramSpeechEngine.kt` and the polishing path in `AutomaticCleanup.kt`, with `PolishExecutor.kt` for `neverWorksAgain`. The flag and the step's id on their way to the notice: `SpeechEngine.kt` (`SpeechOutcome.Failed`), `FlowExecutor.kt` (it names the step that failed), `StudioTranscription.kt` (`SpeechFailed`), `StudioViewModel.kt` (`StudioFailure`), `Problems.kt` (the sentence). The notice and its one action: `StudioScreen.kt`, `OverlayErrors.kt` with `DictationOverlayService.kt`, `VoiceKeyboardPanel.kt`, and the dialog the app shows when one of the last two opens it, in `BabbleFlowApp.kt`. `FlowNotice.kt`: `reasonOf` answers `SETUP` for a refused model. `FlowScreen.kt`: `stepStatus` reads a stored setup problem as "Needs setup". A route argument that names a step, in `Routes.kt`, for the app's own navigation only. A new weekly workflow under `.github/workflows` and a new script under `scripts` with its offline tests under `scripts/tests`. `docs/PROVIDERS.md` and `docs/RELEASING.md`. Strings: 2 new |
| Must not touch | `Connections.kt` beyond what the ADR says: `speechModel` and `textModel` stay text and `defaultModel` stays pure. `SpeechSettingsScreen.kt`: the Speech page gets no action. `scripts/check_key_pages.py` stays out of the weekly job. No stored cache. No price or date in the picker. No trace code |
| Tests added | The classifier cases from real error bodies: a "maximum context length" 400 is not a refused model; a `model_not_found` 404 is; a 400 with `param` `model` is; a 404 whose body names the step's model is; a 404 that says "model" and does not name the step's model, such as a data policy answer, is not; a Gemini 404 that names the model is; a Deepgram 400 whose `err_msg` names the model is; a language 400 is not; an HTML 404 is not. The asset: exactly four lists, exact ids, no duplicate, each first entry equal to its preset field. The one tap: it offers the first entry that is not the refused model; a service with one default offers that default to a step on another model; a step on the only known model gets "Choose a model"; the tap saves only that step, and a dismissal saves nothing; the floating mic and the keyboard change nothing themselves. The step id is never an outside name: `RoutesTableTest` asserts that `Routes.isKnown` refuses the step argument. The simple cloud path makes no list request, counted at the model list seam. `stepStatus` reads "Needs setup" after a stored setup problem. The script, offline, on fixtures |
| Tests changed | `OpenAiTranscriptionClassifyTest` and the oss `GeminiSpeechEngineTest`, where they assert the loose rule. The polishing notice tests for the cloud 422 words. `OverlayErrorsTest`, `FlowNoticeTest` and the `stepStatus` cases of `FlowScreenTest`. `PresetNotesTest`, `ModelDiscoveryTest` and `PriceTableTest`: green |
| Acceptance | A refused model gives one notice with one action. Nothing changes a step's model without that tap. The weekly job fails loudly and says that its live checks cover two of eight services |
| Security review | Independent, before merge: the classifier reads a service's error body and the weekly script reads downloaded lists, and both are input the app does not control. The reviewer also confirms that the floating mic's error still does nothing in another app, so the accessibility disclosure of `AGENTS.md` invariant 7 does not change |
| Depends on | this design merged. Built as four pull requests (see Slices); the fourth, the notice with its one tap, merges after S3b. Amended 2026-12-10 (the owner delegated the decision): the cell read "It merges after S3b" for S8 as a whole, which held all four behind S3b |

--------------------------------------------------------------------------------

## Phone checks, accessibility and the layout audit

### Phone checks before the release that carries this

They do not block a merge. They block the release. They run on the oss `spike` build, which installs next to the real app.

1.  **The Advanced door.** Open every row. Back returns to Advanced. A notice that opens Connections or Models goes Back to the Settings board.
2.  **The guided cloud path with browser sign in.** Sign in with OpenRouter from the Speech page and from first run. Then two more times. With the phone rotated while the browser is in front and the app still alive: the key arrives in the form. With the app closed by Android while the browser is in front: the form says to sign in again and nothing was stored.
3.  **The guided cloud path with a pasted key,** for one service with a key shape and one without.
4.  **The guided server path,** with a real setup code, from first run. Then once with "Enter the address by hand": My GPU server opens, and after the server is saved there Back lands on the Polishing stage.
5.  **"Another service or server" in first run:** it opens Connections, and after a local or a custom server is saved there, Back lands on the Polishing stage.
6.  **On my phone with a service in use:** the dialog names the service. Afterwards the service is still listed in Advanced, Speech flow, switched off, and its switch there turns it back on.
7.  **The backup action:** with a phone model ready it shows under a marked service or the marked server and takes one tap. With none ready it does not show, and choosing a model in Models makes this phone the backup.
8.  **The Speech page with TalkBack:** the question, each card, its state, the status row, the backup action.
9.  **The first run polishing stage:** one switch, off. Turned on, it offers the service to a cloud user and the phone model of today's pick to a phone user. A decline leaves it off and shows the later line, which is not there before the tap, and no button ever shows.
10. **On this phone only** turned on from the voice keyboard while the key form is open, and again while the server confirm is open: nothing is sent and the confirm refuses.
11. **The largest text size** on the Speech page, the Polishing page, Advanced, the key form, the confirm and the first run polishing stage.

### Accessibility

| Topic | Rule |
|---|---|
| TalkBack, the cards | Each card is one focus stop with its title and its line. The marked card carries the selected state and a decorative check, so the state is read once. An unavailable card is not a button and reads its reason as its state |
| TalkBack, headings | The question is the Speech page's one heading. The Polishing page has "Polishing style", "Your custom style" when shown, and "Try it on a sample". No heading repeats a page title. Advanced has its four group headings |
| TalkBack, actions | "Change" is the click label of the service row. The backup action is a button. The mixed row and the held notice say where they lead |
| TalkBack, changes | Marking a card, a key check result, "Could not add it", "Could not save the change on this phone. Try again." and the later line of the first run polishing stage are announced, as status lines are today |
| Large text | Every new surface passes the layout audit at font scale 2.0 in a 320dp wide window: no clipped line, no word broken in the middle, no line limit that cuts text. Card lines and style descriptions wrap with no line limit |
| Touch targets | Every control is at least 48dp in both directions. Cards keep their 72dp minimum height (`FirstRun.kt:231`) |
| Colour | A marked card is a check icon and a state, never colour alone. A problem line has an icon and words |
| Motion | No new motion. The sheet and the dialogs use the existing components, which respect the reduce motion setting |

### The layout audit rule

*   `layout-audit-allowlist.json` holds 44 entries and `touch-target-allowlist.json` holds 2. Both ceilings are asserted (`WholeAppLayoutAuditTest.kt:88`, `TouchTargetSweepTest.kt:247`) and may only shrink.
*   **No slice adds an entry.** A fault on a new surface is fixed in the slice that draws it.
*   **S4 removes five.** The `polish-style` entries go with that surface, and the ceiling goes from 44 to 39. A slice uses the numbers it finds on `main`, removes exactly the entries of the surface it removes, and lowers the ceiling by that many.
*   `AuditApp` visits every new surface, so the audits see it: `advanced`, each Speech page state, the service list, the key form, the confirm, the server code dialog, the Polishing page with the hint, each action and the simple consent sheet, the first run polishing stage with its later line, and the refused model dialog of S8. A surface that is not visited is not audited, so each slice adds its visits and asserts they ran (`AuditApp.newScreens`).
*   The sheet contract holds: swiping the service list away, a tap outside it or Back only close it (`AppSheetContractTest`).

--------------------------------------------------------------------------------

## For the iOS app

Nothing in this repository builds for iOS. What is shared is the spec below, not code.

| Platform neutral part | Where it is written |
|---|---|
| The five ideas and their names | "The ideas a user holds" |
| The vocabulary: which words a new user sees and which stay behind Advanced | the same part, and [GLOSSARY.md](../GLOSSARY.md) |
| The Speech choice: its inputs, the rule for E, the card table, the outputs and the statuses | "The Speech choice function". It uses no Android type |
| The table of stored states | "The table". Each row is one test case on both platforms |
| The placement rule, one for the three cards: the chosen way first, every other service switched off and none deleted | "New: `SpeechFlows.useFirst`" |
| The consent rule: one confirm that names the service and its host, nothing saved before it, the three bodies, and the one sentence for a service that stops being used | "The consent words" and "Nothing is saved before the confirm". A title, a body and two buttons fit a system alert |
| The backup sentence and when it is true, and the action that shows only when it is one tap | "The backup line and its action" |
| The Polishing page: one switch, four styles, the order of the one action. In first run, the switch alone | "The Polishing page" and "Polishing in first run" |
| The two privacy switches and what each one stops | The table rows 13 to 17 |
| The stored shapes | `speech_flow_v2`, `polish_flow` and `polish_style` are plain JSON and plain text, and can be read as they are |
| The model defaults | The bundled preference list of ADR-0017 is a file both apps can read |

| Android only | Why |
|---|---|
| The Typing page: the voice keyboard, the floating mic, voice commands through the overlay, the keyboard position | Android input method and accessibility service |
| The floating mic stage of first run and its disclosure | The same |
| Permissions and setup | Android permissions |
| "Speed up on-phone processing" | An Android engine setting |
| The browser panel, the sign in return through an app link, and the text menu action | Android components. The rule they serve, a key never leaves memory before the confirm, is shared |
| The Android Keystore slot for a key, and the Google account backup of the Play build | Platform storage |
| Personal voice, in the oss build only | A build flavour |
| The legacy mirror and `speech_choice` | They exist for older Android versions of the app |

On iOS, "On my phone" may be a model the app downloads or the system's own recognition. The card, its promise and its row in the table are the same.

--------------------------------------------------------------------------------

## Could not be built as decided

Each row is a decision that the code does not allow exactly as written. The nearest thing is what this document specifies.

| Decision | What the code forces | What this design does |
|---|---|---|
| The new function is a type named `SpeechChoice` | A data class of that name exists for Transcribe again (`StudioTranscription.kt:6`) | The file is `SpeechChoice.kt`. The types are `SpeechChoiceInput` and `SpeechChoiceOutput` |
| A simple choice switches every other step off and deletes none | `SpeechFlows.save` refuses any flow that holds a step whose connection is gone, even a switched off one (`SpeechFlow.kt:198`) | `useFirst` drops such a step. It can never run, and it is the only step a simple choice removes |
| Nothing is saved before the confirm, and the confirm saves everything | The connection, its key and the flow are three separate writes (`Connections.kt:303-336`, `SpeechFlow.kt:188-208`). They cannot be one transaction | A fixed order, a flow write that is either stored or thrown, and an undo that puts the connection and the key back when either write fails. For a paired server that got a new address, the undo cannot lift the holds that the save placed |
| `useFirst` saves through `SpeechFlows.save` | `save` stores the flow and then writes the mirror, which can throw. A failure could be reported for a flow that is stored | A checked mode of `save` for this caller: one checked commit, then the mirror as best effort |
| One setter changes only `cloud_allowed` | Every `SpeechFlows.save` writes the caller's copy of that value back (`SpeechFlow.kt:206`) | `save` carries the stored value over, under the setter's lock |
| "Add this phone as a backup" calls `SpeechFlows.usePhone` | `usePhone` switches an existing phone step on where it sits and never moves it (`SpeechFlow.kt:243-256`), so a phone step stored ahead of the service would become the first step. It also saves through `save`, which throws while the first active step has no valid key | The action is offered only when no phone step is stored ahead of the marked step and the status is `READY`, and the page catches a failed call |
| Table row 21 reads `NEEDS_OK` | When every step is switched off, no step is held, and the take fails with "Choose a speech connection in Connections" (`SpeechFlow.kt:404-405`) | The row is split. All held is `NEEDS_OK`. All switched off is `NOTHING_RUNS` |
| The function's outputs are the card, the first name, the backup, the status and three flags | Readiness never changes E, but a take starts on the first step that can run (`SpeechFlow.kt:388-408`). The Recorder badge would name a step that is skipped. And a page that worked out the rest again would drift | `runs`, and the few outputs a page needs so that it never works out E again: `first`, `phone`, `backupAction`, `heldNames`, `privateSkip` |
| The last fallback of the polishing action opens Polishing flow | First run must not open a Settings screen, and `FirstRunJourneyTest` proves it | In first run a tap in that case leaves the switch off and shows the later line, as text. The held notice is text there too |
| A cloud key after phone setup takes 3 decisions | The count that gives 6 decisions today includes giving the key | 6 taps and 4 decisions, counted the way today's 10 taps and 6 decisions are counted |
| The Speech page ships before the guided paths | S3b comes before S5 in the slice order | Until S5 the cloud and server cards do what the chooser does today, and nothing is released in between |
| Local and custom presets stay off the service list, and the cloud path of first run opens no Connections screen | First run has no other door for such a connection, and its Model stage has no skip (`ModelStepContent`). A person whose only engine is a custom or local server could finish first run only by downloading a phone model, and on a phone that cannot run the phone engine (table row 27a) not at all. Today the cloud card takes them to Connections | Decided: in first run only, the list ends with one row, "Another service or server". It does what the cloud card does today: it notes the choice as pending, opens Connections and leaves first run, and setup goes on at Polishing once a connection that can transcribe is saved (`speech_choice_pending`, `FirstRun.completeSaved` and the `leftForRoute` wiring, kept for this row and for "Enter the address by hand" on the server step). The eight listed services never open Connections. In Settings the list has no such row, because Advanced is there |
| A saved connection that can transcribe and is not in use is offered first, so its key is not asked again | The key form and the confirm of the simple path are built from a preset: its name, its address, its note and its key check. Such a form must never be shown for a connection on another address | A saved connection is offered only when it was made from a listed service and its address is still that service's own. One on a custom public address, on the user's own network or with no preset is not offered, and stays in Advanced |

## Choices made where the decisions were silent

| Point | Choice |
|---|---|
| The name of the placement function | `SpeechFlows.useFirst`, one function for the three cards, with `switchedOffBy`, `joinPosition`, `setCloudAllowed`, `Connections.discard` and `FirstRun.finish` beside it |
| The one sentence for a service that stops being used | Its key is `speech_use_switches_off`, new in S3b, and `first_run_phone_only_body` goes. A step whose connection is gone is not named, because it is dropped and could never run, so `first_run_removed_connection` goes too |
| The phone card in first run | `useFirst` runs on the confirm of the dialog, where `selectPhone` runs today. With nothing to switch off, the Choice stage still stores nothing |
| Which stored step of a connection is the chosen one | The first in stored order. It keeps its own model and language, so a model the user picked in Advanced survives a simple choice |
| The automatic last resort on a simple choice | `useFirst` stores a This phone step when the last resort applied, so the phone net that was there stays |
| Two models of one service | The mixed state, by the letter of the card rule |
| Where a service's note shows | On the key form, not under each row of the list |
| A service that is saved already | It is listed once, as the saved service, and used as it is stored. A second account of the same service is added in Advanced |
| "Not now" on the confirm | It closes the whole path and drops the key from memory |
| The model and the language of the server's step | The ones in the setup code, as pairing does today (`ServerConfig.kt:40-48`). With no code in memory, a blank model and "auto", which is the server's default. "The default model and automatic language" holds for a cloud service |
| How a paired server's record is put back | By `Connections.discard`, given the remembered record and token, with no validation |
| The data use chip where the app picks the model | One simple variant, `use_chip_passes_on` |
| A Gemini step that already allows private sessions | A second simple line says so, `speech_use_private_use` |
| A step that sits out private sessions | A line under the status row, and the Recorder badge reads with the Private session switch |
| The `welcome` route | It goes like `polish-style`: the name stays as an alias of the Speech page |
| `advanced` as an outside name | It is not one. No sender needs it |
| Home's "Pair a GPU server" step | It folds into "Choose a speech connection", and both open the Speech page |
| Where the Home chip and the Recorder segment lead | Models when the step they name is the phone, else the Speech page |
| The status words under a marked service | The existing `stepStatus` words, so "Key rejected last time" shows where the floating mic sends the user |
| Where the one tap for a refused model shows | With the failed take. The floating mic and the keyboard open the app, which shows the action. The Speech page shows "Needs setup" |
| The first run polishing stage | The switch is drawn as on the Polishing page, with its state line, and the one line is the body the stage has today. With nothing to offer, a tap on the switch shows the same later line as after a decline. The line is not there before a tap. A download shows one progress line and "You can keep going", as today |
| A failed `usePhone` on the Models screen | Shown in its status line, with `flowscr_err_add` |
| The `PRIVACY.md` sentence on services that are switched off | S3b adds it for On my phone, and S5 widens it to the two service cards |
| The Writing tools paragraph of first run | It goes, and the stage is titled "Polishing" |
| The line on the board under Advanced | "Speech and polishing order, services, models and writing" |
| The Phone and my server only row on Advanced | It moves as it is, with its long text and its two notes |
| An unreadable stored flow and the `cloud_allowed` setter | Nothing is changed and the switch says so, as ADR-0016 decides |

## Alternatives considered

### The two other concepts

| Concept | What it offered | Why it lost |
|---|---|---|
| Outcome presets: two questions, a three way privacy answer and then a style | The cleanest model on paper | Its answer comes from the privacy switches, not from the flow, so most current phone users would see the widest answer marked. It turns On this phone only on by default, removes the "Polish my dictation" switch and merges the consent into a dialog that cannot be a system alert |
| Shared core: one question on day one and defaults for the rest | The shortest first run | It deletes first run stages that are in use, points old screen names at the expert page, and adds a downloaded polishing model to the flow by itself |

The pure function with a table test, the check list look of the cards and the own row for Phone and my server only come from the second. The status row under the marked card, the backup sentence that shows only when true, and "saved only on confirm" come from the first.

### For each decision, the option that lost

[ADR-0016](../adr/0016-simple-by-default.md) lists the options that lost for the mark, the stored flag, the silent backups, a phone card that deletes, a backup action that opens Models, the styles on the first run stage, the setter, the parents of moved routes and a default style that is on. The rest are here.

| Decision | The option that lost | Why, in one line |
|---|---|---|
| The chosen service goes first | Add it at the end, as today | The card would be tapped and the phone would still answer |
| A tap only chooses | A marked card opens its details | One control would do two things; the status row is the visible way |
| Saved only on the confirm | Save the connection when the key form closes | A declined consent would leave a key stored |
| No old name opens Advanced | Point `flow` and `models` at Advanced | An outside notice would land a new user on the expert page |
| One Polishing page | Keep the separate style screen | Three screens for one switch and four choices |
| The switch runs the one action | Keep the refusal with a message | A refusal does not say what to do |
| The two languages row leaves the chooser | Keep it on every setup route | It can start downloads before a way is chosen |
| Practice asks for any sentence | Keep the fixed sentence | It is English in every language |
| The key form asks only for the key | The full editor on the guided path | Name, address and test fields are decisions a new user cannot make |
| The app picks the model | Show the model sheet | A model id is the plainest piece of jargon in the app |
| The note sits on the key form | A note under every row of the list | Eight notes of several sentences make the list unreadable at large text |
| A service the user already saved is offered first | Always ask for a key | The key is already on the phone |

## Risks

| Risk | Likelihood | Impact | What limits it |
|---|---|---|---|
| A user who relied on a second service as a silent backup loses it after a simple choice | Medium | Medium | The confirm, or the dialog of the phone card, names what it stops using. The step stays in Advanced, Speech flow, where its own switch turns it back on |
| A service that is switched off keeps its consent stamp | Low | Medium | A step that is off gets no audio, and no simple action switches a service back on without its own confirm |
| With no phone model ready, nothing on the Speech page tells a cloud user that this phone can be the backup | Medium | Low | The backup sentence shows as soon as a model is chosen in Models. The action shows only when it is one tap |
| Regular users look for a row in its old place | High | Low | Advanced is one tap from the board, every old name still opens its screen, and the changelog says where things went |
| An old outside link named `flow`, `speaker-flow` or `polish-flow` lands on a simple page that no longer links on | Low | Low | The screen is two taps away under Advanced |
| The function and the executor drift apart | Low | High | The function calls `PhoneOnly.restrict` and `withLastResort` instead of copying them, and the agreement test fails first |
| The writes of the confirm are not one transaction | Low | Medium | The checked flow write, the undo of "Nothing is saved before the confirm", and their tests |
| A sign in returns after a rotation, or after Android closed the app | Medium | Medium | The form's id is saved state, so a live app delivers the key. A closed app says to sign in again. The phone check covers both |
| A phone backup makes a slow service give up sooner | Medium | Low | The deadline rule is ADR-0002's. It is stated here |
| A user with the phone first and a service behind it sees no card marked after the update | High | Low | The mixed row says what is true, and one tap on a card fixes it |
| Skipping the model sheet trusts the default | Low | Medium | ADR-0017: the weekly check, and one tap when a model is refused |
| A refused model does not fail the take when this phone took over, so no notice offers the one tap | Low | Medium | The switch notice says it once and the Speech page says "Needs setup". The weekly check warns before a default is retired |
| In first run a person wants a style other than Light polish, such as Remove fillers only, which needs nothing set up | Low | Low | The stage shows no styles. Its one line after a decline names Settings, Polishing, where the four styles are one tap from the board |
| First run has no chooser of the phone polishing model any more, and on a phone that can run both models first run and the Polishing page offer different ones to download | Low | Low | First run keeps today's pick, the fastest model the phone can run, so its download does not grow. Other models are in Advanced, Models, and the Polishing page keeps what its dialog does today |
| A person whose engine is a custom or local server finds no card for it in first run | Low | High | The "Another service or server" row at the end of the service list of first run, which opens Connections as the cloud card does today |
| A new surface clips at the largest text | Medium | Low | The audits, with no allow list entry allowed |
| Merge conflicts in nine `strings.xml` files, `BabbleFlowApp.kt` and the audit tests | High | Low | The slices merge one at a time. New strings go next to related keys |

## Follow ups, out of scope

*   **`cloud_allowed` in backups,** with a restore that can only make the phone stricter. Today a restored phone is "cloud allowed" (`RoutingBackup.kt:16-18`).
*   **Words that still show on a simple page.** None of these is on a guided screen, so the scans of S5 and S7 do not cover them. The held notice of the Polishing page says "connection", "Polishing flow" and "step". Its Learn more says "connections", "polishing flow" and "step". The second line of the mixed row starts with "Flow ·". The line of an unavailable phone card says "a cloud connection". Home and the Recorder say "Choose a speech connection". Each is an existing string and a copy fix of its own.
*   **The "In use" marker of the Models screen** reads `use_local` (`ModelsScreen.kt:210`). Where this phone runs although a service is stored first (table rows 14 and 28), it marks no model while the Speech page says On my phone. Models is an expert screen, and moving its marker to the function is a small fix of its own.
*   **The detail of a key check on the plain key form.** The form shows the headline only. Once the detail sentences of `KeyCheck` are resources in nine languages and pass the word rule, the form can show them again.
*   **The HTTPS only sentence on the My GPU server screen** is still an English constant (`Distribution.HTTPS_ONLY`). The guided dialog has its own resource. The tasks of [ADR-0018](../adr/0018-user-messages.md) cover the screen.
*   **The reader of the speaker labels** treats an unreadable speech flow as cloud off while every other reader treats it as cloud allowed (table row 25).
*   **The missing model markers of the language switch** still read `firstRunnable`, which ignores `cloud_allowed`.
*   **The "Turn on polishing" row of the Polishing flow screen** repeats the switch. It is kept, because removing it was not decided.
*   **Not in this design, as listed under Non-Goals:** the Backup and restore screen, the Typing page, a three way privacy choice, named presets, width caps for tablets, renaming "My GPU server".

## Additional resources

*   [ADR-0016](../adr/0016-simple-by-default.md), [ADR-0017](../adr/0017-model-defaults.md), [ADR-0002](../adr/0002-speech-flow.md), [ADR-0009](../adr/0009-polishing-styles.md), [ADR-0018](../adr/0018-user-messages.md) for how new code reports a message
*   [settings-and-routing.md](settings-and-routing.md), [finished-look.md](finished-look.md), [guided-connect.md](guided-connect.md), [language-toggle.md](language-toggle.md)
*   [GLOSSARY.md](../GLOSSARY.md), `AGENTS.md`, `PRIVACY.md`
