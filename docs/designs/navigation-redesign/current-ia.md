# BabbleScribe navigation and information architecture (main branch, 2026-11-21 snapshot)

Paths below are relative to `app/src/main/kotlin/dev/sudharsana/babbleflow/` unless noted. I did not run the app. Everything here comes from reading source.

## 1. Navigation destinations

**Mechanics**
- `Routes.kt:9-31` defines the route constants.
- `BabbleFlowApp.kt:182-241` is the single `NavHost`, with start destination `home`.
- The top bar is `BabbleFlowApp.kt:171-176`.
  - Home shows the title "BabbleScribe" with the brand mark.
  - Tab screens draw their own `AppTopBar`.
  - Every other screen gets a titled bar with a Back arrow.
- The bottom bar is `BabbleFlowApp.kt:177`, built in `QuickRecord.kt:40-157`.
- There is no navigation rail, no URI deep link and no `navDeepLink` anywhere.
- External entry is only the `screen` string extra on `MainActivity`:
  - Mapping happens in `MainActivity.kt:41-60` and `Routes.kt:50-60`.
  - The back stack is rebuilt through `Routes.parents()` (`Routes.kt:63-66`), which puts Settings under most sub-screens.

**Bottom bar** (`QuickRecord.kt:~130`) has 5 slots, in this order:
1. Home
2. History
3. "Hold to talk" (a mic button, not a destination)
4. Library
5. Settings

Note that `Routes.tabs` lists HOME, HISTORY, LIBRARY, SETTINGS (`Routes.kt:44`). The bar also stays visible on Models, Studio, Meeting and Insights (`Routes.kt:46`). `navSelected` (`QuickRecord.kt:159-163`) lights History for note detail and Insights, and lights Settings for Models only.

**Route table**

| Route | Screen composable (`BabbleFlowApp.kt` line) | Title | How a user reaches it |
|---|---|---|---|
| `home` | `HomeScreen`, or `FirstRunFlow` on first launch (235-240) | BabbleScribe | Tab, or app start |
| `history` | `HistoryScreen` (218) | History | Tab; Home "See all"; Studio "Open saved notes" |
| `history/{noteId}` | `HistoryScreen(openNoteId)` (219-233) | History | Tap a note on Home or History; "See versions" in Studio; overlay and notification via the in-process `OpenNote` handoff |
| `recordings` (named LIBRARY) | `VoiceLibraryScreen` (217) | Library | Tab; History "Library" section row; Studio "Library" section row; Meeting "Open Library" |
| `settings` | `SettingsScreen` (192) | Settings | Tab; the exported `VoiceKeyboardSettingsActivity` (`MainActivity.kt:27`) |
| `models?language=` | `ModelsScreenFor` (188) | Models on this phone | Settings, Connections, Home chip or step, first run, voice keyboard "not downloaded" marker |
| `providers` | `ProvidersScreen` (194) | Connections | Settings, Home "Polishing" chip, Home choose-provider step, Models, Server screen |
| `flow` | `FlowScreen` (195) | Speech flow | Settings, Connections |
| `polish-flow` | `PolishFlowScreen` (196) | Polishing flow | Connections only |
| `speaker-flow` | `SpeakerFlowScreen` (197) | Speaker labels | Connections only |
| `server` | `ServerScreen` (198) | GPU server | Settings "Your data"; Home pair step; first-run "My own server" |
| `backup` | `BackupScreen` (199) | Backup & restore | Settings |
| `setup` | `SetupScreen` (193) | Permissions & setup | Settings "Floating mic" section; Home "Dictate in other apps" |
| `studio` | `StudioScreen` (216) | Recorder | Settings "Recorder" row; Home "Open recorder"; empty states; notification; tile |
| `meeting` | `MeetingScreen` (215) | Meeting | Home "Record a meeting"; notification |
| `insights` | `InsightsScreen` (234) | Insights | History top-bar chart icon; History and Home "This week"; Home recap |
| `licences` | `LicencesScreen` (203) | Licences | Via the Licences dialog's "Full licences" button |
| `model-licences` | `ModelLicencesScreen` (204) | Model licences | Settings About |
| `welcome` | `SpeechChoiceContent` (208-214) | Speech recognition | Settings Dictation, first row |
| `usage` | `UsageScreen` (205) | Usage | Settings "Your data" |
| `polish-style` | `PolishStyleScreen` (206) | Polishing style | Settings; Connections; Studio "Edit your polishing style" |
| `snippets` | `SnippetsScreen` (207) | Snippets | Settings |

