# The record button, a shorter bar, and motion

*   **Author:** Sudharsana
*   **Status:** Shipped in 0.31.0
*   **Superseded in part:** The bottom bar waveform and the motion rule are superseded in part by [finished-look.md](finished-look.md).
*   **Date:** 2026-11-21
*   **Part of:** [Navigation redesign](navigation-redesign.md), design 4 of 4. It ships last.
*   **Depends on:** [notes-list.md](notes-list.md) PR 4 (the four slot bar and the Notes list) and [settings-and-routing.md](settings-and-routing.md) PR 3 (the `BarItem` in the routing table).

--------------------------------------------------------------------------------

## Overview

The two mic buttons in BabbleScribe behave differently on a short press. The voice keyboard mic locks recording on after a short press; the bottom bar mic stops as soon as the finger lifts. This design makes the bar's record button use the keyboard's own gesture code, so both mics work the same way. It then moves the bar to Material's shorter navigation bar with one large record button, and adds a small amount of motion that respects the phone's reduce motion setting. Colours, fonts and the logo stay exactly as they are.

## Terms

*   **Take:** one recording session, from the first touch to stop.
*   **Locked take:** a take that keeps recording after the finger lifts, until the user taps Stop or the button again.
*   **Recorder:** the screen at route `studio`.
*   **`MicGesture`:** the voice keyboard's gesture state machine in `VoiceKeyboardPolicy.kt`. `MicGesture.HOLD_MS` is 350 ms.
*   **Reduce motion:** Android's "Remove animations" setting, read by the existing `rememberReducedMotion()` in `ui/MicOrb.kt`.

## The Problem

*   **Opposite behaviour on a short press.** The bar's `HoldToRecordButton` (`QuickRecord.kt`) starts a take on touch and stops it on release, however short the touch. `MicGesture` locks the take after a release under 350 ms and stops it after a longer hold. A user who learns one mic is surprised by the other.
*   **A crowded bar.** The bar is a `NavigationBar` whose height is measured from five labels in `QuickRecord.kt`. After [notes-list.md](notes-list.md) it has four slots, with the mic as one small slot among them.
*   **Motion is fixed at a short fade.** `docs/UI-THEME.md`, section Motion, allows only a 180 ms page fade and rise and forbids repeating decoration.

## Goals

1.  **One gesture rule for both mics.** The bar's record button uses `MicGesture` unchanged:
    *   a release under 350 ms locks the take and stays on the current screen;
    *   a longer hold stops on release, transcribes, polishes as set and copies;
    *   touching a locked take stops it.
2.  **An accidental tap is easy to undo.** A locked take shows a Discard button with a confirmation. A take locked by a quick tap that hears no speech for 15 seconds stops on its own.
3.  **TalkBack users get named actions** for every gesture.
4.  **A shorter bar** with Home, Notes, a large Record button, and Settings.
5.  **Motion only where it explains a change:** the bar's selected item, the record button's state, Notes rows added or removed, and swipe to pin. With reduce motion on, everything snaps, and nothing is shown only through motion.

## Non-Goals

*   **No change to the voice keyboard's behaviour.**
*   **No quick tap that opens the Recorder.** That option was weighed and not chosen (Alternative B).
*   **No material3 1.5 upgrade.** Everything here exists in the current material3 1.4.0 (`ShortNavigationBar`, `SwipeToDismissBox`) and Compose foundation (`animateItem`). The upgrade is a separate audited PR no earlier than 2026-12-02.
*   **No morphing button shape.** It needs `MaterialShapes`, still experimental in 1.5.
*   **No swipe to delete in this round.** It is deferred; when it comes it opens the same dialog as [notes-delete-rule.md](notes-delete-rule.md).
*   **No note opening out of its list row.** Note detail is a dialog window, which shared motion cannot cross.
*   **No change to colours, theme tokens, fonts or the logo.**

## User Journeys

### Journey 1: Dictate a quick message

*   **Given:** the app is open on Home.
*   **When:** the user holds the record button, speaks, and lets go after two seconds.
*   **Then:** recording started at the touch; on release the words are transcribed, polished as set and copied; the note is saved if Save notes in history is on.

### Journey 2: Record a longer note hands free

*   **Given:** the app is open on Notes.
*   **When:** the user taps the record button quickly and starts talking.
*   **Then:** recording began at the touch and keeps going after the finger lifts. The panel above the bar reads "Recording locked · tap Stop to finish", with Pause, Stop and Discard. Tapping Stop (or the button) transcribes and copies, as a swipe up lock does today.

### Journey 3: Undo an accidental tap

