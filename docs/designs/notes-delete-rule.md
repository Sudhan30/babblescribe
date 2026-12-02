# One delete rule for notes, meetings and audio

*   **Author:** Sudharsana
*   **Status:** Proposed
*   **Date:** 2026-11-21
*   **Part of:** [Navigation redesign](navigation-redesign.md), design 1 of 4. It ships first.

--------------------------------------------------------------------------------

## Overview

Deleting a note in BabbleScribe today removes the words but keeps the audio and the meeting record on the phone. "Delete all history" keeps every recording. This design makes delete mean one thing everywhere: a note's words, versions, labels, meeting record and audio leave the phone together. Removing the copy on the user's own server stays a separate, explicit choice in the same dialog.

It ships before the merged Notes list ([notes-list.md](notes-list.md)), because merging the lists without it would bring every leftover recording back as a row.

## Terms

*   **Take:** one recording session, from the first touch of a mic button to stop.
*   **Note:** the saved text of a take, stored by `TranscriptRepository` (`TranscriptHistory.kt`). Its `recordingId` field names the audio.
*   **Recording:** the saved audio of a take, stored by `VoiceRecordingStore` in the `voice-library` folder (`VoiceRecordings.kt`). For a normal take the note id and the recording id are the same value (`StudioController` uses one `id` for both).
*   **Meeting record:** the extra rows a meeting keeps in `MeetingStore`, keyed by note id.
*   **Your server:** the user's own GPU server, paired by them. BabbleScribe runs no server of its own.
*   **Synced take:** a recording whose manifest has a `serverUrl` and at least one synced chunk, so a copy exists on the user's server.

## The Problem

*   **A deleted note leaves its audio behind.** `TranscriptRepository.delete` removes the note, its versions and its labels, and nothing else. The recording folder and the meeting record stay.
*   **Delete all keeps every recording.** `TranscriptRepository.clear` clears notes, labels and versions, and runs its clear listeners: `MeetingStore.wipe` (registered in `MeetingStore.get`) and the usage log. No listener touches `VoiceRecordingStore`.
*   **Library delete works differently.** The Library dialog (`VoiceLibraryScreen.kt`, "Delete saved recording?") deletes audio only, and offers "Delete everywhere", which queues a server delete through `VoiceDeletionQueue`.
*   **The policy says something else.** `PRIVACY.md` says "Deleting history removes saved notes" and "Open a note and delete it to remove a single" note, with no word about audio.

The harm: a user who deletes a private note reasonably believes the recording of their voice is gone. It is not, and it stays until they find it in Library or uninstall the app. The owner's own phone has such leftovers.

## Goals

1.  **Deleting a note removes everything about it on this phone:** words, versions, labels, meeting record and audio.
2.  **"Delete all history" removes all notes, all meeting records and every recording in `voice-library`.** It keeps today's optional "also delete Google backups" choice.
3.  **The server copy is removed only when the user ticks "Also delete from my server"** in the same dialog. That choice appears only for a synced take.
4.  **Leftover audio from earlier deletes is shown once,** with Delete all and Keep. Nothing is deleted without the user's say.
5.  **Delete never races with running work.** A take that is recording or transcribing cannot be deleted, and the screen says why.
6.  **`PRIVACY.md` says exactly what each delete removes,** in the same PR as the behaviour.

## Non-Goals

*   **No undo window and no swipe to delete.** Delete is a dialog that acts at once (owner decision, 2026-11-21). Swipe actions belong to [record-bar-and-motion.md](record-bar-and-motion.md).
*   **No change to storage or backup formats,** and no change to frozen names: `kural-voice-v1`, `kural-voice-archive-v1`, `KURALBK1`, `kural-backup`, `KURAL1`, `kural-library-v1`, `BFLOW1`. <!-- brand-legacy -->
*   **No list of orphaned copies on the server.** See Future Improvements.
*   **No change to the private take cache, generated speech or voice jobs.** They are separate store folders (`cacheDir/private-voice-*`, `generated-speech`, `voice-jobs`) and keep their own handling.
*   **No change to exports or files the user already shared.**

## User Journeys

### Journey 1: Delete one note

