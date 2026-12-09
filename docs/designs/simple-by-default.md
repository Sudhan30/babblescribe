# Simple by default: two choices and one Advanced door

*   **Author:** written for the owner, who delegated the detailed design
*   **Status:** Proposed. The owner approves it by merging its pull request. No code starts before that.
*   **Date:** 2026-12-09
*   **Decisions:** [ADR-0016](../adr/0016-simple-by-default.md) (the Speech choice, placement, consent, the Advanced door, first run) and [ADR-0017](../adr/0017-model-defaults.md) (model defaults). They amend [ADR-0002](../adr/0002-speech-flow.md) (order added and the consent words) and build on [ADR-0009](../adr/0009-polishing-styles.md) (the four polishing styles).
*   **Brief:** a brief kept outside the repo. Every decision in it is restated here.
*   **Checked against:** `main` at 649a117, version 0.33.3.

A file name with no folder is in the app's main Kotlin source folder, and a test file is in the matching unit test folder. `strings.xml` means `app/src/main/res/values/strings.xml`. A line number is evidence from that commit, not an address to rely on.

--------------------------------------------------------------------------------

## Overview

**The problem, in the owner's terms.** The app works, but its settings and its speech flows are too complex for a new user, and they will not carry over to an iOS app. One level under Settings a first time user meets about 22 screens and 185 controls. Adding a cloud key after phone setup takes about 10 taps and 6 decisions, and then dictation still runs on the phone, because the new service joins the flow behind it.

**The answer, in five sentences.**

1.  BabbleScribe keeps its engines, its three flows and every stored format exactly as they are, and puts two plain choices on top of them.
2.  Settings, Speech asks one question, "How should BabbleScribe hear you?", with three cards: On my phone, My cloud key, My GPU server. One pure function works out the marked card from the stored speech flow every time, so nothing new is stored.
3.  Settings, Polishing is one page: the "Polish my dictation" switch, the four styles under it, and one action when the chosen style has nowhere to run.
4.  A service chosen on a card goes first, after one confirm that names it, and nothing is saved before that confirm. The cloud and server paths return by themselves.
5.  Every expert screen stays as it is, behind one Advanced row at the bottom of the Settings board.

This is a door, not a mode. Nothing switches between a simple and an expert app, and every screen keeps working for everyone.

## Goals

*   **G1. Five ideas are enough.** A new user sets up speech and polishing without meeting the words flow, step, connection, provider, Model ID, endpoint or fallback.
*   **G2. One answer to "where does my speech run".** Every screen that says it reads one function, and that function has a table test.
*   **G3. The card that was tapped is the card that is marked.** A service chosen on the simple path hears the next dictation.
*   **G4. Nothing new is stored.** An update writes nothing. A downgrade is safe.
*   **G5. Nothing in use is removed.** Every expert screen keeps working, one tap further away. Every old screen name still opens a screen.
*   **G6. One confirm per company.** No audio reaches a new company without one explicit confirm that names it, and nothing is saved before it.
*   **G7. A cloud key after phone setup takes at most 6 taps.**
*   **G8. All nine languages.** Every new or changed string ships in the default language and the eight others in the same pull request. No allow list of the layout or touch target audits grows.
*   **G9. Ready for iOS.** The platform neutral parts are written so the future iOS app can use them as its spec.

## Non-Goals

*   **No new features.** This design moves and renames. It adds no capability.
*   **No change to where a dictation goes at run time.** `FlowExecutor` and `SpeechFlows.resolve` are not touched. The one change near a run is ADR-0017's strict check for a refused model.
*   **No change to a stored format** or to any frozen name in `AGENTS.md`.
*   **Not in this design:** the Backup and restore screen, the Typing page, a three way privacy choice, named presets, a default polishing style that is on, width caps for tablets, renaming "My GPU server".
*   **`cloud_allowed` in backups.** It is not in a backup today (`RoutingBackup.kt:16-18`). Adding it, with a restore that can only tighten, is a separate small fix listed under Follow ups.

## The ideas a user holds

| # | Idea | Its one name | Where |
|---|---|---|---|
| 1 | Where your voice becomes text | **Speech**: On my phone, My cloud key or My GPU server | Settings, Speech and first run |
| 2 | How your words come out | **Polishing**: on or off, then Remove fillers only, Light polish, Polished or Custom | Settings, Polishing and first run |
| 3 | The one privacy promise | **On this phone only** | The Settings board, Home and the voice keyboard, unchanged |
| 4 | Everything you said | **Notes** | The bottom bar, unchanged |
| 5 | Dictating in other apps | **Typing**: the voice keyboard and the floating mic | Settings, Typing, unchanged. Android only |

**Handled for the user on the simple path, so nobody has to understand it:**

| Thing | What the app does |
|---|---|
| Languages | "Detect automatically" unless the user picks languages |
| Order | The chosen service goes first. A This phone step stays behind it as the backup |
| Model | The app's default model for that service ([ADR-0017](../adr/0017-model-defaults.md)). No model id is shown |
| Language of a step | Always automatic |

**Words that stay behind Advanced:** flow, step, connection, provider, Model ID, endpoint, fallback. A few existing texts still carry such words on the simple path. They are listed under Follow ups.

--------------------------------------------------------------------------------

## The Speech choice function

One pure function answers "where does speech run, and which card says so". It is the test table for Android and the spec for iOS.

### Where it lives

*   **New file `SpeechChoice.kt`.** Plain Kotlin. It imports nothing from `android` or `androidx`, reads no preference and no file, and takes everything as arguments. It may use the plain data classes `SpeechFlow` and `FlowStep` and the two pure helpers named below.
*   **Its names.** The function is `speechChoice(input: SpeechChoiceInput): SpeechChoiceOutput`, with the enums `StepClass`, `SpeechCard` and `SpeechStatus`. The class name `SpeechChoice` is already taken by the choice of Transcribe again (`StudioTranscription.kt:6`), so no new type carries it. The file keeps the name `SpeechChoice.kt`.
*   **One reader, `SpeechFlows.choice(c, language = null)`,** in `SpeechFlow.kt`, gathers the inputs and calls it. No screen gathers inputs by itself.
*   **It never reads** `speech_choice`, `speech_choice_pending` or the legacy mirror (`use_local`, `selected_speech_profile`, `server_*`). First run and the cards keep writing those keys, so an older version still starts correctly after a downgrade.

### Inputs

| Input | Meaning | Read by `SpeechFlows.choice` from |
|---|---|---|
| `flow` | The stored speech flow: steps in order (target, enabled, held, model, language) and `cloud_allowed` | `SpeechFlows.load` (`SpeechFlow.kt:127`) |
| `phoneOnly` | On this phone only is on | `PhoneOnly.isOn` (`PhoneOnly.kt:82`) |
| class of a step | `PHONE`, `PAIRED_SERVER`, `OWN_NETWORK`, `CLOUD`, or `MISSING` when its connection is gone | The rule of `PreviewRoute.of` (`SpeechPreview.kt:6-21`), with `MISSING` for a connection that is gone, where that rule says cloud today |
| can run, per step | A phone step: its model is installed and the phone engine can load. Any other step: its profile is valid with its stored key | `SpeechFlows.stepCanRun` (`SpeechFlow.kt:259-270`) plus the engine check that `routeStep` makes (`SpeechFlow.kt:467`). With On this phone only, a phone step can run when any phone model is installed, as `phoneOnlyFlow` lets it follow one (`SpeechFlow.kt:178-186`) |
| name, per step | A phone step: the name of the model it runs. Any other step: the connection's name. Empty when it cannot be named | `speechStepName` (`SettingsScreen.kt:83-87`) |
| `phoneReady` | A phone model is ready for the automatic last resort | `SpeechFlows.phoneModelAvailable` (`SpeechFlow.kt:164-168`) |
| `phoneSupported` | The phone engine can run on this device | `NativeEngine.abiSupported` |

With the two language setting on, Home asks once for each of the two languages (`language` given), so the step language filters and the model language rule of `stepCanRun` apply to "can run". The function itself knows nothing about languages.

### The rule

Build the effective list **E** the way a take does. The function calls `PhoneOnly.restrict` (with its argument given) and `withLastResort` instead of copying them, so it cannot drift from them.

1.  Start as `SpeechFlows.effective` does (`SpeechFlow.kt:171-172`): with On this phone only, `PhoneOnly.restrict(flow, on = true)` (`PhoneOnly.kt:106-110`), which keeps the active phone steps and counts an empty result as one phone step. Otherwise `withLastResort(flow, phoneReady)` (`SpeechFlow.kt:83-85`), which adds one phone step at the end when the stored flow has two or more active steps, a phone model is ready and no phone step is stored.
2.  Keep the active steps (switched on and not held), in order, as `resolve` does (`SpeechFlow.kt:391`).
3.  Drop `MISSING` steps. `resolve` drops them too.
4.  With the stored `cloud_allowed` false, drop `CLOUD` steps. `PAIRED_SERVER` and `OWN_NETWORK` stay. This is the `cloud_off` filter (`FlowExecutor.kt:427`).

Whether a step can run never changes E. It only changes the status.

| E | Marked card |
|---|---|
| only `PHONE` steps | On my phone |
| first is `CLOUD`, every later step is `PHONE` | My cloud key, with the connection's name |
| first is `PAIRED_SERVER`, every later step is `PHONE` | My GPU server |
| anything else: the phone first with a service behind it, two or more services, an own network server first | none: the mixed state |
| empty | none |

### Outputs

| Output | Value |
|---|---|
| `card` | `PHONE`, `CLOUD`, `SERVER` or none |
| `firstName`, `firstClass` | The name and class of the first step of E. Empty and none when E is empty |
| `runs`, `runsName` | The class and name of the first step of E that can run now: the step the next dictation starts on. None when no step can run |
| `more` | The size of E minus one, for the words "and 2 more" |
| `phoneBackup` | True only when `card` is `CLOUD` or `SERVER` and a `PHONE` step that can run now sits after the first step of E. The last resort step counts |
| `status` | See below |
| `lockedByPhoneOnly` | `phoneOnly` |
| `cloudOff` | The stored `cloud_allowed` is false, so the cloud card cannot be chosen |
| `heldStep` | Some stored step is switched on and held |

| `status`, the first row that applies | When |
|---|---|
| `NEEDS_OK` | E is empty, and at least one stored step is switched on, and every step that is switched on is held |
| `NOTHING_RUNS` | E is empty for any other reason |
| `READY` | The first step of E can run |
| `PHONE_UNSUPPORTED` | The first step of E is a phone step, it cannot run, and `phoneSupported` is false |
| `NEEDS_MODEL` | The first step of E is a phone step and it cannot run |
| `NEEDS_KEY` | The first step of E is a service or a server and it cannot run: its key is missing or its profile is not valid |

`runs` is one output more than ADR-0016 lists. It is needed because readiness never changes E: when the first step cannot run, the take starts on the next one, and the Recorder badge must name the step that really gets the audio.

### The table

Shorthand for a stored flow, in order: `P` a This phone step, `C` a cloud service step (`A` and `B` when there are two), `S` the paired server step, `O` a step on a server on the user's own network, `M` a step whose connection is gone. `+` means the step can run now and `-` means it cannot. `(off)` is switched off and `(held)` is held. `lr` is the automatic last resort phone step, which is never stored.

Unless a row says otherwise: On this phone only is off, `cloud_allowed` is true, the phone engine can run on the device, and no phone model is ready except where the flow holds `P+`.

The last column names a page state. Each state is drawn under Screens.

| # | Stored state | E | What a dictation does | Marked card | Name shown | `runs` | `phoneBackup` | `status` and flags | The Speech page shows |
|---|---|---|---|---|---|---|---|---|---|
| 1 | Fresh install: `[P-]`, no `model_name`, no `speech_choice` | `[P-]` | Fails: "No speech model chosen. Download one in Models, or pick another connection." | On my phone | none | none | no | `NEEDS_MODEL` | phone needs a model |
| 2 | `[P+]` | `[P+]` | Runs on this phone | On my phone | the model | `PHONE` | no | `READY` | phone ready |
| 3 | `[P-]`: `model_name` is blank, or its model is not downloaded | `[P-]` | Fails: the row 1 sentence, or "Speech model missing or deleted. Download it in Models, or pick another connection." | On my phone | none | none | no | `NEEDS_MODEL` | phone needs a model |
| 4 | `[C+, P+]` | `[C+, P+]` | The service. If it fails, this phone | My cloud key | the service | `CLOUD` | yes | `READY` | cloud with backup |
| 5 | `[C+, P-]` | `[C+, P-]` | The service. If it fails the take fails, because the phone step is dropped | My cloud key | the service | `CLOUD` | no | `READY` | cloud alone. The backup action opens Models |
| 6 | `[C+]` | `[C+]` | The service. Nothing takes over | My cloud key | the service | `CLOUD` | no | `READY` | cloud alone |
| 7 | `[S+, P+]` | `[S+, P+]` | The server. If it fails, this phone | My GPU server | the server | `PAIRED_SERVER` | yes | `READY` | server with backup |
| 8 | `[S+]` | `[S+]` | The server. Nothing takes over | My GPU server | the server | `PAIRED_SERVER` | no | `READY` | server alone |
| 9a | `[C+, S+]`, no phone model | `[C+, S+]` | The service, then the server | none | the service | `CLOUD` | no | `READY` | mixed: "(service) and 1 more" |
| 9b | `[S+, C+]`, a phone model ready | `[S+, C+, lr]` | The server, then the service, then this phone | none | the server | `PAIRED_SERVER` | no | `READY` | mixed: "(server) and 2 more" |
| 10 | `[A+, B+]`, a phone model ready | `[A+, B+, lr]` | A, then B, then this phone | none | A | `CLOUD` | no | `READY` | mixed: "A and 2 more" |
| 11 | `[P+, C+]` | `[P+, C+]` | This phone. The service only if the phone fails | none | the model | `PHONE` | no | `READY` | mixed: "On my phone and 1 more" |
| 12 | `[P-, C+]` | `[P-, C+]` | The service, because the phone step is dropped | none | none | `CLOUD` | no | `NEEDS_MODEL` | mixed: "On my phone and 1 more" |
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
| 20 | `[C (held), P+]` | `[P+]` | The held step is skipped. This phone runs | On my phone | the model | `PHONE` | no | `READY`, `heldStep` | phone ready, held |
| 21a | Every step that is switched on is held: `[C (held)]` | `[]` | Fails: "Your speech flow needs your OK. Open Speech flow." | none | none | none | no | `NEEDS_OK`, `heldStep` | held, no card marked |
| 21b | Every step switched off by a direct edit: `[C (off), P (off)]` | `[]` | Fails: "Choose a speech connection in Connections" | none | none | none | no | `NOTHING_RUNS` | nothing runs |
| 22 | An empty flow `[]`, left by a legacy setup with no connection | `[]` | Fails: "Choose a speech connection in Connections" | none | none | none | no | `NOTHING_RUNS` | nothing runs |
| 23 | `[A (off), B+, P+]` | `[B+, P+]` | B. If it fails, this phone | My cloud key | B | `CLOUD` | yes | `READY` | cloud with backup |
| 24 | A service is saved but not in the flow: `[P+]`, `speech_choice` is `cloud` or `server` | `[P+]` | Runs on this phone | On my phone | the model | `PHONE` | no | `READY` | phone ready |
| 25a | `speech_flow_v2` cannot be read, holds a version 1 body or says version 3. A phone model is installed | read as `[P+]`, cloud allowed | Runs on this phone | On my phone | the model | `PHONE` | no | `READY` | phone ready |
| 25b | The same, with no phone model | read as `[P-]` | Fails: the row 1 sentence | On my phone | none | none | no | `NEEDS_MODEL` | phone needs a model |
| 26 | Upgraded install: `[C+, P+]`, `speech_choice` absent | `[C+, P+]` | The service. If it fails, this phone | My cloud key | the service | `CLOUD` | yes | `READY` | cloud with backup |
| 27a | The phone engine cannot run on this device: `[P-]` | `[P-]` | Fails: the row 1 sentence | On my phone | none | none | no | `PHONE_UNSUPPORTED` | phone unsupported |
| 27b | The same device: `[C+, P-]` | `[C+, P-]` | The service. Nothing takes over | My cloud key | the service | `CLOUD` | no | `READY` | cloud alone, without the backup action |
| 28 | `[C-, P+]`: the service has no key | `[C-, P+]` | The service is dropped as a setup row. This phone runs | My cloud key | the service | `PHONE` | yes | `NEEDS_KEY` | cloud with backup, the status row says "Key missing" |
| 29 | `[C-]` | `[C-]` | Fails with the first problem `resolve` meets, for most services "Enter an API key, or explicitly allow a keyless local server" | My cloud key | the service | none | no | `NEEDS_KEY` | cloud alone, the status row says "Key missing" |