*   **Given:** the user brushes the button by mistake.
*   **When:** they notice the locked panel.
*   **Then:** Discard asks "Discard this recording? The audio is deleted." with Discard and Keep recording. If they do not notice and stay silent, the take stops on its own after 15 seconds of no speech and ends like any silent take does today: "No speech was heard."

### Journey 4: Start a meeting

*   **Given:** the user wants to record a meeting.
*   **When:** they tap "Record a meeting" on Home, or the same button on an idle Recorder, or use the record button's TalkBack action "Record a meeting".
*   **Then:** each opens the Meeting screen, where the meeting starts. Nothing starts a meeting from the bar directly.

### Journey 5: Use the button with TalkBack

*   **Given:** TalkBack is on.
*   **When:** the user double taps the record button.
*   **Then:** the take starts and locks (`MicGesture.click`), and TalkBack announces "Recording locked". Double tapping again stops it. The actions menu offers "Dictate and copy", "Record a meeting", and while recording "Pause", "Stop" and "Discard".

## Technical Plan

### Part 1: The bar uses `MicGesture`

**Today:** `HoldToRecordButton` keeps its own `HoldGesture` (position, active, locked, discarded): touch starts, release stops, a 72 dp swipe up locks, a 96 dp swipe left discards, a TalkBack click starts and locks, Space or Enter press starts and release stops.

**Change:** `HoldToRecordButton` holds one `MicGesture` and maps its commands to the controller:

| Input | `MicGesture` call | Command | Controller action |
|---|---|---|---|
| Finger down | `down(now)` | `START` | `start(copyOnReady = true)` |
| Finger down on a locked take | `down(now)` | `STOP` | `stop()` |
| Finger up under 350 ms | `up(now)` | `LOCK` | `lock()`; stay on screen |
| Finger up after 350 ms | `up(now)` | `STOP` | `stop()`, copy on ready |
| Swipe up 72 dp while holding | not a `MicGesture` input | | `lock()`, as today |
| Swipe left 96 dp while holding | `cancel()` | `CANCEL` | `cancel()`, which discards the audio, as today |
| Touch taken away (system gesture, screen off) | `cancel()` | `CANCEL` | `cancel()`; a locked take is left alone |
| TalkBack click | `click()` | `START` or `STOP` | start and lock, or stop |
| Space or Enter key | unchanged | | press starts, release stops unless locked |

The swipe up lock is kept because it is today's habit and costs nothing: it calls `lock()` and tells `MicGesture` through `reset()` plus its locked state. `VoiceKeyboardSession` keeps its own `MicGesture` and does not change.

**Rules:** a locked take keeps `quickCapture`, so it copies on ready as a swipe up lock does today. Recording never waits for an animation.

**Guard test:** `QuickRecordGestureTest` drives each row of the table with a fake clock and a fake controller.

### Part 2: Discard and the silence stop

**Today:** a locked take shows Pause and Stop; `StudioController.cancel()` already discards a recording take (`AndroidStudioAudio.cancel` sets `discarded` and the capture thread deletes the folder).

**Change:**
*   The locked panel adds Discard, with a confirmation dialog, calling `cancel()`. A meeting is never discarded: `cancel()` already turns into `stop()` for a meeting.
*   A take locked by a quick tap (not by a swipe up, not by TalkBack) stops on its own when the live level stays under the silence floor for 15 seconds. It reuses the level the controller already publishes in `StudioState.level` and the same floor the stop path uses (`pcm.peak < 64`, "No speech was heard"). The take then runs the normal Stop path.

**Rules:** the silence stop runs only in the foreground app; the keyboard and floating mic are unchanged.

**Guard test:** a fake clock with silent levels for 15 s stops the take once; a level above the floor at 14 s resets the timer; a swipe up lock never auto stops.

### Part 3: TalkBack actions and meetings

**Change:** the record button gets custom actions: "Dictate and copy" (start; the next activation stops and copies), "Record a meeting" (navigates to `meeting`), and while recording "Pause", "Stop" and "Discard". Its state description says idle, recording, recording locked, or working. The Recorder gets a "Record a meeting" button when idle, which navigates to `meeting`. Home keeps its existing "Record a meeting" text button with no end date.

**Rules:** only the visible Meeting screen starts a meeting (`StudioController.startMeeting` checks `visible()` through `MeetingGate.refusal`), so no new path can start one from the background.

**Guard test:** the actions exist in each phase; "Record a meeting" navigates and never calls `startMeeting`.

### Part 4: The short bar

**Today:** `NavigationBar` with a height measured from the label list (the `navigationHeight` block in `QuickRecord.kt`).

