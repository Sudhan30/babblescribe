# ADR-004: Connections without models, and a polishing flow

## Status
Accepted (owner approved 2026-10-29). Written before any code. Owner decisions are restated in Context and are not reopened here. This ADR supersedes ADR-002 section 9 and phase P7 (the optional cleanup flow).

Naming: code uses `Connection` (store: `Connections.kt`, pref `connections`), `FlowStep`, `PolishFlow` (pref `polish_flow`), `WritingChoice` (pref `writing_choice`) and `RoutingMigration`. The UI says "connection", "Flow" for speech, "Polishing flow" for polishing, and "Writing" for rewrite and voice commands.

---

## Context

### Today
* **A "connection" is a profile that carries one model and one role.** Editing it changes every place that uses it. To use OpenRouter for speech with Whisper large v3 and for polishing with Gemma 4, the owner needs two profiles, each with its own copy of the key.
* **Polishing has one fixed route with no fallback.** The speech flow (ADR-002) already has ordered steps, switching and fallback. Polishing has none of that.

### Owner decisions (fixed)
* **One connection per account.** A connection holds a name, an address and a key. It has no model, and editing it never changes a model.
* **Models are chosen per flow step** from a dropdown, changeable at any time.
* **A polishing flow** works like the speech flow: ordered steps, switchable, reorderable, with automatic fallback.
* **When every polishing step fails,** keep the original words and show the notice and Retry, as today.
* **"Phone and my server only" and private takes also apply to polishing.** Cloud polishing steps are skipped in both cases.

### What the code forces
* **Every engine, endpoint, discovery and `isPrivateStep` path reads a `ProviderProfile`.** The least risky design keeps that type and builds it from a connection plus a step (section 1).
* **Keys live at `profile_<id>`** in the Keystore backed store, one slot per profile. Moving a key is the riskiest part of any change here, so the design never moves one (section 3).
* **The keyboard, overlay and recording service run in their own entry points.** After an app update, any of them can run before the owner opens the app, so migration cannot live only in the activity.
* **Polishing failures are classified by hand today.** `OpenAiTranscriptionEngine.classify` already turns HTTP and network errors into speech failure kinds. Text has no equivalent.
* **A cleanup branch in `RoutedSpeech` is unreachable,** and `PostProcessor.process`, `effectivePrompt` and `cleanupRequest` are dead. Settings also claims custom instructions are sent with cleanup, which is false.
* **Order of work:** this builds on PR #24 (ElevenLabs speech), which merges first.

---

## Decision

### 1. Data model

**Connection** (`Connections.kt`, pref `connections`)

| Field | Meaning |
|---|---|
| `id` | Stable id. Reuses the id of one old profile (the anchor), so the key already sits at `profile_<id>`. |
| `name` | Unique across all connections. |
| `kind` | Protocol family, see the table below. |
| `baseUrl` | Address. |
| `allowHttp` | Deliberate plain HTTP opt-in for a trusted private network. |
| `allowNoKey` | Allow an empty key (for example a local Ollama). |
| `preset` | Provider preset it came from, if any. Supplies default models. |

Kinds and what they can serve:

| Kind | Speech | Polishing and writing |
|---|---|---|
| `openai_compatible` (OpenRouter, Groq, OpenAI, Ollama, custom) | yes | yes |
| `paired` | yes | yes |
| `elevenlabs` | yes | no |
| `anthropic` | no | yes |
| `openai_responses` | no | yes |
| `gemini` | no | yes |

* `Connection.asProfile(task, model, language)` builds today's `ProviderProfile` with `id = connection.id`. Every engine, endpoint, discovery and `isPrivateStep` path keeps working unchanged.
* **The paired server keeps the id `configured-server`.**
* A connection never stores a model. Editing the name, address or key cannot change any step.

Example:

```json
{
  "id": "p_7f3a",
  "name": "OpenRouter",
  "kind": "openai_compatible",
  "baseUrl": "https://openrouter.ai/api/v1",
  "allowHttp": false,
  "allowNoKey": false,
  "preset": "openrouter"
}
```

**FlowStep** (speech flow version 2, pref `speech_flow_v2`)

| Field | Meaning |
|---|---|
| `id` | Stable step id. New in version 2. |
| `target` | Connection id. |
| `model` | Model id chosen on the step. New in version 2. |
| `language` | Language hint. Speech only. New in version 2. |
| existing fields | Enabled, `skipInPrivate`, consent and the rest, unchanged. |

* A step is unique by `(connection, model[, language])`. One connection can appear twice with different models.
* Old version 1 JSON still parses. Version 2 is written only by the migration and by later edits.

