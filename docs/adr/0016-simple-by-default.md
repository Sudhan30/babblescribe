# ADR-016: Simple by default: two choices and one door

## Status
Accepted (2026-12-09). The owner chose the concept "two choices, one door" on 2026-12-08 and delegated the detailed decisions. The full design is [simple-by-default.md](../designs/simple-by-default.md). This ADR records its decisions on the Speech choice, placement, consent, the Phone and my server only setter, the Polishing page, the Advanced page and first run. It amends [ADR-0002](0002-speech-flow.md) (section 8 and the Order default), goal 5 of [settings-and-routing.md](../designs/settings-and-routing.md), the "each route reached exactly once" line of [finished-look.md](../designs/finished-look.md) and D5 of [language-toggle.md](../designs/language-toggle.md). Model defaults are in [ADR-0017](0017-model-defaults.md). Code is described by symbol, never by line number.

---

## Context

* **The owner's goal.** Settings and the speech flows are too complex for a new user, and the iOS app to come needs something simpler. Fixed by the owner: no new features; hide, do not remove; nothing new is stored; every old link keeps working; the public repository only.
* **Where speech runs is stored in one place.** The speech flow (`speech_flow_v2`, read by `SpeechFlows.load`) holds steps with a target, `enabled`, `held`, `model`, `language` and the consent stamp `addedAt`, plus `cloud_allowed`. On this phone only is the separate `phone_only` value (`PhoneOnly`).
* **Screens disagree with the executor today.**
  * Home, the Recorder badge and the Settings line use `SpeechFlows.firstRunnable` and `SpeechFlows.stepCanRun`, which ignore `cloud_allowed`. With Phone and my server only on and a flow of a cloud service then the phone, they name the cloud service while the phone does the work. With a cloud only flow they say ready while every take fails.
  * `FirstRun.summary` reads `speech_choice` and says "Not chosen yet" on installs set up before first run existed, whatever the flow holds.
  * Permissions and setup reads the legacy mirror (`use_local`, `selected_speech_profile`).
* **Placement and its consent words do not match.** `SpeechFlows.addToFlow` appends at the end, except first when every other step is a phone step that cannot run. `AddToFlowDialog` counts the step number from the end, so in that case it says "step 2" and "the steps above" for a step that is really first.
* **A cloud key after phone setup is hard to add.** It takes 10 taps and 6 decisions (route, service, key, model, language code, consent) and lands behind the phone, so it runs only when the phone fails.
* **Phone and my server only has no setter.** `FlowScreen` saves the whole flow through `SpeechFlows.save`, which validates every step and the key of the first active step before it writes. An unrelated step with a missing key therefore blocks the privacy switch. When `RoutingMigration.ensure` has not produced a flow yet, saving the default flow would overwrite the flow migration would build.
* **Polishing is spread over three screens** (Polishing, Polishing style, Polishing flow). Turning it on with nowhere to run gives a bare refusal. The style screen says a phone step runs Custom as Light, but the run refuses Custom on the phone and keeps the original words.
* **First run leaves itself.** The cloud and server paths open Connections or My GPU server and never return by themselves. The polishing stage shows Light preselected while nothing is stored and polishing stays off. The practice sentence is a fixed English constant (`GuidedSetup.PRACTICE_SENTENCE`).

### Latency budget

Nothing here touches the dictation path. The executor (`FlowExecutor`, `SpeechFlows.effective`, `SpeechFlows.resolve`) does not call the new function.

| Work | Budget |
|---|---|
| `speechChoice` itself (pure, a handful of steps) | under 1 ms |
| Gathering its inputs (one flow parse, the connection list, one key read per connection step, the phone model check) | once per screen open, outside composition |
| Added time per take | 0 ms |
| A phone backup added under a marked service | the first step gets ADR-0002's short deadline (connect 5 s cloud or 2.5 s private, then 8 s plus 0.5 s per audio second) instead of 190 s |

---

## Decision

### 1. One pure function works out the Speech choice, and nothing new is stored

* **New function `speechChoice`**, in its own file `SpeechChoice.kt` (the type name `SpeechChoice` is taken by Transcribe again): plain Kotlin with no Android types and no reads of its own. Everything arrives as arguments, so its table test is also the spec the iOS app shares.
* **Inputs.**
  * The stored speech flow: its steps and `cloud_allowed`.
  * Whether On this phone only is on.
  * For each step's target, its class: PHONE, PAIRED_SERVER, OWN_NETWORK, CLOUD, or MISSING when the connection is gone.
  * For each step, whether it can run now: model installed and native engine for the phone; a valid profile with its key for the rest.
  * Whether a phone model is ready for the automatic last resort.
