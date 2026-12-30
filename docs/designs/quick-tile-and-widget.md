# Quick Settings tile and home screen widget

*   **Author:** Sudharsana
*   **Status:** Proposed (owner approved the idea on 2026-11-20; this page is the plan)
*   **Date:** 2026-11-20

--------------------------------------------------------------------------------

## Overview

Two small shortcuts to the recorder:

*   A **Quick Settings tile**. One tap starts a voice note recording in the app's recorder. A second tap stops it and sends it to transcription, the same as the Stop button. While a recording runs the tile shows its Recording state.
*   A **home screen widget**. It shows a Record button and the title of the most recent saved note. It never shows transcript text, and Android never shows it on the lock screen. If it is redrawn while the phone is locked (or when the screen goes off) it draws nothing at all.

Neither shortcut adds a new way to record. Both open the same recorder, with the same switches, routes and privacy rules. The floating mic and the voice keyboard are not changed.

## How the tile works

*   **Label and icon.** The label is "Voice note" and the icon is the app's existing microphone drawable (`ic_mic`). The subtitle reads "Recording" while a recording runs and "Tap to record" when idle (Android 10 and newer show a subtitle).
*   **State.** The tile is Inactive when nothing records, Active while a voice note records. It follows the recorder's state while the tile is visible (`onStartListening` to `onStopListening`). If the app process is not running, nothing records, so the tile is Inactive. The tile never creates the recorder just to look at it.
*   **First tap (idle).** The tile opens a small invisible screen of the app and that screen starts the recording, then moves to the recorder. Detail below, "Why the tile goes through an activity".
*   **Second tap (recording).** The tile calls the recorder's Stop directly. That is the same call as the Stop button in the recording notification, so it starts nothing new. It applies only to a voice note recording; if a meeting recording or a keyboard take is running, the tile opens the app instead and leaves that recording alone.
*   **Processing or error.** The tile opens the app to the recorder so the person can see the result. It never starts a second recording.

## Why the tile goes through an activity

Two Android rules shape this. Both were checked against the Android documentation on 2026-11-20.