```json
{
  "version": 2,
  "steps": [
    { "id": "s_1", "target": "configured-server", "model": "", "enabled": true },
    { "id": "s_2", "target": "p_7f3a", "model": "openai/whisper-large-v3", "language": "en", "enabled": true }
  ]
}
```

**PolishFlow** (`PolishFlow.kt`, pref `polish_flow`)

* Shape: `{enabled, steps}`. Steps use the same `FlowStep` type, without `language`.
* **No phone step and no automatic last resort.** There is no on-phone polishing model.
* **The paired server is a step with model `""`.** Its row shows the model from `capabilities.cleanup.model`, using the existing 60 second cache, and has no dropdown.
* "Phone and my server only" is one switch, read by both flows.
* **Private takes always skip cloud polishing steps.** Speech keeps its per-step `skipInPrivate`.

```json
{
  "version": 1,
  "enabled": true,
  "steps": [
    { "id": "c_1", "target": "configured-server", "model": "", "enabled": true },
    { "id": "c_2", "target": "p_7f3a", "model": "meta-llama/llama-3.3-70b-instruct", "enabled": true }
  ]
}
```

**WritingChoice** (pref `writing_choice`)

* Shape: `{target, model}`, where `target` is a connection id.
* Used by rewrite, TextTools and overlay voice commands, in place of `selected_text_profile`.

```json
{ "version": 1, "target": "p_7f3a", "model": "meta-llama/llama-3.3-70b-instruct" }
```

### 2. Migration (`RoutingMigration.kt`)

A pure planner, `plan(LegacyState, keyOf, now)`, returns the new connections, flows and writing choice. `ensure(c)` runs it and writes the result.

**When it runs**
* `ensure` is idempotent, synchronized, and does nothing once `routing_version == 2`.
* **Lazy `ensure` from every loader.** It is called from the activity AND from every loader (connections, both flows, writing choice), because the keyboard, overlay and recording service can run before the app is opened after an update.

**Merge rule.** Two profiles merge into one connection when all of these are equal:
* protocol family,
* normalized base URL,
* the HTTP flag and the keyless flag,
* the key.

Exceptions:
* **The paired server never merges.**
* **A profile whose key reads as empty never merges.** A failed key read is indistinguishable from "no key", and a wrong merge would send one profile's traffic with another's key.
* **Address check.** Every merged step's final address (after joining the base URL and the task path) must stay byte for byte the same as before. If not, that profile stays its own connection.

**Anchor id.** A merged connection reuses the id of one old profile, so its key already sits at `profile_<id>`. **Keys never move.**

**Naming**
* A single profile connection keeps its name.
* A merged connection takes the user given name, else a known host name (OpenRouter, Groq and so on).
* Collisions get a counter: "Home 2".

**What the steps become**
* **Speech steps** keep their profile's model and language.
* **Cleanup** becomes polishing step 1: the paired server, or the profile plus its model.
* **The writing profile** becomes `writing_choice`.

**Write and downgrade**
* **One atomic prefs write** (a single `commit()`), which also sets `routing_version = 2`. A failed commit leaves the version unset, so the next load plans again.
* **Old keys are never deleted,** so a downgrade still works.
* **Legacy mirrors.** After migration the app still writes `use_local`, `selected_speech_profile` and the `server_*` mirror from the first speech step, plus `use_post_processing` from the polishing flow's `enabled`. The remaining readers and a downgraded build keep working.
* **No longer written:** `speech_flow` (v1), `cleanup_route`, `selected_cleanup_profile` and `selected_text_profile`. A downgraded build sees those as they were at upgrade time, so later polishing and writing choices do not reach it.
* Keys of merged away profiles are deleted a release later (PR 8).

### 3. Polishing at run time

**Shared failure classifier.** `ProviderFailures` is extracted from `OpenAiTranscriptionEngine.classify`. Text gets the same failure kinds speech has:

| Kind | Cause | Action |
|---|---|---|
| Rejected by the guard | output failed the checks, or paired 422 | try the next step; the step's health is unchanged |
| Key rejected | 401, 403 | skip the step for the rest of the run |
| Allowance used up | 402, or 401/429 with a quota code | skip the step for the rest of the run |
| Not set up | paired 503 `unconfigured`, or cleanup turned off on the server | skip the step for the rest of the run |
| Rate limited | 429 | if this is the last eligible step and Retry-After is 1.5 seconds or less, wait once and retry; otherwise cool until Retry-After, or 60 seconds |
| Offline | no route, DNS, refused | private step: skip the rest of the run after 1; cloud step: after 2 in a row |
| Server error or timeout | 5xx, 408, timeout | skip the rest of the run after 2 in a row |

