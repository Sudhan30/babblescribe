# One Notes list

*   **Author:** Sudharsana
*   **Status:** Shipped in 0.31.0
*   **Superseded in part:** The note detail container is superseded in part by [finished-look.md](finished-look.md).
*   **Date:** 2026-11-21
*   **Part of:** [Navigation redesign](navigation-redesign.md), design 2 of 4.
*   **Depends on:** [notes-delete-rule.md](notes-delete-rule.md) (both PRs merged) and PR 3 of [settings-and-routing.md](settings-and-routing.md) (the routing table, for the `recordings` alias).

--------------------------------------------------------------------------------

## Overview

History lists text notes and Library lists saved audio, so every take shows up twice under two names. This design replaces both with one Notes list. Each take appears once, with its audio attached when there is any, or with a short written state when it has no words yet. The list is built from the existing stores each time it loads; nothing is moved or rewritten in storage, and backups do not change. The weekly numbers move into one This week card on Home.

## Terms

*   **Take, note, recording, meeting record:** as in [notes-delete-rule.md](notes-delete-rule.md). A normal take's note id equals its recording id.
*   **Row:** one entry in the Notes list. It stands for one take.
*   **Part:** one transcribed chunk of a recording (`transcriptChunks` in the manifest).
*   **Recorder:** the screen at route `studio`.
*   **Private take:** a take made in a Private session; it is never saved.
*   **oss and play:** the two build flavors (GitHub APK and Google Play).

## The Problem

*   **Two lists for one thing.** A normal take writes a note to `TranscriptRepository` (shown in History) and its audio to `VoiceRecordingStore` (shown in Library). The bottom bar today has five slots: Home, History, Hold to talk, Library, Settings.
*   **Four names.** The app uses History, Notes, Library and Recordings for these two places. "Library" is also a row inside History, the Recorder and Meeting.
*   **Failed takes are hard to find.** A take whose transcription failed keeps its audio with status `saved` and an English message, and appears only in Library.
*   **Weekly numbers are scattered.** Home has a This week section and a separate weekly recap; History has a chart icon and a This week link; the goal can be edited in Insights and in Settings, Your data.

## Goals

1.  **One list.** Every saved take appears once in Notes. The Library tab is gone. No screen, string or link uses "Library" or "Recordings" for the user's notes.
2.  **Three written states for takes without words,** worked out from data that already exists:
    *   **Not transcribed yet,** with Try again
    *   **Working on it** (recording, transcribing or restoring), with no action
    *   **Interrupted,** with Continue

    The stored English message is never shown as row text.
3.  **Library's other features each get one named home:** server sync and restore under GPU server, the voice archive under Backup, personal voice under its own row in Settings (oss only).
4.  **The list never slows the recorder.** Gates with numbers are in Testing.
5.  **One weekly card.** A This week card on Home shows words, notes and the goal and opens Insights. Insights is the one place the goal is edited.
6.  **Every string added or renamed ships in all 9 locales.**

## Non-Goals

*   **No change to storage or backup formats,** no new manifest field, and no change to frozen names: `kural-voice-v1`, `kural-voice-archive-v1`, `KURALBK1`, `kural-backup`, `KURAL1`, `kural-library-v1`, `BFLOW1`. <!-- brand-legacy -->
*   **No pins on audio-only rows.** A pin lives on the note.
*   **No row animation, swipe actions or `LazyColumn` change.** Those are in [record-bar-and-motion.md](record-bar-and-motion.md).
*   **No new record button.** The interim bar keeps today's Hold to talk button.
*   **No network telemetry.**

## User Journeys

### Journey 1: Find yesterday's note and replay it

*   **Given:** a dictated note saved yesterday with Save notes in history on.
*   **When:** the user taps Notes.
*   **Then:** one list; yesterday's note appears once under a Yesterday heading with a small audio mark; opening it shows the words and a play control. No Library tab exists.

### Journey 2: Recover a take that failed