1.  **Starting activities from a tile.** Android 14 (API 34) deprecates `TileService.startActivityAndCollapse(Intent)` and says to use `startActivityAndCollapse(PendingIntent)` instead
    ([TileService reference](https://developer.android.com/reference/android/service/quicksettings/TileService)). The app supports Android 11 (API 30) and newer, so it uses the PendingIntent form on API 34 and newer and the Intent form below that. A plain `startActivity` from a tile is not allowed.
2.  **Microphone foreground service limits.** The recorder runs a foreground service of type `microphone`. Android treats the microphone as a while in use permission, and on apps that target Android 14 or newer, creating such a service from the background throws a `SecurityException`. The documented exemptions are a system component, interaction with an app widget, interaction with a notification, a PendingIntent sent by a different visible app, and a few device policy cases. A Quick Settings tile is **not** in the list
    ([Restrictions on starting a foreground service from the background](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start), the sections "Exemptions" and "While in use permission").

So a tile click must **not** start the recorder's foreground service itself. Instead the tile fires a PendingIntent for an activity, and that activity (visible, so the app is in the foreground) starts the recording. The app already handles a refused start safely: the take ends in an error that the recorder shows (`ForegroundStartRefused`).

Stopping is different. Stop does not create a microphone service; it ends the capture and asks the already running service to move to its data sync step, exactly as the notification's Stop action does today.

**Locked phone.** Starting needs the app on screen, so the tile calls `unlockAndRun` and only then opens the activity (`isLocked` is checked first). The person has to unlock first. Stopping a recording that is already running does not reveal anything, and the notification Stop action already works on the lock screen, so the tile's stop does not ask for an unlock.

## The new activity and the intent (the part to review)

*   A new activity, `QuickRecordActivity`, is **not exported**. Only the app's own entry points can reach it: the tile, the widget and the two launcher shortcuts (see [launcher-shortcuts.md](./launcher-shortcuts.md)). No other app can start a recording through it, and it takes no extras and no data.
*   It checks that the intent's action is one of two fixed actions, `dev.sudharsana.babblescribe.action.QUICK_RECORD` or `QUICK_OPEN_MEETING` (launcher shortcut, opens the meeting screen and starts nothing), and ignores anything else (it closes). Extras are never read.
*   When it resumes with the right action it calls the recorder's `start()` with the default parameters and `lock()` (the Record button's call) only when the tile would start too, that is when nothing records and nothing waits (a result not saved yet, a failed take kept for Retry and any take in progress are never replaced). Then it opens `MainActivity` on the recorder screen and closes itself. With no microphone permission the recorder already shows its "Allow microphone" panel.
*   `MainActivity` stays exactly as it is, so the exported activity gains no new action.
*   It is translucent, has an empty task affinity and is excluded from recents, like the existing `MicPermissionActivity`.

## The widget

*   **What it shows.** A Record button (microphone icon and the word "Record") and, under it, the title of the most recent saved note. Only the stored title is used. If the note has no title, the widget shows "Untitled note" and never falls back to the first line of the text. With no saved notes it shows "No notes yet". With Save notes in history off it shows no title line at all, because notes may exist that the widget does not read.
*   **Taps.** The Record button fires the same PendingIntent as the tile, so it opens the recorder and starts. The title area opens the app on History. The widget does not start the microphone service itself either, so it does not depend on the widget exemption above.
*   **Locked phone.** The widget is declared for the home screen only (`widgetCategory="home_screen"`), so Android never puts it on a lock screen. As a second guard, when it builds its view it checks the phone is unlocked; if the phone is locked, or the user's storage is not unlocked yet, it renders an empty view with no text and no button. The empty view has one invisible tap target that only redraws the widget, and after a restart Android sends the widget `APPWIDGET_UPDATE` once the user first unlocks, which draws it, so it does not stay blank.
*   **Refresh.** Updates come from the widget host (including `APPWIDGET_UPDATE` after the first unlock following a restart), and from hooks in the app process that run only while a widget exists: a redraw when the note list changes, when the Save history setting changes, when the user unlocks (`USER_PRESENT`) and when the screen goes off (`SCREEN_OFF`, so it is drawn empty if the phone locks). The two system broadcasts are registered not exported. Only one redraw runs at a time. There is no timed polling (`updatePeriodMillis` is 0).
*   **No new dependency.** It is a plain `AppWidgetProvider` with `RemoteViews`, in light and dark with the app's palette (`bf_*` colours), with content descriptions for TalkBack. Glance is not used.

## Manifest and allowlist

Both are exported components and must be added to `play/manifest-allowlist.json` under `exported_components`:

*   `service:dev.sudharsana.babbleflow.QuickRecordTileService` (exported with `android.permission.BIND_QUICK_SETTINGS_TILE`, so only the system can bind it);
*   `receiver:dev.sudharsana.babbleflow.QuickRecordWidgetProvider` (a widget host must be able to send it broadcasts; it acts on nothing but a redraw: `APPWIDGET_UPDATE`, `APPWIDGET_ENABLED` and the app's own refresh action, and reads no extras).

No new permission and no new foreground service type are needed. `QuickRecordActivity` is not exported, so it is not in the list.

## How existing rules still hold

*   **On this phone only.** The switch is bound before any component runs (`PhoneOnlyInitializer`), and a recording started by the tile goes through the same controller and the same route as any other, so the switch applies unchanged.
*   **Private takes.** The recorder's Private session switch keeps its meaning. The tile and widget do not set or clear it. A private take is never saved, so it never appears as the widget's latest title.
*   **Floating mic and keyboard.** Untouched. The tile does not start while the voice keyboard or the floating mic is recording (the controller already refuses a second start).
*   **Privacy text.** The app reads one more thing (the latest note title) for the widget, on the phone only, so `PRIVACY.md` gets one sentence and `docs/privacy.html` is regenerated.
*   **Strings.** All new text is in string resources in the default values and all 8 other locales.

## Test plan

*   Robolectric: the tile state follows the recorder state (idle, recording, processing, meeting); a tile click while recording calls stop and a click while idle fires the PendingIntent.
*   Robolectric: the widget view has no text and only one redraw tap target while the phone is locked, and shows the title (never text) when unlocked.
*   Robolectric: `QuickRecordActivity` with an unknown or missing action does nothing and starts no recording; with the right action it starts one.
*   A manifest test: the activity is not exported, the tile requires the bind permission.
*   On the emulator and on the owner's phone with a debug build (same package as release): add the tile, add the widget, record and stop from each, and check the locked behaviour.

## Out of scope

The Expressive redesign, a meeting tile, pause from the tile, and a Glance widget.