* **It never reads** `speech_choice`, `speech_choice_pending` or the legacy mirror (`use_local`, `selected_speech_profile`, `server_*`). First run keeps writing those keys, so an older build still starts correctly after a downgrade.
* **Rule.** Build the effective list E the way the executor does:
  1. active steps (enabled and not held), in stored order;
  2. drop MISSING steps;
  3. with On this phone only, keep only PHONE steps, and count an empty result as one PHONE step, as `PhoneOnly.restrict` does;
  4. with `cloud_allowed` false, drop CLOUD steps (PAIRED_SERVER and OWN_NETWORK stay);
  5. add the automatic last resort phone step when `withLastResort` would.

  It calls `withLastResort` and `PhoneOnly.restrict` (with its argument given) instead of copying them. Readiness never changes E. Then:

| E | Marked card |
|---|---|
| only PHONE steps | On my phone |
| first is CLOUD, every later step is PHONE | My cloud key, with the connection's name |
| first is PAIRED_SERVER, every later step is PHONE | My GPU server |
| anything else: the phone first with a service behind it, two or more services, an own network server first | none (the mixed state) |
| empty | none |

* **Outputs.**
  * The marked card or none, and the display name of the first step.
  * `phoneBackup`: true only when a PHONE step that can run now sits after the first step, or the last resort applies.
  * A status: READY, NEEDS_MODEL, NEEDS_KEY, NEEDS_OK (every enabled step is held), NOTHING_RUNS, PHONE_UNSUPPORTED.
  * `lockedByPhoneOnly`; `cloudOff` (the cloud card is unavailable because Phone and my server only is on); `heldStep` (some enabled step is held).
* **Every surface that tells the user where speech runs reads it:** the Settings board Speech line (`settingsSummary`), the Speech page, the Home hero, chip and chip target (`homeState`), the Recorder status line and its route badge (`PreviewRoute`), and the Permissions and setup progress. An existing string is used wherever one fits. The Home rule for two languages (both need a step that can run) stays and is fed the same per step answers.
* **Nothing new is stored.** Nothing is written on upgrade. A flow that fits no card is left exactly as it is (order, consent stamps, held steps) until the user taps a card.

### 2. A tap on a card puts the chosen service first and switches the others off

* A tap only chooses. Details are reached from a status row under the marked card: "Models on this phone" for the phone; the service name with "Change" for a cloud key; "Paired · (model)" for My GPU server.
* **On my phone:** unchanged. `FirstRun.choose`, the "Use only this phone?" dialog that names what goes, then `SpeechFlows.selectPhone`. With no model on the phone it then opens Models.
* **My cloud key and My GPU server:** the guided path of section 7. On its confirm, one new function in `SpeechFlows` (working name `useFirst`; the design doc fixes the name) builds the flow and saves it through `SpeechFlows.save`:
  1. the chosen step first, with a fresh consent stamp, the app's default model ([ADR-0017](0017-model-defaults.md)) and language auto; a new Gemini step follows the private take rule of `SpeechFlows.addedSkipInPrivate`;
  2. then the existing PHONE steps, in their order, each with its own state;
  3. every other step stays in the list, switched off (`enabled = false`). None is deleted. Held steps stay held.

  If the chosen connection already has a step, that step is moved first, switched on and released, with a fresh stamp.

  **Could not be built exactly as decided.** `SpeechFlows.save` refuses any flow that holds a step whose connection no longer exists, even a switched off one. Such a step can never run, and `speechChoice` already ignores it as MISSING, so `useFirst` drops it. It is the only step a simple choice removes.
* **Why switched off and not kept as backups.** The card names one service. A second company that silently receives audio when the first fails is exactly what a new user cannot see. After a simple choice the active flow is always [chosen] or [chosen, this phone], so the card that was tapped is the card that is marked. An expert who wants several services in order uses Advanced, Speech flow, where `SpeechFlows.addToFlow` keeps appending at the end as today.
* **The confirm sheet names what will be switched off**, by name, in one sentence, and only when something is.
* **"If (name) cannot answer, this phone takes over."** shows under a marked cloud or server card only when `phoneBackup` is true. Otherwise the row offers "Add this phone as a backup": with a model installed it calls `SpeechFlows.usePhone`, which appends the phone step at the end; with none it opens Models.

