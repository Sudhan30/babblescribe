# ADR-016: Simple by default: two choices and one door

## Status
Accepted (2026-12-09). The owner chose the concept "two choices, one door" on 2026-12-08 and delegated the detailed decisions. The full design is [simple-by-default.md](../designs/simple-by-default.md). This ADR records its decisions on the Speech choice, placement, consent, the Phone and my server only setter, the Polishing page, the Advanced page and first run. It amends [ADR-0002](0002-speech-flow.md) (section 1, section 8 and the Order default), goal 5 of [settings-and-routing.md](../designs/settings-and-routing.md), the "each route reached exactly once" line of [finished-look.md](../designs/finished-look.md) and D5 of [language-toggle.md](../designs/language-toggle.md). Model defaults are in [ADR-0017](0017-model-defaults.md). Code is described by symbol, never by line number.

---

## Context

* **The owner's goal.** Settings and the speech flows are too complex for a new user, and the iOS app to come needs something simpler. Fixed by the owner: no new features; hide, do not remove; nothing new is stored; every old link keeps working; the public repository only.
* **Where speech runs is stored in one place.** The speech flow (`speech_flow_v2`, read by `SpeechFlows.load`) holds steps with a target, `enabled`, `held`, `model`, `language` and the consent stamp `addedAt`, plus `cloud_allowed`. On this phone only is the separate `phone_only` value (`PhoneOnly`).
* **Screens disagree with the executor today.**
  * Home, the Recorder badge and the Settings line use `SpeechFlows.firstRunnable` and `SpeechFlows.stepCanRun`, which ignore `cloud_allowed`. With Phone and my server only on and a flow of a cloud service then the phone, they name the cloud service while the phone does the work. With a cloud only flow they say ready while every take fails.
  * `FirstRun.summary` reads `speech_choice` and says "Not chosen yet" on installs set up before first run existed, whatever the flow holds.
  * Permissions and setup reads the legacy mirror (`use_local`, `selected_speech_profile`).
* **Placement and its consent words do not match.** `SpeechFlows.addToFlow` appends at the end, except first when every other step is a phone step that cannot run. `AddToFlowDialog` counts the step number from the end, so in that case it says "step 2" and "the steps above" for a step that is really first.
* **The phone card deletes.** `SpeechFlows.selectPhone` replaces the flow with one This phone step, so a tap on On my phone removes every other step with its model and its consent stamp.
* **A cloud key after phone setup is hard to add.** It takes 10 taps and 6 decisions (route, service, key, model, language code, consent) and lands behind the phone, so it runs only when the phone fails.
* **Phone and my server only has no setter.** `FlowScreen` saves the whole flow through `SpeechFlows.save`, which validates every step and the key of the first active step before it writes. An unrelated step with a missing key therefore blocks the privacy switch. When `RoutingMigration.ensure` has not produced a flow yet, saving the default flow would overwrite the flow migration would build. And every `SpeechFlows.save` writes the caller's own copy of `cloud_allowed` back, so a writer that read the flow earlier can undo the switch.
* **The writes of a save are not one transaction.** `Connections.save` commits the record and then writes the key. `SpeechFlows.save` stores the flow and then writes the legacy mirror through `SpeechFlows.mirrorSpeech`, which encrypts the key again and can throw after the flow is stored.
* **Polishing is spread over three screens** (Polishing, Polishing style, Polishing flow). Turning it on with nowhere to run gives a bare refusal. The style screen says a phone step runs Custom as Light, but the run refuses Custom on the phone and keeps the original words.
* **First run leaves itself.** The cloud and server paths open Connections or My GPU server and never return by themselves. The polishing stage shows Light preselected while nothing is stored and polishing stays off. The practice sentence is a fixed English constant (`GuidedSetup.PRACTICE_SENTENCE`).

### Latency budget

Nothing here touches the dictation path. The executor (`FlowExecutor`, `SpeechFlows.effective`, `SpeechFlows.resolve`) does not call the new function.

| Work | Budget |
|---|---|
| `speechChoice` itself (pure, a handful of steps) | under 1 ms |
| Gathering its inputs in `SpeechFlows.choice` (one flow parse, the connection list, one key read per connection step, the phone model check) | once per read. It never waits for the phone engine to load |
| Added time per take | 0 ms |
| A phone backup added under a marked service | the first step gets ADR-0002's short deadline (connect 5 s cloud or 2.5 s private, then 8 s plus 0.5 s per audio second) instead of 190 s |

---

## Decision

### 1. One pure function works out the Speech choice, and nothing new is stored

* **New function `speechChoice`**, in its own file `SpeechChoice.kt` (the type name `SpeechChoice` is taken by Transcribe again): plain Kotlin with no Android types and no reads of its own. Everything arrives as arguments, so its table test is also the spec the iOS app shares.
* **One reader, `SpeechFlows.choice`,** gathers the inputs and calls it. No screen works out E, the card, `runs` or the status by itself.
* **Inputs.**
  * The stored speech flow: its steps and `cloud_allowed`.
  * Whether On this phone only is on.
  * For each step's target, its class: PHONE, PAIRED_SERVER, OWN_NETWORK, CLOUD, or MISSING when the connection is gone.
  * For each step, whether it can run now: for the phone, its model is installed and the phone engine can run on this device; for the rest, a valid profile with its key. The reader asks `NativeEngine.abiSupported` and never `SpeechFlows.nativeAvailable`, which waits for the engine to load and would block Home and the voice keyboard.
  * For each step, its name. A phone step is named by the model it names, installed or not.
  * Whether a phone model is ready for the automatic last resort (`phoneReady`).
  * The language a reader asks for, when the two language setting is on, and whether the Recorder's Private session switch is on. The Recorder passes it for its route badge and for its status line, so the name and the badge agree, and every other reader describes an ordinary dictation. A private session reading changes only `runs`, `runsName` and `runsClass`. The card, the status, `phoneBackup` and `backupAction` are worked out as for an ordinary dictation. For that reading, `runs` passes over a step that sits out private sessions. Amended 2026-12-10 (the owner delegated the decision): the Recorder's status line and its badge read with the same two inputs, the language the toggle shows and the Private session switch, while the board, Home and the other readers keep the language used last. A private reading with nothing that can run names no step, and the Recorder shows its words for nothing being ready ("Choose an offline model" when the first step is the phone, which never sits out a private session, "Choose a speech connection" otherwise); with the switch off the line still names the first step of the flow.