*   **Given:** the server was off, so a take saved audio with no words.
*   **When:** the user opens Notes.
*   **Then:** the take appears once as "Not transcribed yet" with Try again. Try again uses the current speech setup. When it succeeds, the same row now shows the words, because the row key follows the take.

### Journey 3: Restore recordings from my server after the update

*   **Given:** recordings on the user's own server and an empty phone.
*   **When:** they open Settings, GPU server, "Restore recordings from your server".
*   **Then:** the restore runs as it did in Library; restored takes appear in Notes as "Not transcribed yet".

### Journey 4: See this week's progress

*   **Given:** a weekly word goal.
*   **When:** the user opens Home.
*   **Then:** one This week card shows words, notes and progress; tapping it opens Insights; no other weekly recap appears.

### Journey 5: Open a kept recording from the floating mic

*   **Given:** a floating mic take failed but its audio was kept.
*   **When:** the user taps "Open recording" in the overlay.
*   **Then:** the app opens Notes with that take's row open.

## Technical Plan

```text
  TranscriptRepository   VoiceRecordingStore    MeetingStore
  (notes, encrypted)     (voice-library)        (by note id)
          │                     │                    │
          │ reads               │ reads              │ reads
          v                     v                    v
        +------------------------------------------------+
        |  NotesIndex.build(notes, recordings, meetings) |
        |  pure Kotlin, full rebuild, background thread  |
        +------------------------+-----------------------+
                                 │ List<NoteRow>
               ┌─────────────────┼──────────────────┐
               v                 v                  v
          Notes screen      Home Recent        This week card
          (HistoryScreen)   (top 5 rows)       (counts notes only)
```

### Part 1: `NotesIndex`, the join

**Today:** History reads `TranscriptRepository` only; Library reads `VoiceRecordingStore.entries()`.

**Change:** a new pure Kotlin `NotesIndex.kt` builds one list of rows:

```text
data class NoteRow(
  key: String,               // "take:<recordingId>" when a recording exists, else "note:<noteId>"
  note: TranscriptEntry?,
  recording: VoiceRecording?,
  meeting: MeetingSummary?,
  state: RowState?,          // null when the row has words
  sortTime: Long,
  pinned: Boolean)           // always false without a note

enum class RowState { NOT_TRANSCRIBED, WORKING, INTERRUPTED }
```

**Join rules:**
*   A note joins the recording named by its `recordingId`. That is the only link, and it points from note to recording.
*   A recording that no note names becomes a row without a note.
*   A meeting record joins by note id, which equals the recording id. A meeting with no note shows its meeting status line.
*   Two notes naming one recording (after a restore conflict) both show; each row's key uses its own note id in that case, so keys stay unique. Delete counts references ([notes-delete-rule.md](notes-delete-rule.md), Part 2).
*   A note whose `recordingId` names a missing recording is a plain note row.
*   The take in progress (the studio session id) stays out of the index until it stops.
*   Only `VoiceRecordingStore.get(c)` (folder `voice-library`) is read. The private take cache, `generated-speech` and `voice-jobs` are separate folders and never appear.

**State rules** (derived only; no stored field):

| Recording status | Note exists | Row state |
|---|---|---|
| any | yes | none (shows the words) |
| `saved` or `complete` | no | Not transcribed yet |
| `recording`, `transcribing`, `restoring` | no | Working on it |
| `interrupted` | no | Interrupted |
| `synthetic` | not applicable | never listed (that status only appears in `generated-speech`) |

The existing `staleReconciled` repair still runs on load, so a `recording` or `transcribing` status left by a crash becomes `interrupted`.

**Guard test:** `NotesIndexTest`, one case per row of the join rules and the state table.

### Part 2: Rebuild, not incremental

**Today:** `VoiceRecordingStore.entries()` decrypts every manifest while holding the store lock, and `changes` fires on every audio write during a take.