### 3. Consent words for a service placed first, and nothing saved before the confirm

* **On the simple path the sheet has no step number:**

| Part | Words |
|---|---|
| Title | "Use (name) for dictation?" |
| Body, cloud | "When you dictate, your audio goes to (name) (host). Their terms apply." |
| Body, own network | "When you dictate, your audio goes to (name) (host), your own server." |
| Body, Gemini | "When you dictate, your audio goes to (name) (host) with your own Google key. Their terms apply." |
| Also shown | the data use chip and the Gemini private session line, as today |
| Buttons | "Use for dictation" and "Not now" |

* **In Advanced** the sheet keeps "(name) joins your flow as step (n)". The number comes from one shared function next to `SpeechFlows.addToFlow`, so the number shown is the position the step really gets. A step that really lands first gets the "When you dictate" body there too, because no step sits above it. This fixes the wrong number in `AddToFlowDialog`.
* **Nothing is saved before the confirm.** On the guided path the connection and the key are written only when the user taps "Use for dictation", and then `useFirst` runs. "Not now" writes nothing. If the flow cannot be saved, the connection and key written by that tap are removed again and the sheet says why. Until the confirm the key lives in memory only and never in saved state (AGENTS.md invariant 11).
* Adding a step is still the opt in, shown once (ADR-0002 section 8). Nothing joins the flow without the primary tap.

### 4. A setter for Phone and my server only that changes one value

* **One new setter in `SpeechFlows`** (working name `setCloudAllowed`) changes only `cloud_allowed` inside `speech_flow_v2`. It does not run the step validation of `SpeechFlows.save`, so no unrelated step (a missing key, a held step, a removed connection) can block it, in either direction.
* **Write order.**
  1. Run `RoutingMigration.ensure`. If it fails, change nothing and report it. Never write the default flow over legacy keys that migration has not turned into a flow yet.
  2. Read the stored flow. If a stored value is present but cannot be read (a newer version, broken JSON), change nothing and report it.
  3. Change the one value and write it with `commit()`. A failed write is reported to the caller, never ignored.
* **It can never silently do nothing.** Unlike `SpeechFlows.holdInto` and `SpeechFlows.removeInto`, it never returns quietly when the key is missing or unreadable: every path ends in a written value or a reported failure.
* It never touches `phone_only`, the steps, the consent stamps or the legacy mirror. `SpeakerFlows.cloudAllowed` reads the same field, so speaker labels follow the switch with no change.
* **Where it lives.** The switch moves to the Advanced page with its label unchanged. The Speech flow screen shows the state as a read only line, as the Speaker labels and Polishing flow screens already do. The executor still enforces it (the `cloud_off` filter in `StepFilters`).

### 5. One Polishing page, and the switch runs the one action

* **One page.** The route `polish-style` opens it from inside and outside the app. The style screen stops being a destination and its body is reused. The Recorder's "Edit polish style" row and the hint text that names "Settings, Polishing, Polishing style" point at the page.
* **Top to bottom:** the "Polish my dictation" switch (still the only one; the 2026-11-23 decision stands); the held notice when a step is held; the four styles with their descriptions and the Custom editor; a hint line with ONE action when the switch is on and the chosen style has nowhere to run; the Remove fillers only note; Try it on a sample; Learn more. The standing "Polishing flow" row moves to Advanced.
* **The one action**, the first that applies:
  1. A polishing model that can run the style is already on the phone: add it with `PolishFlows.addPhone`, with no prompt, because nothing leaves the phone.
  2. The first active speech step is a connection that can also polish, and neither privacy switch forbids it: the button "Polish with (name)" opens the existing consent sheet `AddToPolishFlowDialog` with the default text model.
  3. The style can run on a phone model: the button "Polish on this phone" opens the existing `AddPhoneStepDialog`.
  4. Otherwise: a button that opens Polishing flow.
* **The switch.** Turning it on when the style has nowhere to run runs that action at once. If the user declines, the switch stays off and the hint with its button stays. The switch keeps today's rule (never on with nothing to run) but no longer answers with a bare refusal.
* **True words.** The text that says a phone step runs Custom as Light is replaced by what happens: on the phone, Custom keeps the original words.

### 6. The Advanced page, and the one row rule restated

