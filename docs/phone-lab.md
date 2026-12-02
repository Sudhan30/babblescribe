# Phone lab: Android emulators for device checks

Use the phone lab for any check that needs an Android device: IME and mic overlay, meetings, downloads, screenshots, and on-device model runs. Do not start your own emulator. The lab leases one emulator per profile, resets it from a clean snapshot, and checks that it works before it hands it to you.

This page covers the agent workflow on the build host. The lab itself is installed there by the owner.

## What an emulator does not tell you

An emulator does **not** measure real phone speed, heat, battery drain, GPU or NPU paths, or Samsung specific behavior. Use it to prove correctness: the screen flow, permissions, that a model loads and answers. Never quote an emulator timing as a phone timing.

Speed checks before a release run on the owner's phone over wireless adb. The owner pairs the phone once per release; ask for it, and do not try to pair it yourself.

## Profiles

| Profile | RAM | Cores | Ports (console / adb) | Use |
|---|---|---|---|---|
| `llm` | 8 GiB | 6 | 5620 / 5621 | Gemma 4 E2B runs |
| `ui` | 4 GiB | 4 | 5630 / 5631 | IME, mic overlay, meetings, downloads, screenshots |

One agent holds a profile at a time. Pick `ui` unless you need the model.

## Workflow

1. **Acquire.**
   ```
   phone-lab acquire --profile ui --agent <your-name> --ttl 45m [--wait 10m]
   ```
   It boots from the clean snapshot (about a minute at most) and prints:
   ```
   SERIAL=emulator-5630
   export ANDROID_ADB_SERVER_PORT=5039 ANDROID_SERIAL=emulator-5630
   RUN_DIR=<results directory>
   LEASE_EXPIRES=<time>
   ```
   If the profile is busy, the command exits with code 3 and names the holder. Use `--wait` to queue, or switch profile.
2. **Set the environment.** Run the `export` line in your shell. The lab has its own adb server on port 5039. Never use the default adb server on 5037 for lab work, and never run `adb tcpip`.
3. **Install and run.** Install your debug APK with `adb install -r`. The emulator starts clean on every acquire, so anything you installed or changed earlier is gone.
4. **Collect results.** Write screenshots, model output and notes into `RUN_DIR`. The lab saves logcat there when the lease ends. `RUN_DIR` is private (mode 0700) and is deleted after 14 days or when the results folder passes 15 GB. Logcat is deleted after 3 days, because it can hold app data. Copy what you need into your PR or notes before then.
5. **Release.**
   ```
   phone-lab release --agent <your-name>
   ```
   The emulator stops at once. Always release, even after a failure. If you forget, the lease expires at its TTL (maximum 4 hours) and a reaper cleans up within 5 minutes.

Other commands: `phone-lab status`, `phone-lab health <serial>`.

## Health rules

An emulator counts as healthy only when all of these return real output within 10 seconds:

* `sys.boot_completed` is `1`.
* `pm path android` answers.
* `screencap -p` returns a non-empty PNG.
* The lab ports listen on loopback only.

If the snapshot boot is unhealthy, `acquire` retries once with a cold boot and prints `WARNING=cold boot used`. A cold boot is **not** reset: the state may be dirty, and the preloaded model may be missing. Note this in your results. If the retry also fails, `acquire` exits with code 4 and leases nothing; report it, and do not work around it with your own emulator.

A lease that stays unhealthy for 5 minutes raises an alert to the owner.

Exit codes: 0 ok, 2 usage, 3 busy, 4 unhealthy, 5 the service manager is unreachable (nothing was changed).

## Rules

* Use **fixture audio only**. Never push the owner's real recordings, transcripts or accounts to an emulator.
* Do not touch other emulators or adb servers. Other sessions may be using them.
* Never kill emulator processes by name or pattern. Use `phone-lab release`.
* Do not edit or rebuild the clean snapshot. The owner or the lab maintainer does that (`phone-lab rebuild-snapshot`) after an image or model change.
* The lab ports accept connections only from user sessions on the build host. CI jobs cannot reach them, so lab checks are not part of CI.

## Model checks (`llm` profile)

The model is preloaded into the spike app's private storage only when the spike APK is installed in the snapshot. Until the maintainer rebuilds the snapshot with the APK and the model, `llm` starts without it: download or push the model yourself and say so in the results.