When every step is skipped for the rest of the run, the remaining sections fail at once with no request. This replaces today's "stop after 3".

**Fallback per section.** The existing section cache stays first. Each step is then tried in order, skipping steps that are off, cloud blocked, cooling or used up. The run sticks to the step that last worked.
* A guard rejection moves to the next step and leaves the step's health unchanged.
* A rejected key, a used up allowance or a step that is not set up skips that step for the rest of the run.
* A short Retry-After (1.5 seconds or less) is waited out once, and only on the last eligible step. Longer ones cool the step until Retry-After, or 60 seconds.
* Offline and server errors skip the step for the rest of the run after the counts in the table.

**When every step fails.** The original words are kept, with "N of M polished · K kept as spoken" or a notice naming the provider. A one step paired flow keeps today's exact strings.

**Paired server busy with a Themes run.** The paired step waits on the Themes run (`LabelGate`) first, as speech already does, so polishing does not jump to the cloud (ADR-003).

**Request volume.** Worst case requests = sections × eligible steps, plus one short wait. A skipped step sends nothing. The last eligible step, when it is the paired server, can also get one retry after a Themes wait and one after a short Retry-After, so it may be asked up to 4 times for one section.

**Amended 2026-12-21, decided on 2026-12-21 (the owner delegated the decision).** A cloud connection step is now given as many sections as one answer can hold in one request (ADR-009, amendment of 2026-12-21). The fallback and health rules above apply per part. A large part that is cut off, times out, is refused for size, comes back without a usable answer or fails a check is asked again as sections by the same step, so the worst case becomes (parts + sections) × eligible steps, plus one short wait. A part is one section when the step is the phone, the paired server or a connection on the user's own network, so their bounds are unchanged.

**History.** An entry stores `cleanup_provider` and `polish_steps`, encrypted with the entry. Private takes store neither.

### 4. UI

**Step rows.** Rows on the Flow screen and the new Polishing flow screen open a step sheet with:
* a **Model** dropdown, using `ModelPickerDialog` plus the existing discovery. OpenRouter's list is already filtered by task, and a custom model id can be typed;
* **Language** (speech only).

**Changing a model** saves that one step and needs no new consent.

**Connection editor.** Name, address, key, advanced settings and Test connection. **No model field.** A host change holds every step of that connection in both flows until the owner confirms.

**Adding a step.** Pick an existing connection or "New connection…", then a model (pre filled from the preset), then the consent sheet (ADR-002 section 8).

**Presets** merge into one per provider ("OpenRouter", "Groq" and so on) with default speech and text models.

> **Amendment 2026-11-25.** Presets gain three optional fields: `keyPage` (the provider's https key page), `keyShape` (a loose, warn only pattern for the provider's keys) and `keyCheck` (data describing the request that proves a key works). Presets without them keep today's editor. **Preset titles are frozen identifiers**, because restores look presets up by title. The connection editor also gains Get a key, Paste key and a real key check. Stored connections, the key slot, the flows and the consent sheets do not change. See [ADR-0013](0013-opening-web-pages.md), [ADR-0014](0014-openrouter-sign-in.md) and the [design](../designs/guided-connect.md).

**Providers screen.** "Your connections", plus Speech → Flow, Polishing → Polishing flow, and Writing → connection then model. **"Apply routing" is removed:** every choice saves at once.

**Settings copy.** Keep the custom instructions setting, use it for drafts, and correct the text that claims it is sent with cleanup.

### 5. Dead code removed (PR 0)
* The unreachable `RoutedSpeech` cleanup branch.
* `PostProcessor.process`, `effectivePrompt` and `cleanupRequest`.

### 6. PR sequence

Each PR ships on its own, and none merges without the owner's OK.

| # | PR | Main files |
|---|---|---|
| 0 | chore: remove the unreachable cleanup path | `StudioTranscription.kt`, `PostProcessor.kt`, `CleanupProviderConfig.kt`, `SettingsScreen.kt` |
| 1 | refactor: shared failure classifier for speech and text | new `ProviderFailures.kt`, `OpenAiTranscriptionEngine.kt`, `ElevenLabsSpeechEngine.kt`, `AutomaticCleanup.kt` |
| 2 | docs: ADR-004 connections and polishing flow | `docs/adr/0004-…`, ADR-002 section 9, `PRIVACY.md` |
| 3 | feat: connection types and migration planner (not wired) | `Connections.kt`, `RoutingMigration.kt`, `SpeechFlow.kt` v2 JSON |
| 4 | feat: a connection is just the connection; steps choose the model (riskiest) | `ProviderProfiles.kt`, `SpeechFlow.kt`, `FlowScreen.kt`, `ProvidersScreen.kt`, `AutomaticCleanup.kt` (one polishing step), `ServerScreen.kt`, `HomeScreen.kt`, `SettingsScreen.kt`, `FirstRun.kt`, `ThemesToneHost.kt` |
| 5 | feat: polishing falls back step by step, per section | `PolishFlow.kt`, `AutomaticCleanup.kt`, `StudioViewModel.kt`, `TranscriptHistory.kt` |
| 6 | feat: Polishing flow screen; Apply routing removed | new `PolishFlowScreen.kt`, `Routes.kt`, `ProvidersScreen.kt`, `ui/components/EditorialDialog.kt` |
| 7 | feat: writing and voice commands use connection and model | new `Writing.kt`, `TranscriptRewrite.kt`, `CleanupProviderConfig.kt`, `DictationOverlayService.kt`, `VoiceLibraryScreen.kt` |
| 8 | chore: delete keys of merged profiles (a release later) | `RoutingMigration.kt` |