*   **Given:** a note with audio and a meeting record, made yesterday.
*   **When:** the user opens it and taps Delete.
*   **Then:**
    *   A dialog reads "Delete this note? This removes its words and its audio from this phone." with "Delete" and "Keep note".
    *   After Delete, the note, its versions, its labels, its meeting record and its recording folder are gone.
    *   Weekly totals drop by that note's words.

### Journey 2: Delete a synced note from the server too

*   **Given:** a note whose recording was synced to the user's server.
*   **When:** they tap Delete.
*   **Then:**
    *   The dialog also shows a checkbox "Also delete from my server", off by default.
    *   With it ticked, the server delete is queued through `VoiceDeletionQueue.enqueue`, then the phone copies are removed.
    *   If the server is not paired any more, or is a different server, the dialog says "Pair with this recording's server first to delete its copy there" and the phone delete still runs.
    *   Under On this phone only, the screen says the server delete waits until server access is allowed, as `VoiceDeletionQueue.drain` already does.
    *   Deleting from the server also removes voice profiles that use this recording as a reference. The dialog keeps today's warning.

### Journey 3: Clear leftovers from before the update

*   **Given:** the user deleted notes in an older version, so their audio is still on the phone.
*   **When:** they open Settings, Your data, after updating.
*   **Then:**
    *   A row reads "3 recordings left from deleted notes" with "Delete them" and "Keep".
    *   Keep hides the row until a new leftover appears. Delete them removes those recording folders only.

### Journey 4: Try to delete a take that is still running

*   **Given:** a take is transcribing.
*   **When:** the user opens Delete all history.
*   **Then:** the dialog says "Stop or finish the current recording first" and deletes nothing.

## Technical Plan

```text
  note detail Delete ──┐                   ┌── Settings, Your data, Delete all history
                       v                   v
                 +---------------------------------+
                 | NoteDeletion (app layer, new)    |
                 | delete(noteId, alsoServer)      |
                 | deleteAll(alsoGoogle)           |
                 | leftovers() / deleteLeftovers() |
                 +---+-----------+-----------+-----+
                     |           |           |
          writes ───>|           |           |
                     v           v           v
            VoiceRecordingStore  MeetingStore  TranscriptRepository
            (voice-library)      (by note id)  (notes, versions, labels)
                     |
                     +──> VoiceDeletionQueue.enqueue (only when alsoServer)
```

### Part 1: `NoteDeletion`, the one delete path

**Today:** three screens call three different store functions.

**Change:** a new object `NoteDeletion` in `NoteDeletion.kt` sits above the stores. Screens call it; no store calls it. Reason: the listener pattern (`addClearListener`) only works for stores that have registered, and `MeetingStore` registers lazily inside `MeetingStore.get`, so a process that never opened a meeting would skip the cascade. Calling each store directly removes that gap.

**Rules:**
*   `delete(c, noteId, alsoServer)`:
    1.  Refuse when the note's take is busy: the studio phase is in `ACTIVE_PHASES` for that session, or the recording status is in `BUSY_STATES`. These are the same checks that already guard Transcribe again in `HistoryScreen.kt`.
    2.  Read the note's `recordingId`.
    3.  If `alsoServer` and the recording is synced, call `VoiceDeletionQueue.enqueue(c, record)`. If it throws, stop and report it; nothing has been deleted yet.
    4.  Delete the audio first: remove the recording folder only when no other note still names it (see Part 2).
    5.  Then `MeetingStore.get(c).delete(noteId)`.
    6.  Then `TranscriptRepository.delete(noteId)`.
    7.  Schedule `VoiceSyncWorker` when a server delete was queued.

    The order puts the note last on purpose. If the app dies part way, the note is still visible, so the user sees it and can delete it again. The reverse order would leave hidden audio, which is the bug this design removes.
*   `deleteAll(c, alsoGoogle)`:
    1.  Refuse while any take is recording or transcribing.
    2.  Delete every folder in `VoiceRecordingStore.get(c)` through a new `clearAll()`, which works only on its own root, so the private take cache and other folders are never touched.
    3.  Call `MeetingStore.get(c).wipe()` explicitly, then `TranscriptRepository.clear()`, which still runs its listeners.
    4.  Keep today's Google backup choice and its call to `deleteBackupsAndWait`.
    5.  Server copies are untouched; the dialog says so.

**Guard test:** `NoteDeletionTest` covers every row of the table below, the refusal while busy, and the order (a fault injected after the audio delete leaves the note in place).