* **Board order:** Speech, Polishing, Typing, More, Advanced. Writing leaves the board. Advanced has its own icon, no status line and one helper line.
* **The Advanced page** is a new route `advanced` with parent Settings. It shows the bottom bar with Settings lit, and its title reuses `settings_more_advanced_title`. Every row opens today's screen unchanged:

| Group | Rows |
|---|---|
| Speech | Speech flow; Models on this phone; Speaker labels; the switch Speed up on phone processing (moved from More); the switch Phone and my server only |
| Polishing | Polishing flow |
| Writing | Writing |
| Connections and setup | Connections; My GPU server; Usage; Personal voice (only in builds that have it, as today) |

* **Parents of moved routes stay `[settings]`.** Back from a cold link goes to the board. No old name opens Advanced.
* **More keeps** Your data (with Backup and restore), Permissions and setup, Appearance and About. Its own "Advanced" section goes.
* **Entry points outside Settings.** Anything that opened Connections because speech needs setting up (Home setup steps and chip, the Recorder status segment, the floating mic "Settings" button on a configuration error) opens the Speech page, which shows the marked card, its status and the one way to fix it. Links about a missing phone model keep opening Models. "Manage connections" on My GPU server keeps opening Connections.
* **The one row rule, restated.** It replaces goal 5 of settings-and-routing.md and the "each route reached exactly once" line of finished-look.md:
  * every expert screen has exactly one standing row, and it is on the Advanced page;
  * a simple page may open an expert screen only from the state it shows: the status row of a marked card, the mixed row, a held notice, or the last fallback of the polishing action.

  `SettingsStatusBoardTest` asserts both halves, lists the allowed contextual links explicitly, and reads the Advanced page file.
* **Words.** "Advanced" is added to docs/GLOSSARY.md. "My GPU server", "On my phone" and "My cloud key" stay.

### 7. First run keeps its stages, returns by itself, and leaves polishing off

* **Stages stay:** choice, model (phone path), polishing, microphone, practice (phone path), floating mic.
* **Cloud path:** pick a service, give the key (paste it, or sign in where the service offers that), one confirm, and setup continues by itself at the polishing stage. No Connections screen and no model sheet: the app uses the default model.
* **Server path:** paste the setup code, one confirm, and setup continues by itself.
* The Speech page uses the same guided screens with a different "done".
* **Services offered:** every cloud preset that can transcribe and has a default speech model, in today's order, each with its existing note. Local and custom presets stay off this list. A saved connection that can transcribe and is not in use is offered first, so its key is not asked for again. The whole path is unavailable while On this phone only is on.
* **The plain key form** shows only the key field (masked, password keyboard, show toggle), Paste key, Get a key, sign in where offered, the key check result and one continue button. Name and address are the preset's and cannot be edited there, so a key is only ever sent to the preset's pinned host. The clipboard rule stays. It ships in its own slice with an independent security review.
* **Polishing stays off until the user turns it on.** The stage shows what is true (Off). Turning it on follows section 5, so a cloud user is offered "Polish with (name)" and a phone user the phone model.
* **The two languages row leaves the chooser.** It stays on the phone model stage, where it steers which model is offered, and in Settings, Speech, Languages. This amends D5 of language-toggle.md.
* **Practice** asks for any short sentence, in the phone's language. The fixed English constant goes. `GuidedSetup.kt` and `SetupPolishStep.kt` join the user visible literals guard.

---

## Alternatives Considered

