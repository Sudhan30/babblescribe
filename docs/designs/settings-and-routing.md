# Settings as a status board, one routing table, and no bare count

*   **Author:** Sudharsana
*   **Status:** Shipped in 0.31.0
*   **Superseded in part:** The Home privacy card and Settings grouping are superseded in part by [finished-look.md](finished-look.md).
*   **Date:** 2026-11-21
*   **Part of:** [Navigation redesign](navigation-redesign.md), design 3 of 4. It can ship alongside [notes-delete-rule.md](notes-delete-rule.md); its PR 1 can merge at once.

--------------------------------------------------------------------------------

## Overview

Three fixes that make the app easier to find your way around, with no change to storage:

1.  **The bare number next to "Pinned" goes.** It is a filtered count with no label.
2.  **One routing table.** Every screen name the app or another app can send resolves through one table, and every old name keeps working.
3.  **Settings reads as a status board in the order a recording travels:** On this phone only, then Speech, Polishing, Writing and Typing, then More. Each row shows its current choice. Duplicate paths to the same choice go away.

A first run journey test proves that a new user who picks the phone path never needs Settings.

## Terms

*   **Status board:** the top Settings screen. Each row shows one step's current choice in a line of text and opens that step's screen.
*   **Speech:** how the words are recognised (the speech flow, models, languages, speaker labels).
*   **Polishing:** runs on every take and tidies the words (on or off, style, the polishing flow).
*   **Writing:** runs only when asked, through voice commands or Shape your thoughts, and rewrites or drafts (the writing connection and writing instructions).
*   **Typing:** where words go outside the app (voice keyboard, floating mic, snippets, personal dictionary, voice commands).
*   **On this phone only:** the strictest privacy switch; nothing leaves the phone. **Phone and my server only:** a switch inside the speech flow; audio goes only to the phone or the user's own server.
*   **Your server:** the user's own GPU server. BabbleScribe runs no server of its own.
*   **Route:** the string name of a screen, as in `Routes.kt`. **Alias:** an old or alternative name that resolves to a route.

## The Problem

**A number with no label.** History shows "All notes" and "Pinned" tabs followed by `${filtered.size}` (`HistoryScreen.kt`, the `ChoiceTabs` trailing text). It counts notes after the tab and search filters, so next to "Pinned" it reads as "Pinned 11". The Pinned group heading (`PinnedGroup`) already exists below it.

**Routing facts are spread out.** Titles, Back labels, parents, the bar's selected item, known names and aliases live in `Routes.title`, `Routes.backLabel`, `Routes.parents`, `Routes.isKnown`, `Routes.resolve` and `navSelected` in `QuickRecord.kt`. An unknown `screen` value silently opens Home (`Routes.resolve`, `else -> HOME`). `resolve` accepts `licences` and `model-licences`, but `isKnown` rejects them.