**Change:** `ShortNavigationBar` (material3 1.4.0) with Home, Notes and Settings as items and the record button drawn as a larger filled button between Notes and Settings. The `navigationHeight` measuring block is removed. The bar shows on the screens the routing table marks `showsBar`.

**Guard test:** `HomeRecordCtaTest` and the layout audit at 360 dp and 150% text show no clipped labels.

### Part 5: Notes in a `LazyColumn`

**Today:** the Notes page lays rows out in a plain `Column` with paging (`PAGE_SIZE` of 50).

**Change:** a `LazyColumn` with stable keys (`NoteRow.key` from [notes-list.md](notes-list.md)), the Pinned heading and day headings as their own items, and grouped cards drawn per item. The paging button goes.

**Guard test:** `NotesScreenshotTest` unchanged visually; a scroll test reaches the last of 500 rows.

### Part 6: Motion

**Today:** `BabbleMotion` (`ui/theme/Motion.kt`) supplies specs; `MicOrb` already animates its corner and scallop shape and reads `rememberReducedMotion()`.

**Change:**
*   **`docs/UI-THEME.md`, section Motion,** is amended first, in its own PR, with the owner's approval in that PR: Expressive springs on the record button; standard motion on the bar and on list rows; everything snaps under reduce motion.
*   **The bar's selected item** uses the built in indicator motion.
*   **The record button's state** reuses `MicOrb`'s shape animation.
*   **Notes rows** use `animateItem` when added or removed.
*   **Swipe to pin** uses `SwipeToDismissBox` from start to end on rows that have a note, with a matching "Pin" or "Unpin" custom action. Rows without a note cannot be pinned and do not swipe.
*   Every animation reads `rememberReducedMotion()`; with it on, specs snap and `animateItem` gets no spec.

**Rules:** every state also has a colour, an icon and text, and state changes are announced.

**Guard test:** `MotionReduceTest`: with reduce motion on, no animation is running one frame after a state change; every swipe has a named action.

## Risks and Mitigations

| Risk | Likelihood | Impact | Mitigation | Guard |
|---|---|---|---|---|
| Users used to hold to talk now get a locked take from a short press | High | Medium | Same rule as the keyboard; clear locked panel; CHANGELOG line | On phone check |
| An accidental tap leaves the mic open | Medium | Medium | Discard button; 15 s silence stop | Silence stop test |
| A gesture loses audio | Low | High | Every touch records; only an explicit swipe left or Discard deletes | `QuickRecordGestureTest` |
| `ShortNavigationBar` needs an opt in annotation | Medium | Low | The PR names the annotation it adds | Lint |
| Motion distracts or breaks with reduce motion | Low | Medium | Theme doc amendment first; snap under reduce motion | `MotionReduceTest` |
| The `LazyColumn` change breaks grouped cards | Medium | Low | Its own PR before motion | Screenshot test |

## Alternatives Considered

### Alternative A: A quick tap opens an idle Recorder

*   **Cons:** recording starts on touch today, so a short tap would clip the first words or throw audio away; the microphone indicator would flash on every tap.
*   **Reason for rejection:** Rejected by author (owner decision: every touch records).

### Alternative B: A quick tap hands the live take to the Recorder

*   **What it is:** a release under 350 ms locks the take and opens the Recorder with it still running.
*   **Cons:** the two mics would still differ (only the bar opens a screen); the handoff must clear `quickCapture` and `copyPending`; the Recorder needs its own Discard.
*   **Reason for rejection:** Rejected by author (owner decision, 2026-11-21: a quick tap locks in place, exactly like the keyboard mic).

### Alternative C: A long press menu on the record button

*   **Cons:** a long press already means dictate; a menu would conflict or delay dictation.
*   **Reason for rejection:** Rejected by author.

### Alternative D: Other bar layouts

*   **The options:** Home, Record, Notes with Settings in a top bar; or no bar, with Notes as Home and the record panel on top.
*   **Cons:** Settings loses its saved tab state; the second option changes the most screens; both depart from the "familiar navigation" promise in `docs/UI-THEME.md`.
*   **Reason for rejection:** Rejected by author (owner decision: Home, Notes, Record, Settings).

### Alternative E: Upgrade to material3 1.5 first

*   **Cons:** nothing here needs 1.5; upgrading first would hold up every PR and bring the `Slider` API change.
*   **Reason for rejection:** Rejected by author (owner decision, 2026-11-21, replacing the earlier "bump now"). The upgrade waits for its own audited PR.

### Alternative F: Swipe to delete with undo

*   **Reason for rejection:** Rejected by author. Delete is a dialog that acts at once ([notes-delete-rule.md](notes-delete-rule.md)).