| Option | Pros | Cons | Latency impact |
|---|---|---|---|
| Concept "outcome presets": two questions (a three way privacy answer, then the polishing style), each answer written to the existing switches | cleanest model; matches the Home pill | the answer comes from the privacy switches, not the flow, so almost every current phone user sees "Phone, my server and cloud" marked; turns the On this phone only lock on by default for new phone users; moves the lock off the top of Settings; removes the Polish my dictation switch and the step language field; a merged consent dialog cannot be an iOS alert; two writes need a safe order and are backed up two different ways; about 650 locale edits | none |
| Concept "shared core": one question on day one, defaults for the rest | simplest for a new user; closest to iOS; best small fixes | deletes first run stages in use today (polishing, microphone, practice, floating mic) and with them the proof of `FirstRunJourneyTest`; points old names (`flow`, `models`, `speaker-flow`, `polish-flow`, `writing`) at Advanced, so outside notices land a new user on the expert page; adds a downloaded polishing model to the flow and switches polishing on, against "Downloading alone does not"; changes the last resort rule | none |
| Keep the old services as silent backups when a card is tapped | no step changes state | a second company receives audio on failure without the card saying so; right after a simple choice the page shows the mixed state instead of the tapped card | none |
| Mark the first step that can run, not the stored order | a phone with no model and a cloud step behind it reads as the cloud | the mark flips by itself when a download finishes; readiness belongs in the status line, not in the choice; it repeats today's `firstRunnable` disagreement with the executor | none |
| Read the stored first run choice (`speech_choice`) | already stored | absent on upgraded installs ("Not chosen yet"); never updated when Speech flow is edited, so it lies after any expert change; a second source of truth | none |
| A stored "simple mode" flag | explicit | breaks "nothing new stored"; needs backup, restore and downgrade rules; doubles the test matrix; the mixed row already serves experts | none |
| A default polishing style that is on (Remove fillers only or Light preselected) | words look tidier from the first take | PRIVACY.md says text cleanup is off by default; Remove fillers only can delete real words when the language was not detected (`FillerPass`); Light needs a large phone model or a cloud connection, so the preselection did nothing | none |
| The privacy switch saved through `SpeechFlows.save`, as today | one writer | an unrelated step with a missing key blocks it; before migration it overwrites the flow migration would build | none |
| Moved routes get parents `[settings, advanced]` | Back retraces the Advanced page | the route table test changes for every moved route; a notice that opens Connections lands two levels deep | none |

---

## Consequences

### Tests that pin today's behaviour and must change

| Test | Pins today | Change |
|---|---|---|
| `FirstRunTest` | "Not chosen yet" for a fresh install, from `FirstRun.summary` | no screen reads `FirstRun.summary` for the Speech line; a fresh install reads On my phone with NEEDS_MODEL |
| `FlowScreenTest`, `DeepgramConsentTest`, `GeminiConsentTest`, `SarvamConsentTest` | the sheet title counted from the end | the number is the real position, and a step that lands first gets the first wording; cases that really append keep their text |
| `SpeechFlowWipeTest` | `SpeechFlows.addToFlow` placement | unchanged for `addToFlow` ("a server added behind an installed phone model stays second" stays true in Advanced); new cases for `useFirst` |
| `SettingsStatusBoardTest` | board `[speech, polishing, writing, typing, more]`; each step screen reached from exactly one row in six files | board `[speech, polishing, typing, more, advanced]`; the restated rule, with the Advanced file in its list |
| `SettingsFinishedLookTest` | one distinct badge per board row; its file lists | the Advanced badge; the Advanced file in its lists |
| `RoutesTableTest` | destinations, the steps map, the bottom bar set | `advanced` added; every old name still opens a screen |
| `CommonTaskTapsTest` | tasks 1 and 8 tap "Speech flow" on the Speech page; changing the style takes 3 taps | tasks 1 and 8 go through Advanced at the same ceilings (4 and 5); `POLISHING_STYLE` lowered from 3 to 2; a new task: a cloud key after phone setup in at most 6 taps and 3 decisions |
| `ConnectionScreensTest` | the "Custom runs as Light" phone text | the text that says the phone keeps the original words |
| `SetupPolishStepTest` | Light preselected on a fresh install | Off preselected |
| `GuidedSetupTest`, `GuidedSetupUiTest` (oss) | `GuidedSetup.PRACTICE_SENTENCE` | the open practice prompt |
| `UserVisibleLiteralsGuardTest` | its fixed file list | adds `GuidedSetup.kt`, `SetupPolishStep.kt` and the Advanced file |
| `SettingsSummaryTest` | the Speech line from `firstRunnable` and the mirror | the line from `speechChoice` |
| `FirstRunJourneyTest`, `GuidedSetupProviderPathTest` | the cloud path leaves the wizard | the cloud and server paths return to the polishing stage |
| `AuditApp` | rows tapped on the Speech and Polishing pages | those rows tapped on Advanced; the Advanced page visited |

No allow list of the layout or touch target audits may grow.

### Docs amended