**Change:**
*   The index runs a full rebuild on a background thread, debounced by 500 ms after the last change from any of the three stores.
*   While a take records, rebuilds pause; one rebuild runs when it stops.
*   The join is driven from the note list. Recording ids come from folder names without decrypting, so only recordings no note names are decrypted. Durations load lazily when a row is drawn.
*   Home Recent is built from the top 5 notes plus unlinked recordings sorted by folder time, so a cold start does not decrypt every manifest.

**Rules:** if the overrun gate in Testing fails on the phone, the fallback is a bounded queue between capture and the store writer, which shows an error when it fills. That fallback is a separate PR and its own decision.

**Guard test:** the speed and overrun gates in Testing.

### Part 3: The Notes screen

**Today:** `HistoryScreen` titled History, with the Pinned group and day headings; Library is a separate tab.

**Change:**
*   `HistoryScreen` reads `NotesIndex` and is titled "Notes". The internal route id stays `history`.
*   Rows show an audio mark when a recording exists, the state label when there are no words, and a meeting mark for meetings.
*   Each row is one TalkBack stop whose description says: title or state, whether it has audio, whether it is pinned.
*   A row with a note opens today's `TranscriptDetail`, which already plays linked audio and offers Transcribe again.
*   A row without a note opens a small detail with playback (`RecordingPlayer`), Try again or Continue, Export, and Delete (through `NoteDeletion`).
*   "Save part edits" on recording parts goes away. A note's text is the one editable copy.
*   "Delete all history" is renamed "Delete all notes".

**Guard test:** `NotesListUiTest`.

### Part 4: Library's sections move

**Today:** `VoiceLibraryScreen.kt` holds the Library tab plus shared code other screens import.

**Change:** a pure move PR first, then the screen is deleted:

| Symbol today in `VoiceLibraryScreen.kt` | New home | Used by |
|---|---|---|
| `TextTools` | `TextTools.kt` | `HistoryScreen.kt`, `StudioScreen.kt` |
| `ACTIVE_PHASES`, `BUSY_STATES`, `staleReconciled`, `recordingStateLabel`, `recordingMeta` | `RecordingRows.kt` | `HistoryScreen.kt`, `NotesIndex.kt` |
| `RecordingPlayer` | `VoicePlayback.kt` | note detail, audio-only detail |
| `SpeechJobs` and its `speechJobs` store | `SpeechJobsSection.kt`, shown in the Personal voice screen | personal voice (oss only) |
| `VoiceReferenceReview` | Personal voice screen, behind `Distribution.personalVoice` | oss only |
| Generated speech section | Personal voice screen | oss only |
| Server sync and restore section | `ServerScreen.kt`, still behind `PhoneOnly.require()` | GPU server |
| Voice archive section | `BackupScreen.kt`, with "separate from the text backup" reworded | Backup |

Callers to update: `BabbleFlowApp.kt` (the `recordings` composable), `HistoryScreen.kt`, `StudioScreen.kt` and `MeetingScreen.kt` (their Library rows go), `OverlayErrors.kt`, `StudioViewModel.kt` (any `Routes.LIBRARY` use), `QuickRecord.kt` (bar item), and the tests `LabelsExclusionTest`, `NotesScreenshotTest`, `TranscribeAgainNoteUiTest`, `EditorialUiTest`, `ExportedIntentTest`, `MainActivityRoutingTest`, `OverlayErrorsTest`, `WholeAppLayoutAuditTest`, `SessionReliabilityTest`.

**Guard test:** after the move PR, the full test suite passes with no behaviour change; after the delete PR, `grep -rn "VoiceLibraryScreen" app/src` returns nothing.

### Part 5: The interim bar and routes

