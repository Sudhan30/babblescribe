# Clear navigation, one Notes list and a Settings chain

* **Author:** Sudharsana
* **Date:** 2026-11-21

## Overview

> **Note (2026-11-21, after review):** this is the brief as written before the design review. Several decisions below were changed by the owner in review: no material3 1.5 upgrade, delete as a dialog with no undo, a quick tap that locks in place, and the cuts listed on the [umbrella page](../navigation-redesign.md). Where this brief and the four designs disagree, the designs win.


BabbleScribe's colours, fonts and look stay exactly as they are (cream and teal, Inter, the speech bubble mark; see `docs/UI-THEME.md`). What changes is how people find things.

**Today's problems:**

* **History and Library both show recordings.** History lists the text notes and Library lists the saved audio, so every take shows up twice under two names. The words "Recordings", "Notes", "History" and "Library" are all used for these two places.
* **An unexplained number.** History shows "All notes | Pinned" tabs followed by a bare number. The number is the count of notes after the tab and search filters. It reads as "Pinned 11", and nothing says what it means.
* **Settings is a maze.** It has 9 sections, 33 rows, 15 sub screens and about 10 dialogs. The same choice can be made from 2 to 5 places. "Speech", "Dictation", "Speech flow", "Connections" and "Providers" overlap, as do "Polishing", "Writing instructions" and "Custom". First run tells people to look in "Settings, Writing", which does not exist.

**The owner's choices (2026-11-21):**

1. **One Notes list.** Each recording appears once, with its audio attached (replay, transcribe again, export). A failed transcription shows as a note that says so. Pinned notes become a labelled group, and the bare number goes away.
2. **One large record button** in the middle of the bar. A tap opens the recorder, a hold dictates, and Record a meeting is just as easy to reach.
3. **Settings reads as a chain:** Speak, then Clean up, then Rewrite, then Where words go. Each step shows its current choice, and everything else sits under More.
4. **Insights becomes a small This week card on Home,** with no other entry points.
5. **A non-technical user never needs Settings.** They can finish setup and dictate without opening it.
6. **Purposeful Material 3 Expressive motion:**
   * a shorter navigation bar
   * a record button that changes shape
   * a note opening out of its list row
   * swipe to pin or delete, with undo
   * lists that move with a light spring

   All of it respects the phone's reduce motion setting.

The map of today's routes and settings, with file and line references as of 2026-11-21, is in [current-ia.md](current-ia.md). The research notes on navigation patterns in popular apps stay outside the repo, because they name other apps.

## Analysis

Seven zero-context reviewers read this concept against the code. The points that matter most:

**It is three projects, not one.**

* **What a note is:** the one list and the This week card.
* **Where choices live:** the Settings chain and setup without Settings.
* **The bar and the motion.**

They touch only where the number of bar slots changes, so each can ship on its own.

**The one list must be a join, not a data move.**

* Notes and recordings are encrypted with their own ids bound in. The recording format is frozen (`kural-voice-v1`), so neither store can absorb the other. <!-- brand-legacy -->
* The list is built when it loads, from both stores. The join key `recordingId` exists, but it points one way only, from note to recording.
* Backups and storage formats do not change.
* Meetings are a third store keyed by note id.

**Delete is the top blocker.**

* Deleting a note today leaves its audio and meeting row behind.
* "Delete all history" never clears recordings.
* Deleting in Library can also delete the server copy.

If the lists are merged without one delete rule, deleted notes come back as audio-only rows, and "Delete all history" refills the list with every saved recording. A delete matrix, `PRIVACY.md` changes and a security review must come before the merge.

**"Failed" is not stored anywhere.**

* A failed take saves its audio with the same status as any other saved recording.
* The only trace of the failure is an English message.
* Rows without a note have several causes: not transcribed yet, restored, a meeting, or a real failure. Each needs its own label.

**The record button has a gesture clash.**

* Recording starts the moment a finger touches the button today, and a long press is already dictation. So "tap opens the recorder" and a long-press menu have no free gesture.
* The reviewers' fix is that **every touch records**:
  * Lifting the finger quickly hands the live take to the recorder, which keeps recording.
  * Holding dictates as today.
  * Record a meeting becomes a choice inside the recorder, plus a TalkBack action.
