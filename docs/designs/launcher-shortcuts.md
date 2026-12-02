# Launcher shortcuts

*   **Author:** Sudharsana
*   **Status:** Approved (2026-11-30)
*   **Date:** 2026-11-30
*   **Depends on:** [Quick Settings tile and home screen widget](./quick-tile-and-widget.md)
*   **Review:** EGM review, 5 stages, 2026-11-30; findings resolved in this version

--------------------------------------------------------------------------------

## Overview

When the user long presses the BabbleScribe icon, Android shows two shortcuts:

| Shortcut | What it does | Starts the microphone |
|---|---|---|
| **Voice note** | Starts a voice note in the recorder, the same way as the home screen widget and the Quick Settings tile. | Yes |
| **Meeting** | Opens the meeting screen, idle. The user presses Start. | No |

Neither shortcut stops, replaces or interrupts anything that is already running.

The widget, the tile, the voice keyboard and the floating mic behave as before.

### Terms

*   **Trampoline:** `QuickRecordActivity`, the invisible, non exported screen the widget and tile already use. It starts a take or opens a screen, then closes itself.
*   **`tileAction`:** the trampoline's rule. Start only when nothing records and no unsaved result waits; otherwise open the recorder.
*   **`lock()`:** keeps a take recording until Stop, as the Record button does.
*   **Builds:** two flavors, oss and play. Only the spike build type adds a package suffix (`.spike`, `app/build.gradle.kts:94`); debug shares the release package.
*   Other terms (take, recorder, meeting screen) follow [`docs/GLOSSARY.md`](../GLOSSARY.md).

## The Problem

Starting a capture today means opening the app and choosing a screen, or adding a widget or tile first. Long pressing the app icon needs no setup, and most Android launchers show app shortcuts there. Meetings have no fast way in: the widget and tile only start a voice note.

### Risks

*   **A shortcut is a new way into the trampoline.** Until now only the app's own widget and tile could reach the non exported `QuickRecordActivity`. The design keeps that screen's rules: not exported, fixed actions only, no extras read.
*   **A meeting records other people.** An accidental tap must not start a meeting recording, so the Meeting shortcut only opens the screen.
*   **Shortcuts can be stale.** Users can pin a shortcut to the home screen, and launchers can restore shortcuts from a backup. Every tap is checked again at the moment it happens (see Security).

## Goals

*   Long press the icon, tap **Voice note**: recording starts, with the same checks as the tile and widget (no second recording, nothing unsaved replaced, the Allow microphone panel if the permission is missing).
*   Long press the icon, tap **Meeting**: the meeting screen opens idle with Start visible. Nothing records until the user presses Start.
*   Every shortcut lands on a screen that shows the current state. A failure to start shows the recorder's existing panel (for example Allow microphone or Choose speech). An unknown or stale action closes without doing anything.
*   `QuickRecordActivity` stays not exported, reads no extras, and acts only on actions it knows. No new exported component is added. `MainActivity` does not change.
*   Labels use existing translated strings, so they appear in every app language and TalkBack reads the same words as the rest of the app.

## Non-Goals

*   Any private or not saved shortcut. A Private note shortcut was considered and dropped by the owner (see Alternatives).
*   Changing the home screen widget or the Quick Settings tile.
*   Starting a meeting recording from any shortcut.
*   The voice keyboard review bar from the original request. Dropped by the owner: Undo after insert already covers it.
*   Any lock screen entry point.

## Open Questions

*   Can a launcher shortcut start `QuickRecordActivity`, and then the microphone foreground service, from a cold start? Answered by device check 1 before merge. If it fails, do not merge; revisit D1.

## Critical User Journeys (CUJs)

### CUJ 1: Voice note from the icon

*   **Given**: The app is installed, the microphone is allowed, and nothing is recording.
*   **When**: The user long presses the icon and taps Voice note.
*   **Then**: The recorder opens and recording starts. Stop, the result and saving work as for a take started in the app.

### CUJ 2: Meeting from the icon

*   **Given**: Nothing is recording.
*   **When**: The user long presses the icon and taps Meeting.
*   **Then**: The meeting screen opens idle. No audio is captured until the user presses Start.

### CUJ 3: A shortcut while something is already running