* **It never reads** `speech_choice`, `speech_choice_pending` or the legacy mirror (`use_local`, `selected_speech_profile`, `server_*`). First run keeps writing those keys, so an older build still starts correctly after a downgrade.
* **Rule.** Build the effective list E the way a take does, in this order:
  1. start as `SpeechFlows.effective` does: with On this phone only, `PhoneOnly.restrict`, which keeps the active phone steps and counts an empty result as one phone step; otherwise `withLastResort`, which adds one phone step at the end when the stored flow has two or more active steps, a phone model is ready and no phone step is stored;
  2. keep the active steps (enabled and not held), in stored order;
  3. drop MISSING steps;
  4. with `cloud_allowed` false, drop CLOUD steps (PAIRED_SERVER and OWN_NETWORK stay).

  The last resort is decided first, on the stored flow, before anything is dropped. The function calls `withLastResort` and `PhoneOnly.restrict` (with its argument given) instead of copying them. Readiness never changes E. Then:

| E | Marked card |
|---|---|
| only PHONE steps | On my phone |
| first is CLOUD, every later step is PHONE | My cloud key, with the connection's name |
| first is PAIRED_SERVER, every later step is PHONE | My GPU server |
| anything else: the phone first with a service behind it, two or more services, two steps of one service, an own network server first | none (the mixed state) |
| empty | none |

* **Outputs.**
  * The marked card or none, and the first step of E with its name and class.
  * `runs`, `runsName` and `runsClass`: the first step of E that can run now, with its name and its class, which is the step the next dictation really starts on. They exist because readiness never changes E: when the first step cannot run, the take starts on the next one, and the Recorder badge must name the step that gets the audio.
  * The first phone step of E, with the name of its model and whether it can run.
  * `phoneBackup`: true only when the card is My cloud key or My GPU server and a PHONE step that can run now sits after the first step of E. The last resort step counts.
  * `backupAction`: whether a marked cloud or server card offers "Add this phone as a backup" (`ADD` or `NONE`).
  * A status: READY, NEEDS_MODEL, NEEDS_KEY, NEEDS_OK (every enabled step is held), NOTHING_RUNS, PHONE_UNSUPPORTED.
  * `lockedByPhoneOnly`; `cloudOff` (the cloud card is unavailable because Phone and my server only is on); `heldStep` (some enabled step is held) with the names of the held steps; `privateSkip` (the first step sits out private sessions).
* **Every surface that tells the user where speech runs reads it:** the Settings board Speech line (`settingsSummary`), the Speech page, the Home hero, chip and chip target (`homeState`), the Recorder status line and its route badge (`PreviewRoute`), the voice keyboard's language tag and the Permissions and setup progress. An existing string is used wherever one fits. The Home rule for two languages (both need a step that can run) stays and is fed the same per step answers.
* **Nothing new is stored.** Nothing is written on upgrade. A flow that fits no card is left exactly as it is (order, consent stamps, held steps) until the user taps a card.

### 2. A tap on a card puts the chosen way first and switches the other services off

* A tap only chooses. Details are reached from a status row under the marked card: "Models on this phone" for the phone; the service name with "Change" for a cloud key; "Paired · (model)" for My GPU server.
* **One rule for the three cards.** A simple choice puts the chosen way first and switches every other service step off. Nothing is deleted, whichever card is tapped. The new function `SpeechFlows.useFirst` does this for a connection and for the phone. It is one function because the rule is one rule: the switched off steps, the dropped step and the checked write are the same for the phone card and for a service, and a sibling for the phone would be a second place to get them wrong.
* **On my phone:** the "Use only this phone?" dialog when a step that is switched on would be switched off, naming each; then `SpeechFlows.useFirst` for the phone; then `FirstRun.choose`, whose phone branch no longer touches the flow. When the phone step cannot run after the choice, it then opens Models. A choice that cannot be stored shows the existing line "Could not save the change on this phone. Try again." In first run the confirm of the dialog runs the same placement, and the model stage writes the rest through `GuidedSetup.activate`, as today. `SpeechFlows.selectPhone` goes, with its call in `FirstRun.choose` and its call in the confirm of the dialog. `useFirst` builds the flow for the phone:
  1. every stored PHONE step first, in stored order. The first is switched on and released, and keeps its model and its language. When none is stored, one new PHONE step;
  2. every other step stays in the list, switched off (`enabled = false`), with its consent stamp, its model and its language untouched. None is deleted. Held steps stay held.
