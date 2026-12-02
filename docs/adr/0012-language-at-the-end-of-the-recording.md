# ADR-012: The recording's language is chosen at the end of the recording

## Status
Accepted (2026-11-19, owner approved PR #247). The full design, with the user journeys, risks and PR plan, is [language-toggle.md](../designs/language-toggle.md). This ADR records the decisions of its sections 1 to 7 and its Decisions table (D1 to D10). Code is described by symbol, never by line number.

It amends ADR-001 (the panel language chip), ADR-002 section 3 (route capture and phone steps) and `docs/designs/onphone-speed.md` (the preload key). Each has a dated note at the top.

---

## Context

* People who dictate in two languages need a different on-phone model for each, and no single model is best at both.
* Today a route is captured once, when the recording starts, with the languages ticked in Dictation languages. A change of language during the recording has nothing to act on.
* The recording's language must also reach polishing, the title, history and any server or cloud speech step.
* With the toggle off, the app must behave exactly as it does today.

---

## Decision

### 1. Capture the route twice, but only when needed (design section 3)

* A recording starts with a route captured for the pair language that is current (`nextLanguage`, else the last used, D8).
* When the recording ends, the language shown in the toggle is the language of the whole recording.
* The route is captured again only when that language differs from the start language, or when Phone only was turned on during the recording. Otherwise the start route is kept, which is today's path.
* A failed second capture (a connection removed meanwhile) ends in the existing `NOT_CONFIGURED` error with the audio kept and Retry offered. The start route is never used for a different language.
* With no pair, nothing changes, byte for byte.

### 2. One privacy gate for every processed route

* The lines in `start()` that mark a private route and gate its polishing become `gate(route, privateTake)`.
* The start route and any route captured at the end both pass through it, so private sessions and ephemeral recordings keep their rules whatever the language.

### 3. The language travels with the route

* `StudioRoute` gains `pairLanguage: String?`, null unless the route was captured with a pair language.
* Retry compares against a fresh capture for `selected.pairLanguage`. Transcribe again with a chosen route never uses the pair language.
* Polishing, the note and the title read one order: the first step's own non-auto language (D7), then `pairLanguage`, then today's rule.

### 4. The model pick rule (D10, design section 2)

* `pick(language, installed, active)` returns the active model if it is installed, lists the language and is not multilingual Whisper. Otherwise it returns the installed model with the fewest languages. Null when none lists the language.
* A phone step with its own model keeps it (D7). If that model does not list the language, the step is skipped with the reason `model_language`.
* A phone step with no model uses `pick`. In Phone only mode with a language, the fallback no longer writes a model into the step, so `pick` decides.

### 5. A language no installed model covers (design section 4)

* A refusing step "This phone" returns the new failure kind `FailureKind.NO_LANGUAGE_MODEL` with `Delivery.NOT_SENT`. It writes no usage row and ranks below every other failure.
* If no step ran and one was skipped with `model_language`, the result is `NO_LANGUAGE_MODEL`, not the generic settings message.
* Models download only when the pair is set, on an explicit tap, never when a recording ends (D4).

### 6. The held recognizer is closed before the next one loads (design section 5)

* `RecognizerKey.of` keeps the language only for multilingual Whisper. Other models ignore it, so a flip between two languages on one model keeps the recognizer.
* When the language changed, the controller calls `TakeRecognizer.get(finalKey)` on IO. It waits for a running load and closes the held model when the key differs, so two large models are never in memory together.
* `loadingLanguage` in `StudioState` drives the "Loading the language model" status.

### 7. What is stored (design sections 1 and 7)

* Prefs `language_pair_on` (D9), `language_pair_first` (D3) and `language_pair_last` (this phone only). The two languages stay in `transcription_languages`. `LanguagePair` is the one reader and exposes `state`.
* Backup carries `on` and `first` in a new top-level `language_pair` object. The prefs stay out of `preferences`, because apps 0.18 to 0.20 reject unknown keys there. An invalid object is dropped with a restore note.
* The recording manifest gains an optional `language` (D1). `kural-voice-archive-v1` stays frozen. `VoiceManifest.validate` accepts blank or a known code. The paired server does not receive it in v1. <!-- brand-legacy -->

### 8. One flag

`BilingualFlags.feature` defaults to `BuildConfig.DEBUG` and becomes true for release in the last PR (R). Off means no toggle, no setup row, and today's route capture everywhere.

---

## Decisions carried from the design

| Id | Decision |
|---|---|
| D1 | Manifest `language` field, archive name unchanged |
| D2 | The toggle shows even when one model covers both languages |
| D3 | The pair has an order; Language 1 starts the first recording |
| D4 | Downloads on an explicit tap only |
| D5 | One optional setup row |
| D6 | The floating mic follows the toggle and shows a read-only label |
| D7 | A step's own fixed language and own model win |
| D8 | Every surface starts on the same language |
| D9 | An explicit on or off switch |
| D10 | The pick rule in section 4 |

---

## Alternatives rejected

Splitting the recording at each flip, locking the toggle while recording, detecting the language automatically, preloading after each flip, a saved language to model map, two phone steps in the flow, and a route capture at the end of every recording. Each is argued in the design under Alternatives Considered.

---

## Consequences

* Flips cost nothing while recording. The one cost is a model load after a recording that ends in the other language, shown as a status.
* One more route capture on a changed language, covered by the gate and the failure path above.
* Open questions Q2 (before P2), Q3 and Q4 do not change these decisions. Q2 may add a fallback inside P2.
* PR order: F, D (this PR), P1 to P4, R.