**Change:**
*   The bar becomes four slots: Home, Notes, Hold to talk, Settings. The new record button comes later in [record-bar-and-motion.md](record-bar-and-motion.md).
*   The label list used to measure the bar height in `QuickRecord.kt` drops "History" and "Library" and adds "Notes".
*   In the routing table from [settings-and-routing.md](settings-and-routing.md), `recordings` becomes an alias of `history`, and `Routes.tabs` drops `LIBRARY`. `tab=2` keeps meaning Settings.
*   **"Open recording" from the floating mic:** `OverlayErrors` sends `Routes.HISTORY` instead of `Routes.LIBRARY`, and `DictationOverlayService.openApp` passes the take's id through the existing `OpenNote` handoff. `HistoryScreen` treats a handoff id as a row key: it matches a note id or a recording id. The id never rides in an intent extra. `BabbleFlowApp` already takes the handoff only when the resolved route is `history`.

**Guard test:** `OverlayErrorsTest` asserts the target is `history`; a routing test asserts `recordings` resolves to `history` and `tab=2` to `settings`.

### Part 6: The This week card

**Today:** `HomeScreen` has a This week section (`onWeek`) and a weekly recap (`onRecap`), both opening Insights; `HistoryScreen` has a chart icon and a This week summary; the goal is edited in `InsightsScreen` and in `HistorySettingsScreen`.

**Change:** one This week card on Home showing words this week, notes this week and progress toward the goal. Tapping it opens Insights. The recap card, the History chart icon and the History This week link go. The weekly goal row in Settings, Your data goes; Insights is the one goal editor. Rows without a note never count, because weekly totals count words.

**Guard test:** `HomeScreenshotTest` shows one weekly card; `InsightsUiTest` still edits the goal.

### Privacy truth table

| Setting | Notes list |
|---|---|
| On this phone only | Same rows. Server sync and restore under GPU server stay blocked by `PhoneOnly.require()`, as today. |
| Phone and my server only | No change. |
| Private take | Never listed. The private cache is a separate folder the index never reads. |
| Save notes in history off | No new notes, and no audio is kept for new takes (the take goes to the throwaway cache), so no new audio-only rows. Meetings cannot start (`MeetingGate.refusal` checks that history is on). |

### Observability

`Diagnostics.kt` keeps its counts as they are. Only the line "Failed takes are not in history, so only trouble inside a take that finished is listed." changes, because it becomes false; it reads "Takes without words are listed in Notes."

## Risks and Mitigations

| Risk | Likelihood | Impact | Mitigation | Guard |
|---|---|---|---|---|
| The rebuild blocks capture and loses audio | Low | High | Pause during a take; drive from notes; decrypt only unlinked manifests | Overrun gate on the phone |
| Cold start gets slower | Medium | Medium | Home Recent reads 5 notes plus folder names | Cold start gate |
| A moved symbol breaks a caller | Medium | Low | Pure move PR before the delete PR | Full suite on the move PR |
| An old link to `recordings` lands on Home | Low | Medium | Alias plus routing test | Routing test |
| Users miss the Library tab | Medium | Low | CHANGELOG line and the audio mark on rows | On phone check |
| Leftover audio from old deletes floods the list | Low | Medium | Cleared by [notes-delete-rule.md](notes-delete-rule.md) PR 2 first | Ordering: this doc depends on it |

## Alternatives Considered

### Alternative A: Move notes into the recording store, or recordings into the note store

*   **Cons:** notes bind `"$id:$createdAt"` into their encryption and recordings bind `kural-voice-v1:$id:$name`, which is frozen. Either move re-encrypts user data, changes backups, and needs the note database's first schema migration (`TranscriptDatabase.onUpgrade` throws today). <!-- brand-legacy -->
*   **Reason for rejection:** Rejected by author. A list built at load time gives the same screen with no data change.

### Alternative B: A stub note for every recording

*   **Cons:** notes refuse blank text; placeholder text would leak into weekly totals, KURALBK1 backups, exports and search. <!-- brand-legacy -->
*   **Reason for rejection:** Rejected by author.

### Alternative C: A sidecar file for links and pins

*   **Cons:** a fourth store to keep in step, with its own backup handling.
*   **Reason for rejection:** Rejected by author for this round. Revisit if users ask to pin audio-only rows.

### Alternative D: Keep two tabs and rename them