* **My cloud key and My GPU server:** the guided path of section 7. On its confirm, `SpeechFlows.useFirst` builds the flow:
  1. the chosen step first, with a fresh consent stamp. A cloud service gets the app's default model ([ADR-0017](0017-model-defaults.md)) and the language auto. The paired server gets the model and the language of its setup code. With no setup code in memory the caller passes a blank model and the language auto, so the step uses the server's default model. A connection that already has a step keeps that step: its first stored step is moved first, switched on and released, with a fresh stamp and its own model and language. Whether the step sits out private sessions is what `SpeechFlows.addedSkipInPrivate` answers for it;
  2. then the existing PHONE steps, in their order, each with its own state. When none is stored and the automatic last resort applied to the stored flow, one new PHONE step, so the phone net that was there stays;
  3. every other step stays in the list, switched off (`enabled = false`). None is deleted. Held steps stay held.

  **Could not be built exactly as decided.** `SpeechFlows.save` refuses any flow that holds a step whose connection no longer exists, even a switched off one. Such a step can never run, and `speechChoice` already ignores it as MISSING, so `useFirst` drops it. It is the only step a simple choice removes.
* **`useFirst` either stores the flow or throws.** It saves through `SpeechFlows.save` in a checked mode that only it uses: the same validation, then the flow text with one checked `commit()`, then the legacy mirror as best effort. A refused commit writes the previous text back and throws. A mirror that fails is written again by the next save. So a failure is never reported for a flow that is stored. A chosen step that is not valid with its stored key throws a named exception, `StepNotReady`.
* **Why switched off and not kept as backups.** The card names one service. A second company that silently receives audio when the first fails is exactly what a new user cannot see. After a simple choice every active step is the chosen service or this phone, so the card that was tapped is the card that is marked. An expert who wants several services in order uses Advanced, Speech flow, where `SpeechFlows.addToFlow` keeps appending at the end as today.
* **Why keeping the consent stamps is safe.** A step that is switched off gets no audio, and the security review found no simple action that switches one back on without a confirm that names its service. The phone card and the backup action switch on only a This phone step. A service step comes back only through its own confirm, which stamps it afresh, or by its own switch in Advanced, Speech flow.
* **One sentence says what is switched off**, by name, and only when something is: on the dialog of the phone card and on the confirm of a service. The names come from one reader, `SpeechFlows.switchedOffBy`: every saved connection, other than the chosen one, that has a step whose switch is on. A step whose connection is gone is not named. This reader replaces `FirstRun.providersLostByPhone`.
* **"If (name) cannot answer, this phone takes over."** shows under a marked cloud or server card only when `phoneBackup` is true. Otherwise the row offers "Add this phone as a backup" only when it is one tap: the status is READY, a phone model is ready (`phoneReady`), the phone engine can run there, and no phone step is stored ahead of the marked step. The tap calls `SpeechFlows.usePhone`, which adds a phone step at the end or switches the stored one on in place and never moves a step. It also clears that step's own model, so the step follows the model chosen in Models. The page catches a failed call and shows "Could not add it", and the same call in the Models screen is guarded too, because a tap handler must not throw. While `phoneReady` is false nothing is offered: the phone becomes the backup by itself once a model is chosen in Models.

### 3. Consent words for a service placed first, and nothing saved before the confirm

* **On the simple path the sheet has no step number:**

| Part | Words |
|---|---|
| Title | "Use (name) for dictation?" |
| Body, cloud | "When you dictate, your audio goes to (name) (host). Their terms apply." |
| Body, own network | "When you dictate, your audio goes to (name) (host), your own server." |
| Body, Gemini | "When you dictate, your audio goes to (name) (host) with your own Google key. Their terms apply." |
| Data use chip | as today, with one simple variant for a service that passes audio on to other companies: "(name) passes what you send to the company that runs the model. That company's terms apply too." The Advanced sheet keeps "Depends on the model you pick" |
| Private sessions, Gemini only | "Private sessions are not sent to this service. You can change that in Advanced, Speech flow.", or "Private sessions are sent to this service. You can change that in Advanced, Speech flow." when a step that is already in the flow allows them. The line is chosen by the same `addedSkipInPrivate` call that `useFirst` makes |
| What is switched off | "BabbleScribe will stop using (names) for speech. You can turn it back on in Advanced, Speech flow." The dialog of the phone card shows the same sentence |
| Buttons | "Use for dictation" and "Not now" |

* **In Advanced** the sheet keeps "(name) joins your flow as step (n)". The number comes from `SpeechFlows.joinPosition`, which `SpeechFlows.addToFlow` also uses for its placement, so the number shown is the position the step really gets. A step that will be the first active step (no step above its place is switched on and not held) gets the "When you dictate" body there too, because it receives every dictation, whatever its number says (amended 2026-12-10: decided on 2026-12-10, the owner delegated the decision). A step placed behind an active step keeps the "steps above" body, also when that step cannot run right now, because it can run again without a new consent. This fixes the wrong number in `AddToFlowDialog`.
* **Nothing is saved before the confirm.** Until "Use for dictation" the service, its key or the setup code live in memory only and never in saved state (AGENTS.md invariant 11). "Not now", Back and a swipe write nothing. The confirm then runs in this order:
  1. check the two privacy switches again, at the tap: refuse while On this phone only is on, and refuse a cloud service while Phone and my server only is on;
  2. remember, in memory, what the tap is about to replace: the stored record of that id and its stored key or token, if any;
  3. write the connection and its key: `Connections.save` for a cloud service, `Connections.pairServer` for a new pairing. A new service takes the preset's address, and the preset's title as its name, made unique with `uniqueName` as the editor does today. A saved service that keeps its key, and a server that is already paired, skip this step;
  4. `SpeechFlows.useFirst`;
  5. if step 3 or step 4 throws, put step 3 back. A connection that did not exist before is removed with its key by the new `Connections.discard`. A cloud service that existed gets its previous key written back, through `Connections.save` so the mirror follows, or its key slot cleared when it had none. A paired server that existed gets its remembered record and its remembered token written back together, also by `Connections.discard`. An old token is never written onto a new address. The sheet stays open with "Could not add it";
  6. only after step 4 has returned: store `speech_choice` through the new `FirstRun.finish`, which also removes `speech_choice_pending`, clear the clipboard if it still holds the pasted key, and end the browser panel session.