* This also makes the bar button match the voice keyboard's mic, which already works this way. Today the two mic buttons behave in opposite ways.

**Settings is a status board, not a pipeline editor.**

* **On this phone only** sits at the top, because it limits every step.
* **Speak and Clean up** run on every take.
* **Rewrite** runs only when asked, through voice commands or Shape your thoughts. It is a side branch, not a step every take passes through.
* **Connections** are one shared list, picked from inside each step.
* **One editor per setting:** a test fails if any second screen edits a setting.

**Other work hidden inside the six choices:**

* **Opening a note from its row needs a refactor.** Note detail is a dialog window today, and shared element motion cannot cross windows, so detail would have to become a real screen.
* **Most of the affected text is hardcoded English in Kotlin.** Under the rule that every string ships in all 9 locales, every rename becomes locale work. The strings move into resources first.
* **Material 3 1.5** went stable on 2026-11-18. The repo's two week audit habit makes 2026-12-02 the earliest bump. Everything except the newest shapes can be built on the current 1.4.
* **Every way into the app is a `screen` string,** and an unknown value silently opens Home. A rename can break the widget, tile, notifications, floating mic or keyboard links without any error. One table of destinations, with every old name kept as an alias and a test, prevents that.
* **The merged list could block the recorder.** If it reloads on every 5 second audio write while holding the recording store's lock, the recorder can lose audio without any error. The list must cache and update only the item that changed.
* **The theme doc conflicts with the motion choice.** `docs/UI-THEME.md` fixes motion at a short fade. It needs a deliberate edit before springier motion goes in.

**What can be reused:**

* `MicOrb`, which already changes shape
* `BabbleMotion` and `rememberReducedMotion`
* `settingsSummary`, which already builds "current choice" text
* the existing Pinned group
* the Home This week section
* Transcribe again in note detail

## Goals vs. Non-Goals

* **In-Scope Goals:**
  * One Notes list joining notes, recordings and meetings at load time, with clear row states and one delete rule.
  * Remove the bare count and make Pinned a labelled group.
  * One record button with a gesture model that never drops audio and has full TalkBack actions.
  * Settings as one status board in the chain order, with More for the rest, no second editor for any setting, and a test that enforces it.
  * A This week card on Home in place of the scattered Insights entry points.
  * First run that ends ready to dictate without Settings, checked by a journey test.
  * Purposeful Expressive motion on the current material3 1.4, with one reduce motion switch. Motion is never the only way something is shown.
  * Every changed string in all 9 locales, with locale checks in CI.
  * Every old route name keeps working through one destination table and its test.
* **Out-of-Scope Non-Goals:**
  * Any change to colours, type, logo or theme tokens.
  * Any change to storage or backup formats or frozen names (`kural-voice-v1`, `KURALBK1`, `BFLOW1` and the others). <!-- brand-legacy -->
  * New dependencies without an audit. The material3 1.5 bump is its own audited PR later.
  * New features beyond navigation and settings.
  * Network telemetry.

## Alternatives Weighed

* **Store the merge by moving notes into recordings, or recordings into notes.** Rejected: both ids are bound into the encryption and the recording format is frozen, so this breaks backups.
* **A stub note for every recording.** Rejected: stub text would leak into word counts, KURALBK1 backups and exports. <!-- brand-legacy -->
* **A sidecar file for links, pins and undo markers.** Deferred: it is a fourth store to keep in step. It is only needed if audio-only rows must be pinnable.
* **Keep two screens and only rename them.** Rejected by the owner: it does not fix the duplicate listing.
* **A long press menu on the record button.** Rejected by reviewers: the long press is already dictation.
* **A separate pipeline editor screen.** Deferred: regroup the existing rows into the chain first, and build a new screen only if that falls short.
* **Named presets ("Quick note", "Message", "Meeting") instead of a chain.** Open: this would also fold meetings into the recorder's mode switch.
* **A live path strip on Home and in the recorder (for example "Phone model, Light clean up, Goes to keyboard").** Open: it could shrink Settings further.
* **Bar layouts:**
  * **(a)** keep 4 slots: Home, Notes, Record, Settings
  * **(b)** Home, Record, Notes, with Settings in the top bar
  * **(c)** no bar: Notes is Home, with the record panel on top

  Material asks for at least three destinations. Open for the owner.