*   **Given**: A voice note is recording, or a result is waiting to be saved, or a meeting is recording.
*   **When**: The user taps either shortcut.
*   **Then**: The app opens. Nothing new starts, and nothing is replaced or stopped. Voice note opens the recorder. Meeting opens the meeting screen, which already shows the running take's recording panel and keeps Start blocked until it ends.

### CUJ 4: Microphone permission missing

*   **Given**: The microphone permission is not granted.
*   **When**: The user taps Voice note.
*   **Then**: The recorder opens with its Allow microphone panel. Nothing records.

## Technical Plan (Architecture)

### How each shortcut reaches the app

```text
long press icon
  ├── Voice note ─▶ QuickRecordActivity (QUICK_RECORD)       ─▶ start() and lock() when tileAction is START ─▶ MainActivity, recorder
  └── Meeting    ─▶ QuickRecordActivity (QUICK_OPEN_MEETING) ─▶ starts nothing                             ─▶ MainActivity, meeting screen
```

*   **Voice note** uses the existing action `dev.sudharsana.babblescribe.action.QUICK_RECORD`. The trampoline's code for it does not change: it starts only when `tileAction` is START, otherwise it opens the recorder (CUJ 1, CUJ 3).
*   **Meeting** uses a second fixed action, `dev.sudharsana.babblescribe.action.QUICK_OPEN_MEETING`, on the same trampoline. That action never calls `start()`. It only calls `startActivity(QuickShortcut.openIntent(this, Routes.MEETING))`, the intent the meeting notifications already use. `MeetingGate` still requires the visible screen and an explicit Start.
*   **Why both go through the trampoline.** Android launches static shortcut intents with task clearing flags. Aimed at `MainActivity`, those would rebuild the app's task and drop unsaved edits. The trampoline has an empty task affinity (`AndroidManifest.xml:199`), so the flags clear only its own task, and `openIntent` (single top, clear top) then reaches `MainActivity` through `onNewIntent`, as the notifications do. This also keeps `MainActivity` unchanged.
*   **No routing rules.** When a voice note runs, the meeting screen already shows the compact recording panel and its wait message, and `MeetingGate` refuses Start with BUSY. So Meeting needs no redirect.
*   **XML repeats the action strings.** `shortcuts.xml` cannot call Kotlin, so it spells the two action strings by hand. The declaration tests in `QuickShortcutsTest` fail if either differs from `QuickShortcut.ACTION` or `QuickShortcut.ACTION_OPEN_MEETING`.
*   **Rollback.** After a downgrade the static shortcuts disappear with the older build's manifest. A pinned or restored Meeting copy reaching an older build carries an action that build does not know, so the trampoline closes without doing anything.

### Security

*   No new exported component. `QuickRecordActivity` stays not exported. Launcher shortcuts are started by the system with the publishing app's identity, which is what lets them reach a non exported activity of the same app. This is an assumption confirmed by device check 1 before merge.
*   New caller: any app holding the launcher role can fire the app's own shortcuts. It can only start a voice note in the visible recorder, with the recording notification shown, or open the meeting screen. It cannot pass extras, choose a route, or start a meeting recording.
*   Every tap is checked again at that moment (`tileAction`, microphone permission, speech route), so pinned or restored shortcuts cannot do more than a fresh one.
*   An independent security review covers the PR before merge.

### Decision D1: how the shortcuts are declared

**Decided by the author (2026-11-30): D1a, a static file.**

*   **D1a. Static `res/xml/shortcuts.xml`**, declared on `MainActivity` with `android.app.shortcuts` meta data. Shortcuts exist from install, before the app is ever opened, and the system relabels them on a phone language change. Costs: the XML hard codes the target package, so the spike build (package suffix `.spike`) removes the meta data in its own manifest and has no shortcuts; the meta data name goes into `play/manifest-allowlist.json` (`scripts/check_play_manifest.py` rejects new meta data names); shortcuts cannot be hidden or changed at runtime; the in-app language does not relabel them, because Android resolves static shortcut labels in the system locale. Fails if a future build type adds a package suffix without removing the meta data; the declaration tests in `QuickShortcutsTest` pin this.
*   **D1b. Dynamic, published in code** with `ShortcutManagerCompat.setDynamicShortcuts`. The package comes from the running app, with no manifest or allowlist change. Costs: the shortcuts appear only after the app has been opened once; code must republish on a language change; a small publisher class and its tests. Rejected: the author preferred shortcuts that exist from install.