**Notes on the table.**

*   Rows 1 to 27 are the stored states found in the code. Rows 28 and 29 are added so `NEEDS_KEY` has a case.
*   **Row 21 is split.** A flow whose steps are all switched off has nothing waiting for an OK, so 21b is `NOTHING_RUNS`, not `NEEDS_OK`.
*   **Rows 14 and 16 change what the user is told.** Today Home and the Recorder name the cloud service in both, because `stepCanRun` ignores `cloud_allowed` (`SpeechFlow.kt:259-270`). In row 14 the phone does the work, and in row 16 every take fails.
*   **Row 24 changes.** Today Home points at Connections while the Recorder badge says On phone (`FirstRun.kt:128-139`).
*   **Row 26 changes.** Today the Speech page says "Not chosen yet" whatever the flow holds (`FirstRun.kt:143`).
*   **Row 25.** `SpeakerFlows.cloudAllowed` reads an unreadable flow as cloud off (`SpeakerFlow.kt:233-238`). That reader is not changed here.

### Who reads it

Every place that tells the user where speech runs reads `SpeechFlows.choice`. Words come from existing strings wherever one fits.

| Surface | Today | After |
|---|---|---|
| Settings board, Speech line (`settingsSummary`, `SettingsScreen.kt:89-163`) | `firstRunnable`, `use_local` | See "The Settings board" |
| Speech page | `FirstRun.summary`, `flowSummary` | See "The Speech page" |
| Home "ready" and its setup step (`homeState`, `HomeScreen.kt:141-187`) | `firstRunnable`, `FirstRun.phoneRoute` | Ready when `runs` is set. With two languages, when it is set for both. `NEEDS_MODEL` asks for a speech model. On this phone only with no model keeps its download step. Every other case with nothing to run asks to choose, with the existing "Choose a speech connection" words |
| Home speech chip | name of the first runnable step, else the mirror | `runsName`, else `firstName`, else the existing "No speech model" or "No speech connection" |
| Home chip target and Recorder status segment target | Models or Connections, by `FirstRun.phoneRoute` | Models when the step it names is the phone, else the Speech page |
| Recorder status line (`StudioScreen.kt:201-213`) | `firstRunnable`, `use_local` | The same name as the Home chip |
| Recorder route badge (`SpeechPreview.read`, `SpeechPreview.kt:35-36`) | class of the first runnable step, ignoring `cloud_allowed` | Class of `runs`, with today's words (`routeBadgeText`, `StudioScreen.kt:497-502`): "On phone", "My GPU server", "Your server" for an own network server, "Cloud". No badge when nothing can run, as today |
| Voice keyboard language tag | `SpeechPreview.read` | The same read, so it follows the step a take really starts on |
| Permissions and setup progress (`setupProgress`, `SetupScreen.kt:58-72`) | `use_local`, `primaryProfile` | Speech is done when `runs` is set. Its button opens Models when the step it names is the phone, else the Speech page |
| Advanced rows "Models on this phone" and "Connections" (`speechModels`, `providers`) | `use_local`, `firstRunnable` | The same lines, fed by `runs` |

Not changed: the share sheet and Transcribe again, which already read `SpeechFlows.effective` and `resolve`, and the missing model markers of the language switch.

--------------------------------------------------------------------------------

## What each tap writes

A tap on a card only chooses. Details are reached from the status row under the marked card.

| Tap | What happens | What is written |
|---|---|---|
| On my phone, not marked | The "Use only this phone?" dialog when the flow holds a service or a server, naming each. Then `FirstRun.choose`. With no phone model that can run, Models opens | As today: `speech_choice` = `phone`, `use_local` = true, `speech_flow_v2` = one This phone step, and `model_name` when none was chosen |
| My cloud key, not marked | The guided cloud path. Nothing is written until "Use for dictation" | On the confirm: the connection and its key, then `speech_flow_v2` and its mirror through `SpeechFlows.useFirst`, then `speech_choice` = `cloud` |
| My GPU server, not marked | The guided server path. Nothing is written until "Use for dictation" | On the confirm: the paired server and its token, then `SpeechFlows.useFirst`, then `speech_choice` = `server` |
| A marked card | Nothing. The card is already the choice | Nothing |
| A card that is locked or off | Nothing. The card says why | Nothing |
| Status row, phone | Opens Models | Nothing |
| Status row, cloud: "Change" | Opens the guided service list with the current service marked | Nothing until a confirm |
| Status row, server | Opens My GPU server | Nothing |
| "Add this phone as a backup" | `SpeechFlows.usePhone` when a phone model is ready, else Models opens | `speech_flow_v2`: the phone step joins after the service, or is switched on in place |
| The mixed row, the held notice | Opens Speech flow | Nothing |
| Languages | The existing Dictation languages dialog | As today |

### Functions reused as they are

Each was read in the code. The design depends on the side effects listed.

| Function | Signature | What it stores and does |
|---|---|---|
| `FirstRun.choose` | `fun choose(prefs: SharedPreferences, choice: FirstRunChoice, locale: Locale = Locale.getDefault()): String` (`FirstRun.kt:94-106`) | Phone: stores `speech_choice`, removes `speech_choice_pending`, sets `use_local`, calls `selectPhone`, and stores a suggested `model_name` only when none in the catalog is chosen. It downloads nothing. Returns the route to open |
| `SpeechFlows.selectPhone` | `internal fun selectPhone(p: SharedPreferences)` (`SpeechFlow.kt:418-421`) | Replaces the steps with one This phone step. Keeps `on_empty` and `cloud_allowed`. Every other step and its consent stamp is deleted. It does not touch the mirror |
| `FirstRun.providersLostByPhone` | `internal fun FirstRun.providersLostByPhone(c: Context, prefs: SharedPreferences): List<String>` (`FirstRun.kt:159-164`) | Reads only. The names the dialog shows |
| `SpeechFlows.usePhone` | `fun usePhone(c: Context)` (`SpeechFlow.kt:243-256`) | With no phone step: adds one at the end, or first when no other step is active. With one: switches the first phone step on and releases it in place, and never moves it. It never removes or reorders another step, and it does not check that a model is installed |
| `SpeechFlows.save` | `fun save(c: Context, requested: SpeechFlow)` (`SpeechFlow.kt:188-208`) | Validates every step, checks the key of the first active service before it writes, writes `speech_flow_v2`, then the legacy mirror. It refuses a flow that holds a step whose connection is gone (`SpeechFlow.kt:198`) |
| `SpeechFlows.addToFlow` | `fun addToFlow(c: Context, connectionId: String, model: String, language: String = "auto", now: Long = System.currentTimeMillis())` (`SpeechFlow.kt:292-307`) | The Advanced way to add a step. Unchanged: it adds at the end, or first when every other step is a phone step that cannot run |
| `SpeechFlows.freshStep`, `addedSkipInPrivate` | (`SpeechFlow.kt:313-328`) | A new Gemini step, and a held one that is released, sit out private sessions |
| `Connections.save` | `fun save(c: Context, connection: Connection, key: String): Boolean` (`Connections.kt:303-336`) | Validates first. One checked `commit()` for the record, then the key into its encrypted slot. A changed address holds every step of the connection |
| `Connections.pairServer` | `fun pairServer(c: Context, name: String, address: String, token: String, allowHttp: Boolean, model: String, language: String, allowNoKey: Boolean = false): Boolean` (`Connections.kt:354-367`) | Validates first, saves the paired server and its token through `save`, never adds a step |
| `flowSummary` | `internal fun flowSummary(c: Context, flow: SpeechFlow, connections: List<Connection>, phoneAvailable: Boolean): String` (`SpeechFlow.kt:104-112`) | Reads only: "Flow · A, then B, then this phone" from the stored steps that are on, plus the last resort. It does not know `cloud_allowed` |
| `stepStatus` | `internal fun stepStatus(...)` (`FlowScreen.kt:94-116`) | Reads only. The status words of a step, including what its last dictation met |
| `PhoneOnly.set` | `fun set(c: Context, on: Boolean)` (`PhoneOnly.kt:85-97`) | Unchanged. The board switch |

### New: `SpeechFlows.useFirst`

The one new way to place a step. ADR-0016 left the name open. This is the name.

```kotlin
fun useFirst(c: Context, connectionId: String, model: String, language: String = "auto", now: Long = System.currentTimeMillis())
```

| Part | Contract |
|---|---|
| Reads | `load(c)`, so the routing migration has run, and the saved connections |
| Refuses, with nothing written | The connection does not exist. It cannot transcribe (`supports(Task.SPEECH)` is false). `model` is blank, the connection is not the paired server and it has no step yet |
| The chosen step | The first stored step of that connection, when there is one: moved first, switched on, released, stamped `now`. It keeps its own id, model and language. Otherwise a new step from `freshStep(connection, connectionId, model, language, now)`. The private session rule of `addedSkipInPrivate` applies either way |
| Then | Every stored This phone step, in stored order, each exactly as it is |
| Then | Every other stored step, in stored order, with `enabled = false`. `held`, the consent stamp, the model and the language are not changed. None is deleted |
| The one exception | A step whose connection no longer exists is dropped. `save` refuses any flow that holds one, such a step can never run, and `SpeechFlows.dropTarget` already prunes them |
| Writes | The new flow through `SpeechFlows.save`, so validation and the legacy mirror happen as for every save |
| Never touches | `cloud_allowed`, `on_empty`, `phone_only`, `model_name`, the connections, any key, the polishing flow, the speaker flow, `speech_choice` |
| Fails | With whatever `save` throws. Nothing was written. The caller shows the fixed line "Could not add it" (`flowscr_err_add`), never the exception text |

After it, the active flow is always `[chosen]` or `[chosen, this phone]`, so the card that was tapped is the card that is marked.

**Why the others are switched off and not kept as backups.** The card names one service. A second company that receives audio when the first fails is exactly what a new user cannot see. An expert who wants several services in order uses Advanced, Speech flow, where `addToFlow` keeps adding at the end.

### New: `SpeechFlows.joinPosition`

```kotlin
internal fun joinPosition(c: Context, connectionId: String, model: String, language: String = "auto"): Int
```

The position, counted from 1, that `addToFlow` will give the step: the place of the held step it would release, else 1 when every other step is a phone step that cannot run, else the count of other steps plus 1. `addToFlow` uses the same function for its own placement, so the two cannot disagree. The consent sheet in Advanced reads it for its step number, which fixes the wrong number at `FlowScreen.kt:509-511`.

### New: `SpeechFlows.setCloudAllowed`

```kotlin
fun setCloudAllowed(c: Context, allowed: Boolean): Boolean
```

It changes only `cloud_allowed` inside `speech_flow_v2`. It returns true when the value is stored and false when nothing was changed.

1.  Run `RoutingMigration.ensure` (`RoutingMigration.kt:38`). If it returns false, change nothing and return false. The default flow is never written over legacy keys that the migration has not turned into a flow yet.
2.  Read the stored text.
    *   Missing, after a migration that worked: write the default flow, one This phone step, with the new value.
    *   Present and readable as version 2: set the one field in the stored JSON and leave every other field as it is. No step is validated, so a step with a missing key, a held step or a removed connection cannot block the switch in either direction.
    *   Present and not readable as version 2: change nothing and return false.
3.  Write with `commit()` and return its answer.

The Advanced switch shows "Could not save the change on this phone. Try again." (`l10n_fin_c_bk_save_change`) on false and stays where it was. The function never touches `phone_only`, a step, a consent stamp or the mirror. `SpeakerFlows.cloudAllowed` reads the same field, so speaker labels follow with no change.

### The consent words