## Key Decisions & Staging for Next Steps

**Decided by the owner (2026-11-21):**

* **Look:** colours and theme stay exactly as they are.
* **Notes list:** one list, joined when it loads. Storage and backup formats do not change.
* **Delete:** removes the words and the audio on this phone, with a few seconds to undo. "Delete all history" also deletes all audio. Removing the server copy is a separate, explicit choice and never happens on a swipe. `PRIVACY.md` changes, and a security review is needed.
* **Record button:** every touch records. Recording starts on touch, as today. A quick tap hands the live take to the recorder, which keeps recording. A hold dictates and copies on release. Record a meeting is a choice inside the recorder, plus a TalkBack action. Audio is never thrown away. The button matches the voice keyboard mic.
* **Bottom bar:** Home, Notes, Record, Settings. Library goes away into Notes.
* **Settings steps:** Speech, Polishing, Writing, Typing, with On this phone only above them and More below. Each step shows its current choice. Writing is marked as running only when asked.
* **Library's other sections move to Settings, More:** server sync and restore go under GPU server, the voice archive under Backup, and personal voice under More.
* **Row states:** add an optional reason field to the recording manifest for new recordings: failed, not yet transcribed or restored. Older recordings get their state worked out from existing data. Labels are written out and actionable, and the stored English message is never shown. The field is checked in `VoiceManifest.validate`, kept through archive restore, and stripped from what is sent to the server unless the server changes too.
* **Insights:** a This week card on Home.
* **New users:** no Settings needed. A journey test proves it.
* **Motion:** purposeful, and it respects reduce motion.
* **Opening a note out of its list row:** later, as its own decision and PR.
* **Material 3 1.5:** bump now, with an owner exception to the two week wait. It is its own audited PR before the motion work.

**Proposed defaults for the draft (the owner can override):**

* **Audio-only rows:**
  * They show in Notes and Recent with their state label.
  * They cannot be pinned.
  * They do not count toward This week, which counts words.
* **Meetings** show in Notes with a meeting mark and open the Meeting view.
* **Two notes sharing one recording after a restore:** both show. The note with the original id owns the audio, and deleting either asks before removing the shared audio.
* **Placement:**
  * On this phone only sits at the top of Settings.
  * Languages go under Speech.
  * Snippets, Personal dictionary and Voice commands go under Typing.
  * Speaker labels go under Speech.
  * Save notes goes under More, Your data.
  * Speed up goes under More, Advanced.
  * "Phone and my server only" stays inside Speech, renamed "Only my phone and my server", next to an explanation.
* **The Insights screen** stays, opened only from the This week card.
* **`docs/UI-THEME.md` motion section:** amended in the motion PR, with the owner's approval in that PR.
* **A TalkBack double tap on the record button** starts recording and opens the recorder, the same as a quick tap. A custom action handles dictate and copy.

**Proposed staging (each PR ships alone):**

1. The material3 1.5 bump, audited (owner exception).
2. Move the affected strings into resources.
3. Locale and wording guards in CI.
4. One destination table, with a test for every old route name.
5. Remove the bare count next to Pinned. This is the quick fix.
6. One delete rule across the stores, with `PRIVACY.md` changes and a security review.
7. The `NotesIndex` join (no UI yet), with tests and a 2,000 item speed test.
8. The one Notes list. Library's tab goes, and its sections move.
9. Remove duplicate settings paths.
10. Regroup Settings into the chain plus More.
11. The This week card.
12. A first run journey test, then first run without Settings.
13. The record button on the short navigation bar.
14. The theme doc motion edit, then list motion and swipe with undo.
15. Deferred, each needing its own decision:
    * a note opening from its list row
    * the button that changes shape (once 1.5 is in)