### Strings and docs

*   No new strings. Each shortcut uses the same existing string for its short and long label: `quick_tile_label` ("Voice note", 10 characters) and `routes_title_meeting` ("Meeting"). Both exist in the default and the 8 other locales, and both fit Android's limits (10 characters short, 25 long).
*   `docs/GLOSSARY.md` gains a "voice note" row whose translations are the existing `quick_tile_label` values.
*   `quick-tile-and-widget.md` lines 43, 44 and 80 and the `QuickRecordActivity` comments are corrected (see Files).
*   `PRIVACY.md` does not change: a voice note from the icon is the same as one from the tile.

## Alternatives Considered

All rejected by the author or the owner as noted.

*   **Private note shortcut, in every variant** (force the Private session switch on; a per take private flag on `start()`; a phone only take). Dropped by the owner on 2026-11-30. It was the source of every serious review finding: a failed take could leave the Private session switch on, its "did not start" line had no way to show, and its label risked suggesting the speech stays on the phone. It also adds a second meaning of "private".
*   **Meeting shortcut that starts recording at once.** Rejected: a meeting records other people, and an accidental tap must not record a room.
*   **Meeting aimed straight at `MainActivity`.** Rejected: static shortcut task flags rebuild the app's task and drop unsaved edits, and a routing rule there would also change the meeting notifications.
*   **Dynamic shortcuts (D1b).** See Decision D1.
*   **Extend `quick-tile-and-widget.md` instead of a new doc.** Rejected: a separate doc keeps the launcher entry points readable; the old doc gets corrected lines and a pointer.

## Detailed Implementation Plan

One PR, one atomic phase. Exception to the full local gate in `AGENTS.md`, by owner decision (2026-11-30): the coder runs targeted tests in both flavors, CI runs the full suite, and the merge script reruns the targeted tests.

### Files