*   **Reason for rejection:** Rejected by author (owner decision, 2026-11-21): every take would still appear twice.

### Alternative E: Store a reason field on new recordings

*   **What it is:** an optional manifest field (`failed`, `server_unreachable`, `restored`) so rows can show finer labels.
*   **Cons:** a stored change for a label difference; older recordings need derived states anyway.
*   **Reason for rejection:** Rejected by author (owner decision, 2026-11-21, replacing the earlier "store a reason"). Three derived states cover the actions the user can take.

### Alternative F: Incremental index updates

*   **What it is:** change events carry the id, and the index replaces one row.
*   **Cons:** more code and a new `changes` contract on two stores, for a list that rebuilds in well under the gate.
*   **Reason for rejection:** Rejected by author for now. If the gates fail, use a dirty id set rather than the `StateFlow` counter.

## Testing

*   **`NotesIndexTest` (new):** one case per join rule and per state row; the private cache folder is never read; a shared recording gives two rows with unique keys.
*   **`NotesIndexSpeedTest` (new, JVM):** 2,000 notes and 2,000 recordings build in under 300 ms on the CI runner.
*   **On the phone, owner's S26 with the real Keystore, 2,000 items:**
    *   the first Notes frame within 500 ms of tapping Notes;
    *   cold start within 50 ms of a baseline measured on `main` before PR 1 of this doc;
    *   zero capture buffer overruns (`StudioAudio` reports none) during a 5 minute take with Notes open.
*   **`NotesListUiTest` (new):** one row per take; the three state labels; no pin action on a row without a note; the TalkBack description of each row type.
*   **`OverlayErrorsTest`, `TranscribeAgainNoteUiTest`, `NotesScreenshotTest`, `OpenNoteFromHomeTest`, `EditorialUiTest`, `SettingsScreenshotTest`, `VoiceUiPolishTest`, `HomeScreenshotTest`, `InsightsUiTest` (modify):** rewritten for the merged list and the one card.
*   **Mutation proofs in the PR body:** drop the private cache exclusion and show a test fails; make a row key use the note id for a take with a recording and show the Try again test fails.

--------------------------------------------------------------------------------

## Detailed Implementation Plan

Five PRs. Each passes the full AGENTS.md gate (the six commands listed in `AGENTS.md`, "Build and test") before push. PRs 2 and 4 need an independent security review, with every Medium or higher fixed before merge. Each PR body carries its mutation proofs.

**CHANGELOG template:** `* <New|Changed|Fixed>: <what the user now sees, one plain sentence>.`

### PR 1: `refactor: move the Notes and Library strings into resources`

1.  **`HistoryScreen.kt`, `VoiceLibraryScreen.kt`, `HistorySettingsScreen.kt`, `QuickRecord.kt` (bar labels), `QuickShortcuts.kt` (widget text "Opens History"), `OverlayErrors.kt` ("Open recording") (Modify):** move only the strings this doc renames or removes into `stringResource` or `getString` calls. No wording change.
2.  **`app/src/main/res/values/strings.xml` and the 8 locale files (Modify):** keys named `notes_*`, `library_*`, `bar_*`; locale text reuses wording already shipped.
3.  **No CHANGELOG line** (no user-visible change).

### PR 2: `feat: add the Notes index, not yet shown`

1.  **`app/src/main/kotlin/dev/sudharsana/babbleflow/NotesIndex.kt` (Create):** `NoteRow`, `RowState`, `build(...)`, the debounced rebuild holder.
2.  **`app/src/main/kotlin/dev/sudharsana/babbleflow/VoiceRecordings.kt` (Modify):** `ids(): List<String>` listing folder names without decrypting.
3.  **`app/src/main/kotlin/dev/sudharsana/babbleflow/Diagnostics.kt` (Modify):** the one line change in Observability.
4.  **Tests:** `NotesIndexTest`, `NotesIndexSpeedTest` (Create); `DiagnosticsTest`, `BackupDocumentGoldenTest` (Modify: golden file unchanged).
5.  **No CHANGELOG line.**