* [ADR-0002](0002-speech-flow.md), in place: the consent words for a service placed first, the Order default, and where Phone and my server only lives.
* settings-and-routing.md goal 5 and its guard test lines; finished-look.md ("each route reached exactly once"); language-toggle.md D5.
* docs/GLOSSARY.md gains "Advanced".
* PRIVACY.md: the lines that name a Settings path for a screen that moves (Usage, My GPU server) change in the same pull request as the move, and `docs/privacy.html` is rendered again. The promise "Audio goes only to the connections in your flow, in the order you set" stays true: a switched off step receives nothing, and the user sets the order with the tap that chooses a card.
* docs/PROVIDERS.md: the path "Settings, Polishing, Polishing style" and the Polishing flow "on the same page".
* CHANGELOG.md: one user facing line per slice under Unreleased.

### Upgrade and downgrade

* **Upgrade** writes nothing. Screens that disagreed with the executor now match it: a cloud service then the phone under Phone and my server only reads On my phone; a cloud only flow under that switch reads NOTHING_RUNS; an upgraded install with no `speech_choice` reads its flow. A flow that fits no card stays exactly as it is until a card is tapped.
* **Downgrade** is safe because nothing new is stored. A switched off step is the existing `enabled = false`. `useFirst` saves through `SpeechFlows.save`, which still writes the legacy mirror, and first run still writes `speech_choice`. An older build that receives an outside link to `advanced` refuses the unknown name (`Routes.isKnown`) and opens its default screen.

### What the iOS app shares

* The `speechChoice` table and its test rows are the spec. The `speech_flow_v2` JSON is portable.
* The consent sheet is a title, a body and two buttons, so it maps to a system alert.
* The Speech page, the Polishing page with its action order, and the Advanced list carry over. Typing, Speed up on phone processing, Permissions and setup and the floating mic stage are Android only; on iOS the floating mic stage is simply absent.
* Nothing in this repository builds for iOS. What is shared is the spec, not code.

### Risks that remain

* A user who relied on a second service as a silent backup loses it after a simple choice. The confirm sheet names it, and it stays in Advanced, Speech flow, switched off.
* Adding a phone backup shortens the first step's deadline, so a slow cloud start moves to the phone sooner.
* `speechChoice` mirrors the executor's rules. If the executor changes and the function does not, screens drift again. The agreement test fails first.
* `cloud_allowed` is still not in backups (`RoutingBackup`), so a restored phone is "cloud allowed". Adding it, with restore only ever tightening, is a separate follow up.
* The guided key path handles keys and sends them to a service. That slice and the plain key form each need an independent security review.

---

## Testing

* **`speechChoice` table test (JVM):** every stored state the design doc lists, each with its marked card, status, `phoneBackup` and flags. It covers at least: a cloud service then the phone under Phone and my server only (On my phone); a cloud only flow under that switch (none, NOTHING_RUNS); a phone with no model first, then a cloud step (mixed); a held cloud step first, then the phone (On my phone with `heldStep`); every step held (none, NEEDS_OK); a step whose connection is gone (ignored); an empty flow (none).
* **Agreement test:** for each row, E equals the steps the executor would try, built from `SpeechFlows.effective` and `StepFilters.skip`. Mutation check: remove the `cloud_allowed` filter from `speechChoice` and a row must fail.
* **Upgrade test:** flows stored by 0.33.3 load, and the executor resolves the same steps before and after.
* **`useFirst`:** the chosen step first; phone steps keep their order and state; every other step switched off, never deleted; held steps stay held; an existing step of the connection is moved, switched on, released and stamped again; a new Gemini step follows its private take rule; a step whose connection is gone is dropped; a failed save leaves nothing written.
* **Consent position:** the number shown equals the index `SpeechFlows.addToFlow` produces, including first behind phone steps that cannot run.
* **Setter:** turns on with a missing key on the first cloud step; with legacy keys and no flow it migrates first; when migration fails it changes nothing and reports; a refused `commit()` is reported; an unreadable stored flow is left as it is. Mutation check each guard.
* **Navigation and journeys:** `RoutesTableTest` proves every old name still opens a screen; `CommonTaskTapsTest` with the new counts; a first run journey test for the cloud path; a test with a local server stub that On this phone only sends no request on the guided path; `SettingsStatusBoardTest` for both halves of the rule; the four cases of the polishing action; first run polishing Off.
* **Phone checks** before the release that carries this (they do not block a merge): the Advanced navigation; the guided cloud path with browser sign in, including a return after the activity was recreated; the guided server path; TalkBack on the Speech page.

---

## Review Date
After the Speech page ships in a release, or 2027-03-31, whichever comes first.
