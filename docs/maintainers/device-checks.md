# Device checks before a release switches a feature on

Some features ship switched off and are switched on later in a release pull request. This page holds the checks that must pass on a real phone first. Tests under Robolectric do not replace them (see "Lessons that cost time" in [README.md](README.md)).

Use fixture audio only on emulators and shared test devices. Never copy a person's real recordings, transcripts or accounts onto them.

Notes about a particular phone, how it is connected and who owns it stay out of the repository. A maintainer keeps them in `docs/maintainers/local/`.

## Share audio in

The entry is the alias gated by `bool/share_audio_enabled`. It is `false` in `app/src/main/res/values/bools.xml` and `true` in the debug and spike build types. Switch it on only in a release pull request, and only after every step below has passed. Record the phone model, the Android version, the file types that worked and the times for the long files in the open questions of `docs/designs/share-audio-in.md`.

**Before you start**

1. Install a test build that has its own application id suffix, so it sits next to the normal app and never replaces it. The `spike` build type of the `oss` flavor has one (`./gradlew :app:assembleOssSpike`). Never install a build with the normal application id over an app that holds real notes.
2. Open the test build once and set up one working speech connection, and a paired server if you use one. Turn on Save notes in history (Settings): sharing needs it.
3. Collect real files: a few voice notes from a chat app (Opus), one M4A, one MP3, one AMR, a file of about 10 minutes and a file of about 40 minutes.

**Real file types**

4. Share one voice note to BabbleScribe from the app that holds it. Expect a sheet with a place for the audio to go (`share_sheet_where`), a language, the length and one Start button. Tap Start. Expect the sheet to close and a notification that says the note is being transcribed.
5. Open the "Shared voice note ready" notification. Expect a note with the text, playable audio and a title that starts "Shared voice note". Write down how long it took.
6. Repeat with the M4A, the MP3 and the AMR. Write down any type that is refused or plays wrong.
7. Share a file that is not audio, or a video. Expect a short refusal and nothing stored.

**Long files and speed**

8. Choose "On this phone" and share the 10 minute file. Expect an estimate on the sheet. Write down the real time from Start to ready.
9. Share the 40 minute file the same way and write down the time. Expect the note to start with "First 40 minutes only" only when the file is longer than 40 minutes.
10. Open the note while a long file runs. Expect the text to grow and a line like "Transcribing, 3 of 9".

**Several files and dictation**

11. Share three voice notes at once. Expect three separate notes, each with its own progress.
12. Start a long import, then dictate with the voice keyboard. Expect the dictation to start at once and finish normally, and the import to pause and then carry on. The finished import must have no missing or doubled text at the join.

**Interruptions**

13. Start the 40 minute import, wait until it is part way, then force stop the app. Open it again. Expect a "Shared voice note paused" notification with "Tap to continue", and nothing running by itself. Tap it. Expect the work to carry on from the next piece.
14. Turn notifications off for BabbleScribe and share a short voice note. Expect the job to show on Home and in Notes with its progress. Turn notifications back on afterwards.
15. Turn Save notes in history off and try to share. Expect "Turn on Save notes in history to use Share" and a way to the setting. Turn it back on.

**Privacy lines**

16. With the paired server off, choose "On this phone or my GPU server" and share a short note. Expect the phone to transcribe it if it has a model for the language, and "Waiting for your server" if not. Turn the server on. Expect a note the phone wrote to offer "Get a better transcript from your server", and the first text to stay under Versions.
17. On a note kept off the cloud, tap Polish with a cloud connection. Expect "This note was kept off the cloud. Send it to ...?" with Send and Cancel.
18. Turn on On this phone only and open the sheet. Expect "My speech flow" greyed out with the reason.
19. Finish one share, lock the phone and look at the lock screen. Expect the ready notification to show the transcript text there (`ShareImportService.kt` sets public visibility). A normal dictation notification must not.
20. Start an import, then delete all history in Settings during it. Expect the import to stop cleanly, no note to appear afterwards, and the app to keep working.