* **`Connections.discard`** is internal and undoes only what this tap wrote. It acts only when the stored record equals what this tap wrote and the key slot holds the key this tap wrote, or nothing. With nothing to put back, it deletes: it refuses when a step of the speech, polishing or speaker flow, the writing choice or the legacy mirror names the connection, and it clears the key slot first and removes the record second. With the remembered record and token of a paired server, it puts both back: it clears the key slot first, writes the remembered record second and its token third. It does not go through `Connections.save`, which validates and would refuse a record that was not usable before the tap.
* **What the undo cannot put back.** When a setup code gives the paired server a new address, saving it holds every step of the server in the three flows and clears the writing choice, as any change of address does, and `Connections.pairServer` gives the server's first speech step the model and the language of the code. A failed confirm leaves these as they are, which is the safe side: a held step gets nothing until the user agrees again.
* Adding a step is still the opt in, shown once (ADR-0002 section 8). Nothing joins the flow without the primary tap.

### 4. A setter for Phone and my server only that changes one value

* **`SpeechFlows.setCloudAllowed`** changes only `cloud_allowed` inside `speech_flow_v2`. It does not run the step validation of `SpeechFlows.save`, so no unrelated step (a missing key, a held step, a removed connection) can block it, in either direction.
* **Write order.**
  1. Run `RoutingMigration.ensure`. If it fails, change nothing and report it. Never write the default flow over legacy keys that migration has not turned into a flow yet.
  2. Read the stored flow. If a stored value is present but cannot be read (a newer version, broken JSON), change nothing and report it.
  3. Change the one value and write it with `commit()`. A refused commit writes the previous text back and is reported to the caller, so the running app reads what the switch shows.
* **It is the only writer of that value.** `SpeechFlows.save` reads the stored `cloud_allowed` again inside its own write and carries it over, whatever the caller's copy says. The setter and `save` run under one lock. So a writer that read the flow before the switch was turned on cannot turn it back off.
* **It can never silently do nothing.** Unlike `SpeechFlows.holdInto` and `SpeechFlows.removeInto`, it never returns quietly when the key is missing or unreadable: every path ends in a written value or a reported failure.
* It never touches `phone_only`, the steps, the consent stamps or the legacy mirror. `SpeakerFlows.cloudAllowed` reads the same field, so speaker labels follow the switch with no change. A take that is already running keeps the route it captured, as today.
* **Where it lives.** The switch moves to the Advanced page with its label unchanged. The Speech flow screen shows the state as a read only line, as the Speaker labels screen already does. The executor still enforces it (the `cloud_off` filter in `StepFilters`).

### 5. One Polishing page, and the switch runs the one action

* **One page.** The route `polish-style` opens it from inside and outside the app. The style screen stops being a destination and its body is reused. The Recorder's "Edit polish style" row and the hint text that names "Settings, Polishing, Polishing style" point at the page.
* **Top to bottom:** the "Polish my dictation" switch (the 2026-11-23 decision now reads: declared once, shown on the Polishing page and on the first run stage); the held notice when a step is held; the four styles with their descriptions and the Custom editor; a hint line with ONE action when the switch is on and the chosen style has nowhere to run; the Remove fillers only note; Try it on a sample; Learn more. The standing "Polishing flow" row moves to Advanced.
* **The one action**, the first that applies:
  1. A polishing model that can run the style is already on the phone: add it with `PolishFlows.addPhone`, with no prompt, because nothing leaves the phone.
  2. The first active speech step is a connection that can also polish, and neither privacy switch forbids it: the button "Polish with (name)" opens the existing consent sheet `AddToPolishFlowDialog` with the default text model. On this page the sheet uses simple words: the title "Use (name) for polishing?", the existing body for a first step ("When polishing runs, your words go to ..."), and the buttons "Use for polishing" and "Not now". The Advanced screen keeps today's title and buttons.
  3. The style can run on a phone model: the button "Polish on this phone" opens the existing `AddPhoneStepDialog`.
  4. Otherwise: a button that opens Polishing flow.