**Settings has no shape.** 9 sections and 33 rows lead to 15 more screens and about 10 dialogs (the full list is in [the map of today's routes](navigation-redesign/current-ia.md), section 4). Speech setup is reachable from 5 places, polishing style from 4. "Polish my dictation" exists twice (`ProvidersScreen.kt` and `PolishFlowScreen.kt`). Connections repeats Speech flow, Speaker labels, Models, Polishing style and Polishing flow. The Home Polishing chip opens Connections, not Polishing. First run tells people to look in "Settings, Writing" (`SetupPolishStep.NO_WRITING`), which does not exist, and `docs/HISTORY.md` points at "Settings → Insights", which does not exist either.

## Goals

1.  **No unexplained numbers.** The bare count and the All notes and Pinned tabs go. Pinned notes sit under the existing Pinned heading. During a search, a labelled line reads "N notes match".
2.  **One routing table** in `Routes.kt`. Every route, alias, title, Back label, parent and bar item comes from it. Every `screen` string the app sends is known, and a test proves it.
3.  **Every old name keeps working,** with no end date, and lands at the top of the screen that replaced it.
4.  **Settings is a status board:** On this phone only, Speech, Polishing, Writing (marked "when you ask"), Typing, More.
5.  **Each setting is reached from one status board row.** No Settings screen repeats another screen's control. Shortcuts outside Settings open the owning screen. One structural navigation test guards this. Restated 2026-12-09 in [simple-by-default.md](simple-by-default.md): every expert screen has one standing row, on the Advanced page, and a simple page opens one only from the state it shows.
6.  **A new user who picks the phone path finishes setup and sees a transcript without opening Settings.** A journey test proves it.
7.  **Every new or changed string ships in all 9 locales,** and locale checks run in CI.

## Non-Goals

*   **No change to how speech, polishing or writing work.** Only where they are configured changes.
*   **No rename of the "Phone and my server only" or "Save notes in history" labels.** The app's exact labels stay.
*   **No enforcement that only one screen may write each setting.** A typed accessor and source scan per setting was weighed and cut (Alternative D).
*   **No change to the cloud and server steps of first run.** They are deferred.
*   **No change to the language icon on the voice keyboard and no pseudolocale.** They go in a separate small PR outside this design.
*   **No change to storage or backup formats,** and no change to frozen names: `kural-voice-v1`, `kural-voice-archive-v1`, `KURALBK1`, `kural-backup`, `KURAL1`, `kural-library-v1`, `BFLOW1`. `PhoneOnly.KEY` stays as it is, because it is written into backups. <!-- brand-legacy -->

## User Journeys

### Journey 1: Change the polishing style

*   **Given:** the user wants lighter polishing.
*   **When:** they open Settings.
*   **Then:** the third row reads "Polishing" with its current choice, for example "Light polish, on this phone". One tap opens the Polishing screen, where the style, the on and off switch and the polishing flow live. The Polishing chip on Home opens the same screen.

### Journey 2: Open the app from the widget, the tile or the keyboard after updating

*   **Given:** the old widget, the Quick Settings tile and the voice keyboard.
*   **When:** the user taps each.
*   **Then:** each opens its screen: the widget's Notes link opens Notes, the tile opens the Recorder, the keyboard's settings entry opens Settings at Typing. Back goes to the parent the table names: Notes → Home, Recorder → Home, Typing → Settings. None silently falls back to Home.

### Journey 3: First run without Settings

*   **Given:** a fresh install.
*   **When:** the user picks "On my phone" and follows setup.
*   **Then:** setup takes them through the speech model, polishing style, microphone permission and a practice take that shows a transcript, then ends on Home. No Settings screen appears.

### Journey 4: Search notes

*   **Given:** 40 notes, 3 pinned.
*   **When:** the user types a word in the search box.
*   **Then:** a line reads "5 notes match". Without a search there is no number.

## Technical Plan

```text
 widget, tile, notifications,      "screen" extra        +------------------------------+
 floating mic, voice keyboard, ─────────────────────────>| Routes table (Routes.kt)     |
 wrapper activities                                      | route, titleRes, backRes,    |
                                                         | parents, barItem, showsBar,  |
                                                         | aliases                      |
                                                         +---------------+--------------+
                                                                         v
                         Settings status board (SettingsScreen.kt)
   ┌────────────────┬──────────┬───────────┬──────────┬──────────┬──────────┐
   On this phone    Speech     Polishing   Writing    Typing     More
   only (switch)    (speech)   (polishing) (writing)  (typing)   (more)
```

### Part 1: The bare count goes

**Today:** `ChoiceTabs` with "All notes" and "Pinned" and a trailing `${filtered.size}`; `filterNotes(entries, search, pinnedOnly)`; an empty state "Try another search, or switch to All notes."

**Change:** remove the tabs and the trailing number. `pinnedOnly` is removed from the screen; `filterNotes` keeps its signature for its tests and is always called with `false`. The Pinned group and the day headings get heading semantics. During a search, a line "N notes match" appears above the list. The empty state becomes "No notes match your search."

**Guard test:** `HistoryHeadingsTest`: no bare number node; headings carry heading semantics; the match line appears only during a search.

### Part 2: One routing table

**Today:** six functions and one set in `Routes.kt` plus `navSelected` in `QuickRecord.kt`.

**Change:** restructure `Routes.kt` in place (no new file). Keep the route constants. Add:

```text
enum class BarItem { HOME, NOTES, SETTINGS }      // the record button is not a destination

data class Destination(
  route: String,
  titleRes: Int,
  backRes: Int,
  parents: List<String>,
  barItem: BarItem?,       // which bar item lights on this screen
  showsBar: Boolean,       // replaces withBottomBar
  aliases: List<String>)

val destinations: List<Destination>
```

`resolve`, `isKnown`, `title`, `backLabel`, `parents`, `tabs` and `withBottomBar` become lookups into `destinations`; `navSelected` reads `barItem`. `title` and `backLabel` take a `Context` (or return a resource id) so the labels come from resources; their callers in `BabbleFlowApp.kt` and `QuickRecord.kt` and their tests change with them.

**Rules:**
*   `models?language=xx` keeps its special case: `modelsLanguage` stays and the table row for `models` covers it.
*   `history/{noteId}` (`Routes.NOTE`) keeps its argument; its parent is `history`.
*   `screenFor` in `MainActivity.kt` keeps `tab == 2` meaning Settings, exactly as today.
*   `licences` and `model-licences` become known.
*   An unknown `screen` still opens Home. That is the safe default for an exported activity; the sender test proves no name the app sends is unknown.

**Alias table** (aliases are kept with no end date; an alias lands at the top of its screen, so no section anchors are needed):

| Old name | Resolves to | Added in |
|---|---|---|
| `playground` | `studio` | today |
| `provider-editor` | `providers` | today |
| `welcome` | `speech` | PR 5 |
| `flow`, `speaker-flow` | `speech` | PR 5 |
| `models` | stays its own screen, Models, under Settings (`models?language=xx` opens it filtered). The download notices and the floating mic Models button send it | PR 5 |
| `polish-style`, `polish-flow` | `polishing` | PR 5 |
| `snippets` | `typing` | PR 5 |
| `providers` | stays its own screen, Connections, under More | today |
| `recordings` | `history` | [notes-list.md](notes-list.md) PR 4 |

`welcome`, `flow`, `models`, `speaker-flow`, `polish-style`, `polish-flow` and `snippets` stay real screens reachable from inside their step; an outside link with an old name lands on the step screen, except `models`, which opens Models.

**Guard tests:**
*   `RoutesTableTest`: every destination and alias gives the expected route, title, parent chain and bar item.
*   `ScreenSendersTest`: scans the source of every file that puts a `screen` extra or calls `navigate` with a literal (`QuickShortcuts.kt` for the widget and tile, `RecordingService.kt`, `MeetingRecording.kt`, `OverlayErrors.kt`, `DictationOverlayService.kt`, `VoiceKeyboardService.kt`, `VoiceKeyboardPolicy.kt` for `openApp`, and the wrapper activities `ModelLibraryActivity`, `ProviderSettingsActivity`, `ServerSettingsActivity` and `VoiceKeyboardSettingsActivity` in `MainActivity.kt`) and fails if any literal is unknown.
*   `MainActivityRoutingTest`, `ExportedIntentTest` and `WholeAppLayoutAuditTest` keep their checks and gain the `tab=2` case.

### Part 3: Duplicate settings paths go

**Today:** see The Problem.

**Change:**
*   `ProvidersScreen.kt` drops its Speech flow, Models, Polishing style and "Polish my dictation" rows. Its Speaker labels and Polishing flow rows stay until PR 5 gives them a home, then go.
*   `ModelsScreen.kt` drops its Connections row.
*   **Amended 2026-11-23 (owner): the one "Polish my dictation" switch lives on the Polishing page (`PolishingSettingsScreen.kt`), as Journey 1 and the Part 4 table say. `PolishFlowScreen.kt` keeps the steps and a "Turn on polishing" action when steps wait. The Home Polishing chip opens the Polishing page.** (Superseded: `PolishFlowScreen.kt` keeps the one "Polish my dictation" switch.) `PolishStyleScreen.POLISHING_OFF` stops pointing at Connections.
*   The Home Polishing chip opens Polishing style (Polishing after PR 5). Amended 2026-11-23: it opens the Polishing page.
*   `SetupPolishStep.NO_WRITING` says "Set them up any time in Settings, Writing", which becomes true in PR 5; until then it says "in Settings, Connections".
*   `docs/HISTORY.md` drops "or **Settings → Insights**".
*   The Settings "Recorder" row goes. The Recorder is reached from Home and the bar.

**Guard test:** `SettingsScreenshotTest` updated; a test that "Polish my dictation" appears on exactly one screen.

### Part 4: The status board

**Today:** `SettingsScreen.kt` with nine sections.

**Change:** five new screens, each mostly today's content regrouped:

| Order | Row | Shows (from `settingsSummary`) | Opens | Holds |
|---|---|---|---|---|
| 0 | On this phone only | switch | itself | `PhoneOnly.KEY` |
| 1 | Speech | e.g. "Parakeet on this phone, English and Tamil" | `speech` | Change how speech is recognised (the chooser at `welcome`), Models on this phone, Languages, Speech flow (with "Phone and my server only"), Speaker labels |
| 2 | Polishing | e.g. "Light polish, on this phone" | `polishing` | Polish my dictation, Polishing style, Polishing flow |
| 3 | Writing | e.g. "When you ask: my cloud key" | `writing` | Writing connection, Writing instructions ("Your writing style") |
| 4 | Typing | e.g. "Voice keyboard on, floating mic off" | `typing` | Voice keyboard, Return to my keyboard after inserting, Keyboard position, Floating mic, Size and position, Snippets, Personal dictionary, Voice commands |
| 5 | More | | `more` | Your data (Save notes in history, Export notes, Delete all notes, Usage), Backup and restore, GPU server, Personal voice (oss only), Connections, Permissions and setup, Appearance, Advanced (Speed up on phone processing), About (version, Privacy, Privacy policy, Export diagnostics, Licences, Model licences) |

The weekly goal row stays under Your data until [notes-list.md](notes-list.md) PR 5 moves the goal to Insights.

**`SettingsSummary` fields** for the board: `speech` (engine and where, plus languages), `polishing` (on or off, style, where), `writing` (target, or "Not set up"), `typing` (keyboard and floating mic state). They are built from the existing fields (`speechModels`, `languages`, `speechFlow`, `polishStyle`, `providers`, `instructions`, `voiceKeyboard`, `floatingMic`).

**Declared shortcuts** (allowed outside the board; each opens or acts on the owning setting): On this phone only on Home, Settings and the voice keyboard (`PRIVACY.md` names all three); first run for speech model and polishing style; the language toggle in the Recorder and the keyboard; the Home chips.

**Guard test:** `SettingsStatusBoardTest`: row order; each summary line; each step screen is reached from exactly one board row; one tap from each row opens its screen. The one row rule is restated in [simple-by-default.md](simple-by-default.md), and this test changes with it.

### Part 5: First run journey test

**Today:** the phone path already stays inside the wizard (`GuidedSetup.kt`, `SetupStage.CHOICE` goes to `SetupStage.MODEL` for the phone). A practice take is never saved (`StudioController` marks it ephemeral: "Private field · this transcript is not saved").

**Change:** only a test. `FirstRunJourneyTest` drives first run on the phone path with a fake model, records every route visited, and asserts: no Settings route (`settings`, `speech`, `polishing`, `writing`, `typing`, `more`, or any alias of them) appears; the practice step shows a transcript; the run ends on Home.

**Guard test:** the test itself, with a mutation proof that routing the polishing step through `polish-style` makes it fail.

### Part 6: Locale and wording guards

**Change:** `python3 -I scripts/check_locales.py` runs in `.github/workflows/build-apk.yml`. `LocalizationResourceTest` covers all 8 non-English locales, not only French. A wording test fails on: the forbidden terms pattern from `scripts/check-listing.sh` (the `forbidden=` line) applied to every `strings.xml` and `plurals.xml`; the locale stems `traduc`, `перев`, `翻译`, `翻訳` and `çevir`; and dashes used as separators in prose strings.

**Guard test:** the wording test, with a mutation proof that adds a forbidden word to a test resource.

### Privacy truth table

| Setting | Settings |
|---|---|
| On this phone only | Shown first on the board, and still on Home and the keyboard. |
| Phone and my server only | Stays inside the speech flow, with its explanation, under Speech. |
| Private take | No change. |
| Save notes in history off | Lives under More, Your data. |

## Risks and Mitigations

| Risk | Likelihood | Impact | Mitigation | Guard |
|---|---|---|---|---|
| An old link lands on Home | Low | Medium | Alias for every removed name | `RoutesTableTest`, `ScreenSendersTest` |
| Unknown names still fall back to Home | Certain | Low | Safe default for an exported activity; no name the app sends is unknown | `ScreenSendersTest` |
| A setting gets a second editor later | Medium | Low | Structural navigation test; review | `SettingsStatusBoardTest` |
| Step names read badly in some locales | Medium | Medium | `docs/GLOSSARY.md` (PR 2); owner's locale review | `check_locales.py` |
| Users look for a row in its old place | High | Low | Every old screen still exists inside its step | On phone walk through |

## Alternatives Considered

### Alternative A: A separate pipeline editor screen

*   **Cons:** a new screen with its own state on top of the screens it replaces; hard with TalkBack and large text; Writing is not on every take's path, so a chain drawing misleads.
*   **Reason for rejection:** Rejected by author for this round. A status board of regrouped screens gives the order with less new code.

### Alternative B: Named presets instead of steps

*   **Cons:** a new concept, new stored data and backup fields, and it hides the individual choices.
*   **Reason for rejection:** Rejected by author for this round.

### Alternative C: Other step names

*   **The options:** "Speak, Clean up, Rewrite, Where words go", or "How it hears you, Tidy your words, Rewrite when you ask, Dictate in other apps".
*   **Cons:** "Clean up" reads as erase in several of the app's languages; "Where words go" is an idiom; the second set is long for a row.
*   **Reason for rejection:** Rejected by author (owner decision: Speech, Polishing, Writing, Typing).

### Alternative D: One owner per setting, enforced

*   **What it is:** a `SettingOwners` map, a typed accessor per key, and a source scan that fails on any raw `put*(KEY` outside the accessor.
*   **Cons:** a large change across many screens for a rule a navigation test mostly covers.
*   **Reason for rejection:** Rejected by author (owner decision, 2026-11-21).

### Alternative E: Type safe Navigation routes

*   **Cons:** outside callers still send strings, so the alias table is needed anyway.
*   **Reason for rejection:** Rejected by author.

### Alternative F: A custom lint rule for screen names

*   **Cons:** more build machinery for the same result as a source scan test.
*   **Reason for rejection:** Rejected by author.

### Alternative G: A new `Destinations.kt` beside `Routes.kt`

*   **Cons:** two files with overlapping names for one job.
*   **Reason for rejection:** Rejected by author. `Routes.kt` is restructured in place.

## Testing

*   **`HistoryHeadingsTest` (new):** no bare number; heading semantics; "N notes match" only during a search, with N equal to the filtered size.
*   **`RoutesTableTest` (new):** every destination and alias (about 30 rows).
*   **`ScreenSendersTest` (new):** zero unknown literals across the listed senders.
*   **`SettingsStatusBoardTest` (new):** 6 rows in order; each step screen reached from exactly 1 row. Restated in [simple-by-default.md](simple-by-default.md).
*   **`FirstRunJourneyTest` (new):** 0 Settings routes visited; ends on `home`; practice transcript shown.
*   **`LocalizationResourceTest` (modify):** 8 locales.
*   **`MainActivityRoutingTest`, `ExportedIntentTest`, `WholeAppLayoutAuditTest`, `VoiceKeyboardSetupTest`, `SettingsSummaryTest`, `SettingsScreenshotTest`, `NotesScreenshotTest`, `FirstRunUiTest`, `FirstRunTest` (modify)** as each PR needs.
*   **On the phone:** each entry point lands where Journey 2 says; TalkBack walk through of the board; 150% text at 360 dp shows no clipped row.

--------------------------------------------------------------------------------

## Detailed Implementation Plan

Six PRs. Each passes the full AGENTS.md gate (the six commands in `AGENTS.md`, "Build and test") before push. None changes what the app stores or sends, so none needs a security review; `PRIVACY.md` changes only where it names a Settings path. Each PR body carries its mutation proofs.

**CHANGELOG template:** `* <New|Changed|Fixed>: <what the user now sees, one plain sentence>.`

**String resource keys:** `settings_<step>_<thing>` for the board and step screens, `routes_title_<route>` and `routes_back_<route>` for the table. A "hardcoded literal" is any string literal passed to `Text(`, `title =` or a content description in the files a PR touches; PR 2's test counts them per file.

### PR 1: `fix: remove the bare count next to Pinned`

1.  **`HistoryScreen.kt` (Modify):** as in Part 1.
2.  **`app/src/main/res/values/plurals.xml` and the 8 locale `plurals.xml` (Modify):** `notes_match`.
3.  **Strings (Modify):** the new empty state, in 9 locales.
4.  **Tests:** `HistoryHeadingsTest` (Create); `NotesScreenshotTest` (Modify).
5.  **`CHANGELOG.md`:** `* Fixed: the unlabelled number next to Pinned in History is gone. Searching now says how many notes match.`

### PR 2: `ci: check locales and wording in every build`

1.  **`.github/workflows/build-apk.yml` (Modify):** a `python3 -I scripts/check_locales.py` step.
2.  **`LocalizationResourceTest.kt` (Modify):** 8 locales.
3.  **`LanguageNeutralWordingTest.kt` (Modify):** the forbidden pattern and stems from Part 6; a per file count of hardcoded literals for the files this design touches, failing if a count grows.
4.  **`docs/GLOSSARY.md` (Create):** one row per idea (note, recording, pin, speech, polishing, writing, typing, delete, status board), with the chosen word in each of the 9 locales and a short note for whoever writes that locale. Today "Polishing", "Tidy your words", "Light polish" and "Clean up" all name one thing; the glossary picks one.
5.  **No CHANGELOG line.**

### PR 3: `refactor: one routing table in Routes.kt`

1.  **`Routes.kt` (Modify):** `BarItem`, `Destination`, `destinations`, and the lookups.
2.  **`QuickRecord.kt`, `BabbleFlowApp.kt`, `MainActivity.kt` (Modify):** read the table; `screenFor` unchanged in behaviour.
3.  **Strings (Modify):** titles and Back labels move to resources, wording unchanged.
4.  **Tests:** `RoutesTableTest`, `ScreenSendersTest` (Create); `MainActivityRoutingTest`, `ExportedIntentTest`, `WholeAppLayoutAuditTest` (Modify).
5.  **No CHANGELOG line** (no visible change).

### PR 4: `refactor: remove duplicate paths to the same settings`

1.  **`ProvidersScreen.kt`, `ModelsScreen.kt`, `PolishFlowScreen.kt`, `PolishStyleScreen.kt`, `HomeScreen.kt`, `SetupPolishStep.kt`, `SettingsScreen.kt` (Modify):** as in Part 3.
2.  **`docs/HISTORY.md`, `docs/PROVIDERS.md` (Modify):** paths that changed.
3.  **Strings (Modify):** changed pointers, in 9 locales.
4.  **Tests:** `SettingsScreenshotTest`, `SetupPolishStepTest`, `HomeScreenshotTest` (Modify); a one copy test for "Polish my dictation" (Create).
5.  **`CHANGELOG.md`:** `* Changed: each setting now has one place in Settings. The Polishing chip on Home opens your polishing style.`

### PR 5: `feat: Settings opens on a status board`

1.  **`SettingsScreen.kt` (Modify):** the board.
2.  **`SpeechSettingsScreen.kt`, `PolishingSettingsScreen.kt`, `WritingSettingsScreen.kt`, `TypingSettingsScreen.kt`, `MoreSettingsScreen.kt` (Create):** host today's rows and screens (`FlowScreen`, `ModelsScreen`, `SpeakerFlowScreen`, `PolishStyleScreen`, `PolishFlowScreen`, `WritingConnectionChooser`, `SnippetsScreen`, `DictionaryDialogs`, the floating mic and keyboard rows, `HistorySettingsScreen` content).
3.  **`Routes.kt`, `BabbleFlowApp.kt` (Modify):** five routes (`speech`, `polishing`, `writing`, `typing`, `more`) and the PR 5 aliases.
4.  **`MainActivity.kt` (Modify):** `VoiceKeyboardSettingsActivity` starts at `typing` and still drops every extra.
5.  **`ProvidersScreen.kt` (Modify):** drops its Speaker labels and Polishing flow rows; it is now a plain list of connections.
6.  **`SetupPolishStep.kt` (Modify):** "Settings, Writing".
7.  **Strings (Modify):** step names, summaries, in 9 locales.
8.  **`PRIVACY.md`, `docs/privacy.html` (Modify, regenerate)** only if a sentence names an old Settings path (search for "Settings,").
9.  **Tests:** `SettingsStatusBoardTest` (Create); `SettingsSummaryTest`, `SettingsScreenshotTest`, `RoutesTableTest`, `VoiceKeyboardSetupTest` (Modify).
10. **`CHANGELOG.md`:** `* Changed: Settings opens on one screen in the order a recording travels: Speech, Polishing, Writing, Typing, then More.`

### PR 6: `test: first run reaches a transcript without Settings`

1.  **`app/src/test/kotlin/dev/sudharsana/babbleflow/FirstRunJourneyTest.kt` (Create):** as in Part 5.
2.  **No CHANGELOG line.**

--------------------------------------------------------------------------------

## Future Improvements

*   **Cloud and server steps inside first run,** so those users also never need Settings.
*   **A live path strip** on Home and in the Recorder, for example "Parakeet on this phone, Light polish, copies to clipboard".
*   **Named presets** picked in the Recorder.

## Additional Resources

*   [Navigation redesign umbrella](navigation-redesign.md), [brief](navigation-redesign/brief.md), [map of today's routes](navigation-redesign/current-ia.md)
*   `docs/HISTORY.md`, `docs/PROVIDERS.md`, `AGENTS.md`

*Drafted with EGM*