That makes 23 routes plus the note-detail route. `Routes.title()` and `Routes.backLabel()` (`Routes.kt:68-115`) hold the screen names and the lowercase Back descriptions.

**Other entry points**
- Legacy aliases are `playground` to Studio and `provider-editor` to Providers (`Routes.kt:51-52`).
- Three activities only wrap routes:
  - `ModelLibraryActivity` opens `models`.
  - `ProviderSettingsActivity` opens `providers`.
  - `ServerSettingsActivity` opens `server`.
- Other entry paths:
  - The Quick Settings tile and widget open Studio or Home (`QuickShortcuts.kt:96,137`).
  - The widget text says "Opens History".
  - `RecordingService` notifications open Studio or Meeting.

**In-screen dialogs, not routes** (`PreferenceDialogs.kt:39-45`)

| Dialog key | Dialog title |
|---|---|
| `languages` | Dictation languages |
| `instructions` | Your writing style |
| `dictionary` | (dictionary editor) |
| `commands` | Voice commands |
| `bubble` | (size and position) |
| `privacy` | Privacy |
| `licences` | Licences |

Diagnostics and the connection editor are also dialogs.

## 2. Library vs History

| | History (`history`) | Library (`recordings`) |
|---|---|---|
| Composable | `HistoryScreen.kt` (821 lines) | `VoiceLibraryScreen.kt` (1119 lines) |
| Store | `TranscriptRepository`, an encrypted SQLite database of text notes (`TranscriptHistory.kt`) | `VoiceRecordingStore`, an encrypted audio and transcript-part store (`VoiceRecordings.kt`, `store.entries()`) |
| Shows | Search box, "All notes / Pinned" tabs plus a count, a "Pinned" group, day groups, a copy button per note, "This week", and a link to Library | Section "Recordings" (expandable rows with Transcribe, export WAV or TXT, delete), "Private server", "Audio backup", and the archive export and import |
| Detail | `TranscriptDetail`: edit, versions, polish chips, "Shape your thoughts" | `RecordingDetail`, which also embeds `TextTools` / "Shape your thoughts" (`VoiceLibraryScreen.kt:515,730`) |
| Top-bar action | Insights chart icon (`HistoryScreen.kt:180`) | None |

- They are different stores, not the same one. A normal take writes both: the note goes to History and the audio goes to Library.
- `docs/HISTORY.md:17`: "Normal takes retain encrypted original audio independently of transcription success."
- `docs/HISTORY.md:15` calls the note store "History … SQLite" and "the library", and separates it from "the recording library".
- Library started as a voice-recording sync library in 0.7.0 (`CHANGELOG.md:338-352`, "recording sessions and a voice library").
- The Library empty state says: "Earlier versions saved text only. New recordings appear here, even if transcription fails." (`VoiceLibraryScreen.kt:264`).
- The Library tab exists to give access to the audio: retranscribe, export, and server sync.
- The cross-link rows say "Library: Saved recordings and your voice" (`HistoryScreen.kt:238-243`, `StudioScreen.kt:267-271`). The label "Library" is therefore shown as a section in History and Studio as well as being a tab.
- Naming drift:
  - The route constant `LIBRARY = "recordings"` (`Routes.kt:11`).
  - The Library section is titled "Recordings".
  - `docs/HISTORY.md:45` says "Recordings" and "Library" for the same place.
  - The "Library" section label sits in History, Studio and Meeting; there is no separate Recordings screen.
  - Settings row "Recorder" opens the `studio` route, a third word for recording.
  - The strings "Notes" (History search, "No notes yet"), "History" (notes), "Library" (recordings) and "Recorder" (record screen) all coexist.
  - I found no CHANGELOG entry explaining the rename from "Recordings" to "Library".