* **The switch.** Turning it on when the style has nowhere to run runs that action at once. If the user declines, the switch stays off and the hint with its button stays. The switch keeps today's rule (never on with nothing to run) but no longer answers with a bare refusal. A This phone step whose model is downloading or being checked counts as somewhere to run: its progress shows, no hint shows and no second download is offered. The progress line follows the model that step names while it downloads, which in first run is the model the dialog was handed. With no download running, the page names the model `LocalPhoneModel.choose` picks, the one the dialog offers. While On this phone only is on, only the first action is offered.
* **True words.** The text that says a phone step runs Custom as Light is replaced by what happens: on the phone, Custom keeps the original words. It shows only when no later step can run Custom.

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
* **`advanced` is not an outside name.** `MainActivity` is exported and a new intent moves the running app, and the page holds a privacy switch. `Routes` keeps the route for the app's own navigation only, as it does for a note, so an outside `advanced` is unknown and opens Home.
* **More keeps** Your data (with Backup and restore), Permissions and setup, Appearance and About. Its own "Advanced" section goes.
* **Entry points outside Settings.** Anything that opened Connections because speech needs setting up (Home setup steps and chip, the Recorder status segment, the floating mic "Settings" button on a configuration error) opens the Speech page, which shows the marked card, its status and the one way to fix it. Links about a missing phone model keep opening Models. "Manage connections" on My GPU server keeps opening Connections. "Enter the address by hand", under the code field of the guided server step, opens My GPU server.
* **The one row rule, restated.** It replaces goal 5 of settings-and-routing.md and the "each route reached exactly once" line of finished-look.md:
  * every expert screen has exactly one standing row, and it is on the Advanced page;
  * a simple page may open an expert screen only from the state it shows: the status row of a marked card, the mixed row, a held notice, the last fallback of the polishing action, or "Enter the address by hand" under the code field of the guided server step, which opens My GPU server. One more link is allowed, in first run only: the "Another service or server" row of the service list, which opens Connections.

  `SettingsStatusBoardTest` asserts both halves, pins the exact count of each allowed link per file, and sees every file that opens an expert screen. A standing row leaves a simple page in the slice that brings its replacement.
* **Words.** "Advanced" is added to docs/GLOSSARY.md, with "service" and the phone as a "backup". "My GPU server", "On my phone" and "My cloud key" stay.

### 7. First run keeps its stages, returns by itself, and leaves polishing off

* **Stages stay:** choice, model (phone path), polishing, microphone, practice (phone path), floating mic.
* **Cloud path:** pick a service, give the key (paste it, or sign in where the service offers that), one confirm, and setup continues by itself at the polishing stage. No Connections screen and no model sheet: the app uses the default model.
* **Server path:** paste the setup code, one confirm, and setup continues by itself. A server counts as paired when its record is valid with its stored token. A server that is already paired needs no code and stays on the confirm after a rotation, as a saved service that keeps its key does.
* **Pairing by a typed address and token stays reachable.** Under the code field of the guided server step there is one text button, "Enter the address by hand". In Settings it opens the existing My GPU server screen. In first run it does what the server card does today: it notes the choice as pending, opens that screen and leaves first run, and setup goes on at the polishing stage once the server is saved there. The save alone finishes the choice (`FirstRun.completeSaved`). Nothing that works in first run today is lost.
* The Speech page uses the same guided screens with a different "done".
* **The path is worked out, not remembered.** First run counts four steps whenever the first step of E is not the phone, and six otherwise. After a confirm, the chooser marks the confirmed card, and a tap on it goes on to polishing with no new key and no new confirm. One case stays remembered, as today: a run that left through "Another service or server" or "Enter the address by hand" comes back on the four step path once the choice is finished, also when the saved connection or server has not joined the flow yet.
* **Services offered:** every cloud preset that can transcribe and has a default speech model, in today's order, each with its existing note. Local and custom presets stay off this list. A saved connection is listed first when it was made from one of those presets, its address is still that service's own and it can transcribe. The one in use is marked and asks for a new key. Another one with a stored key goes straight to the confirm, so its key is not asked for again. A saved connection is used as it is stored: only its key can change. Every other saved connection stays in Advanced, because a key form built from a preset must never be shown for a connection on another address. The whole path is unavailable while On this phone only is on, and the cloud path while Phone and my server only is on.
* **One row still leaves first run.** First run has no other door for a custom or local server, and its model stage has no skip. So the service list ends, in first run only, with one row, "Another service or server". It does what the cloud card does today: it notes the choice as pending, opens Connections and leaves first run, and setup goes on at the polishing stage once a connection that can transcribe is saved. The save alone finishes the choice (`FirstRun.completeSaved`). In Settings the list has no such row, because Advanced is there.
* **The plain key form** shows only the key field (masked, password keyboard, show toggle), Paste key, Get a key, sign in where offered, the key check result and one continue button. A new service takes the preset's name, made unique as the editor does, and the preset's address. A saved service keeps its stored name and address. Neither can be edited on the form, so a key goes only to the service's own host. The result of a key check shows its headline only, with no detail in brackets, so no English sentence and no word from behind Advanced reaches the form. The clipboard rule stays. A revealed key is hidden again when the app goes to the background. Every way out of the path ends the browser panel session. It ships in its own slice with an independent security review.
* **Words on the guided screens.** No sentence on the service list, the key form, the confirm or the server code dialog uses a word that stays behind Advanced (flow, step, provider, Model ID, endpoint, fallback). "Connection" for a saved service and the name of an Advanced screen given as a path are allowed. A preset's note is shown only when it passes that rule. The key form shows fixed strings only, and the word list test scans that fixed list.
* **First run polishing is one switch, off until the user turns it on.** The stage shows the "Polish my dictation" switch and one line that says what polishing does. It is the switch of the Polishing page, declared once and shown in both places. No styles, no Custom editor and no sample: the style is Light polish, the default, until the person picks another in Settings, Polishing, which keeps the full page. Turning the switch on runs the one action of section 5 for that style, so a cloud user is offered the service and a phone user the phone model. First run keeps today's pick of that model: the dialog is handed the model the stage recommends today (`setupRecommendedModel`), the smaller, faster one. "Choose another model" leaves first run, and other models are in Advanced, Models. The Polishing page in Settings keeps what its dialog does today. If the person declines, or nothing can be offered, the switch stays off and one line says: "You can turn polishing on later in Settings, Polishing." That line shows only after a tap that could not turn the switch on. A fresh stage shows the switch and its one line. The later line and the held notice are text only in first run, with no link. With the first run flag the stage has one control, the switch, and never an action button: after a decline the switch stays off and the later line shows, and a second tap on the switch opens the same dialog again.
* **The two languages row leaves the chooser.** It stays on the phone model stage, where it steers which model is offered, and in Settings, Speech, Languages. This amends D5 of language-toggle.md.
* **Practice** asks for any short sentence, in the phone's language. The fixed English constant goes. `GuidedSetup.kt` and `SetupPolishStep.kt` join the user visible literals guard.