Version bumps and a release build happen after PR 4 and after PR 6, so the owner can test on the phone.

---

## Alternatives Considered

| Option | Pros | Cons |
|---|---|---|
| Keep profiles, add a polishing chain on top | smallest change | two copies of every key, model edits still hit every use, the confusion stays |
| Move keys into a new store | clean model | a failed move loses keys; downgrade breaks |
| Delete legacy prefs after migration | no stale data | downgrade breaks; no recovery from a bad migration |
| Run migration only in the activity | simple | the keyboard and overlay can run before the app opens, and read a half upgraded state |
| Merge OpenAI speech and OpenAI Responses into one connection | one OpenAI entry | different protocol families and addresses; fails the address check |
| Automatic phone step in the polishing flow | never fully fails | there is no on-phone polishing model |
| Cloud polishing allowed in private takes | simpler rules | breaks the private take promise |

## Consequences
* One connection serves speech and polishing, so one key edit fixes both.
* **OpenAI speech and OpenAI Responses stay two connections.** They differ in protocol family and address, so the merge rule keeps them apart. The owner can add the same key twice.
* **If key reads fail, nothing merges, so duplicates can appear.** A profile whose key reads as empty stays its own connection. This is safe but untidy. Duplicates are fixed by hand in the connection editor.
* **Request volume is capped at sections × eligible steps, plus one short wait.** A long take with many steps and a failing first step costs more requests than today's single try.
* **Old History traces keep old names.** Entries saved before the upgrade store the profile names of that time. They do not follow later renames.
* Downgrade works, but changes made after the upgrade stay in the new keys and do not reach the old app.
* A pure planner with captured fixtures makes the migration testable without a device.
* PR 4 is large because the profile type, the flow screen and the cleanup path change together. It ships alone, with a release build for a phone test.

## Testing
* **Fixtures.** Capture real 0.14 prefs from a debug build set up with a realistic mix: the paired server; OpenRouter speech and OpenRouter text with the same key; Groq; two "Home" profiles at different addresses; a held step and a step that is switched off; cleanup via a profile; a writing choice. Strip secrets and store them as `app/src/test/resources/prefs/v0_14_*.xml`.
* **`RoutingMigrationTest`:** each step's address, auth header and model are unchanged; running `ensure` twice changes nothing; old keys are byte identical; the lazy path works without the activity; a failed commit leaves the version unset.
* **`PolishExecutorTest`:** fallback per section; skip and cooling rules; the request cap of sections × eligible steps; cloud steps skipped by "Phone and my server only" and in private takes (mutation check: removing the filter must fail the test); the paired step waits during a Themes run.
* **`AutomaticCleanupTest`:** a one step paired flow keeps today's notices.
* **`FlowScreenTest` and `PolishFlowScreenTest`:** changing a model touches only that step; editing a connection never changes any model; a host change holds steps in both flows.
* **Every PR:** `./gradlew :app:testOssDebugUnitTest :app:testPlayDebugUnitTest :app:lintOssDebug :app:lintPlayDebug :app:assembleOssDebug :app:assemblePlayDebug`, `python3 scripts/check_locales.py`, `./scripts/check-brand.sh`, and CI.
* **On the phone:**
  1. Install 0.14.1.
  2. Upgrade with `adb install -r`.
  3. Dictate from the keyboard before opening the app.
  4. Check the Flow and Polishing screens: OpenRouter appears once and serves both.
  5. Downgrade with `adb install -r -d` and dictate again.
  6. Run Whisper large v3 in speech and Gemma 4 in polishing on the same OpenRouter connection, then turn the OpenRouter step off and confirm the flow moves to Groq.

## Review Date
After PR 6 ships, or 2027-01-31, whichever comes first.
