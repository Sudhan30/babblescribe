# ADR-018: How code outside the screens reports a message a person reads

## Status
Proposed (2026-12-08). The maintainer approves it by merging this PR. The follow up tasks `copy-l10n-02` to `copy-l10n-07` (called tasks 02 to 07 below) start only after that. Numbers 0016 and 0017 are kept for the "simple by default" design. Code is described by symbol, never by line number.

---

## Context

* Engines, stores, workers and services write English sentences. Lookup tables match them to resources by exact text: `UserText` (its `exact` map plus its regex `shapes`), `RecordingMessages.show`, `DownloadMessages.text`, `FinalText` (backup) and `LabelRunText` (themes). A sentence missing from a table reaches the person in English. A scan of the code found about 200 hardcoded English literals across about 25 Kotlin files. That is a rough count, and the tables already cover some of them.
* **Typed reasons already exist, but they sit next to English strings.**
  * `FailureKind`, `StudioFault` and `StudioFailure` reach `StudioState`, yet `StudioState.message` still gets the English text of `Problems.speech`.
  * `FlowNotice.Kind` and `FlowNotice.Reason` exist and `FlowNotice.text()` still builds English. `VoiceKeyboardPanel` renders the same reasons from resources on its own.
  * `DownloadState.Error` carries a `DownloadFailure` and also the raw exception message.
  * `AndroidDictationCleaner` (in `AutomaticCleanup.kt`) computes reason keys such as `phone:busy` and `rejected`. Its `notice()` and `phoneNotice()` then turn them into inline literals, not even constants.
* **Rendered text is used as an identity.** `DictationOverlayService` and `VoiceKeyboardSession` decide that a flow notice was shown by checking whether the pill text ends with `flowNotice.text()`. `StudioController.clipboardFinished` glues `text()` onto `message`. The argument `FlowNotice.PHONE_NAME` is the English words "this phone".
* **Three stored fields hold messages.**
  * `TranscriptEntry.cleanupWarning`, stored as `cleanup_warning` and copied into version rows.
  * `VoiceRecording.message`, stored in the manifest and also sent to the paired server by `syncJson()`.
  * `MeetingPending.failure`, written by `MeetingPassRunner.settle`.
  * `DownloadState.Error.message` is not stored. It lives only in the in memory state flows of `ModelDownloader` and `LocalPolishDownloads`.
* **`MeetingViewScreen` shows `MeetingPending.failure` as written, through no table.** None of the `MeetingPassRunner` sentences (`STOPPED`, `UNEXPECTED`, `NOT_SAVED` and the others) is mapped in `UserText`, so each one shows in English in every locale today.
* **Those fields already mix three kinds of content.**
  * English keys.
  * Text already in the reader's language when it was written: `VoiceServerClient` writes `getString(...)` results such as `l10n_srv_vs_synced` into the recording row.
  * Raw exception or engine text: `VoiceServerClient` writes `e.message` when a sync fails, `StudioAudio` writes a capture exception's message and an unmapped literal ("Microphone interrupted; ..."), and `MeetingPassRunner` stores the engine's `note` (for example "Gemini stopped before it finished (MAX_TOKENS)") through `PassResult.Failed`.
* **Diagnostics take closed codes only.** `Diagnostics.take` builds `TakeFact.codes` from a `FailureKind` name or a skip code, followed by `/` and the HTTP status when the step recorded one. `SetupTrouble.record` accepts only its closed `CODES` and the pattern `EXCHANGE_HTTP_` followed by three digits (`SetupTrouble.isCode`). AGENTS.md invariant 11 forbids keys and addresses in diagnostics. A provider body has no safe home there.
* **Raw provider text reaches people today.** `SpeechOutcome.Failed.note` is documented as "Safe to show". `keyCheckLine` appends the provider's own words. `LocalisedLiteralsTest` pins "HTTP 404" passing through `DownloadMessages.text`. `HttpFailure` builds "Download returned HTTP n".
* **Android types sit in shared logic.** `OverlayErrors.classify` takes a `(Int) -> String` lambda over `R.string` ids. Resource ids are Android types and change from one build to the next.
* **The guard has three gaps.** `UserVisibleLiteralsGuardTest`:
  1. scans only 13 screen files and none of the producers;
  2. skips lines that contain `const val`, `require(`, `check(` or `error(` (and a few other markers such as `getString(` and `Log.`);
  3. uses a `phrase` regex whose character set has no `·` or `;`, so every "... · original words kept" sentence would escape even in a scanned file.
* **Existing tests list constants by hand.** `UserTextTest` and `LocalisedLeftoversTest` name each constant, so a new constant left out of a table is not caught.

---

## Decision

### Rule 1. A message that never leaves memory is a reason value, turned into words by one renderer per reason type

* The producer returns a small enum or sealed type, with arguments where needed.
* Each reason type has exactly one renderer, in Android presentation code (a screen helper, a service or a notification builder). The renderer is a `when` with no `else`, so the compiler catches a new reason.
* Before: `DownloadState.Error("Download returned HTTP 404")`, shown as written.
* After: `DownloadState.Error` is shown through `DownloadMessages.text` from its `kind` (`NETWORK`). The exception message stays for tests only.
* `DownloadState.Error` belongs under this rule, not under Rule 5, because it is never stored.