## 3. "Pinned" and the number

- History screen, `HistoryScreen.kt:188-199`: `ChoiceTabs(listOf("all" to "All notes", "pinned" to "Pinned"))`. It has a `trailing` bare number: `Text("${filtered.size}")`.
- `filtered = filterNotes(entries, search, pinnedOnly)` (`HistoryScreen.kt:97-107`).
- So the number is the count of notes after the search and tab filter, with no label:
  - "All notes" tab: all matching notes.
  - "Pinned" tab: only pinned notes.
  - Search active: only matches.
  - It sits next to the "Pinned" tab text, which is why it reads as "Pinned 11". It is not a badge on Pinned.
- "Pinned" is also a group header (`HistoryScreen.kt:136-147`, `PinnedGroup.label = "Pinned"`), shown above notes that were pinned with the pin icon in note detail (`HistoryScreen.kt:417-425`, "Pin note" / "Unpin note"). The header has no count.
- "Pinned only" is an Insights filter chip (`InsightsScreen.kt:371-373`, `Insights.kt:23,35`).
- Pinned sorts first and ignores the date (`HistoryScreen.kt:106`).
- Pin appears nowhere in Library, Home or Settings.
- There is no explanation of pinning on screen, and "Pin note" is an icon only inside note detail.

## 4. Settings tree

`SettingsScreen.kt:126-218`. Rows are listed with the label as coded. Only Snippets, the polish-phone strings and a few others come from `strings.xml`. The rest are hardcoded English literals in Kotlin, not `res/values/strings.xml` (`strings.xml` has 301 lines, mostly voice keyboard, snippets, phone-polish and rerun strings).

**Privacy** (1 row)
1. On this phone only (switch, `vk_phone_only`)

**Dictation** (11 rows, line 141)
1. Change how speech is recognised. Opens `welcome` (the 3-way chooser: On my phone / My cloud key / My own server).
2. Models on this phone. Opens `models`: sections Speech (filters All / Downloaded / Fits my languages), Speaker labels, Polishing, and a "Connections" row at the bottom.
3. Languages. Opens the "Dictation languages" dialog.
4. Speech flow. Opens `flow`: switch "Phone and my server only", "Your flow", "Add", "Recent dictations".
5. Connections. Opens `providers`:
   - "Your connections"
   - "Speech", with rows Speech flow, Speaker labels and "Models on this phone"
   - "Polishing", with the switch "Polish my dictation" and rows Polishing style and Polishing flow
   - "Writing", with the row "Writing connection"
6. Polishing style. Opens `polish-style`: Remove fillers only, Light polish (the default), Polished, Custom; plus "Try it on a sample" and "Your custom style".
7. Snippets. Opens `snippets`: "Use snippets" switch, "Cue word", "Your snippets".
8. Writing instructions. Opens a dialog titled "Your writing style".
9. Personal dictionary. Dialog.
10. Voice commands. Dialog.
11. Recorder. Opens `studio`.

**Floating mic** (3 rows, line 155)
1. Floating mic (switch)
2. Size and position. Dialog.
3. Permissions & setup. Opens `setup`: Microphone, Notifications, "Dictate in other apps (optional)" with Floating mic and Voice keyboard, and Speech model. The nested counter reads "N of N steps done".

**Voice keyboard** (3 rows, line 165)
1. Voice keyboard. Opens Android keyboard settings or the picker.
2. Return to my keyboard after inserting (switch)
3. Keyboard position (Left / Centre / Right chips)

**Your data** (7 rows, line 175)
1. Save notes in history (switch)
2. Weekly word goal. Dialog.
3. Export notes
4. Delete all history
5. Usage. Opens `usage`.
6. Backup & restore. Opens `backup`.
7. GPU server. Opens `server`.

(Rows 1 to 4 come from `HistorySettingsScreen.kt:86-96`.)

**Appearance** (1 row, line 182): System / Light / Dark chips

**Advanced** (1 row): Speed up on-phone processing (switch)

**About** (6 rows, line 210): BabbleScribe + version, Privacy (dialog), Privacy policy (browser), Export diagnostics, Licences (dialog, then the `licences` route), Model licences (`model-licences`).