| Action | Note, versions, labels | Meeting record | Audio on this phone | Copy on your server |
|---|---|---|---|---|
| Delete one note | removed | removed | removed, unless another note names it | untouched |
| Delete one note with "Also delete from my server" | removed | removed | removed, unless another note names it | queued for delete; waits under On this phone only |
| Delete all history | all removed | all removed | all of `voice-library` removed | untouched |
| Delete leftovers | not touched | not touched | the listed leftover folders removed | untouched |

### Part 2: Shared audio is counted, not owned

**Today:** after a restore conflict, a copied note gets the id `restore-<digest>` but keeps its `recordingId` (`TranscriptRepository` restore path), so two notes can name one recording.

**Change:** before removing a recording, `NoteDeletion` reads `TranscriptRepository.all()` and keeps the audio while any other note names it. There is no owner, no prompt and no extra label.

**Rules:** the note payload is encrypted and `recordingId` lives inside it, so the check decrypts the note list. That is acceptable for a user action that runs at most a few times a day.

**Guard test:** two notes naming one recording: deleting the first keeps the folder, deleting the second removes it.

### Part 3: The delete dialog

**Today:** the note detail dialog in `HistoryScreen.kt` reads "Delete this note?" with "Delete note" and "Keep note". The Library dialog offers phone only or "Delete everywhere".

**Change:**
*   The note detail dialog text becomes "This removes its words and its audio from this phone. It does not remove copies you already shared or exported."
*   For a synced take it adds the checkbox "Also delete from my server" and, under it, today's voice profile warning.
*   The Library dialog keeps its two choices until [notes-list.md](notes-list.md) removes the Library screen, and its text drops "Transcript history is managed separately".
*   The Delete all history dialog adds "This also removes all audio saved on this phone."

**Guard test:** a Robolectric test shows the checkbox only when the recording has a `serverUrl` and synced chunks.

### Part 4: Leftovers from earlier deletes

**Today:** every note deleted before this release left its recording folder behind.

**Change:** `NoteDeletion.leftovers(c)` lists recordings in `voice-library` whose id no note names and whose status is `complete` (transcribed, so a note existed once). Settings, Your data shows one row with the count, "Delete them" and "Keep". Keep stores the current set of ids in a plain preference (`leftover_audio_kept`) and hides the row until a leftover appears that is not in that set.

**Rules:** recordings with status `saved` are not leftovers. They are takes that were never transcribed (a failed or stopped transcription, or a restore), and the user still wants them; [notes-list.md](notes-list.md) shows them as rows.

**Guard test:** a fixture with one `complete` orphan, one `saved` orphan and one linked recording lists exactly the first.

### Part 5: Sync meets a deleted recording

**Today:** `VoiceSyncWorker` snapshots `store.entries()` and calls `client.sync` per id inside one try block. A folder removed between the snapshot and the call throws and ends the whole run with a retry.

**Change:** a missing folder for one id is skipped and the loop continues.

**Guard test:** a sync run with one id deleted after the snapshot syncs the rest and returns success.

### Privacy truth table

| Setting | Delete one note | Delete all history |
|---|---|---|
| On this phone only | Phone copies removed at once. A queued server delete waits and the screen says so (`VoiceDeletionQueue.drain` returns early while `PhoneOnly.isOn`). | Phone copies removed at once. |
| Private take | Not applicable: a private take is never saved, and its audio lives in a throwaway cache folder (`StudioAudio`, `retain=false`). | Never touches that cache. |
| Save notes in history off | Not applicable to new takes (no note is saved). Older notes delete as above. | Same as above. |

## Risks and Mitigations

| Risk | Likelihood | Impact | Mitigation | Guard |
|---|---|---|---|---|
| A crash part way leaves pieces | Low | Low | Audio, then meeting, then note, so a visible note remains to delete again | Fault injection case in `NoteDeletionTest` |
| A user expects undo | Medium | Medium | The dialog says plainly what is removed; Keep note is the default focus | On phone TalkBack check of the dialog |
| Shared audio removed too early | Low | High | Reference count over all notes | Shared recording case |
| Server copies remain after Delete all | Certain | Low | The dialog and `PRIVACY.md` say so; per note server delete stays available | Dialog text test |
| `VoiceDeletionQueue.enqueue` throws for an unpaired server | Medium | Low | Stop before any phone delete and say why | Unpaired server case |
| Leftover pass shows real takes | Low | Medium | Only `complete` orphans count | Leftover fixture test |