| Where | Title | Body | Buttons |
|---|---|---|---|
| Simple path | "Use (name) for dictation?" | The first body below | "Use for dictation", "Not now" |
| Advanced, the step lands first | "(name) joins your flow as step 1" (`flowscr_join_title`) | The first body below | "Add to flow", and "Save without adding" or "Not now", as today |
| Advanced, the step lands later | "(name) joins your flow as step (n)", with n from `joinPosition` | Today's body: "When the steps above can't take a dictation, your audio goes to (name) (host). Their terms apply." and its two variants | As today |

| The first body | Words |
|---|---|
| A cloud service | "When you dictate, your audio goes to (name) (host). Their terms apply." |
| The paired server or a server on the user's own network | "When you dictate, your audio goes to (name) (host), your own server." |
| Google Gemini | "When you dictate, your audio goes to (name) (host) with your own Google key. Their terms apply." |

Also on the simple sheet, as today: the data use chip (`DataUse.chip`) and, for Gemini, the existing private session line. One more sentence shows only when the choice switches something off: "This switches off: (names). To switch one back on, open Advanced, Speech flow." It names every connection that has a step whose switch goes from on to off.

### Nothing is saved before the confirm

Until "Use for dictation" the chosen service, its key or the setup code live in memory only. "Not now", Back and a swipe write nothing. The confirm then runs in this order:

1.  Remember, in memory, what the tap is about to replace: the stored connection of that id and its stored key, if any.
2.  Write the connection and its key: `Connections.save` for a cloud service, `Connections.pairServer` for a new pairing. A saved service that keeps its key skips this step. If it throws, nothing was written.
3.  `SpeechFlows.useFirst`.
4.  If step 3 throws, put step 2 back: a connection that did not exist before is removed with its key by a new `Connections.discard(c, id)`, and an existing connection gets its previous key back. `discard` deletes one record and clears its key slot. It refuses when any flow or the writing choice names the connection, and it validates no flow. The sheet stays open with "Could not add it".
5.  Store `speech_choice` through a new `FirstRun.finish(prefs, choice)`, which also removes `speech_choice_pending`. Clear the clipboard if it still holds the pasted key (`SensitiveClip.clearIfUnchanged`). End the browser panel session (`BrowserPanel.endSession`).

Step 3 can fail only on a stored flow that is already invalid, one that `save` refuses for any edit today. The two writes are not one transaction, and step 4 is what keeps the promise when that happens.

### The backup line and its action

Shown under the status row of a marked cloud or server card.

| When | Shows | A tap |
|---|---|---|
| `phoneBackup` is true | "If (name) cannot answer, this phone takes over." | none |
| `phoneBackup` is false, the phone engine can run here, and no This phone step is stored ahead of the marked step | "Add this phone as a backup" | With a phone model ready: `SpeechFlows.usePhone`. With none: Models opens, and choosing a model there calls `usePhone` (`ModelsScreen.kt:145-153`) |
| Otherwise | nothing | none |

`usePhone` never moves a phone step. If a switched off phone step were stored ahead of the service, switching it on would put the phone first, and the sentence would be false. That shape only comes from Speech flow, so the action is not offered there. A simple choice never leaves it, because `useFirst` puts the phone steps after the chosen one.

**A known effect.** With a backup, the first step gets the short deadline of ADR-0002: connect in 5 s for a cloud service or 2.5 s for a server, then 8 s plus 0.5 s for each second of audio (`FlowExecutor.kt:177-178`, `371-374`). Alone it has 190 s. A slow start moves to the phone sooner.

--------------------------------------------------------------------------------

## Screens

Every string below is either **reused**, with its key and its English text today, or **new**, with a proposed key. Three lists at the end of this part give the new, the rewritten and the deleted strings.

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
| On my phone, `NEEDS_MODEL` | reused `settings_speech_model_none` "No model chosen yet" |
| On my phone, `PHONE_UNSUPPORTED` | reused `phone_speech_unsupported_short` "Not supported on this device" |
| My cloud key, `READY` | reused `settings_speech_choice_cloud` "My cloud key", then " · " and the service's name |
| My GPU server, `READY` | reused `settings_speech_choice_server` "My GPU server" |
| My cloud key or My GPU server, `NEEDS_KEY` | reused `flow_reason_setup` "%1$s needs setup" with the name |
| Mixed | The title of the mixed row, below |
| `NEEDS_OK` | reused `settings_speech_choice_needs_ok` "Needs your OK" |
| `NOTHING_RUNS` | reused `settings_writing_not_set` "Not set up" |

### The Speech page

One question, the three cards as a check list, then the rows that depend on the state, then Languages. The page takes the notes list as an argument, so the status row can say what the last dictation met.

**Phone ready** (table rows 2, 19a, 24, 25a):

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
Phone needs a model                                    rows 1, 3, 25b
  [x] On my phone
      Your audio stays on this phone. Works offline after one download of about 100 MB.
      Models on this phone                                  >
      (!) No model chosen yet

Cloud with backup                                      rows 4, 23, 26, 28
  [x] My cloud key
      Use your own OpenAI, Groq or similar key. Your audio goes to that company, under its terms.
      OpenRouter                                       Change
      Ready
      If OpenRouter cannot answer, this phone takes over.

Cloud alone                                            rows 5, 6, 29
  [x] My cloud key
      Use your own OpenAI, Groq or similar key. Your audio goes to that company, under its terms.
      OpenRouter                                       Change
      Ready
      [Add this phone as a backup]

Server with backup                                     rows 7, 15b
  [x] My GPU server
      Pair a GPU server with a setup code. Your audio goes to that server.
      Paired · Whisper large v3                             >
      Ready
      If My GPU server cannot answer, this phone takes over.

Server alone                                           rows 8, 15a
  [x] My GPU server
      Pair a GPU server with a setup code. Your audio goes to that server.
      Paired · Whisper large v3                             >
      Ready
      [Add this phone as a backup]

Mixed                                                  rows 9a to 12, 17, 18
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
  Waiting for your OK in Speech flow: OpenRouter

Locked by On this phone only                           rows 13a, 13b
  [x] On my phone
  [ ] My cloud key                                     unavailable
      Your voice and words stay on this phone
  [ ] My GPU server                                    unavailable
      Your voice and words stay on this phone

Cloud off                                              rows 14 to 17
  [ ] My cloud key                                     unavailable
      Off while Phone and my server only is on. Change it in Advanced.

Phone unsupported                                      row 27a
  [x] On my phone                                      unavailable
      Phone models are not supported on this device. Use a cloud connection or your own server.
```

| Page state | Table rows | What the page shows |
|---|---|---|
| **Phone needs a model** | 1, 3, 25b | On my phone is marked. Its status row reads "Models on this phone" over "No model chosen yet" (reused `settings_speech_model_none`), drawn as a problem. It opens Models |
| **Phone unsupported** | 27a | On my phone is marked and drawn as unavailable. Its line is reused `phone_speech_unsupported` "Phone models are not supported on this device. Use a cloud connection or your own server." It has no status row |
| **Cloud with backup** | 4, 23, 26, 28 | My cloud key is marked. Status row: the service's name over its status words, with "Change" (reused `tt_change`). Under it: new `speech_backup_line` "If %1$s cannot answer, this phone takes over." |
| **Cloud alone** | 5, 6, 27b, 29 | The same, with the action new `speech_backup_add` "Add this phone as a backup" in place of the sentence. Row 27b shows neither |
| **Server with backup** | 7, 15b | My GPU server is marked. Status row: reused `settings_more_server_paired` "Paired · %1$s" with the model, over its status words. It opens My GPU server. Under it: the backup sentence |
| **Server alone** | 8, 15a | The same, with the backup action |
| **Mixed** | 9a, 9b, 10, 11, 12, 17, 18 | No card is marked. Under the cards, one row: the mixed title over the line of `flowSummary`, for example "Flow · OpenRouter, then Groq, then this phone". It opens Speech flow |
| **Nothing runs** | 16, 19b, 21b, 22 | No card is marked. Under the question, a problem line: new `speech_nothing_runs` "Nothing can take a dictation right now. Choose one of these." |
| **Held** | 20, 21a | Added to any state: a row titled reused `settings_speech_choice_needs_ok` "Needs your OK" over new `speech_held_line` "Waiting for your OK in Speech flow: %1$s" with the names. It opens Speech flow. In row 21a it is the only extra row |
| **Locked** | 13a, 13b | Added to a phone state: My cloud key and My GPU server are unavailable, and each line is replaced by reused `po_stays` "Your voice and words stay on this phone" |
| **Cloud off** | 14, 15a, 15b, 16, 17 | Added to any state: My cloud key is unavailable, and its line is replaced by new `speech_cloud_off_line` "Off while Phone and my server only is on. Change it in Advanced." When On this phone only is also on, the locked line wins |

| Detail | Rule |
|---|---|
| The mixed title | E has one step: its name. More: reused `settings_speech_choice_more` "%1$s and %2$d more" with the first name and `more`. A phone step first reads reused `settings_speech_choice_phone` "On my phone" as its name |
| The mixed second line | `flowSummary` lists the stored steps that are on. With Phone and my server only on, it can list a cloud step that E leaves out. The title says what runs |
| Status words of a service or the server | `stepStatus` of the first step of E: reused `flowscr_status_ready` "Ready", `flowscr_status_key_missing` "Key missing", `flowscr_status_needs_setup` "Needs setup", `flowscr_status_unreachable` "Unreachable last time", `flowscr_status_key_rejected` "Key rejected last time", `flowscr_status_used_up` "Allowance used up last time" |
| Status row, phone | reused `settings_speech_models_title` "Models on this phone", over reused `settings_speech_on_phone` or, with On this phone only, `settings_speech_on_phone_only` |
| A marked card | A check icon. The card carries the selected state, so TalkBack says it is selected. A tap does nothing |
| An unavailable card | Drawn quiet, not a button, with its reason as the state TalkBack reads, as the first run phone card does today (`FirstRun.kt:228-232`) |
| "Use only this phone?" | Unchanged dialog: reused `first_run_phone_only_title` "Use only this phone?" and `first_run_phone_only_confirm` "Use only this phone". Its body `first_run_phone_only_body` is rewritten, see below |

**Gone from this page:** "Change how speech is recognised", "Models on this phone" as a standing row, "Speech flow" and "Speaker labels" (`SpeechSettingsScreen.kt:23-27`). The first is replaced by the cards. The others have their standing row on Advanced.

### The guided cloud path

The same three screens serve the Speech page and first run. Only what happens after the confirm differs.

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
```

| Rows, in this order | Listed when | A tap |
|---|---|---|
| Saved services, in saved order | The connection can transcribe, its class is `CLOUD`, and a model is known for it: it already has a step, or its preset has a default speech model | The marked one: the key form, to give a new key. Another one with a stored key: straight to the confirm, so its key is not asked again. One with no stored key: the key form |
| Services to add, in the order of `CONNECTION_PRESETS` (`Connections.kt:131-186`) | The preset can transcribe, is not local, has a fixed address and a default speech model, and no saved service above was made from it | The key form for a new connection |

Today that gives eight services to add: OpenRouter, Groq, OpenAI, ElevenLabs, Sarvam, Together, Deepgram, Google Gemini. Ollama, the local Whisper server, "My GPU / compatible speech server" and the three custom presets stay off this list. They are added in Advanced, Connections. So is a second account of a service that is already saved.

**2. The key form.** A full screen form titled with the service's name. Until slice S7 it is today's connection editor. From S7 it shows only this:

```text
OpenRouter
  Use an OpenRouter key. Each step picks its own model; the model list is
  filtered to the task. Prices differ a lot.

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
| The note under the title | The preset's existing note, through `PresetNotes.text`. The eight notes are listed under First run |
| Key field, masked, password keyboard, show toggle | reused `prv_api_key` "API key" |
| Buttons | reused `get_key_from` "Get a key from %1$s", `paste_key` "Paste key", `sign_in_with_openrouter` "Sign in with OpenRouter" (OpenRouter only, where the build offers it) |
| Lines | reused `paste_key_pasted` "Pasted %1$s", `paste_key_check_anyway` "Check anyway", `key_check_works` "Key works", `key_check_rejected` "Key rejected by the provider", `key_check_could_not` "Could not check the key", `key_check_phone_only` "Not checked: On this phone only is on", `paste_key_again`, `sign_in_again`, `sign_in_failed` |
| The one button | reused `l10n_su_g_continue` "Continue". It writes nothing. It hands the key, in memory, to the confirm |

Not on this form: Name, Base URL, Test connection, the sample test and its model field, Advanced network settings, the intro paragraph and Learn more. The rules that protect the key are under Privacy.

**3. The confirm.** A centred dialog, like every consent screen (`EditorialDialog`).

```text
Use OpenRouter for dictation?

When you dictate, your audio goes to OpenRouter (openrouter.ai). Their terms apply.
[ Depends on the model you pick ]
This switches off: Groq. To switch one back on, open Advanced, Speech flow.

                                        Not now    Use for dictation