### PR 3: `refactor: move shared parts out of VoiceLibraryScreen.kt`

1.  **Create** `TextTools.kt`, `RecordingRows.kt`, `SpeechJobsSection.kt`; **Modify** `VoicePlayback.kt` to hold `RecordingPlayer`. Each symbol in the Part 4 table moves unchanged.
2.  **Modify** every caller listed in Part 4 to import from the new files.
3.  **Tests:** no new tests; the full suite must pass unchanged.
4.  **No CHANGELOG line.**

### PR 4: `feat: one Notes list replaces History and Library`

1.  **`HistoryScreen.kt` (Modify):** reads `NotesIndex`; title "Notes"; row marks and states; the audio-only detail; handoff id as row key.
2.  **`VoiceLibraryScreen.kt` (Delete).**
3.  **`ServerScreen.kt`, `BackupScreen.kt` (Modify):** host the moved sections.
4.  **`SettingsScreen.kt` (Modify):** a Personal voice row (oss only) opening a new `PersonalVoiceScreen.kt` (Create) that hosts `VoiceReferenceReview`, `SpeechJobs` and generated speech. [settings-and-routing.md](settings-and-routing.md) later moves this row under More.
5.  **`Routes.kt` (Modify):** `recordings` alias of `history`; `LIBRARY` leaves `tabs` and `withBottomBar`; a `personal-voice` route.
6.  **`BabbleFlowApp.kt`, `QuickRecord.kt` (Modify):** remove the `recordings` composable; four bar items; height label list.
7.  **`OverlayErrors.kt`, `DictationOverlayService.kt` (Modify):** "Open recording" targets `history` and passes the take id through `OpenNote`.
8.  **`StudioScreen.kt`, `MeetingScreen.kt`, `HomeScreen.kt` (Modify):** remove Library rows; "Open saved notes" goes to Notes.
9.  **`HistorySettingsScreen.kt` (Modify):** "Delete all history" becomes "Delete all notes".
10. **Strings (Modify):** every string that names History, Library or Recordings for the user's notes, in 9 locales, including the widget's "Opens History", "audio kept in Library" and "Open Recordings to recover". Plurals go in `plurals.xml`.
11. **`PRIVACY.md`, `docs/privacy.html`, `docs/HISTORY.md` (Modify, regenerate):** every mention of History and Library as places, the "Server recording library" item, and where sync and the archive now live.
12. **Tests:** `NotesListUiTest` (Create) and every test listed in Part 4 and Testing (Modify).
13. **`CHANGELOG.md`:** `* Changed: History and Library are now one Notes list. Each recording appears once, with its audio, and takes without words say what to do next.`

### PR 5: `feat: one This week card on Home`

1.  **`HomeScreen.kt` (Modify):** merge the This week section and the recap into one card that opens Insights.
2.  **`HistoryScreen.kt` (Modify):** remove the chart icon and the This week link.
3.  **`HistorySettingsScreen.kt` (Modify):** remove the weekly goal row and its dialog.
4.  **`docs/HISTORY.md`, `docs/INSIGHTS.md` (Modify):** say the goal is set in Insights.
5.  **Strings (Modify):** card strings in 9 locales.
6.  **Tests:** `HomeScreenshotTest`, `InsightsUiTest` (Modify).
7.  **`CHANGELOG.md`:** `* Changed: your weekly progress is one This week card on Home. Set your goal in Insights.`

--------------------------------------------------------------------------------

## Future Improvements

*   **Pins on audio-only rows,** through a sidecar file, if users ask.
*   **A note opening out of its list row** with shared motion. It needs note detail to become a screen instead of a dialog window.

## Additional Resources

*   [Navigation redesign umbrella](navigation-redesign.md), [brief](navigation-redesign/brief.md), [map of today's routes](navigation-redesign/current-ia.md)
*   `docs/HISTORY.md`, `docs/INSIGHTS.md`, `PRIVACY.md`

*Drafted with EGM*