## Testing

*   **`QuickRecordGestureTest` (new):** every row of the Part 1 table, including 349 ms (locks) and 351 ms (stops).
*   **Silence stop tests (new, in the same file):** stops at 15 s of silence; resets on sound at 14 s; never for a swipe up lock or a TalkBack start.
*   **`HomeRecordCtaTest`, `VoiceKeyboardPolicyTest` (modify):** the bar and keyboard give the same command sequence for the same input times.
*   **`MotionReduceTest` (new):** as in Part 6.
*   **`NotesScreenshotTest`, `WholeAppLayoutAuditTest` (modify).**
*   **Mutation proofs in the PR body:** change `HOLD_MS` in a test copy and show the 349 ms case fails; remove the reduce motion check and show `MotionReduceTest` fails.
*   **On a phone, numbered in `docs/maintainers/device-checks.md`:** quick tap locks; hold copies; Discard deletes the take's folder; 15 s of silence stops; TalkBack double tap and each action; reduce motion on shows no movement; scrolling 500 notes stays smooth.

--------------------------------------------------------------------------------

## Detailed Implementation Plan

Five PRs. Each passes the full AGENTS.md gate (the six commands in `AGENTS.md`, "Build and test") before push. None changes what the app stores or sends; PR 1 changes when audio is deleted (Discard), so it gets an independent security review. Each PR body carries its mutation proofs.

**CHANGELOG template:** `* <New|Changed|Fixed>: <what the user now sees, one plain sentence>.`

### PR 1: `feat: the bar mic works like the keyboard mic`

1.  **`QuickRecord.kt` (Modify):** `HoldToRecordButton` uses `MicGesture`; the Discard button and dialog in the locked panel; the TalkBack actions and state description.
2.  **`StudioViewModel.kt` (Modify):** the silence stop timer on `StudioController`, armed only for a quick tap lock.
3.  **`StudioScreen.kt` (Modify):** "Record a meeting" button when idle.
4.  **Strings (Modify):** Discard, its dialog, the actions, in 9 locales.
5.  **Tests:** `QuickRecordGestureTest` (Create); `HomeRecordCtaTest`, `VoiceKeyboardPolicyTest` (Modify).
6.  **`docs/maintainers/device-checks.md` (Modify):** the numbered on phone checklist for the button.
7.  **`CHANGELOG.md`:** `* Changed: a quick tap on the record button now keeps recording until you tap Stop, like the keyboard mic. Hold it to dictate and copy.`

### PR 2: `feat: a shorter bar with one large record button`

1.  **`QuickRecord.kt` (Modify):** `ShortNavigationBar`; remove the `navigationHeight` block.
2.  **`Routes.kt` (Modify):** confirm each `showsBar` value.
3.  **Tests:** `HomeRecordCtaTest`, `WholeAppLayoutAuditTest`, `HomeScreenshotTest` (Modify).
4.  **`CHANGELOG.md`:** `* Changed: a shorter bottom bar with one large record button.`

### PR 3: `docs: allow motion on the record button, the bar and lists`

1.  **`docs/UI-THEME.md` (Modify):** the Motion section as in Part 6. The owner approves in this PR.
2.  **No CHANGELOG line.**

### PR 4: `refactor: show Notes in a lazy list`

1.  **`HistoryScreen.kt` (Modify):** as in Part 5.
2.  **Tests:** `NotesScreenshotTest` (Modify); a 500 row scroll test (Create).
3.  **No CHANGELOG line.**

### PR 5: `feat: motion on the bar, the record button and Notes, with swipe to pin`

1.  **`QuickRecord.kt`, `HistoryScreen.kt` (Modify):** as in Part 6.
2.  **`ui/theme/Motion.kt` (Modify):** a list spec and a button spring in `BabbleMotion`, both snapping under reduce motion.
3.  **Strings (Modify):** Pin and Unpin action labels, in 9 locales.
4.  **Tests:** `MotionReduceTest` (Create).
5.  **`CHANGELOG.md`:** `* New: swipe a note to pin it. Lists and the record button move gently, and stay still if you turn off animations.`

--------------------------------------------------------------------------------

## Future Improvements

*   **Swipe to delete,** opening the delete dialog.
*   **The morphing record button shape,** once `MaterialShapes` is stable.
*   **A note opening out of its list row,** after note detail becomes a screen.

## Additional Resources

*   [Navigation redesign umbrella](navigation-redesign.md), [brief](navigation-redesign/brief.md)
*   `docs/UI-THEME.md`, `docs/maintainers/device-checks.md`

*Drafted with EGM*