### Rule 2. Reason types are plain Kotlin, and resource ids live only at the Android edge

* A reason type and its arguments use only Kotlin standard types and the app's own enums: no `Context`, no `R` id and no `android.*` class. This keeps the same reasons usable by a possible future iOS app.
* A `StringRes` id is allowed only in Android presentation code. `OverlayErrors.classify` and notification builders count as presentation code.
* `Connection.validate` (in `Connections.kt`) throws a typed problem that carries a reason (for example "name missing"), never a `StringRes`. `localProblem` and `userProblem` (in `ProblemMessages.kt`) map the reason to a resource.
* Before: `require(name.isNotBlank() ...) { "Enter a connection name" }`, shown raw.
* After: `Connection.validate` throws a connection problem with the reason "name missing", and `userProblem` renders it.

### Rule 3. Arguments are names and numbers, never words the app wrote

* Allowed arguments: a name the user typed (a connection name), counts, durations and a language code.
* Any word the app chooses becomes a reason value.
* Before: `FlowNotice(producer = "this phone")`.
* After: the producer is either "this phone" as a reason value or a connection name, and the renderer picks the words.

### Rule 4. Never compare, search or join rendered text

* Code decides by comparing reason values, never the words on screen.
* Before: a notice counts as shown when the pill text ends with `flowNotice.text()`.
* After: the pill state carries the `FlowNotice` value and the check compares values. `FlowNotice.text()` is deleted. One renderer serves Studio, the pill and the keyboard.

### Rule 5. A stored field holds only a frozen English key, a known stored shape, or `NO_MESSAGE`

* This covers `cleanupWarning`, `VoiceRecording.message` and `MeetingPending.failure`.
* The English text of a stored key is frozen data, not copy. Change the wording only in the resource. A retired key stays mapped for good.
* Never write to a stored field: text already put into the reader's language (`getString`), an exception message, or an engine `note`.
* Each stored field has one table: `UserText` for `cleanupWarning` and `MeetingPending.failure`, `RecordingMessages` for the recording row. No new tables. (`UserText.show` ends by calling `RecordingMessages.show`, so a recording key also resolves through `UserText`.)
* Before: `notice()` returns the inline "Server busy · original words kept".
* After: the sentence is a named constant in one notices object, mapped in `UserText`. The resource behind it may be plainer than the key.
* Before: a failed sync stores `e.message` in the recording row.
* After: it stores a new named constant in `RecordingMessages` (for example `SYNC_PENDING`), mapped there to its resource.

### Rule 6. The existing in memory string channels may keep carrying keys for now

* `StudioState.message`, `LabelRunState.message` and `MeetingResult.message` are strings read by up to three surfaces. They may carry English keys resolved by `userText` (and `LabelRunText` for themes).
* This lets task 03 lift the `Problems.speech` literals into constants without a large refactor.
* No new string channel may be added. A new field uses a reason value.

### Rule 7. Provider words never reach a person or a file

* An HTTP status reaches diagnostics only as a closed code paired with the reason. The existing `TakeFact.codes` (a kind, then `/` and the status when there is one) is the model.
* Provider bodies, provider tokens such as `MAX_TOKENS` and exception messages are never shown, stored or written to diagnostics. They stay inside the failure value, for tests and debugging.
* The doc comment of `SpeechOutcome.Failed.note` changes from "Safe to show" to "never shown".
* "Send provider text to diagnostics" is not an option: diagnostics accept closed codes only.
* Before: `keyCheckLine` adds "(provider text)".
* After: the line is the headline for the `KeyCheckResult` reason only.

### Rule 8. The guard gap is closed at the sink and by registries, not by widening the line scan

* `require(`, `check(` and `error(` messages are developer text by rule and stay skipped by the literal scan. Enforce at the sink instead: a screen or service shows a `Throwable` only through `userProblem` or a typed problem's renderer.
* `const val` sentences are allowed only in the stored key registries named by the registry test.
* The `phrase` regex gains `·` and `;`.
* A producer file joins `scanned` in the same PR that migrates it. Task 02 does this for `OverlayErrors.kt` and `OverlayPill.kt`.

---

## What stays as it is

* The lookup tables and `userText` as the display entry point for stored keys.
* The regex `shapes` in `UserText` and `FinalText`, for values already stored. Rules 1 and 3 replace any new shape.
* `FinalText` for backup sentences. No task in this set touches it.
* `localProblem` and `userProblem`. They gain reason cases.
* The `UserFacing` exception for its existing sentence, and the `NOTHING_TO_TRANSCRIBE` prefix rule in `UserText.show`.
* `FailureKind`, `StudioFault`, `Delivery` and `DownloadFailure`. Values are added only where a task needs them.
* The closed code sets of `Diagnostics`, and the paired server's own error text through `VoiceServerError` (see open point 2).

---

## Alternatives rejected

