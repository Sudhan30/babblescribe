# BabbleScribe finished look (Tier 3 modernization)

*   **Author:** Sudhan30
*   **Status:** Shipped in the next release after 0.31.1 (approved by the owner 2026-11-24; all eleven PRs merged, defaults flipped in PR 11)
*   **Date:** 2026-11-24
*   **Brief:** a brief kept outside the repo (owner decisions D1 to D10 recorded there)
*   **Source review:** `docs/PRODUCT-UX-GAPS-0.31.0.md`, Tier 3 items M1 to M5 (called T3.M1 to T3.M5 here, because "M1 to M7" already names the speaker label milestones)

--------------------------------------------------------------------------------

## Overview

BabbleScribe works, but its owner says it does not look finished, and Settings looks the least finished. This design changes how existing screens look and where their controls sit, without changing what the app stores, where it sends anything, or what any action does. It covers Settings first, then the note screen, Home, pickers, the speech, polishing and speaker flows, First Run and Insights, inside the existing palette and fonts in `docs/UI-THEME.md`.

The work ships screen by screen. Each screen family is its own milestone with a before and after screenshot set the owner signs off, and a set of automated checks that fail the build if a screen clips text, shrinks a touch target below 48dp, adds taps to a common task, or leaves English text in a screen that is meant to be in nine languages.

## The Problem

The app grew feature by feature. Every section on every screen uses the same bordered white card, so nothing reads as more or less important. Settings repeats its page title as a section heading, repeats the same teal mic badge three times on one screen, writes paragraph long summaries in single rows, and still has English headings inside screens whose titles are already in the user's language. Choosing a model or re-transcribing can stack up to four pop-ups on top of each other. The note screen is a long vertical form of chips, switches, pickers and buttons under the text. Flows show an ordered fallback chain as flat rows. Empty screens are a line of plain text.

None of this is broken behaviour; the Tier 0 to 2 fixes that were broken have landed (2026-11-23). What is left is presentation, and three things make presentation work risky in this codebase today:

1.  **The theme rules forbid parts of it.** `docs/UI-THEME.md` requires hairline borders on grouped rows (line 46), allows motion in four named places only (line 76), keeps the note screen's action area out of scope (line 90), and `EmptyState` says "plain words, no illustration". The rules must change first, on the owner's approval, or every PR breaks them.
2.  **The checks that should define "finished" cannot fail.** The whole app layout audit writes a report and asserts nothing, skips the five Settings step screens and never runs at the owner's font scale (1.15). There is no app wide 48dp check, no tap counter, and the locale check cannot see English text passed to the app's own components in Kotlin.
3.  **Shared components are used everywhere.** `Section` and `Card` have roughly 74 to 126 call sites in about 40 files. Changing their default look restyles every screen at once, which breaks "Settings first" and invalidates every screenshot test in one step.

The solution is: amend the theme rules, make the checks real, then move one screen family at a time onto quieter components, with the owner signing off each family from screenshots the checks themselves produce.

## Goals

*   **G1. Owner sign off per screen family.** For each family (Settings and its five step screens; the note page; Home; pickers; flows; First Run; Insights), the owner approves a before and after screenshot set covering light and dark, font scale 1.0 and 1.15, portrait and landscape, and one long text language (ru or fr).
*   **G2. No added taps for common tasks.** About 8 named tasks are measured on `main` before any visual change and recorded as ceilings. A journey test fails if any task needs more taps afterwards. Any task that gains a tap (for example Delete moving into an overflow menu) is listed with its before and after count and approved by the owner before the PR merges.
*   **G3. Nothing clipped.** The layout audit fails the build on clipped or cut off text, mid word breaks, or a control pushed off screen, at font scale 1.0, 1.15 and 2.0, in portrait and in a landscape window, on every route this design touches, including the five Settings step screens, the note page and opened sheets. Its allow list may only shrink.
*   **G4. Every touch target at least 48dp.** An app wide check measures every clickable or toggleable element on touched routes and fails below 48dp, with a reviewed allow list that may only shrink.
*   **G5. Every string on a touched screen is in all nine languages.** The wording check is widened to catch English passed to the app's own components (`Section`, `NavRow`, `ListRow`, `AppTopBar` and similar) and must read zero for every file a PR in this design touches.
*   **G6. Behaviour locked.** Stored data, backup content, routing targets, what leaves the phone and what each action does stay the same. Existing tests that pin behaviour keep passing unchanged; only tests that pin layout or wording are updated, deliberately, in the PR that changes them. Dismissing any sheet only closes it: it never confirms, sends or starts work, and a test proves it.
*   **G7. Quieter, consistent grouping.** Secondary content stops being boxed; primary, tappable groups keep their card. Pickers open as bottom sheets, never more than one deep. Delete confirmations, consent screens and the accessibility disclosure stay centred dialogs.
*   **G8. Screen specific finish.** Settings drops repeated headings, uses one line summaries and gives each board row its own icon once; the note screen becomes a normal app page with the text first and actions in one place; Home keeps its record button and uses the slim 48dp privacy pill; flows show their order as numbered connected steps; First Run shows its three choices as distinct cards; Insights leads with a short summary; empty screens get a soft icon; the top bar shows a hairline only when the page is scrolled; the bottom bar shows a real level waveform.

## Non-Goals