**Counts**
- Top-level Settings: 9 sections and 33 rows.
- Navigable sub-screens reachable from Settings:
  - Directly: `welcome`, `models`, `flow`, `providers`, `polish-style`, `snippets`, `studio`, `setup`, `usage`, `backup`, `server`, `model-licences`, `licences`.
  - Only via Connections: `polish-flow` and `speaker-flow`.
  - That is 15 sub-screens.
- Dialogs: languages, instructions, dictionary, commands, bubble, privacy, licences, weekly goal, delete all history and diagnostics.
- The Settings tree has no rows labelled "Providers", "Writing", "Writing styles" or "Insights".
  - "Providers" is the route name and `Routes.PROVIDERS`; its screen title is "Connections".
  - "Writing" exists only as a section inside Connections.
  - `docs/HISTORY.md` mentions "Settings → Insights", which does not exist in the Settings screen.

**Path from "I want to dictate" to each choice**
- Home chips (`HomeScreen.kt:257-261`, `onSpeech`/`onLanguage`/`onPolishing`):
  - The first chip (the speech model name) goes to Models if local, else to Connections.
  - The language chip opens the languages dialog.
  - The "Polishing on / off" chip goes to Connections, not Polishing style.
- Speech provider:
  - Settings, Dictation, "Change how speech is recognised" (`welcome`), or "Connections" then "Speech flow".
  - First run asks this first.
- Model:
  - "Models on this phone", or inside Speech flow (tap a step to change its model).
- Polishing:
  - Settings, Dictation, "Polishing style" (sets the style) and Connections, "Polishing" (on/off and the flow).
- Writing:
  - Settings, Dictation, "Writing instructions" is a free-text dialog.
  - The writing connection is in Connections, "Writing", which is separate from the writing instructions.
  - Actual drafting (Format, Tone, "Shape your thoughts") is in the note or recording detail, not in Settings (`VoiceLibraryScreen.kt:700-770`).

## 5. Home (`HomeScreen.kt`)

In order, inside a scroll column (`HomeContent`, line 238):
1. "On this phone only" card, a switch that is always first.
2. The primary-container hero card:
   - Headline "Ready to listen." or the setup-gap headline (line 100).
   - Three assist chips: the speech model name (opens Models or Connections), the language (opens the languages dialog), and "Polishing on / off / paused" (opens Connections).
   - One filled button, either a setup step ("Choose a speech model", "Choose a speech connection", "Pair a GPU server", "Allow the microphone", or a model download) or "Open recorder" / "Open transcript" or "Record a thought".
   - A text button, "Record a meeting".
3. "Your week in review" recap, which is dismissible and opens Insights.
4. Section "Recent": the last 5 notes (`entries.take(5)`) and a "See all" link that goes to History.
5. Section "This week", with words, notes and a goal bar; opens Insights.
6. Section "Dictate in other apps" (Voice keyboard, Floating mic), shown until dismissed with "Not now"; both rows open `setup`.

Home has no top-bar actions. The top bar only shows the brand.

## 6. Overlaps and duplicates

| Setting / concept | Places |
|---|---|
| Speech route choice | `welcome` ("Change how speech is recognised"), `flow` (Speech flow), `providers` ("Speech" section), `models` (which model), Home chip, first run |
| Speech flow | A Settings row, plus a row in Connections' "Speech" section |
| Models on this phone | A Settings row, plus a row in Connections; Models also ends with a "Connections" row (`ModelsScreen.kt:206`) |
| Polishing on/off | Connections switch "Polish my dictation" and the Polishing flow screen, same label, same data (`PolishFlowScreen.kt:140`, `ProvidersScreen.kt:243`); the Home chip |
| Polishing style | Settings "Polishing style", Connections "Polishing style", Studio "Edit your polishing style", the setup step |
| Writing connection | Connections "Writing connection", the Writing chooser from `PolishedInTabs.kt:266`, and Server "Manage all connections" |
| Custom writing text | `custom_instructions` is edited in Settings "Writing instructions" (dialog titled "Your writing style") and in "Writing instructions (optional)" in "Shape your thoughts" |
| Weekly goal | Settings "Weekly word goal" and Insights |
| Phone-only | Settings, Home, voice keyboard, and Speech flow's "Phone and my server only" (a different setting with a similar name) |