## Alternatives Considered

### Alternative A: Swipe to delete with an undo window

*   **What it is:** the row leaves at once and the real delete runs after a few seconds unless the user taps Undo.
*   **Pros:** forgiving; common in mail and note apps.
*   **Cons:** the delete must survive a process kill, so it needs a lasting pending list, a startup sweep, and a filter in every reader (Notes, Home, This week, Insights, the widget, search, backup). Each reader that forgets the filter shows deleted data.
*   **Reason for rejection:** Rejected by author (owner decision, 2026-11-21, replacing the earlier "delete both, with undo"). A dialog that acts at once removes the pending state entirely.

### Alternative B: A "Recently deleted" area

*   **What it is:** deleted notes sit in a bin for some days before removal.
*   **Pros:** recovers mistakes days later.
*   **Cons:** keeps private voice data on the phone after the user asked for it to go.
*   **Reason for rejection:** Rejected by author. It works against the privacy goal.

### Alternative C: Delete listeners registered by each store

*   **What it is:** extend `addClearListener` with a delete listener that `MeetingStore` and `VoiceRecordingStore` register.
*   **Pros:** the repository needs no knowledge of the other stores.
*   **Cons:** stores register lazily; a process that never created `MeetingStore` would skip the meeting delete.
*   **Reason for rejection:** Rejected by author. `NoteDeletion` above the stores gives the same separation without the gap.

### Alternative D: Keep today's behaviour and only fix the policy text

*   **Reason for rejection:** Rejected by author. It leaves voice recordings behind after a delete, which is the harm this design exists to remove.

## Testing