*   **No new colours or fonts.** Palette and Inter typography stay exactly as `docs/UI-THEME.md` defines them. A quiet group is made by removing a box, not by adding a fill colour.
*   **No new features.** No audio player on the note screen for recorded notes (a note from Share audio in has a compact one), no meeting export or share, no new note tools, no new settings. Items in the source review that would add a feature are dropped (see Technical Plan, stale claims).
*   **No behaviour or data changes.** No change to what is stored, how it is stored, what is sent, to whom, or when. The Appearance setting keeps storing "System", "Light" or "Dark" exactly, even when its labels are shown in other languages.
*   **No consent or disclosure redesign.** The accessibility disclosure stays a centred dialog. The Transcribe again send step may move into a sheet only with an independent security review and the dismissal test from G6.
*   **No navigation restructure.** The three tab bar, the single record button, the routing table and the Settings step order from the 0.31.0 redesign stay. Turning the note screen from a full screen dialog into the existing `Routes.NOTE` page is the one routing change, decided by the owner (D6).
*   **No speed work and no guided connection setup.** Tier 4 performance items and the guided connection setup have their own designs.
*   **No dependency changes.** The current Compose BOM already provides bottom sheets and menus.

## Open Questions

*   **Q5. The common task tap counts.** *Resolved 2026-11-25 (PR 2).* The task list is fixed in Part 2. The counts on `main`, measured by `CommonTaskTapsTest`, are the ceilings. A count is every tap from the starting screen to the tap that does the task; scrolling and typing are not counted, and a confirmation of a destructive action is. *Approved changes (PR 8, 2026-11-26):* Delete a note goes from 2 taps to 3 (2 to reach the confirmation, was 1), because Delete moves into the More options menu; the Versions list goes from a row on the page to the More options menu (2 taps). Nothing else may rise: Copy, Share and Pin stay 1, and the rewrite tools go from a scroll to 1 tap on Tools.

    | # | Task | Starts on | Taps today |
    |---|---|---|---|
    | 1 | Change the speech model | Settings | 4 (Speech, Speech flow, the step, Save) |
    | 2 | Turn polishing on | Settings | 2 (Polishing, the switch) |
    | 3 | Change the polishing style | Settings | 3 (Polishing, Polishing style, a style) |
    | 4 | Transcribe a note again with another model | Notes | 6 (the note, Transcribe again, the model, the connection, Use this model, Send to {Name}) |
    | 5 | Pin a note | the open note | 1 |
    | 6 | Delete a note | the open note | 2 (1 to reach the confirmation, 1 to confirm) |
    | 7 | Copy a note | the open note | 1 |
    | 8 | Add a speech step to the flow | Settings | 5 (Speech, Speech flow, Add, Next, Add to flow) |

    Part 4c says Delete goes "from one tap to two": that is the count to the confirmation (1 today, 2 with the overflow menu). With the confirmation it is 2 today and 3 after.
*   **Q6. Does a material3 1.4 `ModalBottomSheet` set dialog semantics?** *Resolved 2026-11-25 (PR 2, confirmed again in PR 5): yes.* With a `ModalBottomSheet` open, `onAllNodes(isDialog())` finds one node, the same as with an `AlertDialog`. Tests that find pop-ups with `isDialog()` (`PolishStyleScreenTest`, `TranscribeAgainNoteUiTest`) keep working when their pop-up becomes a sheet, so PR 5 item 40 needs no switch to test tags.
*   **Q7. Does a faked font scale reach content inside sheets and dialogs?** *Resolved 2026-11-25 (PR 2): no.* With `LocalDensity` provided at 2.0 around the content, inline text sees a font scale of 2.0 but text inside a `Dialog`, an `AlertDialog` and a `ModalBottomSheet` sees 1.0: each is its own window and sets its own density. The audit and the sweep therefore use a real `@Config(fontScale = ...)` for every scale, which reaches every window. Existing tests that fake a scale for a pop-up or a full screen dialog (for example the large text case in `TranscribeAgainNoteUiTest`, because the note detail is a `FullScreenDialog`) measure 1.0 for that content; PR 6 and PR 8 move them to a real font scale when they move the note page.

### Decisions recorded (author, 2026-11-24)

*   **Shared cards and sections: opt in, one screen family at a time.** New style options default to today's look; a final cleanup PR flips the default and deletes the old style.
*   **Sheets: a new shared sheet component** on Material's `ModalBottomSheet`, rebuilding the dialog frame's fixes; the four existing raw sheets move onto it.
*   **Note tools: lift their state to the note page first** (no visible change), then a Tools bottom sheet.
*   **Scroll aware top bar: one shared lift state** provided by the app shell and the note page, written by the shared scroll containers, reset on every route change.

## Critical User Journeys (CUJs)

### CUJ 1: Owner reviews Settings

*   **Given**: the Settings milestone PR is open and its CI passed.
*   **When**: the owner opens the before and after page that the review command produced (`docs/screenshots/finished-look/settings/`), covering the board and its five step screens in light and dark, at font scale 1.0 and 1.15, portrait and landscape, in English and one long text language.
*   **Then**: every screen shows no repeated page title as a heading, one line summaries, each board row's icon once, quiet unboxed secondary groups, and no English in the non English set; the owner approves, or marks screens with what still looks unfinished, which become items in the same PR.

### CUJ 2: Change the speech model from a flow

*   **Given**: a speech flow with a cloud step.
*   **When**: the user taps the step and picks a model.
*   **Then**: the step sheet opens as one bottom sheet; picking a connection and then a model happens as pages inside that sheet with an in-sheet back arrow, never as a second sheet on top; the tap count is no higher than the recorded ceiling; swiping the sheet away saves nothing.

### CUJ 3: Re-transcribe a note with consent

*   **Given**: a saved note whose current setup includes a cloud step.
*   **When**: the user taps Transcribe again, chooses a model in the sheet, and taps "Send to {Name}".
*   **Then**: nothing is sent before that tap; dismissing the sheet at any page sends nothing; the send button is reachable at font scale 1.15 and in a short landscape window.