---

### Amendment, 2026-12-21: first run does not wait for the speech model

Decided on 2026-12-21 (the owner delegated the decision). Section 7 kept the stages; the model stage also held the person until the download ended, and Back cancelled it.

* Once a download has started, setup goes on. Continue activates the phone route before the model is installed. Back never cancels; Cancel is its own action.
* A quiet line on the later stages shows progress, or one Retry. Only the practice stage waits, and "Skip practice" goes on from it to the floating mic and voice keyboard stage. Home and a take started meanwhile say that the model is still downloading.
* The last stage offers the voice keyboard next to the floating mic, both optional.
* Nothing new about the person is stored: the state is read from the downloader and its pending list.

The details are in the design doc, "Setup goes on while the speech model downloads".

---

## Alternatives Considered

| Option | Pros | Cons | Latency impact |
|---|---|---|---|
| Concept "outcome presets": two questions (a three way privacy answer, then the polishing style), each answer written to the existing switches | cleanest model; matches the Home pill | the answer comes from the privacy switches, not the flow, so almost every current phone user sees "Phone, my server and cloud" marked; turns the On this phone only lock on by default for new phone users; moves the lock off the top of Settings; removes the Polish my dictation switch and the step language field; a merged consent dialog cannot be an iOS alert; two writes need a safe order and are backed up two different ways; about 650 locale edits | none |
| Concept "shared core": one question on day one, defaults for the rest | simplest for a new user; closest to iOS; best small fixes | deletes first run stages in use today (polishing, microphone, practice, floating mic) and with them the proof of `FirstRunJourneyTest`; points old names (`flow`, `models`, `speaker-flow`, `polish-flow`, `writing`) at Advanced, so outside notices land a new user on the expert page; adds a downloaded polishing model to the flow and switches polishing on, against "Downloading alone does not"; changes the last resort rule | none |
| Keep the old services as silent backups when a card is tapped | no step changes state | a second company receives audio on failure without the card saying so; right after a simple choice the page shows the mixed state instead of the tapped card | none |
| Keep `SpeechFlows.selectPhone` for the phone card, which deletes the other steps | no change to the phone card | three cards follow two rules: two warnings, two code paths and two lines in the iOS spec; a deleted step loses its model and its consent stamp | none |
| Offer the backup action while no phone model is ready too, and open Models | one more way to a backup | Models is the first expert screen a new cloud user would meet; the phone becomes the backup by itself once a model is chosen there | none |
| The four styles on the first run polishing stage | the same choice as in Settings | a style marked under a switch that is off reads as on; a heavier stage than today's | none |
| Mark the first step that can run, not the stored order | a phone with no model and a cloud step behind it reads as the cloud | the mark flips by itself when a download finishes; readiness belongs in the status line, not in the choice; it repeats today's `firstRunnable` disagreement with the executor | none |
| Read the stored first run choice (`speech_choice`) | already stored | absent on upgraded installs ("Not chosen yet"); never updated when Speech flow is edited, so it lies after any expert change; a second source of truth | none |
| A stored "simple mode" flag | explicit | breaks "nothing new stored"; needs backup, restore and downgrade rules; doubles the test matrix; the mixed row already serves experts | none |
| A default polishing style that is on (Remove fillers only or Light preselected) | words look tidier from the first take | PRIVACY.md says text cleanup is off by default; Remove fillers only can delete real words when the language was not detected (`FillerPass`); Light needs a large phone model or a cloud connection, so the preselection did nothing | none |
| The privacy switch saved through `SpeechFlows.save`, as today | one writer | an unrelated step with a missing key blocks it; before migration it overwrites the flow migration would build | none |
| Decide success of the confirm by the exception alone, with today's `save` | no change to `save` | the mirror can throw after the flow is stored, so the sheet could say "Could not add it" while the service is first | none |
| Moved routes get parents `[settings, advanced]` | Back retraces the Advanced page | the route table test changes for every moved route; a notice that opens Connections lands two levels deep | none |
| `advanced` as an outside name | a link could open it | any app could bring a privacy switch forward at a moment it chooses; no sender needs it | none |

---

## Consequences

### Tests that pin today's behaviour and must change