## 7. First run

First run only applies when `FirstRun.needed()` (`FirstRun.kt:49-58`) is true and the app starts on Home. `SetupStage` (`GuidedSetup.kt:56-61`) has 6 steps for the phone path; the cloud and server choices leave it:
1. Speech recognition. "How should BabbleScribe hear you?" with three rows, On my phone, My cloud key and My own server. The cloud choice opens Connections and the server choice opens GPU server; both leave the wizard.
2. Speech model. Pick, download and continue.
3. "Polishing and writing". Title "Tidy your words": a Style choice (Off, Light recommended, Polished), a "Polish on this phone" model block, and a "Writing tools" text. The text says that rewrite, reply drafts and voice commands need your own server or a cloud key, and "Set them up any time in Settings, Writing". There is no "Settings, Writing" entry (writing is a section inside Connections).
4. Microphone. Request the permission.
5. Practice. A practice take.
6. Floating mic. Optional; the "Not now" choice is remembered.

Setup then ends and Home shows. `SetupScreen` (route `setup`) separately lists Microphone, Notifications, the optional dictate-in-other-apps items and Speech model, and shows "N of N steps done".

## Confusions, with evidence

1. **Library and History both show recordings.**
   - They are two stores: text notes in `TranscriptRepository` and audio in `VoiceRecordingStore`.
   - The tab names don't say which is which, and "Library" is also a section row in History, Studio and Meeting.
   - `HistorySettingsScreen.kt:99` says "No audio recordings are saved", while Library holds saved audio and a note's detail offers "Transcribe again" (`docs/HISTORY.md:45`).
   - The Library empty state says "Earlier versions saved text only".
   - "Recordings", "Notes", "History" and "Library" all name the same pair of stores in different strings.
   - `Routes.LIBRARY = "recordings"`, and the History widget says "Opens History" for a note.
2. **"Pinned 11".** It is the History tab strip: tabs "All notes | Pinned" plus an unlabelled count of the currently filtered notes (`HistoryScreen.kt:188-199`). The count changes with the tab and the search, and is not a badge on Pinned. Pinning is an icon only visible inside note detail, and nothing explains it.
3. **Speech vs Dictation vs Flow vs Connections vs Providers.**
   - Settings groups everything under "Dictation", including Writing instructions, Snippets and Recorder.
   - "Speech flow" and "Models on this phone" are each reachable from Settings and from Connections.
   - `providers` is titled "Connections" but is a route called Providers.
   - Connections also contains "Speech", "Polishing" and "Writing" sections that link back to the same screens.
4. **Polishing vs Writing vs Writing styles vs Custom.**
   - Polishing style options are "Remove fillers only", "Light polish", "Polished" and "Custom".
   - "Writing instructions" opens a dialog titled "Your writing style" that does not apply to polishing.
   - "Custom" means a custom polishing prompt, a different thing from custom writing text.
   - Drafting controls (Format, Tone, "Shape your thoughts") live only in note or recording detail, not in Settings.
   - The first-run step is titled "Polishing and writing" but only configures polishing.
   - There is no "Writing styles" screen in the app.
5. **Settings is deep and flat.** 9 sections and 33 rows at the top level, 15 sub-screens, 7+ dialogs. Most labels are hardcoded in Kotlin rather than `strings.xml`, so a rename means changing many files.
6. **The wizard's pointer is wrong.** First run says "Settings, Writing" for writing tools, which has no matching row.
7. **Same word, different meaning.** "Phone and my server only" (Speech flow) and "On this phone only" (Privacy switch) are two settings with similar names; `PhoneOnly.RELATIONSHIP` explains the relationship in the Speech flow screen.
8. **Hidden screens.** `polish-flow` and `speaker-flow` are reachable only from Connections. "Usage" and "GPU server" sit under "Your data".
9. **Docs drift.** `docs/HISTORY.md` points to "Settings → Insights", which does not exist. Insights opens from History's chart icon and the Home week and recap rows.