### CUJ 4: Rewrite a note and close the tools

*   **Given**: an open note page.
*   **When**: the user opens Tools, starts Make concise, and closes the sheet before it finishes.
*   **Then**: the rewrite keeps running and its result appears on the same note when reopened; nothing is lost or charged twice.

### CUJ 5: Glance at Home

*   **Given**: Home with recent notes.
*   **When**: the user opens the app.
*   **Then**: "Ready to listen" and the record button own the top; On this phone only is a slim 48dp pill (filled teal only when on); the three status chips and the This week row show a chevron so they read as tappable.

## Technical Plan (Architecture)

The plan has five parts. Part 1 and Part 2 change no pixels and land first. Part 3 adds shared components without changing any screen. Part 4 moves screen families onto them one milestone at a time. Part 5 removes the old paths.

```text
Part 1 Theme rules ──┐
Part 2 Checks ───────┼──> Part 3 Foundation (additive) ──> Part 4 Screen milestones ──> Part 5 Cleanup
                     │                                     4a Settings (owner gate)
                     │                                     4b Pickers to sheets
                     │                                     4c Note page (owner gate)
                     │                                     4d Home and bar (owner gate)
                     │                                     4e Flows, First Run, Insights (owner gate)
```

### Part 1: Theme rules amendment (docs only)

*   **Today**: `docs/UI-THEME.md` forbids unboxed groups (line 46), sheets, a fading or scrolling element (motion allowed in four places only, line 76), and changes to the note action area (line 90); `EmptyState` is "plain words, no illustration".
*   **Change**: one docs PR that quotes each current sentence beside its replacement:
    *   grouping: primary, tappable groups keep the card and hairline; secondary and read only groups are unboxed with a heading;
    *   motion: add the bottom sheet slide (standard Material, off with Remove animations) and the live level waveform, which is classed as data, not decoration; the top bar hairline appears and disappears without animation;
    *   note page: its action area is in scope for this design;
    *   empty states: a 48dp tonal icon medallion above the words is allowed, using existing container colours.
*   The same PR marks the four shipped 0.31.0 designs "Shipped in 0.31.0", adds forward pointers to the parts this design supersedes, and regenerates `docs/screenshots/theme/` from current `main`.
*   **Rule**: no code change before the owner approves this PR.

### Part 2: Make the checks real (tests only)

*   **Layout audit**: `WholeAppLayoutAuditTest` fails on overflow instead of only writing a report; adds the five Settings step routes, the note page and opened sheets; runs at font scale 1.0, 1.15 and 2.0 and in a landscape window; keeps an allow list that may only shrink.
*   **48dp sweep**: a new test walks every clickable or toggleable node on touched routes and fails below 48dp, measured on the control's layout node (Compose widens touch bounds to 48dp by itself, so they cannot fail).
*   **Wording check**: `LanguageNeutralWordingTest` also catches English passed as the first argument to the app's own components (`Section`, `NavRow`, `ListRow`, `SwitchRow`, `AppTopBar`, dialog titles and buttons); ceilings reset to the true counts, and files touched by this design must reach 0.
*   **Tap journeys**: a journey test, modelled on `FirstRunJourneyTest`, counts taps for these common tasks and fails above the recorded ceiling: (1) change the speech model; (2) turn polishing on; (3) change the polishing style; (4) re-transcribe a note with another model; (5) pin a note; (6) delete a note; (7) copy a note; (8) add a speech step to the flow.
*   **Screenshots for review**: one capture helper that draws the activity and then every open window in order (so sheets render over their screen), with a fixed clock, and a documented command that renders `origin/main` and the branch into `artifacts/review/{before,after}/` with a side by side Markdown page. Only the owner review set is committed, under `docs/screenshots/finished-look/<family>/`.
*   **Rule**: every new check is proven able to fail (remove the guard, see the test fail, restore it).
*   **State after PR 2 (2026-11-25)**: the layout audit walks 30 screens and pop-ups (44 views with the scrolled ends) at font scale 1.0, 1.15 and 2.0 and in a 640 by 320 landscape window. Its allow list holds 84 known problems, each with a reason and the milestone that fixes it; almost all are at font scale 2.0 in a 320dp wide window, and one (a cut off line on the speaker flow screen) shows at 1.0. The 48dp sweep finds 15 controls under 48dp (the heatmap day bars, the Casual and Formal chips, a route chip on Recorder and a plus sign in the note), all in its allow list. It measures the whole layout node of the control, because Compose widens the touch bounds of any clickable to 48dp by itself and a sweep on touch bounds could never fail. `LanguageNeutralWordingTest` counts English literals per file (ceilings reset to the true counts on 2026-11-25 and lowered again after PR 4 and PR 5); every file not listed has a ceiling of 0. The audit's language dimension (one long text language) is not in PR 2: the audit reaches inner screens by tapping on their English labels, so it runs in English only until PR 4 moves those labels to resources and adds tags.

*   **State after PR 11 (2026-11-26)**: `Section` defaults to `Quiet` and every card group asks for `Primary` by name; `EmptyState` shows its medallion by default and an error passes `icon = null`; `FlowStepRow` always draws the connector (the `connector` parameter is gone and the foundation test that pinned the old default was rewritten on purpose). No picker still uses the centred dialog frame, so item 66 removed nothing: `ChoiceListDialog`, the model list, the Languages and floating mic size pickers and the step sheet are all `AppSheet` pages. `SheetSourceScanTest` now fails on a raw `ModalBottomSheet` outside `AppSheet.kt` or on a centred dialog that holds picker rows (empty allow list). `LanguageNeutralWordingTest` ceilings for the three flow screens, Insights, the Tools sheet content and the model list are 0; English that other objects produce (Insights labels and the recap card, `TidyRun` and `unsavedDraftMessage` messages) is still owed.