| Test | Pins today | Change |
|---|---|---|
| `FirstRunTest` | "Not chosen yet" for a fresh install, from `FirstRun.summary` | no screen reads `FirstRun.summary` for the Speech line; a fresh install reads On my phone with NEEDS_MODEL |
| `FlowScreenTest`, `DeepgramConsentTest`, `GeminiConsentTest`, `SarvamConsentTest` | the sheet title counted from the end | the number is the real position, and a step that will be the first active step (no step above its place is switched on and not held) gets the first wording; cases behind an active step keep their text |
| `SpeechFlowWipeTest` | `SpeechFlows.addToFlow` placement; the phone choice names every step that is not the phone, and `selectPhone` leaves only the phone step | unchanged for `addToFlow` ("a server added behind an installed phone model stays second" stays true in Advanced); the new cases for `useFirst` are in a new class, `SpeechFlowUseFirstTest`; the phone choice case is rewritten for `SpeechFlows.switchedOffBy` and `useFirst` |
| `FirstRunUiTest`, `SpeechFlowTest` (oss) | after "Use only this phone" only the phone step is left; `FirstRun.choose` collapses a stored flow | the other steps stay stored, switched off; `FirstRun.choose` leaves the flow alone |
| Every test that turns Phone and my server only on by saving a flow | `SpeechFlows.save` writes `cloud_allowed` | the test calls `SpeechFlows.setCloudAllowed` |
| `SettingsStatusBoardTest` | board `[speech, polishing, writing, typing, more]`; each step screen reached from exactly one row in six files | board `[speech, polishing, typing, more, advanced]`; the restated rule, with exact counts per file and per slice |
| `SettingsFinishedLookTest` | one distinct badge per board row; its file lists | the Advanced badge; the Advanced file in its lists |
| `RoutesTableTest` | destinations, the steps map, the bottom bar set; every `Routes` constant is a destination | `advanced` added and not an outside name; the constants of the two screens that go are removed; every old name still opens a screen |
| `CommonTaskTapsTest` | tasks 1 and 8 tap "Speech flow" on the Speech page; changing the style takes 3 taps | tasks 1 and 8 go through Advanced at the same ceilings (4 and 5); `POLISHING_STYLE` lowered from 3 to 2; a new task: a cloud key after phone setup in 6 taps and 4 decisions, counted the way today's 10 taps and 6 decisions are counted |
| `ConnectionScreensTest` | the "Custom runs as Light" phone text | the text that says the phone keeps the original words |
| `PolishFlowScreenTest` | the switch with no step answers with a refusal | the one action |
| `SetupPolishStepTest`, `SetupFlowFixesTest` | Light preselected on a fresh install; the style radios, the phone model row and the Writing text of the stage | one switch, off, and one line; the cases of `setupRecommendedModel` stay, because first run still offers that model |
| `PolishSwitchOnePlaceTest` | "Polish my dictation" is one switch on one screen, and no other screen repeats it | declared once, shown on the Polishing page and on the first run stage: its comment says so, and a new case proves that the stage shows the switch exactly once |
| `GuidedSetupTest`, `GuidedSetupUiTest` (oss) | `GuidedSetup.PRACTICE_SENTENCE` | the open practice prompt |
| `UserVisibleLiteralsGuardTest` | its fixed file list | adds `GuidedSetup.kt`, `SetupPolishStep.kt` and the Advanced file |
| `SettingsSummaryTest` | the Speech line from `firstRunnable` and the mirror | the line from `speechChoice` |
| `HomeRecordCtaTest` | the "Pair a GPU server" step on Home | the step folds into "Choose a speech connection" |
| `FirstRunProviderContinuesTest` | the cloud and server paths leave the wizard | the cloud and server paths return to the polishing stage |
| `FirstRunJourneyTest` | the phone journey reads the row "Change how speech is recognised" and the tag of the Light style | it reads "Advanced" and the polishing switch |
| `GuidedSetupProviderPathTest` | the step counts of the two paths | none: it stays green |
| `AuditApp` | rows tapped on the Speech and Polishing pages | those rows tapped on Advanced; the Advanced page visited |

A slice may change any test that pins behaviour it changes, and names it in its pull request. No allow list of the layout or touch target audits may grow.

### Docs amended

* [ADR-0002](0002-speech-flow.md), in place: one writer (section 1), the consent words for a service placed first, the Order default, and where Phone and my server only lives.
* settings-and-routing.md goal 5 and its guard test lines; finished-look.md ("each route reached exactly once"); language-toggle.md D5.
* docs/GLOSSARY.md gains "Advanced", "service" and "backup".
* PRIVACY.md: the lines that name a Settings path for a screen that moves (Usage, My GPU server) change in the same pull request as the move, and `docs/privacy.html` is rendered again. The promise "Audio goes only to the connections in your flow, in the order you set" stays true: a switched off step receives nothing, and the user sets the order with the tap that chooses a card. One sentence is added: services switched off by a choice stay on the phone with their keys until they are removed in Connections. It arrives with the phone card and is widened with the guided path. The sentence on when "Use as connection key" leaves the text menu names the guided ways out.
* AGENTS.md invariant 11: the clipboard is cleared after Save, and after "Use for dictation" on the guided path.
* docs/PROVIDERS.md: the path "Settings, Polishing, Polishing style" and the Polishing flow "on the same page".
* CHANGELOG.md: one user facing line per slice under Unreleased.

### Upgrade and downgrade

* **Upgrade** writes nothing. Screens that disagreed with the executor now match it: a cloud service then the phone under Phone and my server only reads On my phone; a cloud only flow under that switch reads NOTHING_RUNS; an upgraded install with no `speech_choice` reads its flow. A flow that fits no card stays exactly as it is until a card is tapped. A tap on a card deletes nothing: where the phone card deleted the other steps, it now switches them off.
* **Downgrade** is safe because nothing new is stored. A switched off step is the existing `enabled = false`. `useFirst` saves through `SpeechFlows.save`, which still writes the legacy mirror, and first run still writes `speech_choice`. `advanced` is not an outside name in this build or an older one, so a link from outside opens the default screen in both (`Routes.isKnown`).

### What the iOS app shares

* The `speechChoice` table and its test rows are the spec. The `speech_flow_v2` JSON is portable. The placement rule is one rule for the three cards.
* The consent sheet is a title, a body and two buttons, so it maps to a system alert.
* The Speech page, the Polishing page with its action order, and the Advanced list carry over. Typing, Speed up on phone processing, Permissions and setup and the floating mic stage are Android only; on iOS the floating mic stage is simply absent.
* Nothing in this repository builds for iOS. What is shared is the spec, not code.