**Android versions**

21. Repeat steps 4, 8, 12 and 13 on Android 14, 15 and 16. On Android 15 and later a long job may stop at the system's daily budget for background transfers, and should then show "Tap to continue". Write down the version for each pass.

## Guided connection setup

Run these once on the build named for each step.

**Sign in with OpenRouter (release build)**

1. Install a release build. Open Settings, Connections, and add an OpenRouter connection.
2. The Sign in with OpenRouter button appears only after Android has verified the site for the app (the manifest entry uses `autoVerify`). Right after install it may take a short while. On a build that is not verified, such as a debug build, expect only Paste key.
3. Tap Sign in with OpenRouter. Expect the provider's own page in a panel over the app. Sign in and allow. Expect to land back in the app with the key filled in and checked, and not saved until you tap Save.
4. Tap Sign in with OpenRouter again, then force stop the app while the panel is open. Open it again. Expect the editor to say "Sign in again" and no key filled in.
5. Repeat step 3 with each browser that may be the default. Write down any browser that leaves you on a web page instead of returning to the app. That page should say to go back and tap Sign in again.
6. Before a release, confirm the provider refuses a sign in code made without the phone's check: start a sign in on the provider's site without a code challenge, then send that code to the key exchange with any check value. It must be refused. If it is accepted, the protection that ties a code to this phone does not hold: stop and report it.

**Use as connection key (text menu)**

7. In the connection editor, tap Get a key. Expect the provider's key page in a panel.
8. Create or open a key, long press to select it and open the text menu. Expect "Use as connection key". Tap it. Expect to return to the editor with the key filled in and not saved.
9. Do steps 7 and 8 with two different default browsers. Write down where the menu item sits in each.
10. Leave the panel and the editor, then select text in any other app. Expect "Use as connection key" to be missing. It exists only while a Get a key panel is open, and for at most 15 minutes.
11. Tap Paste key. Expect Android's own "pasted" notice, the key filled in and a check result. After Save, paste somewhere else: the clipboard should be empty if it still held that key.

## Record button (bottom bar mic)

Run these on a build with the bar mic gesture, using fixture audio. The strings quoted are in `app/src/main/res/values/strings.xml` (`bar_mic_*`); the 30 minute limit is `IDLE_CAP_MS` in `BarMicGesture.kt`.

1. Tap the bottom bar record button quickly. The panel above the bar reads "Recording locked · tap Stop to finish" (or the longer line that names the 15 second silence stop), and the screen does not change.
2. Tap Stop. The words are transcribed and copied.
3. Hold the record button, speak for two seconds, let go. The words are transcribed and copied.
4. Tap quickly, then tap Discard. A dialog asks "Discard this recording?". Choose Keep recording: recording continues. Tap Discard again and confirm: the take stops and its audio folder is gone.
5. Tap quickly and stay silent. After 15 seconds the take stops by itself and says no speech was heard.
6. Tap quickly, speak, then stay silent for 15 seconds. The take stops and is transcribed with your words.
7. Hold, slide up, let go. The take stays locked and never stops on silence.
8. Hold, slide left. The take is discarded.
9. With TalkBack on, double tap the record button. It says "Recording locked". Double tap again to stop.
10. Open the TalkBack actions menu. Idle: Dictate and copy, Record a meeting. Recording: Pause, Stop, Discard.
11. Choose "Record a meeting". The Meeting screen opens and nothing records until you start there.
12. Open the Recorder. With nothing recording it shows a Record a meeting button that opens the Meeting screen.
13. Tap quickly, speak, pause, wait a minute, resume. The take keeps recording and does not stop on resume. TalkBack says "Paused" while paused.
14. Tap quickly and leave the phone untouched. After 30 minutes without any touch, pause, resume or panel action the take stops, is transcribed and saved, never discarded. Any touch restarts the 30 minutes.
15. Hold, then pull the notification shade down so the system takes the touch. The take stops and is transcribed, not discarded.