*   **`NoteDeletionTest` (new):** each row of the delete table; refusal while busy (studio phase `RECORDING` or `PROCESSING`, recording status `recording` or `restoring`); fault after the audio step leaves the note; the shared recording case; `deleteAll` leaves `cacheDir/private-voice-*`, `generated-speech` and `voice-jobs` folders untouched (count of files before equals after).
*   **`VoiceRecordingsTest` (modify):** `clearAll()` removes every folder under its root and nothing outside it.
*   **Sync test (new case in an existing sync test, or `VoiceSyncWorkerTest`):** one id deleted after the snapshot; the run returns success and syncs the others.
*   **Dialog test (new `NoteDeleteDialogTest`):** the server checkbox appears only for a synced take; the busy refusal text appears for a running take.
*   **Mutation proofs in the PR body:** remove the reference count check and show the shared recording case fails; swap the delete order and show the fault case fails.
*   **On the phone (owner's S26):** delete a note with audio and confirm with `adb shell run-as` that its `voice-library/<id>` folder is gone; delete a synced note with the box ticked and confirm the server copy is gone after the next sync.

## Future Improvements

*   **"Copies on your server":** a GPU server screen section listing server copies whose phone note is gone, with Delete. It needs a server listing call and is out of scope here.
*   **Swipe to delete** that opens this same dialog, in [record-bar-and-motion.md](record-bar-and-motion.md).

--------------------------------------------------------------------------------

## Detailed Implementation Plan

Two PRs. Each passes the full AGENTS.md gate before push:

```sh
./gradlew :app:testOssDebugUnitTest :app:testPlayDebugUnitTest \
  :app:lintOssDebug :app:lintPlayDebug :app:assembleOssDebug :app:assemblePlayDebug --console=plain
scripts/check-brand.sh
python3 -I scripts/check_test_seams.py
python3 -I scripts/check_locales.py
python3 -I scripts/render_privacy.py --check
./gradlew :app:printFlavorClasspaths -q --console=plain | python3 -I scripts/check_flavor_classpath.py
```

Both PRs need an independent security review, with every Medium or higher fixed before merge. Each PR body carries its mutation proofs.

**CHANGELOG template** (one line per user-visible PR, under `## Unreleased`): `* <New|Changed|Fixed>: <what the user now sees, one plain sentence>.`

### PR 1: `fix: deleting a note also deletes its audio and meeting record`

1.  **`app/src/main/kotlin/dev/sudharsana/babbleflow/NoteDeletion.kt` (Create):** the `NoteDeletion` object with `delete`, `deleteAll` and a `DeleteRefusal` result (`Busy`, `ServerNotPaired`). Pure orchestration over the three stores and `VoiceDeletionQueue`.
2.  **`app/src/main/kotlin/dev/sudharsana/babbleflow/VoiceRecordings.kt` (Modify):** add `@Synchronized fun clearAll()` on `VoiceRecordingStore`, deleting each child folder of `root` and bumping `changes` once.
3.  **`app/src/main/kotlin/dev/sudharsana/babbleflow/TranscriptHistory.kt` (Modify):** add `suspend fun notesNaming(recordingId: String): List<String>` on `TranscriptRepository`, reading `all()` under the existing lock. `delete` and `clear` keep their signatures.
4.  **`app/src/main/kotlin/dev/sudharsana/babbleflow/HistoryScreen.kt` (Modify):** the note detail Delete calls `NoteDeletion.delete`; new dialog text and the server checkbox; refusal text.
5.  **`app/src/main/kotlin/dev/sudharsana/babbleflow/HistorySettingsScreen.kt` (Modify):** Delete all history calls `NoteDeletion.deleteAll`; dialog adds the audio sentence; busy refusal. Correct the `LearnMoreSettings` text that says "No audio recordings are saved", which is false.
6.  **`app/src/main/kotlin/dev/sudharsana/babbleflow/VoiceLibraryScreen.kt` (Modify):** dialog text only, as in Part 3.
7.  **`app/src/main/kotlin/dev/sudharsana/babbleflow/VoiceSyncWorker.kt` (Modify):** skip a missing folder per id and continue.
8.  **`app/src/main/res/values/strings.xml` and the 8 `values-*/strings.xml` (Modify):** the new dialog strings, keys `delete_note_body`, `delete_note_also_server`, `delete_note_busy`, `delete_all_includes_audio`, `delete_server_not_paired`, in all 9 locales.
9.  **`PRIVACY.md` (Modify) and `docs/privacy.html` (regenerate with `python3 -I scripts/render_privacy.py`):** the "Deleting history removes saved notes" sentence under the Private session item, the "Server recording library" item, the "No new log" item that says failed takes stay in Library, and the "Notes and history" and "A recording on your server" items under deleting your data. Each says what is removed on the phone and that the server copy goes only on request. Search the file for "Library" and "delete" and update every match this PR makes false.
10. **Tests:** `NoteDeletionTest` (Create), `NoteDeleteDialogTest` (Create), `VoiceRecordingsTest` (Modify), a sync worker case (Create or Modify), `TranscriptHistoryTest` (Modify, `notesNaming`).
11. **`CHANGELOG.md` (Modify):** `* Fixed: deleting a note now also deletes its audio and meeting details from this phone. Delete all history removes all saved audio too.`

### PR 2: `fix: show and clear audio left by earlier deletes`

1.  **`app/src/main/kotlin/dev/sudharsana/babbleflow/NoteDeletion.kt` (Modify):** `leftovers(c)` and `deleteLeftovers(c, ids)`, with the `leftover_audio_kept` preference. That preference is excluded from backups the same way other device-only preferences are (check the backup key list in `BackupArchive.kt` and add it to the exclusions if needed).
2.  **`app/src/main/kotlin/dev/sudharsana/babbleflow/HistorySettingsScreen.kt` (Modify):** the leftovers row with "Delete them" and "Keep", shown only when the list is not empty.
3.  **`app/src/main/res/values/plurals.xml` and the 8 locale `plurals.xml` (Modify):** `leftover_recordings` ("%d recording left from deleted notes" and its other forms).
4.  **`PRIVACY.md` and `docs/privacy.html` (Modify, regenerate):** one sentence under deleting your data about the leftovers row.
5.  **Tests:** `NoteDeletionTest` (Modify, leftover fixture), `HistorySettingsLeftoversTest` (Create: the row shows the right count, Keep hides it, a new leftover shows it again).
6.  **`CHANGELOG.md` (Modify):** `* New: Settings, Your data shows audio left behind by notes you deleted before, so you can delete it.`

--------------------------------------------------------------------------------

## Additional Resources

*   [Navigation redesign umbrella](navigation-redesign.md) and the [brief with the owner's decisions](navigation-redesign/brief.md)
*   `PRIVACY.md`, `AGENTS.md` (invariant 6 and the security review rule)

*Drafted with EGM*