### Risks that remain

* A user who relied on a second service as a silent backup loses it after a simple choice. The confirm sheet, or the dialog of the phone card, names it, and it stays in Advanced, Speech flow, switched off.
* A service that is switched off keeps its consent stamp. A step that is off gets no audio, and no simple action switches a service back on without its own confirm.
* Adding a phone backup shortens the first step's deadline, so a slow cloud start moves to the phone sooner.
* `speechChoice` mirrors the executor's rules. If the executor changes and the function does not, screens drift again. The agreement test fails first.
* The writes of the confirm are not one transaction. The checked flow write and the undo limit what a failure in the middle leaves: at worst a saved service with no step, which the list offers again.
* `cloud_allowed` is still not in backups (`RoutingBackup`), so a restored phone is "cloud allowed". Adding it, with restore only ever tightening, is a separate follow up.
* The guided key path handles keys and sends them to a service. That slice and the plain key form each need an independent security review.

---

## Testing

* **`speechChoice` table test (JVM):** every stored state the design doc lists, each with every output. It covers at least: a cloud service then the phone under Phone and my server only (On my phone); a cloud only flow under that switch (none, NOTHING_RUNS); a phone with no model first, then a cloud step (mixed); a held cloud step first, then the phone (On my phone with `heldStep`); every step held (none, NEEDS_OK); a step whose connection is gone (ignored); a missing step and a service with a phone model ready (My cloud key with the last resort as backup); the paired server and a cloud step under Phone and my server only with a phone model ready (My GPU server with the last resort as backup); two steps of one service (mixed); an empty flow (none); the phone with a switched off service behind it (On my phone); a cloud service alone with a phone model ready (`backupAction` is ADD), and with a missing key (NONE); the paired server alone with a phone model ready (`backupAction` is ADD); a private session reading, which differs only in `runs`, `runsName` and `runsClass`.
* **Agreement test:** for each row, the steps of E that can run are the steps that `SpeechFlows.resolve` gives for `SpeechFlows.effective` and that `StepFilters.skip` lets through, in the same order. No step of E can run exactly when `resolve` throws or `StepFilters.skip` rejects every step it returns. Mutation checks: remove the `cloud_allowed` filter from `speechChoice` and a row must fail; add the last resort after the drops and a row must fail.
* **Upgrade test:** flows stored by 0.33.3 load, and the executor resolves the same steps before and after.
* **`useFirst`:** the chosen step first; phone steps keep their order and state; every other step switched off, never deleted; held steps stay held; an existing step of the connection is moved, switched on, released and stamped again, and keeps its model, its language and its private session choice; a new Gemini step sits out private sessions; a step whose connection is gone is dropped; a flow that had the last resort gains a phone step; a refused commit or a step that is not valid throws and leaves the stored flow as it was; a mirror that fails does not fail the call. For the phone: the phone steps go first, the first is switched on, one is added when none is stored, and every service step is switched off with its consent stamp, its model and its language unchanged. `SpeechFlows.switchedOffBy` names exactly the connections whose step `useFirst` then switches from on to off.
* **Consent position:** the number shown equals the index `SpeechFlows.addToFlow` produces, including first behind phone steps that cannot run.
* **Setter:** turns on with a missing key on the first cloud step; with legacy keys and no flow it migrates first; when migration fails it changes nothing and reports; a refused `commit()` is reported and a later read gives the old value; an unreadable stored flow is left as it is; a flow copied before the switch and saved after it leaves the switch as the setter put it. Mutation check each guard.
* **The confirm:** with the key store failing after the record is committed, the record is discarded and the sheet says "Could not add it"; with it failing inside the mirror, the choice succeeds and no error shows; `Connections.discard` refuses a connection the tap did not write; a new key for a saved connection on a regional host keeps its host; a new service whose preset title another connection holds is saved under the title made unique; a failed confirm for a paired server that had a record puts the remembered record and its token back together, and never leaves the old token on the new address; a rotation on the confirm of a server that is already paired stays on the confirm, with no code asked.
* **The phone card and the backup action:** "Use only this phone?" shows only when a step that is switched on would be switched off, names each and deletes none; a phone choice that cannot be stored shows "Could not save the change on this phone. Try again."; the backup action shows only when it is one tap; a failed `usePhone` shows "Could not add it" on the Speech page and on the Models screen.
* **Navigation and journeys:** `RoutesTableTest` proves every old name still opens a screen and that `advanced` is not an outside name; `CommonTaskTapsTest` with the new counts; first run journey tests for the cloud and the server path; the service list of first run ends with the row that opens Connections, and the list of Settings has no such row; the code dialog of the server step has the button that opens My GPU server, and in first run setup goes on at the polishing stage once the server is saved there; a test that On this phone only makes no call on the guided path, counted at the seams of the key check, the sign in and the model list, and that the confirm refuses; `SettingsStatusBoardTest` for both halves of the rule; the four cases of the polishing action; the first run polishing stage: one switch, off, shown exactly once, the later line only after a tap that could not turn the switch on, the phone model of today's pick, and the held notice as text; a scan of the guided screens' strings for the words that stay behind Advanced, the fixed list of the key form among them.
* **Phone checks** before the release that carries this (they do not block a merge): the Advanced navigation; the guided cloud path with browser sign in, including a return after a rotation and after Android closed the app; the guided server path; TalkBack on the Speech page.

---

## Review Date
After the Speech page ships in a release, or 2027-03-31, whichever comes first.