## Record button checks (bottom bar mic)

Run these on a build with the bar mic gesture, using fixture audio. On the owner's S26 the owner runs them.

1. Tap the bottom bar record button quickly. The panel above the bar reads "Recording locked · tap Stop to finish", and the screen does not change.
2. Tap Stop. The words are transcribed and copied.
3. Hold the record button, speak for two seconds, let go. The words are transcribed and copied.
4. Tap quickly, then tap Discard. A dialog asks "Discard this recording?". Choose Keep recording: recording continues. Tap Discard again and confirm: the take stops and its audio folder is gone.
5. Tap quickly and stay silent. After 15 seconds the take stops by itself and says "No speech was heard."
6. Tap quickly, speak, then stay silent for 15 seconds. The take stops and is transcribed with your words.
7. Hold, slide up, let go. The take stays locked and never stops on silence.
8. Hold, slide left. The take is discarded.
9. With TalkBack on, double tap the record button. It says "Recording locked". Double tap again to stop.
10. Open the TalkBack actions menu. Idle: Dictate and copy, Record a meeting. Recording: Pause, Stop, Discard.
11. Choose "Record a meeting". The Meeting screen opens and nothing records until you start there.
12. Open the Recorder. With nothing recording it shows a Record a meeting button that opens the Meeting screen.
13. Tap quickly, speak, pause, wait a minute, resume. The take keeps recording and does not stop on resume. TalkBack says "Paused" while paused.
14. Tap quickly and leave the phone untouched in a noisy room. After 30 minutes without any touch, pause, resume or panel action the take stops, is transcribed and saved, never discarded. Any touch restarts the 30 minutes.
15. Hold, then pull the notification shade down so the system takes the touch. The take stops and is transcribed, not discarded.

## Device gate: Share audio in (owner checklist)

This list is for you, the owner. Do it once on your phone before the share entry is switched on in a release. Nothing here needs a computer except step 1. Write the times down as you go: they go into the Open Questions of `docs/designs/share-audio-in.md` and set the estimate on the share sheet.

Keep `share_audio_enabled` false in release builds until every step below passes. Switching it on is one line in `app/src/main/res/values/bools.xml`, in a release PR.

**Before you start**

1. **Install the test build.** Ask an agent to build the `oss` debug build and install it over wireless debugging. It must have its own app id suffix, so it installs next to your apps and never over them. Your daily BabbleScribe and the side by side copy keep their notes and settings. The test build is the only one with the Share entry on. If an agent hands you a build with the same app id as your daily app, stop: it would replace your notes. Open the test build once and set up one working speech connection and the paired server, if you use one.
2. In the test build, turn on Save notes in history (Settings). Sharing needs it.
3. Collect these real files: a few WhatsApp voice notes (they are Opus), one M4A (a voice memo from the phone), one MP3, one AMR (a phone call recorder file or an old voice note), a 10 minute file and a 40 minute file. Use files you are happy to transcribe.

**Real file types**

4. Share one WhatsApp voice note: long press it in the chat, tap Share, pick BabbleScribe. Expect a sheet over WhatsApp with "On this phone or my server" and "My speech flow", a language, the length, and one Start button. Tap Start. Expect the sheet to close back to WhatsApp and a message that says it is transcribing in the background.
5. Open the notification when it is ready. Expect a note with the text, playable audio, and the title "Shared voice note" with its length. Write down how many seconds it took.
6. Repeat step 4 with the M4A, then the MP3, then the AMR. Expect the same each time. Write down any file type that is refused or sounds wrong when you play the note.
7. Share a file that is not audio, or a video. Expect a short refusal and nothing stored.

**Long files and speed (on your phone model)**

8. Pick "On this phone or my server" with the server turned off or out of reach, and share the 10 minute file. Expect the sheet to say about how many minutes it will take. Write down the real time from Start to ready.
9. Share the 40 minute file the same way. Write down the real time. Expect the note to start with the line "First 40 minutes only" only if the file is longer than 40 minutes.
10. While a long file runs, open the note. Expect text that grows and a "Transcribing, 3 of 9" style line.

**Several files and dictation**

11. Share three voice notes in one go. Expect the sheet to say "3 voice notes" and three separate notes afterwards, each with its own progress.
12. Start a long import, then dictate with the voice keyboard in any app. Expect the dictation to start at once and finish normally. Expect the import to pause and then carry on from where it stopped. The finished import must not have missing or doubled text at the join.