* **Resource ids everywhere (producers return `@StringRes`).** One step to text and no tables, but it puts an Android type in logic that a second platform would share. Ids change between builds, so they can never be stored. Arguments are untyped, and logic tests need Robolectric.
* **Text put into the reader's language at write time.** It freezes old rows in the language that was active when they were written. The paired server receives that text, already in the user's language, through `syncJson`. It breaks comparisons such as `isLowStorageMessage`, and every producer needs a `Context`. `VoiceServerClient` already does this, and that is a defect, not a model.
* **One large sealed `UserMessage` hierarchy.** One exhaustive renderer, but one file that all six tasks edit (they already conflict on `UserText`), meetings, downloads and connections coupled, a `when` with about 200 branches, and stored English still unsolved.
* **Store machine codes such as `polish.busy` in place of English keys.** Cleaner keys, but older app versions, user exports and the paired server read these fields as text and would show the code. English keys degrade to today's behaviour.
* **A shared Kotlin Multiplatform resource library now.** Real sharing, but a new build system and dependency for an app that does not exist yet. Rule 2 keeps that door open.

---

## Consequences

**Migration order**
1. **Task 02, floating mic.** Rule 1 with the existing text lambda and no stored data. It adds `OverlayErrors.kt` and `OverlayPill.kt` to `scanned`.
2. **Task 03, dictation headline.** Rule 6. Add the registry test here.
3. **Task 04, polishing notices.** The first Rule 5 task. Lift every `notice()` and `phoneNotice()` literal into one constants object, then freeze it.
4. **Task 06, meeting pass.** In `MeetingPending.failure`, store the frozen English key for the failure: a named constant that `UserText` maps, chosen from the `FailureKind`. Never store the enum name and never the note. Render `pending.failure` through `userText` in `MeetingViewScreen` and map the `MeetingPassRunner` constants in `UserText`. Until this lands, the stored keys still show in English.
5. **Task 07, PhoneOnly, downloads, HTTPS only and LabelRun.** Downloads move to Rule 1. The "HTTP 404" assertion in `LocalisedLiteralsTest` is inverted.
6. **Task 05, connections.** Waits for the connection editor redesign decision. It uses Rule 2 reasons, not `StringRes`.

Tasks 02 and 03 conflict, as do 03, 04, 06 and 07. Run them one after another.

**Gaps that no task 02 to 07 covers. Add them as tasks:**
* `FlowNotice.text()` and the identity checks (Rule 4). Do this after task 03.
* The recording row writers in `VoiceServerClient` and `StudioAudio` (Rule 5). Do this after task 07.

**Tests that enforce the rules**
* **Compiler.** A `when` with no `else` in each renderer.
* **One test per reason under `ja`.** The text must contain characters beyond U+02FF. Reuse the `notEnglish` check from `LocalisedLeftoversTest`. It is a private function there today, so lift it into a shared test helper first.
* **New `StoredKeysTest`, current keys.** Every String constant that contains a space, in each registry object, resolves under `ja`. It reads the constants by reflection, not from a hand list.
* **`StoredKeysTest`, every key ever written.** An append only fixture lists every English key that was ever stored, and each one must stay mapped. This protects old rows when a constant is renamed or deleted.
* **`UserVisibleLiteralsGuardTest` changes.** The `phrase` regex gains `·` and `;`. `scanned` grows file by file. A sink scan fails when a scanned file shows `.message` or `.localizedMessage` of a `Throwable` outside `userProblem`. Dozens of lines in screen, section, sheet and service files read `.message` today, and not all of them are exceptions, so the first run of this scan needs an allow list. Confidence medium.
* **Existing checks stay.** The `Diagnostics` tests (closed codes) and `scripts/check_locales.py` (all 9 locales).
* **Mutation check.** Remove one mapping and watch the registry test fail.

**Stored data compatibility**
* Old rows render through the same table. A known English key shows in the reader's current language. For `MeetingPending.failure` this holds only after task 06 adds the table lookup.
* An unknown stored value is shown unchanged, as today. Old rows can legitimately hold text that was written in the user's language at the time, and code cannot tell that apart from raw text.
* Accepted risk: old rows that hold raw exception text or engine notes still show that text.
* Rows written after these tasks hold only keys.
* The paired server and a future iOS app read the same English keys, so the key list becomes part of the data contract. Record it in `docs/API.md` when task 04 lands.

**Other costs**
* `UserText` keeps growing.
* Two kinds of message exist side by side (reason values and stored keys), and contributors must know which one a field is. `docs/ARCHITECTURE.md` points here.

---

## Open points for the maintainer

1. **Unknown text in `MeetingPending.failure`.** It can only be a raw engine note or an old key. Should it show `MeetingPassRunner.UNEXPECTED` instead of being passed through? This changes only how old meeting rows read.
2. **The paired server's own error text.** `VoiceServerError` text is still shown, because it comes from the user's own server. Should the server send reason codes in a later server change?
3. **Task 05 timing.** Do it now, or with the connection editor redesign?

## Review date
After task 07 merges, or by 2027-03-01, whichever comes first.