### Part 3: Foundation components (additive, no screen changes)

| Component | File | Today | After | Window |
|---|---|---|---|---|
| Group style | `ui/components/Section.kt` | Every section is a bordered card | `Section(style = Primary \| Quiet)`, default `Primary` (today's look); `Quiet` drops the box, keeps a heading; icon parameter separated from tone; label uppercasing uses the device locale | Any |
| Sheet | new `ui/components/AppSheet.kt` | Four raw `ModalBottomSheet` calls; pickers use centred `DialogFrame` | One sheet component carrying the dialog frame's fixes (keyboard as one inset source, actions visible while the body scrolls, Samsung three button navigation fallback, screenshots allowed), a drag handle, pages with an in-sheet back arrow and `BackHandler`, its own notice host, reduced motion respected | Own window |
| Top bar lift | `ui/components/AppTopBar.kt`, `SettingsRows.kt` | Flat bar always | A `LocalTopBarLift` state provided by the app shell and by the note page; `SettingsColumn` and the Home and Notes lists write it; the bar draws a hairline when lifted; reset on every route change | Activity, note page |
| Empty state | `ui/components/EmptyState.kt` | Plain words | Optional icon and tone parameters, default off; 48dp tonal medallion when set | Any |
| Waveform | `StudioScreen.kt` `Waveform` | Teal, Recorder only | A colour parameter; passes level 0 while paused; reused by the bottom bar | Activity |
| Flow step connector | `FlowScreen.kt` `FlowStepRow` | Step number, no line | Optional decorative connector line behind the leading slot, reusing `SetupStep`'s circle | Activity |

*   **Rule**: every new parameter defaults to today's look, so this part changes no screenshot.
*   **Rule**: dismissing an `AppSheet` only closes it; it never confirms, sends or starts work. A contract test opens each sheet in the app and dismisses it by swipe, scrim and back, and asserts no confirm or run callback fired.

### Part 4: Screen milestones

#### 4a. Settings (owner sign off gate)

*   **Today**: section headings repeat page titles (`SpeechSettingsScreen`, `PolishingSettingsScreen`, `WritingSettingsScreen`); Typing repeats the teal mic badge on three sections; paragraph summaries in `NavRow`; a chooser block duplicated in `MoreSettingsScreen` and `SettingsScreen`; English headings in screens that are otherwise in the user's language; the Appearance value stored as its display label.
*   **Change**: remove headings that repeat the page title; one line summaries (detail moves to the step page); each board row gets its tone medallion once in its leading slot and step page sections become neutral `Quiet` groups; one shared chooser block; every string on these screens into resources in all nine languages; Appearance labels shown in each language while the stored value stays exactly "System", "Light" or "Dark".
*   **Kept as is**: the board's row order, the privacy switch at the top, the `settings-step-*` tags, each route reached exactly once. The last rule is restated in [simple-by-default.md](simple-by-default.md): every expert screen has one standing row, on the Advanced page, and a simple page opens one only from the state it shows.

#### 4b. Pickers to sheets

*   **Change**: `ChoiceListDialog`, `ModelPickerDialog`, the Languages and floating mic size pickers in `PreferenceDialogs`, and `StepSheet` move onto `AppSheet`. The step sheet and the Transcribe again flow become pages inside one sheet driven by their existing `picking` state, instead of up to four stacked pop-ups. Model lists use the sheet's own scroll (no fixed 420dp list inside a scrolling column).
*   **Stays centred**: delete and discard confirmations, consent screens, the accessibility disclosure.
*   **Rule**: the Transcribe again send step gets an independent security review, the dismissal contract test, and a check that "Send to {Name}" is reachable at 1.15 and in a 640 by 320 window; `PRIVACY.md` wording stays literally true.

#### 4c. Note page (owner sign off gate)

*   **Step 1, routing (D6)**: the note detail moves from a `FullScreenDialog` to the existing `Routes.NOTE` page, keeping deep links, Back behaviour, the unsaved changes guard and the fixed Transcribe again action.
*   **Step 2, state lift (no visible change)**: the rewrite tools' preview, busy flag and running job move from inside `TextTools` and `NoteActions` to the note page level, so closing the tools never cancels a running rewrite.
*   **Step 3, layout**: the page shows title and text first, with Save directly under the text and enabled only when there are unsaved edits; a bottom dock holds Copy, Share, Transcribe again and Tools; the top bar holds Pin and a "More options" menu with Versions and Delete.
*   **Tap changes for owner approval**: Copy, Share and Pin stay one tap; Delete goes from one tap to two; Versions from a row to the menu (two taps); rewrite tools from scrolling to one tap on Tools.

#### 4d. Home and bottom bar (owner sign off gate)

*   **Change**: `PhoneOnlyCard` on Home is replaced by the existing 48dp `PhoneOnlyPill` (switch role, spoken state, explanation within one tap, filled teal only when on), with the two size assertions in `PhoneOnlyUiTest` changed in the same PR; the three status chips and the This week row get a trailing chevron; secondary Home sections become `Quiet`; the hero record button stays (it is the only record control on first run). The bottom bar's synthetic bars are replaced by the shared `Waveform` in recording red, level 0 while paused, keeping the compact height rule.

#### 4e. Flows, First Run and Insights (owner sign off gate)

*   **Flows**: Speech, Polishing and Speaker flow steps show the decorative connector between numbered steps and compact status pills; behaviour and fallback order unchanged.
*   **First Run**: the three speech choices become distinct cards with short capability lines checked against `PRIVACY.md` (no competitor names, no dashes).
*   **Insights**: a compact summary of four figures in tabular digits leads the page; sections that repeat the same figure are merged; filters and the grain switch keep today's behaviour.
*   **Empty states**: every `EmptyState` call site that is not an error gets an icon and the screen's tone.

### Part 5: Cleanup

*   Flip the defaults (`Section` style, `EmptyState` icon), delete the old picker dialogs, and add a source scan test that fails if a new raw `ModalBottomSheet` or a centred picker dialog appears outside `AppSheet`.

### Relation to Tier 0 to 2 fixes

All Tier 0 to 2 items this design overlapped have landed and are prerequisites, not part of this work: P0.1 and P0.7 (#308), P0.6 and the 48dp bar buttons (#305), P1.1 truthful Settings status (#314), the switch row and disabled button items (#321), shared component wording in nine languages (#320). Before screenshots are taken from `main` after those merges.

### Stale claims in the source review

| Claim | Current code | Action |
|---|---|---|
| Notes rows repeat a Copy icon | No Copy icon | Dropped |
| Note title wraps as "Trans / cript" | Title is "Note" | Recheck in ru, ja, tr at 2.0 only |
| Note screen needs a compact audio player bar | No player exists; it would be a feature | Dropped for recorded notes. Shared notes (Share audio in) have a compact player so the user can check a misheard name |
| Flow rows use Up and Down icons | Number, drag handle, status, Move up and down in a menu | Rewritten as connectors only |
| Stacked `AlertDialog`s | All are the app's `DialogFrame` | Rewritten as the sheet plan |
| Buttons flush against card borders | Cards pad 16dp and a test enforces it | Dropped |
| A waveform must be built | `Waveform` exists | Reused |

## Alternatives Considered

### Alternative A: A Settings only pass, no new components

*   **Pros**: smallest change; fixes most of what makes Settings look unfinished (repeated headings, repeated badges, paragraph summaries, English headings) in about six files; one owner review.
*   **Cons**: leaves the stacked pickers, the note form, Home and the flat flows untouched, so the rest of the app keeps the look the owner wants gone.
*   **Reason for Rejection**: Rejected by author: the owner chose the full T3.M1 to T3.M5 scope this round (D9). The Settings pass survives as milestone 4a and its first owner gate.

### Alternative B: One global change to the shared card and section look

*   **Pros**: no period with two looks side by side; one decision made from a contact sheet of every screen; fewer PRs.
*   **Cons**: restyles about 40 files at once, breaks "Settings first", updates every screenshot test in one large PR, and offers no per screen way back if one screen looks wrong.
*   **Reason for Rejection**: Rejected by author: opt in options with one screen family per PR were chosen, so each family is reviewed on its own and a cleanup PR removes the old look at the end.

### Alternative C: Quiet groups by a tonal fill colour

*   **Pros**: keeps every group visibly grouped; a familiar Material pattern.
*   **Cons**: in light mode the existing `surfaceContainerLow` is the same colour as today's cards (about 1.03:1 on the paper background), so the fill is invisible; `surfaceContainer` is darker than the page and inverts the current lighter card model; any new neutral is a new colour outside `docs/UI-THEME.md`.
*   **Reason for Rejection**: Rejected by author: secondary groups lose the box instead (D4), which needs no new colour and no change to the palette.

### Alternative D: Sheets as a presentation switch inside the existing dialog frame

*   **Pros**: keeps every hard won fix in `DialogFrame` (keyboard insets, visible actions while scrolling, the Samsung three button navigation fallback) and every caller unchanged.
*   **Cons**: not a real Material bottom sheet: no drag handle physics or swipe down unless the frame grows its own sheet gestures; the four existing raw sheets would stay a different component.
*   **Reason for Rejection**: Rejected by author: a new shared sheet component on Material's `ModalBottomSheet` was chosen, rebuilding the frame's fixes and moving the four existing sheets onto it.

### Alternative E: Deferred real sheets with bottom aligned dialogs in the meantime

*   **Pros**: no new component now; quick visual change.
*   **Cons**: a bottom aligned dialog looks like a sheet but behaves like a dialog, so it would be replaced again later.
*   **Reason for Rejection**: Rejected by author: same decision as Alternative D; building the real sheet once avoids doing the pickers twice.

### Alternative F: Note tools behind a collapsed row on the page

*   **Pros**: nothing leaves the page, so a running rewrite can never be cancelled by closing it; no refactor of the note page's state.
*   **Cons**: the tools still sit under the text when expanded, so the page is calmer only while they are collapsed.
*   **Reason for Rejection**: Rejected by author: the tool state is lifted to the note page first (a no visible change PR) and the tools move into a Tools sheet, which gives the calmest page.

### Alternative G: A scrolled parameter passed by each screen to the top bar

*   **Pros**: explicit and easy to test; a screen without the change simply shows no hairline.
*   **Cons**: about 25 screens using `SettingsColumn` each need a change, and the hairline arrives screen family by screen family.
*   **Reason for Rejection**: Rejected by author: one shared lift state provided by the app shell and the note page, written by the shared scroll containers, was chosen; the route change reset is guarded by a test.

### Alternative H: Keep the note detail as a full screen dialog

*   **Pros**: no routing change; the existing dialog fixes keep working.
*   **Cons**: a sheet opened from it lives in a different window from one opened on a page, and changing the container later would redo the note page layout work.
*   **Reason for Rejection**: Rejected by author: the note detail becomes the existing `Routes.NOTE` page first (D6), before its layout changes.

### Alternative I: Keep the 72dp privacy card on Home, or slim the hero record button too

*   **Pros**: keeping the card leaves a just shipped, tested design alone; slimming the hero would give the most compact top.
*   **Cons**: the card stacks a heavy teal block above "Ready to listen"; the hero button is the only record control on first run, when the bottom bar is hidden.
*   **Reason for Rejection**: Rejected by author: keep the hero button and replace the card with the existing 48dp `PhoneOnlyPill` (D7).

### Alternative J: Most pop-ups become sheets, including consent screens

*   **Pros**: one consistent pop-up style across the app.
*   **Cons**: sheets add swipe, scrim and predictive back dismissal, which is risky on consent and send screens and on the Play accessibility disclosure.
*   **Reason for Rejection**: Rejected by author: pickers only become sheets, at most one deep; confirmations, consent screens and the accessibility disclosure stay centred dialogs (D5).

### Alternative K: Localise only new strings

*   **Pros**: much less wording work (the touched screens hold roughly 38 English literals in Settings and 89 in Home and note files).
*   **Cons**: screens that are meant to look finished keep showing English to users in the other eight languages.
*   **Reason for Rejection**: Rejected by author: every string on each touched screen goes into all nine languages (D8).

### Alternative L: Judge taps by eye from screenshots

*   **Pros**: no new test harness.
*   **Cons**: a layout change that adds taps to a frequent task would not be caught until someone noticed it in use.
*   **Reason for Rejection**: Rejected by author: about 8 common tasks are measured on `main` and asserted as ceilings (D10).

--------------------------------------------------------------------------------

## Non-Functional Requirements

*   **Security and privacy**: no change to what is stored or sent. Sheets add new ways to close a pop-up (swipe, scrim, predictive back), so every sheet is covered by the dismissal contract test. The Transcribe again send step and the note tools state lift get an independent security review. The accessibility disclosure is not touched (AGENTS.md invariant 7). `PRIVACY.md` stays literally true; if a sentence about where a control lives changes ("on Home", "in Settings"), it is edited and `docs/privacy.html` regenerated in the same PR.
*   **Performance**: the shared `Waveform` runs a 20 Hz loop; the bottom bar uses it only while recording, and tests must still reach idle. No new dependency.
*   **Rollout and rollback**: there are no runtime flags. Each milestone ships in a normal release; rollback is a revert plus a new version, because users cannot install a lower `versionCode`. The opt in style parameters let a single screen family be reverted without touching the others until Part 5.
*   **Throughput**: CI runs the Android jobs in parallel on GitHub hosted runners, 22 to 28 minutes cold. PRs are kept to one screen family, and the new audit configurations run only on touched routes, so the suite does not grow past its timeout.

### Additional Resources

*   `docs/PRODUCT-UX-GAPS-0.31.0.md` (Tier 3), `docs/UI-THEME.md`, `AGENTS.md`
*   `docs/designs/navigation-redesign.md`, `settings-and-routing.md`, `record-bar-and-motion.md`, `notes-list.md`
*   a brief kept outside the repo (seven lens brainstorm and owner decisions)

### Future Improvements

*   **Phone evidence**: Robolectric renders are not phone evidence (`UI-THEME.md` line 62); a phone check of each milestone at the owner's font scale on the S26.
*   **Native review of the eight languages**: wording added for these screens should be read by native speakers, starting with ja, zh, ru and tr.

--------------------------------------------------------------------------------

## Detailed Implementation Plan

Paths are relative to the repository root; Kotlin sources live under `app/src/main/kotlin/dev/sudharsana/babbleflow/` (shortened to `K/`) and tests under `app/src/test/kotlin/dev/sudharsana/babbleflow/` (shortened to `T/`). Each numbered group is one PR, in order. No group edits `CHANGELOG.md` directly; user facing lines go to the lead's pending changelog file and land in one docs PR per release.

### Target Files to Create/Modify

#### PR 1: Theme rules amendment (docs only)

1.  `docs/UI-THEME.md` (Modify): quote and replace the grouping rule (line 46), the motion rule (line 76: add the bottom sheet slide and the level waveform as data; the top bar hairline appears without animation), the note action area exclusion (line 90), and allow an empty state medallion. Record the owner's approval and date.
2.  `docs/designs/navigation-redesign.md`, `settings-and-routing.md`, `record-bar-and-motion.md`, `notes-list.md` (Modify): mark "Shipped in 0.31.0"; add a pointer to this design on each part it supersedes (note detail container, Home privacy card, bar waveform).
3.  `docs/screenshots/theme/*.png` (Modify): regenerate from current `main` so the theme doc shows the shipped 3 tab bar and current Settings.
4.  `docs/designs/finished-look.md` (Create): this design, approved.

#### PR 2: Measurement harness (tests only)

5.  `T/WholeAppLayoutAuditTest.kt` (Modify): assert instead of only writing `overflow.json`; add routes `SPEECH`, `POLISHING`, `WRITING`, `TYPING`, `MORE`, the note page and each opened sheet; run at font scale 1.0, 1.15 and 2.0 and in a landscape window; read a checked in allow list that may only shrink.
6.  `T/layout-audit-allowlist.json` (Create): today's known overflows, each with a reason; the test fails if an entry is added.
7.  `T/TouchTargetSweepTest.kt` (Create): for each touched route, walk every node with a click or toggle action and fail if its touch bounds are under 48dp in either dimension; reviewed allow list that may only shrink.
8.  `T/LanguageNeutralWordingTest.kt` (Modify): also match English string literals passed as the first argument to `Section(`, `NavRow(`, `ListRow(`, `SwitchRow(`, `AppTopBar(`, and to dialog title and button parameters; reset per file ceilings to the true counts.
9.  `T/CommonTaskTapsTest.kt` (Create): journey tests for the 8 tasks in Part 2, counting taps from the starting screen to the end state; ceilings are today's counts, written into this design's Q5.
10. `T/ScreenCapture.kt` (Create): shared capture helper that draws the activity and then every open window in order, with a fixed clock, used by the screenshot tests and the review command.
11. `scripts/render_review.sh` (Create): renders `origin/main` and the current branch into `artifacts/review/{before,after}/` and writes a side by side Markdown page; documented in `CONTRIBUTING.md`.
12. `CONTRIBUTING.md` (Modify): document the review command and the rule that only the owner review set is committed under `docs/screenshots/finished-look/<family>/`.
13. One off checks in the same PR, deleted after use: whether `ModalBottomSheet` sets dialog semantics (Q6) and whether a faked font scale reaches windowed content (Q7); results written into this design.

#### PR 3: Foundation components (additive, default to today's look)

14. `K/ui/components/Section.kt` (Modify): add `style: GroupStyle = GroupStyle.Primary` (`Quiet` draws no box and keeps the heading); add an optional `icon` parameter separate from `tone`; uppercase labels with the current locale; give `CardSlice` the card semantics key so the inset test covers it.
15. `K/ui/components/AppSheet.kt` (Create): the shared sheet on `ModalBottomSheet` with a drag handle; keyboard handled as one inset source; actions pinned while the body scrolls; the Samsung three button navigation fallback from `DialogWindow`; screenshots allowed; pages with an in-sheet back arrow and `BackHandler`; its own `NoticeHost`; reduced motion respected; `onDismiss` only closes.
16. `K/ui/components/AppTopBar.kt` (Modify): read `LocalTopBarLift`; draw a hairline (`outlineVariant`) when lifted, no animation.
17. `K/ui/components/TopBarLift.kt` (Create): the `LocalTopBarLift` state holder and a modifier that writes it from a scroll state.
18. `K/ui/components/SettingsRows.kt` (Modify): `SettingsColumn` writes the lift from its scroll state.
19. `K/BabbleFlowApp.kt` (Modify): provide `LocalTopBarLift` at the Scaffold and reset it on every route change.
20. `K/ui/components/EmptyState.kt` (Modify): optional `icon` and `tone`; 48dp tonal medallion when set; title already a heading.
21. `K/StudioScreen.kt` (Modify): `Waveform(color = ...)` parameter; level 0 while paused.
22. `K/FlowScreen.kt` (Modify): `FlowStepRow(connector = false)` optional decorative line behind the leading slot, reusing `SetupStep`'s circle.
23. `K/MeetingViewScreen.kt`, `K/ModelsPolishing.kt`, `K/PolishedInTabs.kt` (Modify): move the four raw `ModalBottomSheet` calls onto `AppSheet` with no visible change beyond the shared frame.
24. `T/AppSheetContractTest.kt` (Create): for every `AppSheet` in the app, dismiss by swipe, scrim and back and assert no confirm, send or run callback fired; advance the clock and assert the sheet is displayed before any screenshot is trusted.
25. `T/TopBarLiftTest.kt` (Create): hairline appears after scrolling and is cleared on a route change.
26. `T/CardInsetTest.kt`, `T/PaletteParityTest.kt` (Modify): cover `CardSlice` and the `Quiet` style; pin the hairline colour.

#### PR 4: Settings milestone (owner sign off gate)

27. `K/SettingsScreen.kt` (Modify): board rows get their tone medallion once in the leading slot; secondary groups `Quiet`; use the shared chooser block.
28. `K/SpeechSettingsScreen.kt`, `K/PolishingSettingsScreen.kt`, `K/WritingSettingsScreen.kt` (Modify): remove section headings that repeat the page title; one line summaries; sections `Quiet`.
29. `K/TypingSettingsScreen.kt` (Modify): one mic icon (on the board row), neutral step sections, one line summaries.
30. `K/MoreSettingsScreen.kt` (Modify): use the shared chooser block; show Appearance labels in each language while mapping them to the fixed stored values "System", "Light", "Dark".
31. `K/ui/components/SettingsChooser.kt` (Create): the chooser block shared by `SettingsScreen` and `MoreSettingsScreen`.
32. `app/src/main/res/values*/strings.xml` (Modify, all 9): every string these screens show, using the `settings_<step>_<thing>` key scheme.
33. `T/SettingsStatusBoardTest.kt`, `T/SettingsScreenshotTest.kt` (Modify): update label and layout pins deliberately; prefer tags over label text; keep the row order, privacy switch position, `settings-step-*` tags and single navigation per route.
34. `T/AppearanceStoredValueTest.kt` (Create): stored values stay exactly "System", "Light", "Dark" in every locale.
35. `docs/screenshots/finished-look/settings/` (Create): the owner review set.

#### PR 5: Pickers to sheets

36. `K/ui/components/EditorialDialog.kt` (Modify): `ChoiceListDialog` and `ModelPickerDialog` render in `AppSheet`; the model list uses the sheet's scroll instead of a fixed 420dp list inside a scrolling column.
37. `K/PreferenceDialogs.kt` (Modify): the Languages and floating mic size pickers render in `AppSheet`; confirmations stay `QuietDialog`.
38. `K/StepSheet.kt` (Modify): connection then model as pages inside one sheet.
39. `K/TranscribeAgainSheet.kt` (Modify): render its `picking` states as pages in one `AppSheet`; "Send to {Name}" stays the only send action; independent security review.
40. `T/TranscribeAgainNoteUiTest.kt`, `T/PolishStyleScreenTest.kt` (Modify): switch from `isDialog()` to tags if Q6 says sheets lack dialog semantics; add the send reachable check at 1.15 and 640 by 320.
41. `PRIVACY.md`, `docs/privacy.html` (Modify only if a sentence about where a control lives changes; regenerate with `scripts/render_privacy.py`).

#### PR 6: Note page routing (D6)

42. `K/BabbleFlowApp.kt` (Modify): the `Routes.NOTE` destination renders the note page directly instead of opening `HistoryScreen` with a dialog.
43. `K/HistoryScreen.kt` (Modify): extract `TranscriptDetail` into a page composable used by `Routes.NOTE`; opening a note from the list navigates to `Routes.NOTE`; keep the unsaved changes guard on Back and the fixed Transcribe again action.
44. `K/NotePage.kt` (Create): the note page host (top bar, lift provider, content), so `HistoryScreen.kt` shrinks.
45. `T/OpenNoteFromHomeTest.kt`, `T/NoteUnsavedGuardTest.kt`, `T/NoteEditorRecreateTest.kt` (Modify): navigate to the page instead of a dialog; behaviour assertions unchanged.

#### PR 7: Note tools state lift (no visible change)

46. `K/NoteToolsState.kt` (Create): holds preview, busy flag and the running job for the rewrite tools, scoped to the note page and keyed by note id.
47. `K/TextTools.kt`, `K/NoteActions.kt` (Modify): read and write `NoteToolsState` instead of local `remember` and `rememberCoroutineScope`.
48. `T/NoteToolsStateTest.kt` (Create): a running rewrite survives the tools leaving composition and its result lands on the same note; independent security review (paid cloud calls).

#### PR 8: Note page layout (owner sign off gate)

49. `K/NotePage.kt`, `K/HistoryScreen.kt` (Modify): title and text first; Save under the text, enabled only with unsaved edits; bottom dock with Copy, Share, Transcribe again, Tools; top bar Pin and "More options" (Versions, Delete).
50. `K/NoteToolsSheet.kt` (Create): the Tools sheet on `AppSheet` hosting `TextTools` and `NoteActions`.
51. `app/src/main/res/values*/strings.xml` (Modify, all 9): "Tools", "More options" and every string on the note page.
52. `T/CommonTaskTapsTest.kt` (Modify): record the approved tap changes (Delete 1 to 2, Versions row to menu).
53. `docs/screenshots/finished-look/note/` (Create): the owner review set.

#### PR 9: Home and bottom bar (owner sign off gate)

54. `K/HomeScreen.kt` (Modify): `PhoneOnlyPill` replaces `PhoneOnlyCard`; chevrons on the three chips and the This week row; secondary sections `Quiet`; hero record button kept.
55. `K/PhoneOnlyUi.kt` (Modify only if the pill needs Home spacing; switch role, spoken state and one tap explanation kept).
56. `K/QuickRecord.kt` (Modify): replace the synthetic bars with `Waveform(color = recording red)`; level 0 while paused; compact height rule kept.
57. `T/PhoneOnlyUiTest.kt`, `T/HomeRecordCtaTest.kt`, `T/CompactBarCueTest.kt`, `T/HomeScreenshotTest.kt` (Modify): change the two 72dp assertions with the owner's recorded choice; prove the bar tests still idle.
58. `docs/screenshots/finished-look/home/` (Create): the owner review set.

#### PR 10: Flows, First Run, Insights, empty states (owner sign off gate)

59. `K/FlowScreen.kt`, `K/PolishFlowScreen.kt`, `K/SpeakerFlowScreen.kt` (Modify): turn on step connectors and compact status pills.
60. `K/FirstRun.kt` (Modify): three distinct choice cards with short capability lines checked against `PRIVACY.md`.
61. `K/InsightsScreen.kt` (Modify): a four figure summary in tabular digits at the top; merge sections that repeat a figure.
62. Every non error `EmptyState` call site (Modify): pass an icon and the screen's tone.
63. `app/src/main/res/values*/strings.xml` (Modify, all 9) and `T/InsightsScreenshotTest.kt` (Modify).
64. `docs/screenshots/finished-look/flows-firstrun-insights/` (Create): the owner review set.

#### PR 11: Cleanup

65. `K/ui/components/Section.kt`, `K/ui/components/EmptyState.kt` (Modify): flip the defaults to the new look; delete the unused old paths.
66. `K/ui/components/EditorialDialog.kt`, `K/ui/components/QuietDialog.kt` (Modify): remove picker uses of the centred frame; `QuietDialog` stays for confirmations and consent.
67. `T/SheetSourceScanTest.kt` (Create): fails if a raw `ModalBottomSheet` or a centred picker dialog appears outside `AppSheet`.
68. `docs/designs/finished-look.md` (Modify): status "Shipped", with the release it shipped in.

### Verification Plan

*   **Compilation/Build**: `./gradlew :app:assembleOssDebug :app:assemblePlayDebug` and both release variants in CI.
*   **Unit Tests**: `./gradlew :app:testOssDebugUnitTest :app:testPlayDebugUnitTest`, including the new audit, sweep, tap and contract tests.
*   **Static Analysis & Linting**: `./gradlew :app:lintOssDebug :app:lintPlayDebug`; `scripts/check-brand.sh`; `python3 -I scripts/check_locales.py`; `python3 -I scripts/check_test_seams.py`; `python3 -I scripts/render_privacy.py --check`.
*   **Owner review**: `scripts/render_review.sh` output for each milestone; the owner approves in the PR before merge.
*   **Proven checks**: every new guard is mutation checked (remove it, see the test fail, restore it), listed in its PR body.
*   **Phone**: after each milestone ships in a release, a check on the owner's S26 at font scale 1.15, portrait and landscape.

--------------------------------------------------------------------------------

*Drafted with EGM*