**Interruptions**

13. Start the 40 minute import, wait until it is part way, then swipe BabbleScribe away from Recents and force stop it. Open the app again. Expect a "Tap to continue" notification and the job marked as paused. Nothing starts by itself. Tap it. Expect the work to continue from the next piece, not from the start.
14. In Android settings, turn notifications off for BabbleScribe and share a short voice note. Expect the on screen confirmation after Start, and the job visible on Home and in Notes with its progress. Turn notifications back on afterwards.
15. Turn Save notes in history off and try to share. Expect "Turn on Save notes in history to use Share" and a button to that setting. Turn it back on.

**Privacy lines**

16. Pick "On this phone or my server" with the paired server off. Expect the phone to transcribe if it has a model for the language, and "Waiting for your server" if it has none. Share a short note this way, then turn the server on. Expect a note the phone transcribed to offer "Get a better transcript from your server". Tapping it must keep the first text as a version.
17. On a note you kept off the cloud, tap Polish with a cloud connection. Expect one extra line, "This note was kept off the cloud. Send it to ...?", with Send and Cancel.
18. Turn on On this phone only, then open the sheet. Expect "My speech flow" greyed out with the reason.
19. Finish one share, lock the phone, and look at the lock screen. Expect the ready notification to show the transcript text there. This is intended for shared notes only. Confirm a normal dictation notification does not.
20. Start an import, then open Settings and tap Clear history during it. Expect the import to stop cleanly, no note to appear afterwards, and the app to keep working.

**Android versions**

21. Repeat steps 4, 8, 12 and 13 on Android 14, 15 and 16 if you can borrow phones for them. On Android 15 and later a long job may stop after the system's daily budget for background transfers, and should then show "Tap to continue". Write down the version for each pass.

**Result**

22. Write down: the phone model, the Android version, the file types that worked, and the times for the 10 and 40 minute files. Tell the agent. The agent writes them into the design and prepares the release PR that turns the Share entry on.

## Device checks: guided connection setup

Run these once on the build named for each step.

**Sign in with OpenRouter (Phase 2, release build)**

1. Install a release build from Play internal testing or the GitHub pre-release. Open Settings, Connections, add an OpenRouter connection.
2. The Sign in with OpenRouter button appears only after Android has verified babblescribe.com for the app. Right after install it may take a short while. On a build that is not verified, such as a debug build, expect only Paste key, and no sign in button. Write down which you saw.
3. Tap Sign in with OpenRouter. Expect OpenRouter's own page in a panel over the app. Sign in there and allow. Expect to land back in the app with the key filled in and checked, and expect it not to be saved until you tap Save.
4. Tap Sign in with OpenRouter again, then force stop BabbleScribe while the panel is open. Open the app again. Expect the editor to say "Sign in again". No key is filled in.
5. If you use Samsung Internet or Firefox as the default browser, repeat step 3 in each. Write down any browser that leaves you on a web page instead of returning to the app. That page should say to go back and tap Sign in again.
6. Before release, confirm OpenRouter refuses a sign in code made without the phone's check. Start a sign in on OpenRouter's site without a code challenge, then send that code to the key exchange with any check value. It must be refused. If OpenRouter accepts it, tell the agent: the protection that ties a code to this phone would not hold.

**Use as connection key (text menu)**

7. In the connection editor, tap Get a key. Expect the provider's key page in a panel.
8. Create or open a key, long press to select it, and open the text menu. Expect "Use as connection key" in the menu. Tap it. Expect to return to the editor with the key filled in and not saved.
9. Do steps 7 and 8 once with Chrome as the default browser and once with Samsung Internet. Write down where the menu item sits in each.
10. Leave the panel and the editor, then select text in any other app. Expect "Use as connection key" to be missing from the menu. It exists only while a Get a key panel is open, and for at most 15 minutes.
11. Tap Paste key. Expect Android's own "pasted" notice, the key filled in, and a check result. After Save, paste somewhere else: the clipboard should be empty if it still held that key.

## Troubleshooting

* `busy` and the holder is stale: wait for its TTL, or ask the holder to release. Do not try to remove its lease.
* `adb devices` shows nothing: you forgot the `export` line, or you are using the default adb server.
* `acquire` exits 4 twice in a row: stop and report to the owner with the output.