```

| Part | String |
|---|---|
| Title | new `speech_use_title` "Use %1$s for dictation?" |
| Body | new `flowscr_join_body_first`, `flowscr_join_body_first_private` or `flowscr_join_body_first_gemini`, see "The consent words" |
| Chip | reused, from `DataUse.chip`: for example `flowscr_chip_depends` "Depends on the model you pick" |
| Gemini only | reused `flowscr_join_private_skip` "Private sessions skip this step unless you turn that on from the step's menu." |
| Only when something is switched off | new `speech_use_switches_off` "This switches off: %1$s. To switch one back on, open Advanced, Speech flow." |
| Buttons | new `speech_use_confirm` "Use for dictation", reused `flowscr_join_dismiss_not_now` "Not now" |
| On a failed save | reused `flowscr_err_add` "Could not add it" |

"Not now" closes the whole path and returns to where it started. Nothing was written, and the key is dropped from memory.

### The guided server path

| Step | Shows | String |
|---|---|---|
| 1, only when no server is paired | A dialog with one hidden field | reused `l10n_srv_paste_title` "Private setup code", `l10n_srv_paste_hidden` "The code is hidden as you paste it.", `l10n_srv_paste_field` "Paste complete setup JSON", `l10n_srv_import_code` "Import code". A bad code: reused `l10n_srv_invalid_code` "Invalid setup code. Check the JSON fields." |
| 2 | The confirm above, with the server's name and host and the own server body | "Use My GPU server for dictation?" |

"Import code" reads the code into memory (`ServerConfig.fromJson`) and saves nothing. The address, the token, the model and the language all come from the code. With a server already paired, the card goes straight to the confirm. Where Android asks for it, the confirm first asks for access to the local network, as the My GPU server screen does on Save (`ServerScreen.kt:138-144`).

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
| 2 | Held notice, a row that opens Polishing flow | a step that is switched on is held | reused `settings_polishing_held` "A polishing connection changed its address. Open the Polishing flow and tap the step to confirm it." |
| 3 | The four styles | always | heading reused `l10n_set_style_title` "Polishing style". Names reused `l10n_fin_c_style_fillers` "Remove fillers only", `l10n_fin_c_style_light` "Light polish", `l10n_fin_c_style_polished` "Polished", `l10n_fin_c_style_custom` "Custom". Descriptions reused `lo_style_desc_fillers`, `lo_style_desc_light`, `lo_style_desc_polished`, `lo_style_desc_custom`, with no line limit. Also reused: `l10n_set_style_default` "Default" and `l10n_set_style_selected` "Selected" |
| 4 | The Custom editor | Custom is chosen | unchanged (`PolishStyleScreen.kt:188-212`) |
| 5 | Status lines | when true | reused `lo_paired_no_polished`, `lo_paired_no_custom`, `polish_style_phone_light_only`, `lo_custom_attention`, and `settings_polishing_paused` "Paused while On this phone only is on". `polish_style_phone_custom_light` is rewritten, see below. While the This phone step's model is not on the phone: its name with reused `phone_status_needs_model` "Download needed", `phone_model_downloading` "Downloading %1$d%%" or `phone_model_checking` "Checking" |
| 6 | The hint and the one action | see below | hint: `lo_style_needs_connection`, rewritten |
| 7 | The Remove fillers only note | that style is chosen | reused `lo_style_fillers_on_phone` |
| 8 | Try it on a sample | always | unchanged (`SamplePanel`) |
| 9 | Learn more | always | reused `settings_polishing_learn_more` |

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

**Gone from this page:** the "Polishing style" row and the standing "Polishing flow" row (`PolishingSettingsScreen.kt:47-53`). The notice "Polishing is off. Turn on Polish my dictation in Settings, Polishing to use a style." is not shown here, because the switch is on the same page.

**When a style has nowhere to run.** The style is not Remove fillers only, and the polishing flow has no step that is switched on, not held and able to run it. Light polish and Polished can run on any such step. On a phone model that only does Light, Polished runs as Light, and the existing line says so. Custom cannot run on a This phone step, where the run refuses and keeps the original words (`AutomaticCleanup.kt:496`), so for Custom only a service or the server counts.

**The hint and the action show** when a style has nowhere to run and either the switch is on, or the user just tried to turn it on and declined. The action is the first that applies:

| Case | Applies when | The user sees | The tap | What is stored |
|---|---|---|---|---|
| a | Light polish or Polished, and a polishing model is already on this phone | When the switch started it: nothing to tap. As a standing hint: the button reused `phone_dialog_title` "Polish on this phone" | The step is added with no dialog | `PolishFlows.addPhone(c, modelId, enable = true)` (`PolishFlow.kt:150-154`). No prompt, because nothing leaves the phone |
| b | The first step of E is a service or the server that can also polish, a default text model is known or it is the paired server, and neither privacy switch forbids it | button new `polish_with` "Polish with %1$s" | opens the existing consent sheet `AddToPolishFlowDialog` (`PolishFlowScreen.kt:312-340`) with `defaultModel(connection, Task.POLISH)` | On "Add to flow": `PolishFlows.addToFlow`, then `PolishFlows.setEnabled(c, true)` when the switch started it. On "Not now": nothing |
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

**Two details the code forces.** `AddToPolishFlowDialog` adds the step and does not turn polishing on (`PolishFlow.kt:141-147`), so case b turns it on after the tap. The Polishing flow screen adds its own phone step without `addPhone` (`PolishFlowScreen.kt:251-257`). That screen is not changed.

### The Advanced page

A new route `advanced`: parent Settings, the bottom bar shown with Settings lit, title reused `settings_more_advanced_title` "Advanced", Back label new `routes_back_advanced` "advanced". Every row opens today's screen, unchanged.

| Group, a heading | Row | Summary line | Opens |
|---|---|---|---|
| reused `routes_title_speech` "Speech" | reused `settings_speech_flow_title` "Speech flow" | `flowSummary`, for example "Flow · OpenRouter, then this phone" | `flow` |
| | reused `settings_speech_models_title` "Models on this phone" | "Parakeet 110M · on this phone", "No model chosen yet", or reused `settings_speech_not_in_use` "Not in use · %1$s handles speech" | `models` |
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

Sixteen keys, each in all nine languages.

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
| 9 | `speech_held_line` | Waiting for your OK in Speech flow: %1$s | S3b |
| 10 | `speech_nothing_runs` | Nothing can take a dictation right now. Choose one of these. | S3b |
| 11 | `polish_with` | Polish with %1$s | S4 |
| 12 | `speech_use_title` | Use %1$s for dictation? | S5 |
| 13 | `speech_use_confirm` | Use for dictation | S5 |
| 14 | `speech_use_switches_off` | This switches off: %1$s. To switch one back on, open Advanced, Speech flow. | S5 |
| 15 | `model_refused_notice` | %1$s did not accept the model this step uses. | S8 |
| 16 | `model_refused_use` | Use %1$s | S8 |

### Rewritten strings

The key stays and the words change, in all nine languages.

| Key | Today | After | Slice |
|---|---|---|---|
| `speakerscr_gate_on` | "Phone and my server only is on, so cloud steps are skipped. Change it in the Speech flow." | "Phone and my server only is on, so cloud steps are skipped. Change it in Advanced." | S2 |
| `speakerscr_gate_off` | "Phone and my server only is off, so cloud steps may run. Change it in the Speech flow." | "Phone and my server only is off, so cloud steps may run. Change it in Advanced." | S2 |
| `personal_voice_sample_empty` | "Approve a sample of your voice in Settings, Personal voice, first." | "Approve a sample of your voice in Settings, Advanced, Personal voice, first." | S2 |
| `personal_voice_queued` | "Speech queued. Open Settings, Personal voice, to listen or export." | "Speech queued. Open Settings, Advanced, Personal voice, to listen or export." | S2 |
| `setup_polish_no_writing` | "... Set them up any time in Settings, Writing." | "... Set them up any time in Settings, Advanced, Writing." It is deleted in S6 | S2 |
| `first_run_phone_only_body` | "Your speech flow will drop %1$s. Audio will stay on this phone. You can add them back in Speech flow." | "BabbleScribe will stop using %1$s for speech. Audio will stay on this phone." | S3b |
| `lo_style_needs_connection` | "%1$s needs a polishing connection. Choose one in Polishing flow." | "%1$s has nowhere to run yet, so your words are kept as you said them." | S4 |
| `polish_style_phone_custom_light` | "On this phone, %1$s cannot follow custom instructions, so Custom runs as Light." | "On this phone, %1$s cannot follow custom instructions, so with Custom your original words are kept." | S4 |
| `l10n_su_g_pr_body` | "Read the sentence aloud. The words appear below. This practice is not saved and nothing leaves this phone." | "Say any short sentence. The words appear below. This practice is not saved and nothing leaves this phone." | S6 |

One hint that is a Kotlin constant and not a resource also changes in S4: `StudioText.EDIT_STYLE_HINT` goes from "Edit your style in Settings › Polishing › Polishing style" to "Edit your style in Settings › Polishing" (`StudioTranscription.kt:133`).

### Deleted strings

Thirty keys go, each from all nine files. Each was checked to have no other use in the main source.

| Slice | Keys | Why |
|---|---|---|
| S3a | `settings_speech_choice_none`, `settings_speech_connection`, `home_step_pair_server`, `home_head_pair` | "Not chosen yet" is never true again. The board line no longer says "speech connection". Home's "Pair a GPU server" step folds into its "Choose a speech connection" step, because the function does not tell the two apart and both lead to the Speech page |
| S3b | `settings_speech_change_title`, `routes_title_welcome`, `routes_back_welcome` | The row and the chooser route are replaced by the cards |
| S4 | `settings_polishing_style_title`, `routes_title_polish_style`, `routes_back_polish_style` | The row and the style route are replaced by the page |
| S6 | `l10n_su_g_stage_polish`, `l10n_su_g_quote`, `l10n_su_p_style`, `l10n_su_p_style_off`, `l10n_su_p_style_light`, `l10n_su_p_style_light_d`, `l10n_su_p_style_polished`, `l10n_su_p_style_polished_d`, `l10n_su_p_recommended_paren`, `l10n_su_p_recommended_dot`, `l10n_su_p_phone_light`, `l10n_su_p_polish_phone`, `l10n_su_p_other_model`, `l10n_su_p_choose_model`, `l10n_su_p_nothing_sent`, `l10n_su_p_writing_tools`, `setup_polish_no_writing`, `setup_polish_writing_uses`, `setup_polish_writing_removed`, `setup_polish_stays_off` | The first run polishing stage becomes the shared choice, and the fixed practice sentence goes |

Two open pull requests touch strings in this list or near it: one renames the first run style labels, one rewrites the microphone stage body `l10n_su_g_mic_body`. Whichever merges first, S6 deletes what is left of the keys above.

--------------------------------------------------------------------------------

## First run and the guided paths

### Stages

The six stages stay. The header keeps reading "Step N of M · title" (`l10n_su_g_step_of`).

| Stage, with its header title | Shows | Stores | Moves on by |
|---|---|---|---|
| Choice, "Speech recognition" | The question, "Pick one to start. You can change it any time in Settings." (`first_run_subtitle`) and the three cards. No card is marked. The two languages row is gone from here | nothing | A tap on a card. On my phone goes to the Model stage. The other two open a guided path |
| Model, "Speech model". Phone path only | Unchanged: "Get a speech model", the facts, the download, the two languages row, "Choose a different model" | Once the model is on the phone and this stage shows, and again on Continue, `GuidedSetup.activate` (`GuidedSetup.kt:112-120`, called at `:224-226` and `:284`): `model_name`, `use_local`, the phone step through `usePhone`, then `speech_choice` = `phone` | Continue |
| Polishing, "Polishing" (was "Polishing and writing") | The heading and body of today (`l10n_su_p_head`, `l10n_su_p_body`), then the same choice as Settings, Polishing: the switch, the four styles, the hint and the one action | Only what the user taps. The switch starts off, and Continue writes nothing | Continue |
| Microphone | Unchanged | The Android permission | Continue or Skip |
| Practice. Phone path only | "Try your first dictation" with the rewritten body. No fixed sentence | nothing: the take is never saved | Continue, Try again or Skip |
| Floating mic | Unchanged | "Not now" marks it skipped | Finish |

| Path | Stages | M in the header |
|---|---|---|
| Phone | Choice, Model, Polishing, Microphone, Practice, Floating mic | 6 |
| Cloud | Choice, then the guided cloud path, then Polishing, Microphone, Floating mic | 4 |
| Server | Choice, then the guided server path, then Polishing, Microphone, Floating mic | 4 |

### The cloud and server paths return by themselves

*   **Today** the cloud card stores `speech_choice_pending`, opens Connections and leaves first run (`BabbleFlowApp.kt:281-284`). The user adds a connection, confirms a model sheet and a consent sheet, and then has to press Back to find setup again. The server card does the same through My GPU server.
*   **After**, the card opens the guided path over the chooser. On "Use for dictation" the writes of "Nothing is saved before the confirm" run, with `speech_choice` = `cloud` or `server`, and setup goes on to Polishing as "Step 2 of 4". "Not now", Back or a closed sheet return to the chooser with nothing stored.
*   **No Connections screen and no model sheet.** The app uses `defaultModel(connection, Task.SPEECH)` and never shows a model id.
*   **Back from Polishing** on these two paths returns to the chooser, as today (`GuidedSetup.kt:262`). The service that was confirmed stays set up.
*   **The whole path is unavailable while On this phone only is on.** Both cards are unavailable, as on the Speech page.
*   **In the code** `FirstRunFlow` keeps the "came through a service" state itself. The `leftForRoute` and `viaProvider` wiring in `BabbleFlowApp.kt:89-94` goes.

### The services on the simple cloud list

The default model is the one the confirm stores. It is never shown. The note is shown on the key form.

| Service | Default speech model | Key check | Its existing note |
|---|---|---|---|
| OpenRouter | `openai/whisper-large-v3` | yes, and Sign in with OpenRouter where the build offers it | "Use an OpenRouter key. Each step picks its own model; the model list is filtered to the task. Prices differ a lot." |
| Groq | `whisper-large-v3` | yes | "Very fast speech and text. Use a Groq API key." |
| OpenAI | `gpt-transcribe` | yes | "Use an OpenAI API key. whisper-1 and the gpt-4o transcribe models still work until OpenAI shuts them down on 2027-02-26; type one of them in the Model ID field to keep using it." |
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
| A key goes only to the service's own host | The name and the address are the preset's and cannot be edited. `KeyCheck` pins the host, the port and the path of the preset and follows no redirect (`KeyCheck.kt:85-110`) |
| The key lives in memory only until the confirm | It is held in plain `remember`, never in saved state, a route argument or a log (`AGENTS.md`, invariant 11). If Android closes the app, the form comes back without it and says "Paste your key again. Android closed BabbleScribe while you were away, and keys are never kept for that." |
| The clipboard rule stays | Paste reads the clipboard only on the tap. After the confirm the app clears the clipboard only if it still holds that same item |
| A key that does not look like the service's key is not sent by itself | As today: it waits for "Check anyway" (`ProvidersScreen.kt:296-341`) |
| Nothing is sent while On this phone only is on | The cards are unavailable. `KeyCheck` answers first with "Not checked: On this phone only is on" (`KeyCheck.kt:94`), sign in refuses, and the confirm refuses |
| The text menu action keeps working | "Use as connection key" fills this form through the same inbox, from the same browser only, for fifteen minutes |

### Polishing in first run

*   **It is the same choice as in Settings, and it is off until the user turns it on.** Today the stage shows Light preselected while nothing is stored and polishing stays off (`SetupPolishStep.kt:91-95`, `101-106`). The new stage shows what is true.
*   **Turning it on follows the Polishing page.** A cloud user is offered "Polish with (name)". A phone user is offered "Polish on this phone", with the model and the size of its download named in the existing dialog.
*   **One difference from Settings.** Case d shows the hint with no button, because first run must not open a Settings screen (`FirstRunJourneyTest`). Try it on a sample and Learn more are left out of the stage.
*   **While a model downloads** the stage shows its progress and reused `l10n_su_p_keep_going` "You can keep going. The download continues in the background."
*   **The Writing tools paragraph goes.** Writing is behind Advanced and is not one of the five ideas.
*   **Why polishing does not default to on.** The public statement that text cleanup is off by default stays true. Remove fillers only can delete real words when the language of a take was not detected, because some hesitation sounds are words in other languages (`FillerPass.kt:8-10`).

### Practice and the two languages row

*   **Practice.** The fixed English sentence `GuidedSetup.PRACTICE_SENTENCE` (`GuidedSetup.kt:98`, shown at `:544`) goes. The stage asks for any short sentence, in the phone's language.
*   **The two languages row** ("I dictate in two languages") leaves the chooser (`FirstRun.kt:219`). It stays on the Model stage (`GuidedSetup.kt:442`), where it steers which model is offered, on Permissions and setup (`SetupScreen.kt:202`), and as the switch inside Settings, Speech, Languages. Today it can start downloads before a way is chosen. This amends D5 of [language-toggle.md](language-toggle.md).
*   **The literals guard.** `GuidedSetup.kt` and `SetupPolishStep.kt` join `UserVisibleLiteralsGuardTest`. The English `title`, `label` and `detail` fields of `SetupStage` and `SetupStyle` go, because the screens read the resources.

--------------------------------------------------------------------------------

## Entry points outside Settings

Parents of every moved route stay `[settings]`, so Back from a cold link goes to the Settings board and the route table test does not change for them.

| Sender | Where | Opens today | Opens after | Slice |
|---|---|---|---|---|
| Board rows | `SettingsScreen.kt:214` | speech, polishing, writing, typing, more | speech, polishing, typing, more, advanced | S2 |
| Speech page, "Change how speech is recognised" | `SpeechSettingsScreen.kt:23` | `welcome` | the row is gone: the cards are on the page | S3b |
| Speech page, "Models on this phone" | `SpeechSettingsScreen.kt:24` | `models` | the Advanced row, and the status row of the marked phone card | S2, S3b |
| Speech page, "Speech flow" | `SpeechSettingsScreen.kt:26` | `flow` | the Advanced row, and the mixed row and the held notice | S2, S3b |
| Speech page, "Speaker labels" | `SpeechSettingsScreen.kt:27` | `speaker-flow` | the Advanced row | S2 |
| Languages dialog, a language with no model | `SpeechSettingsScreen.kt:30`, `HomeScreen.kt:209`, `PreferenceDialogs.kt:164` | `models` for that language | same | none |
| Polishing page, "Polishing style" | `PolishingSettingsScreen.kt:47` | `polish-style` | the row is gone: the styles are on the page | S4 |
| Polishing page, "Polishing flow" | `PolishingSettingsScreen.kt:52` | `polish-flow` | the Advanced row, and the held notice and case d | S2, S4 |
| Polishing style, "Open Polishing flow" | `PolishStyleScreen.kt:298` | `polish-flow` | case d of the one action | S4 |
| Typing, "Snippets" | `TypingSettingsScreen.kt:64` | `snippets` | same | none |
| More: Usage, My GPU server, Personal voice, Connections | `MoreSettingsScreen.kt:34`, `:36`, `:40`, `:46` | `usage`, `server`, `personal-voice`, `providers` | the Advanced rows | S2 |
| More: Backup & restore, Permissions & setup, Model licences, Licences | `MoreSettingsScreen.kt:35`, `:47`, `:65`, `:69` | `backup`, `setup`, `model-licences`, `licences` | same | none |
| Home step "Choose a speech model" | `HomeScreen.kt:216` | `models` | same | none |
| Home step "Choose a speech connection" | `HomeScreen.kt:217` | `providers` | `speech` | S3b |
| Home step "Pair a GPU server" | `HomeScreen.kt:218` | `server` | the step folds into the one above | S3a, S3b |
| Home step under On this phone only | `HomeScreen.kt:211`, `:220` | starts the recommended download, then `models` | same | none |
| Home speech chip | `HomeScreen.kt:224` | `models` or `providers` | `models` when the step it names is the phone, else `speech` | S3b |
| Home polishing chip, Home "other apps" | `HomeScreen.kt:226`, `:233` | `polishing`, `setup` | same | none |
| Recorder status segment | `StudioScreen.kt:223` | `models` or `providers` | `models` when the step it names is the phone, else `speech` | S3b |
| Recorder, a language with no model | `StudioScreen.kt:246` | `models` for that language | same | none |
| Recorder, "Edit your polishing style" | `StudioScreen.kt:718` | `polish-style` | `polishing` | S4 |
| Speech flow, Speaker labels, Polishing flow: the This phone step | `FlowScreen.kt:262`, `SpeakerFlowScreen.kt:124`, `:134`, `PolishFlowScreen.kt:200` | `models` | same | none |
| Models, "Use it for polishing" | `ModelsPolishing.kt:239` | `polish-flow` | same | none |
| My GPU server, "Manage all connections" | `ServerScreen.kt:260` | `providers` | same | none |
| Permissions and setup, the speech step | `SetupScreen.kt:75`, `:119` | `models` or `speech`, by `use_local` | the same two, by the function | S3a |
| First run, On my phone | `GuidedSetup.kt:277` | the Model stage | same | none |
| First run, My cloud key | `FirstRun.kt:50`, `BabbleFlowApp.kt:281-284` | `providers`, leaving first run | the guided cloud path, inside first run | S5 |
| First run, My GPU server | `FirstRun.kt:51` | `server`, leaving first run | the guided server path, inside first run | S5 |
| The chooser opened from Settings | `BabbleFlowApp.kt:237-243` | `models`, `providers` or `server` | the route is gone. Until S5 the cards do what it did | S3b, S5 |
| Floating mic error, "Settings", on a configuration error | `OverlayErrors.kt:121`, sent at `DictationOverlayService.kt:1527` | `providers` | `speech` | S3b |
| Floating mic error, "Models" | `OverlayErrors.kt:119-120` | `models` for the language | same | none |
| Voice keyboard, a language with no model | `VoiceKeyboardService.kt:91` | `models` for the language | same | none |
| Voice keyboard settings entry | `MainActivity.kt:34` | `typing` | same | none |
| Model download notices | `ModelDownloadHost.kt:88-89`, used at `LocalPolishDownloads.kt:174`, `:199`, `:210` | `models` | same | none |
| Share, "history is off" notice | `ShareAudioActivity.kt:121` | `more` | same | none |
| Outside names `welcome`, `flow`, `speaker-flow` | `Routes.kt:125` | `speech` | same | none |
| Outside names `polish-style`, `polish-flow` | `Routes.kt:126` | `polishing` | same | none |
| Outside names `providers`, `server`, `usage`, `models`, `writing`, `personal-voice` | `Routes.kt:103-127` | their own screens | same | none |
| Outside name `advanced` | none | unknown, so Home | `advanced` | S2 |

**Two names stop being screens of their own.** `welcome` and `polish-style` are today both a destination and an alias (`Routes.kt:119`, `:121`, `:125-126`). Their destination rows go, in S3b and S4. Each name stays as an alias, and `resolveInternal` now gives the step page for it, so an old name opens the page that replaced its screen from inside and outside the app. No old name opens Advanced.

**Text that names a path.** Strings that name a moved path are in the rewritten list. Strings that name an expert screen by its own name, such as "Fix it in Connections" or "Download it in Models", stay true and are not changed.

--------------------------------------------------------------------------------

## The one row rule, restated

**Before.** Goal 5 of [settings-and-routing.md](settings-and-routing.md) says each setting is reached from one status board row, and [finished-look.md](finished-look.md) keeps "each route reached exactly once". With cards and an Advanced page, both a simple page and Advanced can lead to the same screen, so the rule needs a new form.

**The rule now.**

1.  Every expert screen has exactly one standing row, and it is on the Advanced page.
2.  A simple page may open an expert screen only from the state it shows: the status row of a marked card, the mixed row, a held notice, or the last fallback of the polishing action.

| Kind | Which |
|---|---|
| Expert screens | Speech flow, Models on this phone, Speaker labels, Polishing flow, Writing, Connections, My GPU server, Usage, Personal voice |
| Simple pages | The Settings board, Speech, Polishing, Typing, More, and from S5 the guided paths |
| Sub screens of a simple page, one row each, as today | Snippets on Typing. Backup & restore, Permissions & setup, Licences and Model licences on More |

| The allowed links, by file | Opens | Shown from |
|---|---|---|
| `SpeechSettingsScreen.kt` | `models` | The status row of the marked phone card. After choosing On my phone with no model that can run. "Add this phone as a backup" with no model ready. A language with no model in the Languages dialog |
| `SpeechSettingsScreen.kt` | `server` | The status row of the marked server card |
| `SpeechSettingsScreen.kt` | `flow` | The mixed row. The held notice |
| `PolishingSettingsScreen.kt` | `polish-flow` | The held notice. Case d of the one action |
| `SpeechSettingsScreen.kt`, from S3b until S5 only | `providers`, `server` | The cloud and server cards, which until S5 do what the chooser does today |

### How `SettingsStatusBoardTest` changes

| Test today | Change |
|---|---|
| `the board lists the steps in the order a recording travels, under On this phone only` (`SettingsStatusBoardTest.kt:39-46`) | Expects `[speech, polishing, typing, more, advanced]` |
| `the summary lines follow the stored choices` (`:67-82`) | The Writing line is no longer a board line and is asserted through `summary.writing` only. Adds: the Advanced line is the helper, and the More line is still null |
| `each screen under a step is reached from exactly one row` (`:92-104`) | Replaced by the four tests below |

| New test | Asserts |
|---|---|
| `every expert screen has exactly one standing row, on the Advanced page` | In `AdvancedSettingsScreen.kt`, each of `FLOW`, `MODELS`, `SPEAKER_FLOW`, `POLISH_FLOW`, `WRITING`, `PROVIDERS`, `SERVER`, `USAGE` and `PERSONAL_VOICE` is opened exactly once, and the file opens nothing else |
| `a simple page opens an expert screen only from the allowed list` | For each simple page file, the set of expert routes it opens equals the set the table above allows for that file. It counts `navigate(Routes.NAME)` and `Routes.models(`. A `navigate(` whose argument is not a `Routes` constant or `Routes.models(` fails, so a route passed through a variable cannot hide. The one exception is the board's `navigate(step)`, whose steps the first test pins |
| `each sub screen of a simple page has one row` | Today's count of exactly one, for `SNIPPETS`, `BACKUP`, `SETUP`, `MODEL_LICENCES` and `LICENCES`. `WELCOME` leaves this list in S3b and `POLISH_STYLE` in S4 |
| `the test sees every settings page file` | Every file in the source folder whose name ends in `SettingsScreen.kt` is in exactly one list of this test: simple, Advanced, or expert. Today that is seven files, and `AdvancedSettingsScreen.kt` makes eight. A new page file that is in no list fails |

Mutation checks for the pull request: add a second `navigate(Routes.FLOW)` to the Advanced page, add `navigate(Routes.PROVIDERS)` to the Speech page, and remove a row from Advanced. Each must fail a test.

--------------------------------------------------------------------------------

## Model defaults

The rule and its reasons are in [ADR-0017](../adr/0017-model-defaults.md). This part only states what the screens show.

| Where | What the user sees |
|---|---|
| The guided cloud path | No model id, no model list, no request for a list. The confirm stores `defaultModel(connection, Task.SPEECH)`, which stays a pure function and returns the first entry of the bundled preference list |
| "Polish with (name)" | The same for text: `defaultModel(connection, Task.POLISH)` |
| A service refuses the model of a step, by the strict check | One notice that names the service: new `model_refused_notice` "%1$s did not accept the model this step uses." With exactly one action |
| The one action, for OpenRouter and Groq, speech and text | new `model_refused_use` "Use %1$s", with the friendly name of the first entry in the list that is not the refused model. The tap changes the model of that one step, through `SpeechFlows.updateStep` or `PolishFlows.updateStep`. It needs no new consent, because the service does not change |
| The one action, for every other service | reused `rerun_choose_model` "Choose a model", which opens that step's model sheet behind Advanced |
| Anything that is not a refused model by the strict check | Today's words, unchanged. A "maximum context length" error is not a refused model |
| The switch notice and the note's trace | reused `flow_reason_setup` "%1$s needs setup" and `trace_fail_bad_request` "setup problem" |

Nothing is switched without the tap. This design adds one thing to ADR-0017: on the Speech page the status row of the marked card carries the same words and the same one action, so the page a notice opens is also the page that fixes it.

--------------------------------------------------------------------------------

## Stored data

### Nothing new is stored

| Value | Key | Written by this design | New |
|---|---|---|---|
| The speech flow | `speech_flow_v2` | `useFirst`, `setCloudAllowed`, and today's `selectPhone`, `usePhone`, `addToFlow` | no. A switched off step is today's `enabled = false` |
| The legacy mirror | `use_local`, `selected_speech_profile`, `server_*` | `SpeechFlows.save`, as today | no |
| The first run choice | `speech_choice`, `speech_choice_pending` | `FirstRun.choose`, `GuidedSetup.activate`, and the new `FirstRun.finish` | no. Still written, never read by the function |
| Connections and keys | `connections`, the encrypted key slots | `Connections.save` and `pairServer` on the confirm | no |
| The polishing flow and style | `polish_flow`, `use_post_processing`, `polish_style`, `polish_custom_prompt` | `PolishFlows.addPhone`, `addToFlow`, `setEnabled`, `PolishStyles.save`, as today | no |
| The marked card, the status, the backup line | none | computed on every read | nothing is stored |
| A "simple mode" flag | none | none | none exists |

### What is written when

| Moment | Written |
|---|---|
| The app updates to the version with this design | nothing |
| Any Settings page opens | nothing |
| A tap on My cloud key or My GPU server, a guided path before its confirm, "Not now" | nothing |
| A tap on On my phone when nothing would be dropped, or "Use only this phone" in its dialog | see "What each tap writes" |
| "Use for dictation" | the connection and key, the flow and its mirror, `speech_choice` |
| "Add this phone as a backup" | the flow |
| The Polishing switch, a style, the one action | the polishing flow or the style, as today |
| The Advanced switch Phone and my server only | the one field `cloud_allowed` |

The one write that can still happen without a tap is today's routing migration, `RoutingMigration.ensure`, which runs once on an install that predates flows. It is not new.

### Upgrade from 0.33.3

No stored value is converted. Each stored shape is read as the table says.

| Stored by 0.33.3 | Table row | The Speech page after the update | What the user notices |
|---|---|---|---|
| The phone only, with a model | 2 | On my phone is marked | The page is shorter. The expert rows are behind Advanced |
| The phone first, then a cloud key added later. The usual shape, because `addToFlow` adds at the end | 11 | No card is marked. "On my phone and 1 more" | The page now says plainly that the phone answers first. A tap on My cloud key offers the saved service with no key asked, and one confirm puts it first |
| A cloud service first, then the phone | 4, 26 | My cloud key is marked, with the backup sentence | "Not chosen yet" is gone |
| A cloud service only | 6 | My cloud key is marked, with "Add this phone as a backup" | A new one tap action |
| The paired server, with or without the phone | 7, 8 | My GPU server is marked | The same |
| Two or more services, or an own network server first | 9, 10, 17, 18 | No card is marked. The mixed row opens Speech flow | Nothing changes until a card is tapped. Order, consent stamps and held steps stay |
| Phone and my server only on | 14 to 17 | The card for what really runs is marked. My cloud key is unavailable and says why | Home and the Recorder stop naming a service that is skipped |
| Steps held after a restore or an address change | 20, 21a | The held notice opens Speech flow | The same OK as today, one tap from the page |
| On this phone only on | 13a, 13b | On my phone is marked. The other two cards are unavailable | The stored flow is untouched and returns when the switch goes off |
| Polishing on with a step | none | The switch is on and the stored style is marked | The style list is on the page |
| Polishing on with no step that can run | none | The hint and the one action | A way forward, where there was only a notice |
| The Writing connection, Usage, Speaker labels, My GPU server | none | Not on this page | One tap deeper, under Advanced |

An upgrade test loads flows as 0.33.3 stored them and proves three things: the stored text is byte for byte the same after the function has read it and the pages have been drawn, `SpeechFlows.resolve` gives the same steps before and after, and each fixture gets the card this table names.

### Downgrade

*   A flow written by `useFirst` is an ordinary version 2 flow. An older version shows its switched off steps as "Off" in Speech flow.
*   `SpeechFlows.save` still writes the legacy mirror, and the cards still write `speech_choice`, so an older version starts correctly.
*   An older version that gets an outside link to `advanced` does not know the name and opens Home (`Routes.kt:151-154`).

### Backups

*   No new key goes into a backup. Connections and steps travel as today, without keys, switches or `cloud_allowed` (`RoutingBackup.kt:16-18`).
*   A step that a simple choice switched off is in the backup as a step. On a new phone every restored step arrives held (`RoutingBackup.kt:237`), so no service gets audio until the user agrees again. The Speech page then shows On my phone with the held notice.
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
| 37 | "Audio goes only to the connections in your flow, in the order you set." | none. It stays true: a switched off step gets nothing, and the tap that chooses a card sets the order | none |
| 48 | Sign in with OpenRouter: "nothing is saved until you tap Save" | adds the guided path: nothing is saved until Save, or Use for dictation | S5 |
| 49 | "Paste key in the connection editor", and the clipboard and text menu sentences that end at "Save" | adds the key form and Use for dictation | S5, S7 |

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

They are today's rules. The guided path does not add an exception.

*   A key is stored only in its encrypted slot, and only by the confirm.
*   Before the confirm it lives in memory only. It never enters saved state, a route argument, the clipboard, a log or a diagnostics code.
*   It is sent only to the pinned host of its service, never through a redirect.
*   A key that does not look like the service's key waits for a second tap before it is checked.
*   The clipboard is read only on the Paste tap, and cleared after the confirm only if it still holds that same item.
*   The setup code of a server is hidden as it is pasted, and it is never echoed in a message.
*   S5 and S7 each get an independent security review, because they change where a key sits in memory and when it is written.

--------------------------------------------------------------------------------

## The seven everyday tasks, before and after

Taps are counted from the Settings board, except task a, which starts at first launch. Typing and pasting text are not taps. A decision is a point where the person must choose between options or agree to something. The "before" numbers are counted from the code at the commit named at the top.

| # | Task | Before | After |
|---|---|---|---|
| a | Fresh install to the first dictation, on the phone | 10 taps in the app: the card, Download, Continue, Continue, Allow microphone, Continue, Start recording, Stop, Continue, Not now. 3 decisions: the way, a polishing style that stores nothing, the floating mic | 10 taps. 3 decisions: the way, polishing on or off, the floating mic. The polishing stage shows what is true, and the practice asks for any sentence |
| b | Use a cloud key for speech, after phone setup | 9 taps, 10 with the tap that opens Settings, and then Back: Speech, Change how speech is recognised, My cloud key, Add a connection, the service, Paste key, Save connection, Next, Add to flow. 6 decisions: the way, the service, the key, the model, the language code, the consent. The service then sits behind the phone, so 4 more taps to move it up: Speech, Speech flow, the step's menu, Move up | 6 taps: Speech, My cloud key, the service, Paste key, Continue, Use for dictation. 4 decisions by the same count: the way, the service, the key, the consent. The model and the language code are no longer asked. It goes first |
| c | Change the speech model of the service in use | 4 taps: Speech, Speech flow, the step, Save | 4 taps: Advanced, Speech flow, the step, Save |
| d | Turn polishing on and make it stronger | On with a step: 2 taps. On with nothing set up: refused with a message, then 5 taps and a download for the phone, or 7 taps for a saved cloud service. A stronger style: 3 taps | On with a step: 2 taps. On with nothing set up: 2 taps when a polishing model is on the phone, else 3 (Polishing, the switch, the confirm). A stronger style: 2 taps |
| e | Make this phone the backup of a service | 3 taps, and knowing the rule: Speech, Speech flow, This phone under Add | 2 taps: Speech, Add this phone as a backup. None at all after task b from a phone setup, because the phone step stays behind the service |
| f | Change the dictation language | 4 taps: Speech, Languages, the language, Save | 4 taps, the same dialog |
| g | Find out why a dictation failed | 3 taps to the list of recent dictations: Speech, Speech flow, the row | 3 taps: Advanced, Speech flow, the row. The floating mic's Settings button now opens the Speech page, whose status row says what the last dictation met |

The target for task b was at most 6 taps and 3 decisions. The taps are met: 6 from the board, where the tap test starts. Counted the way the "before" is counted, giving the key is a decision, so the honest number is 4. Without the key it is 5 before and 3 after.

--------------------------------------------------------------------------------

## Slices

Eight slices, nine pull requests, in this order. Each is small enough to review in one sitting.

| Slice | What | Role | Needs |
|---|---|---|---|
| S1 | The consent sheet names the real position and has the "first" words. `useFirst`. The `cloud_allowed` setter | flows | this design merged |
| S2 | The Advanced route and page, the board order, Writing off the board, More trimmed, rows moved, the rule test rewritten, the `PRIVACY.md` paths | ui | S1, for the setter |
| S3a | `SpeechChoice.kt` with its table test, and every reader switched to it | flows | this design merged |
| S3b | The Speech page | ui | S2, S3a |
| S4 | The Polishing page | ui | S2 |
| S5 | The guided cloud and server paths that return, from the Speech page and from first run | flows, security review | S1, S3b |
| S6 | First run: the polishing stage, the practice prompt, the two languages row | ui | S4, S5 |
| S7 | The plain key form | flows, security review | S5 |
| S8 | Model defaults: the asset, the strict refusal check and the one tap, the weekly job | flows and CI | this design merged |

**Rules for every slice.**

*   The full gate of `AGENTS.md` passes before the push.
*   Every new, rewritten or deleted string changes in `values/` and all eight other languages in the same pull request. `python3 -I scripts/check_locales.py` passes.
*   No allow list of the layout or touch target audits grows. A new surface is fixed, not listed.
*   Every new guard is checked by mutation: remove the check, see a test fail, put it back. The pull request says which.
*   One user facing line under `## Unreleased` in `CHANGELOG.md`.
*   A slice touches only the files it names. A file named under "must not touch" is not edited.

### S1: the consent position, `useFirst`, the `cloud_allowed` setter

| | |
|---|---|
| Changes | `SpeechFlow.kt`: `joinPosition`, `useFirst`, `setCloudAllowed`, and `addToFlow` placing through `joinPosition`. `FlowScreen.kt`: `AddToFlowDialog` takes its number from `joinPosition` and uses the first body at position 1, `joinBodyRes` gains the three first variants, and the switch at the top calls `setCloudAllowed` and shows the failure line. Nine `strings.xml` files: 3 new |
| Must not touch | `FlowExecutor.kt`, `PhoneOnly.kt`, `RoutingMigration.kt`, `RoutingBackup.kt`, `Connections.kt`, `Routes.kt`, and every screen but `FlowScreen.kt` |
| Tests added | `SpeechFlowUseFirstTest`: the chosen step is first; phone steps keep their order and state; every other step is switched off and none is deleted; a held step stays held; an existing step of the connection is moved, switched on, released and stamped, and keeps its id, model and language; a new Gemini step sits out private sessions; a step whose connection is gone is dropped; a failed save leaves the stored text unchanged; `cloud_allowed` and `on_empty` do not change. `CloudAllowedSetterTest`: it turns on with a missing key on the first cloud step and with a step whose connection is gone; with legacy keys and no flow it migrates first; when the migration fails nothing is written and it answers false; an unreadable stored value is left as it is; a refused `commit()` answers false; every other field of the stored JSON is byte for byte the same. `JoinPositionTest`: the number equals the index `addToFlow` then produces, for an end placement, a first placement behind phone steps that cannot run, and a held step in place |
| Tests changed | `DeepgramConsentTest`, `SarvamConsentTest`, `GeminiConsentTest`: on their fresh flow the title now says step 1 and the body is the first body (today they pin "the steps above" for a step that lands first, `DeepgramConsentTest.kt:27-28`). `FlowScreenTest`: "Gamma joins your flow as step 3" (`:112`) and the held step in place (`:180`) keep their text; `theSwitchAtTheTopStoresPhoneAndMyServerOnly` runs through the setter and gains a case with a step whose key is missing. `LabelsAndWordingTest` (`:52-53`) follows the new `joinBodyRes`. `SpeechFlowWipeTest`, "a server added behind an installed phone model stays second", stays green: it now documents the Advanced way |
| Acceptance | A step added in Speech flow shows the number it really gets. A step that lands first reads "When you dictate". Phone and my server only can be turned on and off while a step has no key. No screen calls `useFirst` yet |
| Depends on | this design merged |

### S2: the Advanced door

| | |
|---|---|
| Changes | `Routes.kt`: the constant `ADVANCED` and its row (title `settings_more_advanced_title`, Back label `routes_back_advanced`, parent Settings, Settings lit, bar shown). `BabbleFlowApp.kt`: one `composable`. New `AdvancedSettingsScreen.kt`. `SettingsScreen.kt`: the steps, the badge, the helper line, the second group. `MoreSettingsScreen.kt`: four rows and the Advanced section leave. `SpeechSettingsScreen.kt`: three rows leave. `PolishingSettingsScreen.kt`: the Polishing flow row leaves. `FlowScreen.kt`: the switch becomes the read only line. Strings: 2 new, 5 rewritten. `PRIVACY.md` lines 24, 46 and 131, and `docs/privacy.html` rendered again. `README.md` and `docs/PROVIDERS.md`: the paths to Models, Connections, My GPU server and Usage. `docs/GLOSSARY.md` already holds "Advanced", added with this design |
| Must not touch | `SpeechFlow.kt`, `FlowExecutor.kt`, `PolishFlow.kt`, `Connections.kt`, and the bodies of the expert screens: `ProvidersScreen.kt`, `ServerScreen.kt`, `UsageScreen.kt`, `PersonalVoiceScreen.kt`, `WritingSettingsScreen.kt`, `ModelsScreen.kt`, `SpeakerFlowScreen.kt`, `PolishFlowScreen.kt` |
| Tests added | `AdvancedSettingsScreenTest`: every row opens its route; the two switches write; a failed setter shows the line and leaves the switch; the Personal voice row shows only in a build that has it; the page has no English literal |
| Tests changed | `SettingsStatusBoardTest`: rewritten as "The one row rule" says. `SettingsFinishedLookTest` and `SettingsLocalisedScreensTest`: Advanced joins `show`, the file list (`SettingsFinishedLookTest.kt:91`) and the Russian loop (`:126`). `RoutesTableTest`: `advanced` joins the old names, the steps map (`:95`), the parents list (`:133`) and the bar set (`:145`). `AuditApp`: `advanced` is visited, the visits to `flow`, `models`, `speaker-flow` and `polish-flow` start from it (`AuditApp.kt:151-157`), and `advanced` joins `newScreens` (`:273-274`). `CommonTaskTapsTest` tasks 1 and 8 start at `settings-step-advanced` (`:172-173`, `:207-208`) at the same ceilings, 4 and 5. `FlowScreenTest`: the two switch tests move to `AdvancedSettingsScreenTest`, and the screen shows the line. `UserVisibleLiteralsGuardTest`: the new file joins `scanned`. `SettingsScreenshotTest` and `SettingsReviewShotsTest`: the board, More and Advanced. `FirstRunJourneyTest`: green |
| Acceptance | The board reads Speech, Polishing, Typing, More, Advanced. Every expert screen opens from Advanced exactly as before. Every old outside name opens the screen it opened before. Back from a cold link to Connections goes to the board. The layout and touch target audits pass on `advanced` at font scale 2.0 with no new entry |
| Depends on | S1 |

### S3a: the function and its readers

| | |
|---|---|
| Changes | New `SpeechChoice.kt`. `SpeechFlow.kt`: `SpeechFlows.choice`. `SettingsScreen.kt`: `settingsSummary` for the Speech line, `speechModels` and `providers`. `HomeScreen.kt`: `homeState`, and the "Pair a GPU server" step folds into "Choose a speech connection". `StudioScreen.kt`: the status line name. `SpeechPreview.kt`: `read`. `SetupScreen.kt`: `setupProgress`. `SpeechSettingsScreen.kt`: the summary of "Change how speech is recognised" reads the function. `FirstRun.kt`: `summary` and both `phoneRoute` functions go. Strings: 4 deleted |
| Must not touch | `FlowExecutor.kt`, `PhoneOnly.kt`, and the write side of `SpeechFlow.kt`: `save`, `addToFlow`, `usePhone`, `selectPhone`, `useFirst`. No button changes where it leads in this slice |
| Tests added | `SpeechChoiceTableTest`: one case per row of the table, named by its row number, asserting the card, the name, `runs`, `phoneBackup`, the status and the three flags. `SpeechChoiceAgreementTest`: for each row, E equals the steps a take would try, built from `SpeechFlows.effective` and `StepFilters.skip`. Mutation: remove the `cloud_allowed` filter and a row must fail. `SpeechChoicePurityTest`: `SpeechChoice.kt` imports nothing from `android` or `androidx`. `SpeechChoiceUpgradeTest`: fixtures of flows as 0.33.3 stored them, beside `app/src/test/resources/prefs/v0_14_mix.xml`; the stored text is unchanged after a read, `SpeechFlows.resolve` gives the same steps before and after, and each fixture gets its card |
| Tests changed | `SettingsSummaryTest` and `SettingsStatusAccuracyTest` (the Speech line). `SpeechFlowWipeTest`: "the settings summary reads the real flow", "a held or switched off step does not make Home ready", "a step whose key is missing does not make Home ready". `FirstRunTest`: "the phone route is derived from the saved choice, so a mirror reset cannot flip Home" is rewritten against the function. `HomePairReadyTest`, `FlowEdgeCasesTest`, `ProvidersFirstRunTest`, `PhoneOnlyGateTest`, `VoiceKeyboardSetupTest` and `SetupFlowFixesTest`, where they read `homeState`, `phoneRoute` or `setupProgress`. `LabelsAndWordingTest` and the Recorder badge tests, where they build a `SpeechPreview` |
| Acceptance | With Phone and my server only on and a cloud service before the phone, Home, the Recorder and Settings all say the phone. With a cloud only flow under that switch, Home is not ready. An upgraded install no longer reads "Not chosen yet". Nothing is written by a read |
| Depends on | this design merged |

### S3b: the Speech page

| | |
|---|---|
| Changes | `SpeechSettingsScreen.kt`: the page, which now takes the notes list. `FirstRun.kt`: the three cards become a shared `SpeechChoiceCards`, and `ChoiceCard` gains the marked and the unavailable look. `HomeScreen.kt`, `StudioScreen.kt`, `OverlayErrors.kt`: the targets of the entry point table. `Routes.kt` and `BabbleFlowApp.kt`: the `welcome` row and its `composable` go, and the alias stays. Strings: 5 new, 1 rewritten, 3 deleted |
| Must not touch | `SpeechFlow.kt`, `SpeechChoice.kt`, `FlowExecutor.kt`, `Connections.kt`, `ProvidersScreen.kt`, `ServerScreen.kt`, `GuidedSetup.kt` |
| Until S5 | A tap on My cloud key or My GPU server does what the chooser does today: `FirstRun.choose`, then Connections or My GPU server opens. A service added that way still lands behind the phone, as today, and the page then shows the mixed row. The cards open those two screens with `Routes` constants, not with the route `FirstRun.choose` returns, so the rule test can see them |
| Tests added | `SpeechSettingsScreenTest`: one case per page state of the table; the marked card has the selected state; an unavailable card is not a button and reads its reason; the backup action is offered only by its rule; "Use only this phone" names what it drops and writes what the table says |
| Tests changed | `FirstRunUiTest`: `settingsReopensTheChooserAndAChoiceReplacesIt` (`:173`) is rewritten for the cards, and `phoneChoiceWithOtherProvidersAsksFirstAndNamesThem` (`:190`) reads the new body. `FirstRunTest`: "the chooser route is known and sits under settings" and "each choice opens its own screen". `RoutesTableTest`: `welcome` leaves the shared names (`:77`), the internal names (`:81`), the titles (`:118`, `:126`) and the parents (`:133`), and still opens `speech`. `SettingsStatusBoardTest`: the allowed list, and `WELCOME` leaves the sub screens. `SettingsFinishedLookTest`: the Speech page now has exactly one heading, the question (`:66-73`). `AuditApp`: the `welcome` visit goes (`:155`) and the Speech page states and its dialog are visited. `OverlayErrorsTest` (`:19`, `:62`) and `ScreenSendersTest` (`:44`): `speech` in place of `providers`. `FirstRunJourneyTest`: the literal "Change how speech is recognised" (`:68`) becomes "Advanced". `HomeScreenshotTest`, `SettingsScreenshotTest`, `SettingsReviewShotsTest`, `DesignReviewWordingTest`, `UnsupportedDeviceTest`, `PairSetupTest` |
| Acceptance | Every row of the table shows the page state it names. TalkBack reads the question as a heading, the marked card as selected and an unavailable card with its reason. The floating mic's Settings button, the Home step and the Recorder segment open the page. The audits pass on every state at font scale 2.0 |
| Depends on | S2, S3a |

### S4: the Polishing page

| | |
|---|---|
| Changes | `PolishingSettingsScreen.kt`: the page, which now takes the private session flag. `PolishStyleScreen.kt`: `PolishStyleContent` becomes the page body, the statuses of the table, the hint and the one action; `PolishStyleScreen` goes; the line limit on descriptions goes (`:174`). `Routes.kt` and `BabbleFlowApp.kt`: the `polish-style` row and its `composable` go, and the alias stays. `StudioScreen.kt:718`: opens `polishing`. `StudioTranscription.kt`: the hint constant. `docs/PROVIDERS.md`: the path. Strings: 1 new, 2 rewritten, 3 deleted |
| Must not touch | `PolishFlow.kt`, `AutomaticCleanup.kt`, `PolishExecutor.kt`, `PolishFlowScreen.kt`, `PhoneModelUi.kt` |
| Tests added | `PolishingPageActionTest`: each of the four cases; opening the page writes nothing; the switch turned on with nowhere to run runs the action; a declined consent leaves the switch off and the hint visible; case b turns polishing on after "Add to flow"; case a writes with no prompt; nothing is written on a dismissed dialog; Custom with only a This phone step counts as nowhere to run |
| Tests changed | `CommonTaskTapsTest`: task 3 is `settings-step-polishing` then `polish-style-polished`, and its ceiling goes from 3 to 2 (`:85`, `:198-200`), with the table in its comment. `ConnectionScreensTest`: the Custom on the phone words (`:159`) and the status action (`:143-149`). `PolishStyleScreenTest` (`:290`) and `PolishStylesHistoryTest` (`:169`, `:184`): the hint. `PolishSwitchOnePlaceTest`: green, the switch is still declared once. `PolishSampleScreenTest`. `SettingsFinishedLookTest`: the Polishing page has the style and sample headings and none that repeats the page title. `SettingsStatusBoardTest`: `POLISH_STYLE` leaves the sub screens. `RoutesTableTest`: `polish-style`, as `welcome` in S3b. `AuditApp`: the `polish-style` visit goes (`:156`). `layout-audit-allowlist.json`: its five `polish-style` entries are deleted and `ALLOWLIST_CEILING` goes from 49 to 44 (`WholeAppLayoutAuditTest.kt:88`). The same faults must not appear on `polishing` |
| Acceptance | The four styles are one tap from the board row. Turning polishing on never ends in a bare refusal. The page says what Custom does on a phone model. `polish-style` opens the page from inside and outside the app |
| Depends on | S2 |

### S5: the guided paths

| | |
|---|---|
| Changes | New `GuidedSpeech.kt`: the service list, the confirm, the server code dialog, and the confirm's writes. `SpeechSettingsScreen.kt`: the cards and "Change" open the paths. `GuidedSetup.kt`: `FirstRunFlow` opens the paths and goes on to Polishing. `BabbleFlowApp.kt`: the `leftForRoute` wiring goes. `FirstRun.kt`: `finish`. `Connections.kt`: `discard`. `ProvidersScreen.kt`: `ConnectionEditor` gains a mode that hands the connection and the key back in memory and saves nothing. Strings: 3 new. `PRIVACY.md` lines 48 and 49, and `docs/privacy.html` rendered again |
| Must not touch | `FlowExecutor.kt`, `KeyCheck.kt`, `SecureKeyStorage.kt`, `OpenRouterSignIn.kt`, `ConnectReturnActivity.kt`, `KeyFromTextMenuActivity.kt`, `ServerScreen.kt`, the manifest |
| Tests added | `GuidedCloudPathTest`: a new service ends as `[chosen, this phone]` with every other service switched off; "Not now", Back and a swipe at each stage leave the connections, the key slots and the flow byte for byte unchanged; a saved service is offered first and its key is not asked; the marked service asks for a new key; a failed flow write puts the connection store and the key slot back. `GuidedServerPathTest`: the same for a setup code. `FirstRunCloudJourneyTest`: the cloud path reaches Home with no Settings route visited and no Back. `GuidedPhoneOnlyTest`: with On this phone only on, a local server stub sees zero requests on the whole path and the confirm refuses. `CommonTaskTapsTest`: a new task 9, a cloud key after phone setup, with a preset connection and a ceiling of 6 |
| Tests changed | `FirstRunUiTest`: `myCloudKeyOpensProviders` (`:109`), `backingOutOfConnectionsWithoutSavingShowsTheChooserAgain` (`:119`), `myOwnServerOpensPairing` (`:129`). `FirstRunProviderContinuesTest`: all four cases, with no manual Back. `ProvidersFirstRunTest`: the cases that drive first run through Connections. `GuidedSetupProviderPathTest`: green. `GuidedConnectEditorTest`, `OpenRouterSignInTest`, `KeyFromTextMenuSecurityTest`: the editor's hand back mode. `SettingsStatusBoardTest`: the two interim links leave the allowed list, and `GuidedSpeech.kt` joins the simple page files. `AuditApp`: the list, the confirm and the code dialog are visited |
| Acceptance | From the Speech page and from first run, a cloud key ends in use and first, with one confirm. Nothing is stored before it. Setup continues by itself. Task b takes 6 taps |
| Security review | Independent, before merge: where the key sits between the form and the confirm, the order of the writes and the undo, On this phone only, the sign in return after the activity was recreated |
| Depends on | S1, S3b |

### S6: first run

| | |
|---|---|
| Changes | `SetupPolishStep.kt`: the stage hosts the shared polishing choice. `GuidedSetup.kt`: the stage title, the practice card and `PRACTICE_SENTENCE` go, and the English fields of `SetupStage` go. `FirstRun.kt:219`: the two languages row leaves the chooser. `PolishStyleScreen.kt`: the shared content takes a first run flag. Strings: 1 rewritten, 20 deleted |
| Must not touch | `PolishFlow.kt`, `SpeechFlow.kt`, `PairSetup.kt`, `SetupScreen.kt`, the microphone and floating mic stages |
| Tests added | `SetupPolishStageTest`: the switch starts off on a fresh install; Continue writes nothing; turning it on offers "Polish with (name)" to a cloud user and "Polish on this phone" to a phone user; case d shows no button |
| Tests changed | `SetupPolishStepTest`: the cases that pin the old stage are rewritten or go, among them "light and polished write the style and off writes none", "picking a style on an empty flow does not switch the flow on", "the first radio reads the flow and the saved style", "the writing text names the connection or points to settings" and "the screen shows the step, the model row and the writing text". `SetupFlowFixesTest` (`:57`). `GuidedSetupTest` (`:225`, `:232`) and `GuidedSetupUiTest` (`:244`) in the oss tests: the constant. `UserVisibleLiteralsGuardTest`: `GuidedSetup.kt` and `SetupPolishStep.kt` join `scanned` (`:18-21`), and `allowed` may only shrink. `PairSetupTest`: the chooser no longer hosts the row. `FirstRunJourneyTest` and `GuidedSetupProviderPathTest`: green. `AuditApp`: the first run visits |
| Acceptance | On a fresh install the polishing stage shows the switch off and stores nothing on Continue. The practice asks for any sentence, in the phone's language. The chooser has three cards and nothing else |
| Depends on | S4, S5 |

### S7: the plain key form

| | |
|---|---|
| Changes | `ProvidersScreen.kt`: the plain form, built on the editor's own key functions (`applyKeyText`, `pasteKey`, `checkPastedKey`, `signIn`, `keyForRequest`), with no second copy of them. `GuidedSpeech.kt`: uses it. `PRIVACY.md` line 49 and `docs/privacy.html`. No new string |
| Must not touch | `KeyCheck.kt`, `KeyCleaner.kt`, `SecureKeyStorage.kt`, `SensitiveClip.kt`, `BrowserPanel.kt`, `OpenRouterSignIn.kt`, `GuidedKeyInbox.kt`, the manifest. The expert editor looks and behaves as before |
| Tests added | `PlainKeyFormTest`: only the listed controls exist; the name and the address cannot be edited; a key check goes to the preset's host and nowhere else; the key is not in saved state, and after a recreation the field is empty and the form says so; the clipboard is cleared after the confirm only when it still holds the pasted item; a key of the wrong shape is not sent without "Check anyway"; On this phone only sends nothing |
| Tests changed | `GuidedConnectEditorTest` and `AddProviderEditorTest`: green, the expert editor is unchanged. `KeyFromTextMenuSecurityTest` and `OpenRouterSignInTest`: green against the form. `AuditApp`: the form is a visited surface, beside `connection-editor-guided` (`:177-182`) |
| Acceptance | The guided path shows the key and nothing else. No path lets a key reach a host that is not the service's own |
| Security review | Independent, before merge |
| Depends on | S5 |

### S8: model defaults

The decisions and the file names are in [ADR-0017](../adr/0017-model-defaults.md). This table is what a coder needs to start.

| | |
|---|---|
| Changes | A new bundled asset with the four preference lists, beside `app/src/main/assets/usage-prices.json`, and the reader of it. The ADR's working names are `model-defaults.json` for the asset, `ModelRefusal` for the check, `model-freshness.yml` for the workflow and `check_model_defaults.py` for the script. One shared strict check that replaces `mentionsModel` in `OpenAiTranscriptionEngine.kt` and is called from `GeminiSpeechEngine.kt`, `DeepgramSpeechEngine.kt` and the polishing path in `AutomaticCleanup.kt`. The notice and its one action in `FlowNotice.kt`, `OverlayErrors.kt` and `stepStatus`. A route argument that names a step, in `Routes.kt`. A new weekly workflow under `.github/workflows` and a new script under `scripts` with its offline tests under `scripts/tests`. `docs/PROVIDERS.md` and `docs/RELEASING.md`. Strings: 2 new |
| Must not touch | `Connections.kt` beyond what the ADR says: `speechModel` and `textModel` stay text and `defaultModel` stays pure. `scripts/check_key_pages.py` stays out of the weekly job. No stored cache. No price or date in the picker |
| Tests added | The classifier cases from real error bodies: a "maximum context length" 400 is not a refused model; a `model_not_found` 404 is; a 400 with `param` `model` is; a Gemini 404 that names the model is; a Deepgram 400 whose `err_msg` names the model is; a language 400 is not; an HTML 404 is not. The asset: exactly four lists, exact ids, no duplicate, each first entry equal to its preset field. The one tap: it offers the first entry that is not the refused model, a preset with no list offers "Choose a model", the tap saves only that step, and a dismissal saves nothing. The simple cloud path makes no list request. The script, offline, on fixtures |
| Tests changed | `OpenAiTranscriptionClassifyTest` and the oss `GeminiSpeechEngineTest`, where they assert the loose rule. The polishing notice tests for the cloud 422 words. `PresetNotesTest`, `ModelDiscoveryTest` and `PriceTableTest`: green |
| Acceptance | A refused model gives one notice with one action. Nothing changes a step's model without that tap. The weekly job fails loudly and says that its live checks cover two of eight services |
| Depends on | this design merged. Its one tap shows on the Speech page once S3b is in |

--------------------------------------------------------------------------------

## Phone checks, accessibility and the layout audit

### Phone checks before the release that carries this

They do not block a merge. They block the release. They run on the oss `spike` build, which installs next to the real app.

1.  **The Advanced door.** Open every row. Back returns to Advanced. A notice that opens Connections or Models goes Back to the Settings board.
2.  **The guided cloud path with browser sign in.** Sign in with OpenRouter from the Speech page and from first run. Repeat with the activity recreated while the browser is in front: the form says to sign in again and nothing was stored.
3.  **The guided cloud path with a pasted key,** for one service with a key shape and one without.
4.  **The guided server path,** with a real setup code, from first run.
5.  **The Speech page with TalkBack:** the question, each card, its state, the status row, the backup action.
6.  **On this phone only** turned on from the voice keyboard while the key form is open: nothing is sent and the confirm refuses.
7.  **The largest text size** on the Speech page, the Polishing page, Advanced, the key form and the confirm.

### Accessibility

| Topic | Rule |
|---|---|
| TalkBack, the cards | Each card is one focus stop with its title and its line. The marked card carries the selected state and a decorative check, so the state is read once. An unavailable card is not a button and reads its reason as its state |
| TalkBack, headings | The question is the Speech page's one heading. The Polishing page has "Polishing style", "Your custom style" when shown, and "Try it on a sample". No heading repeats a page title. Advanced has its four group headings |
| TalkBack, actions | "Change" is the click label of the service row. The backup action is a button. The mixed row and the held notice say where they lead |
| TalkBack, changes | Marking a card, a key check result and "Could not add it" are announced, as status lines are today |
| Large text | Every new surface passes the layout audit at font scale 2.0 in a 320dp wide window: no clipped line, no word broken in the middle, no line limit that cuts text. Card lines and style descriptions wrap with no line limit |
| Touch targets | Every control is at least 48dp in both directions. Cards keep their 72dp minimum height (`FirstRun.kt:231`) |
| Colour | A marked card is a check icon and a state, never colour alone. A problem line has an icon and words |
| Motion | No new motion. The sheet and the dialogs use the existing components, which respect the reduce motion setting |

### The layout audit rule

*   `layout-audit-allowlist.json` holds 49 entries and `touch-target-allowlist.json` holds 2. Both ceilings are asserted (`WholeAppLayoutAuditTest.kt:88`, `TouchTargetSweepTest.kt:247`) and may only shrink.
*   **No slice adds an entry.** A fault on a new surface is fixed in the slice that draws it.
*   **S4 removes five.** The `polish-style` entries go with that surface, and the ceiling goes to 44.
*   `AuditApp` visits every new surface, so the audits see it: `advanced`, each Speech page state, the service list, the key form, the confirm, the server code dialog, and the Polishing page with the hint and each action. A surface that is not visited is not audited, so each slice adds its visits and asserts they ran (`AuditApp.kt:273-274`).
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
| The placement rule: the chosen service first, then the phone, every other service switched off and none deleted | "New: `SpeechFlows.useFirst`" |
| The consent rule: one confirm that names the service and its host, nothing saved before it, and the three bodies | "The consent words" and "Nothing is saved before the confirm". A title, a body and two buttons fit a system alert |
| The backup sentence and when it is true | "The backup line and its action" |
| The Polishing page: one switch, four styles, the order of the one action | "The Polishing page" |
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
| Nothing is saved before the confirm, and the confirm saves everything | The connection, its key and the flow are three separate writes (`Connections.kt:303-336`, `SpeechFlow.kt:188-208`). They cannot be one transaction | A fixed order, and an undo that puts the connection and the key back when the flow write fails |
| "Add this phone as a backup" calls `SpeechFlows.usePhone` | `usePhone` switches an existing phone step on where it sits and never moves it (`SpeechFlow.kt:243-256`). A phone step stored ahead of the service would become the first step | The action is offered only when no phone step is stored ahead of the marked step |
| Table row 21 reads `NEEDS_OK` | When every step is switched off, no step is held, and the take fails with "Choose a speech connection in Connections" (`SpeechFlow.kt:404-405`) | The row is split. All held is `NEEDS_OK`. All switched off is `NOTHING_RUNS` |
| The function's outputs are the card, the first name, the backup, the status and three flags | Readiness never changes E, but a take starts on the first step that can run (`SpeechFlow.kt:388-408`). The Recorder badge would name a step that is skipped | One more output, `runs` |
| The last fallback of the polishing action opens Polishing flow | First run must not open a Settings screen, and `FirstRunJourneyTest` proves it | In first run that case shows the hint with no button |
| A cloud key after phone setup takes 3 decisions | The count that gives 6 decisions today includes giving the key | 6 taps, as decided. 4 decisions by the same count, 3 when the key is not counted |
| The Speech page ships before the guided paths | S3b comes before S5 in the slice order | Until S5 the cloud and server cards do what the chooser does today |

## Choices made where the decisions were silent

| Point | Choice |
|---|---|
| The name of the placement function | `SpeechFlows.useFirst`, with `joinPosition`, `setCloudAllowed`, `Connections.discard` and `FirstRun.finish` beside it |
| Which stored step of a connection is the chosen one | The first in stored order. It keeps its own model and language, so a model the user picked in Advanced survives a simple choice |
| Where a service's note shows | On the key form, not under each row of the list |
| A service that is saved already | It is listed once, as the saved service. A second account of the same service is added in Advanced |
| A saved service on the user's own network, or one with no known model | Not on the simple list. It stays in Advanced |
| "Not now" on the confirm | It closes the whole path and drops the key from memory |
| The model and the language of the server's step | The ones in the setup code, as pairing does today (`ServerConfig.kt:40-48`). "The default model and automatic language" holds for a cloud service |
| The `welcome` route | It goes like `polish-style`: the name stays as an alias of the Speech page |
| Home's "Pair a GPU server" step | It folds into "Choose a speech connection", and both open the Speech page |
| Where the Home chip and the Recorder segment lead | Models when the step they name is the phone, else the Speech page |
| The status words under a marked service | The existing `stepStatus` words, so "Key rejected last time" shows where the floating mic sends the user |
| The dialog "Use only this phone?" | Its behaviour is unchanged. Its body is rewritten, because it said "speech flow" twice on the simple path |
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

| Decision | The option that lost | Why, in one line |
|---|---|---|
| The mark is worked out from the stored flow | Read the stored first run choice | It is absent on upgraded installs and never follows an edit in Speech flow |
| The mark follows the stored order | Mark the first step that can run | The mark would move by itself when a download ends; readiness belongs in the status |
| No stored "simple mode" | A flag that says which mode the user is in | It breaks "nothing new stored" and needs backup and downgrade rules |
| The chosen service goes first | Add it at the end, as today | The card would be tapped and the phone would still answer |
| The other services are switched off | Keep them as silent backups | A second company would get audio on a failure with no card saying so |
| Nothing is deleted by a cloud or server choice | Delete the other steps, as On my phone does | "Hide, do not remove": an expert's order survives a tap |
| A tap only chooses | A marked card opens its details | One control would do two things; the status row is the visible way |
| Saved only on the confirm | Save the connection when the key form closes | A declined consent would leave a key stored |
| One setter for `cloud_allowed` | Save the whole flow, as today | An unrelated step with no key blocks a privacy switch |
| Moved routes keep the parent Settings | Parents Settings, then Advanced | Every moved route's test changes and a notice lands two levels deep |
| No old name opens Advanced | Point `flow` and `models` at Advanced | An outside notice would land a new user on the expert page |
| One Polishing page | Keep the separate style screen | Three screens for one switch and four choices |
| The switch runs the one action | Keep the refusal with a message | A refusal does not say what to do |
| Polishing is off after first run | Preselect a style that is on | The public statement says off by default, and Remove fillers only can delete real words when the language is not known |
| The two languages row leaves the chooser | Keep it on every setup route | It can start downloads before a way is chosen |
| Practice asks for any sentence | Keep the fixed sentence | It is English in every language |
| The key form asks only for the key | The full editor on the guided path | Name, address and test fields are decisions a new user cannot make |
| The app picks the model | Show the model sheet | A model id is the plainest piece of jargon in the app |
| The note sits on the key form | A note under every row of the list | Eight notes of several sentences make the list unreadable at large text |
| A service the user already saved is offered first | Always ask for a key | The key is already on the phone |

## Risks

| Risk | Likelihood | Impact | What limits it |
|---|---|---|---|
| A user who relied on a second service as a silent backup loses it after a simple choice | Medium | Medium | The confirm names what is switched off. The step stays in Advanced, Speech flow |
| Regular users look for a row in its old place | High | Low | Advanced is one tap from the board, every old name still opens its screen, and the changelog says where things went |
| The function and the executor drift apart | Low | High | The function calls `PhoneOnly.restrict` and `withLastResort` instead of copying them, and the agreement test fails first |
| The two writes of the confirm are not one transaction | Low | Medium | The undo of "Nothing is saved before the confirm", and its test |
| The guided return fails after the browser recreated the activity | Medium | Medium | The key is never in saved state by design, the form says so, and the phone check covers it |
| A phone backup makes a slow service give up sooner | Medium | Low | The deadline rule is ADR-0002's. It is stated here |
| A user with the phone first and a service behind it sees no card marked after the update | High | Low | The mixed row says what is true, and one tap on a card fixes it |
| Skipping the model sheet trusts the default | Low | Medium | ADR-0017: the weekly check, and one tap when a model is refused |
| A new surface clips at the largest text | Medium | Low | The audits, with no allow list entry allowed |
| Merge conflicts in nine `strings.xml` files, `BabbleFlowApp.kt` and the audit tests | High | Low | The slice order. New strings go next to related keys |

## Follow ups, out of scope

*   **`cloud_allowed` in backups,** with a restore that can only make the phone stricter. Today a restored phone is "cloud allowed" (`RoutingBackup.kt:16-18`).
*   **Words that still leak onto the simple path.** The OpenRouter and OpenAI notes say "step", "model list" and "Model ID". The Gemini line of the confirm says "this step". The Learn more of the Polishing page says "connections", "polishing flow" and "step". The polishing consent sheet says "joins your polishing flow as step 1" and "Add to flow". Home and the Recorder say "Choose a speech connection". Each is an existing string and a copy fix of its own.
*   **On my phone deletes the other steps,** through `selectPhone`, while a cloud or server choice switches them off. Making the phone card switch off too would let a user go back without a new confirm of the order.
*   **The first run wiring in Connections.** After S5 no new first run sets `speech_choice_pending`, so the special order and the note for a pending first run in `ProvidersScreen.kt:129-130` and `:150-153` are reached only by an install that updates in the middle of first run. They can go one release later.
*   **The microphone stage body** still says the sound is turned into text on this phone, which is not true on the cloud and server paths. An open pull request fixes it. S6 must not ship before it.
*   **The reader of the speaker labels** treats an unreadable speech flow as cloud off while every other reader treats it as cloud allowed (table row 25).
*   **The missing model markers of the language switch** still read `firstRunnable`, which ignores `cloud_allowed`.
*   **The "Turn on polishing" row of the Polishing flow screen** repeats the switch. It is kept, because removing it was not decided.
*   **Not in this design, as listed under Non-Goals:** the Backup and restore screen, the Typing page, a three way privacy choice, named presets, width caps for tablets, renaming "My GPU server".

## Additional resources

*   [ADR-0016](../adr/0016-simple-by-default.md), [ADR-0017](../adr/0017-model-defaults.md), [ADR-0002](../adr/0002-speech-flow.md), [ADR-0009](../adr/0009-polishing-styles.md), [ADR-0018](../adr/0018-user-messages.md) for how new code reports a message
*   [settings-and-routing.md](settings-and-routing.md), [finished-look.md](finished-look.md), [guided-connect.md](guided-connect.md), [language-toggle.md](language-toggle.md)
*   [GLOSSARY.md](../GLOSSARY.md), `AGENTS.md`, `PRIVACY.md`