| File | Change | Why |
|---|---|---|
| `app/src/main/res/xml/shortcuts.xml` (new) | Two `<shortcut>` entries. `voice_note`: `targetClass` `dev.sudharsana.babbleflow.QuickRecordActivity`, action `dev.sudharsana.babblescribe.action.QUICK_RECORD`, icon `@drawable/ic_shortcut_voice_note`, short and long label `@string/quick_tile_label`. `meeting`: `targetClass` `dev.sudharsana.babbleflow.QuickRecordActivity`, action `dev.sudharsana.babblescribe.action.QUICK_OPEN_MEETING`, icon `@drawable/ic_shortcut_meeting`, short and long label `@string/routes_title_meeting`. Both `targetPackage` `dev.sudharsana.babblescribe`. Ids never change once shipped (launchers key pinned copies on them). | Declares the shortcuts (D1a). The Kotlin package `dev.sudharsana.babbleflow` differs from the app id on purpose (`AGENTS.md`). |
| `app/src/main/res/drawable/ic_shortcut_voice_note.xml` (new) | Copy of the `ic_mic` glyph, filled `#146C5E`. `ic_mic` stays white and unchanged. | Launchers draw shortcut icons on a light circle, so a white glyph is invisible. |
| `app/src/main/res/drawable/ic_shortcut_meeting.xml` (new) | Plain 24dp vector of two people, same style as `ic_mic`, filled `#146C5E`. | No meeting icon exists, and it needs the same tint as the voice note icon. |
| `app/src/main/AndroidManifest.xml` | Add `<meta-data android:name="android.app.shortcuts" android:resource="@xml/shortcuts" />` inside `MainActivity`. Update the comment above `QuickRecordActivity` (line 192) to name the tile, the widget and the two launcher shortcuts. No new component, no change to `exported`. | Static shortcuts attach to the launcher activity. |
| `app/src/spike/AndroidManifest.xml` | Inside `MainActivity`, the same meta data with `tools:node="remove"`. | Spike has a package suffix; it ships no shortcuts instead of keeping a second XML copy. |
| `play/manifest-allowlist.json` | Add `android.app.shortcuts` under `meta_data`. | The Play manifest check rejects new meta data names. |
| `app/src/main/kotlin/dev/sudharsana/babbleflow/QuickShortcuts.kt` | Add `QuickShortcut.ACTION_OPEN_MEETING = "dev.sudharsana.babblescribe.action.QUICK_OPEN_MEETING"`. In `QuickRecordActivity.onResume`: `ACTION` keeps today's code unchanged; `ACTION_OPEN_MEETING` only calls `startActivity(QuickShortcut.openIntent(this, Routes.MEETING))` and never touches `RecordingRuntime`; any other action finishes without acting, as today. Update the `ACTION` and class comments: the tile, the widget and launcher shortcuts reach it. | Meeting path through the trampoline; no extras read. |
| `app/src/test/kotlin/dev/sudharsana/babbleflow/QuickShortcutsTest.kt` (declaration tests, in the same class as the trampoline tests) | Parses `app/src/main/res/xml/shortcuts.xml` from disk: two entries, ids `voice_note` and `meeting`, `targetClass`, action, icon and label ids as above, `targetPackage` equals `dev.sudharsana.babblescribe`, actions equal the `QuickShortcut` constants. Main manifest: `QuickRecordActivity` not exported, no new exported component, shortcuts meta data present on `MainActivity`. Spike manifest (read from disk): removes the shortcuts meta data. Allowlist contains `android.app.shortcuts`. | Pins the declaration. Kept in the existing class: a separate new class made test-play fail on CI with Robolectric's FileSystemAlreadyExistsException; the cause is not proven (the forkEvery partition is a suspect). |
| `app/src/test/kotlin/dev/sudharsana/babbleflow/QuickShortcutsTest.kt` | Add: `ACTION_OPEN_MEETING` never calls `start()` in any recorder state (idle, recording, ready) and opens the meeting screen; an unknown action does nothing; extend the existing extras test to both actions. | Behaviour of the trampoline. |
| `docs/designs/quick-tile-and-widget.md` | Line 43: "the tile, the widget and the two launcher shortcuts (see launcher-shortcuts.md)". Line 44: "one of two fixed actions, `QUICK_RECORD` or `QUICK_OPEN_MEETING`; anything else closes". Line 80: "a debug build (same package as release)". | Keeps the old doc true. |
| `docs/GLOSSARY.md` | Add a "voice note" row; translations copied from `quick_tile_label` in each locale. | Consistent naming. |
| `CHANGELOG.md` | One line under Unreleased: Voice note and Meeting shortcuts on the app icon. | Release notes. |

### Mutation check

Each change must make a test fail: make `ACTION_OPEN_MEETING` call `start()` (no start test fails); accept any action (unknown action test fails); change an action string in `shortcuts.xml` (declaration test fails); remove `tools:node="remove"` from the spike manifest (spike test fails).

### Checks before merge

*   Independent security review of the PR: new caller of `QuickRecordActivity`, the new action, the static shortcut declaration.
*   `python3 -I scripts/check_locales.py`, `./scripts/check-brand.sh`, `python3 -I scripts/check_test_seams.py`, `python3 -I scripts/check_flavor_classpath.py`, `python3 -I scripts/render_privacy.py --check`, `./gradlew :app:processPlayReleaseMainManifest -PallowUnsignedRelease` then `python3 -I scripts/check_play_manifest.py --flavor play`, `:app:lintOssDebug`, `:app:lintPlayDebug`.

### Device checks

On the emulator with a debug build, before merge; then on the owner's phone with the release build, before Play upload.

1.  From a cold start (app swiped away), long press the icon and tap Voice note: recording starts, with no "could not start" error. If this fails, do not merge.
2.  Meeting: the meeting screen opens idle; nothing records until Start.
3.  While a voice note records, tap Meeting: the meeting screen opens with the recording panel, and the recording continues.
4.  Pin both shortcuts to the home screen and tap each.
5.  With the microphone permission denied, tap Voice note: the Allow microphone panel shows and nothing records.
6.  Change the phone language: the shortcut labels appear in the new language. The in-app language does not relabel static shortcuts (Android resolves them in the system locale); this is a known limit.
