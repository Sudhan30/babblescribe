# Phase 1 device checklist

Run this on real phones before a Phase 1 release (BW-001 to BW-005). Nobody has run it yet: every box is open.

**How to use it**

* Tick a box only after you saw the result on a device. Write the device, Android version and build under "Run log" at the end.
* Test at least one small phone on Android 10 to 12, one current phone on Android 14 or later, and one device with an aggressive battery manager (Samsung, Xiaomi or similar).
* Use a build from a release candidate, not a debug build with a debugger attached.
* A step that says "no second recording" means: the recording timer, the notification and the floating mic never show two takes at once, and exactly one note is saved.
* Use the same test sentences each time: one short English sentence, one 90 second passage, one Tamil and English mixed sentence.

Automated tests cover the logic behind many of these (see the end). This list is for what only a device can show.

---

## 1. Install, upgrade and restore

- [ ] Fresh install shows the speech choice screen once, and never again after a choice is made
- [ ] Upgrade from the previous public release keeps History, Library recordings, the speech flow, connections and the dictionary
- [ ] After the upgrade the first launch does not repeat the first run chooser or the guided first dictation
- [ ] Restore an encrypted backup on a second phone: notes, dictionary and flow come back, and keys must be entered again
- [ ] Restore with a wrong recovery key says so and changes nothing
- [ ] Uninstall and reinstall without a backup starts clean and shows no old notes
- [ ] The app label, icon and package look correct in the launcher, App info and the recents screen

## 2. Speech model states

- [ ] No model downloaded: Home shows the model setup button, not Record
- [ ] Download a model on Wi-Fi: progress moves, the button can cancel, and the file passes its integrity check
- [ ] Switch to airplane mode mid download: it fails with a clear message and Retry resumes or restarts cleanly
- [ ] Downloaded model: Home shows "Record a thought" and a take works offline
- [ ] Delete the model in Models, then tap Record: the message says the speech model is missing or deleted and points to Models
- [ ] Same case from the floating mic: the error panel says the model is missing and the button opens Models
- [ ] Same case from the voice keyboard: the message appears and no recording starts
- [ ] **Low storage before recording**: fill the phone until under about 250 MB is free, then tap Record. The message says storage is nearly full, nothing was deleted, and no recording starts
- [ ] **Low storage during recording**: let free space fall under about 250 MB while recording. Recording stops, the audio so far is kept in Library, and the message says how to free space
- [ ] After freeing space, the same recording in Library can be transcribed
- [ ] Low storage while downloading a model says there is not enough space and keeps existing models
- [ ] No setting or message ever deletes your notes or recordings to make room

## 3. Every microphone entry point, one session at a time

For each pair below, start the first, then try the second while the first is recording, and again while it is transcribing. The second must do nothing harmful: no second recording, no second note, no crash.

- [ ] Home "Record a thought" then the bottom mic button
- [ ] Bottom mic button (hold) then Home Record
- [ ] Home Record, then open Recorder: the Recorder shows the same running take
- [ ] Home Record, then switch to another app and use the floating mic
- [ ] Floating mic recording, then open BabbleScribe and tap Home Record
- [ ] Voice keyboard recording, then tap the floating mic and the notification actions
- [ ] Guided first dictation (first run), then tap the bottom mic if it is visible
- [ ] Two quick taps on Home Record: one take starts
- [ ] Rotate the phone while recording: the timer keeps counting and there is still one take
- [ ] Stop, then immediately Record again while transcribing: Record is refused or waits, and the first note is saved once
- [ ] Cancel a recording, then start a new one right away: the new take is clean and the old audio never appears in it

## 4. Insertion targets

- [ ] Messaging app (WhatsApp, Messages or Signal): floating mic inserts into the focused field and sends nothing by itself
- [ ] Email app: inserts into the body, then into the subject, after moving focus
- [ ] Browser text field and a browser search bar
- [ ] Long editor (Docs or a notes app) with 2,000 or more words: insert at the cursor, and move the cursor mid take
- [ ] Move focus to another field while transcribing: text is not typed into the new field
- [ ] **Stale target**: leave the field while transcribing. The floating mic panel says the field changed, offers Copy and Open, and offers no Retry
- [ ] Voice keyboard: a changed field keeps the text in BabbleScribe and the notification says to open the app
- [ ] Text with line breaks goes into a multi line field intact, and becomes one line in a single line field
- [ ] An app whose field offers a custom "Paste and go" style action: the floating mic inserts the text without triggering it. In a normal field the text lands once
- [ ] Nothing is typed into a password field, and the floating mic and the voice keyboard refuse to start there

## 5. Permissions

- [ ] Microphone denied the first time: the message says BabbleScribe needs the microphone, with an Allow button
- [ ] "Don't ask again" denial: the button leads to App info, and after allowing it there recording works without restarting the app
- [ ] Revoke the microphone in Android settings while the app is open: the next Record shows the permission message
- [ ] Revoke it during a recording: recording ends cleanly and the audio so far is kept
- [ ] Notification permission denied: recording still works, and the message does not claim a notification was shown
- [ ] Accessibility service off: the floating mic is absent, the Recorder and keyboard still work
- [ ] Re-grant everything: Home returns to "Record a thought"

## 6. Network and provider failures

Use a cloud speech provider and, separately, a paired server.

- [ ] **Offline**: airplane mode then Record. The message says the speech service could not be reached and to check the connection. It shows no address
- [ ] Offline, then Retry from the Recorder: reuses the same audio, no second recording, one note after success
- [ ] Network drops mid upload: Retry is offered only when it cannot be charged twice
- [ ] Timeout on a slow network: clear message, audio kept, one note after a later success
- [ ] **Rejected key (401)**: set a wrong key. The message says the key or token was not accepted and points to Connections. No Retry on the floating mic
- [ ] **Allowance used up (quota or 402)**: the message says the allowance is used up and suggests another provider
- [ ] Rate limit (429): message says the service is busy, Retry works after a moment
- [ ] Server unreachable (paired server off): same offline message, and with a fallback step the flow moves on and says so
- [ ] A retry after a failure never inserts text twice and never shows two notes
- [ ] Provider that may already have processed the audio: Retry on the floating mic is not offered, and the message says it may have been processed
- [ ] Private session with a cloud step set to skip in private: audio never leaves the phone

## 7. Interruptions and background behaviour

- [ ] Lock the screen while recording from the app: recording continues, the notification shows Pause and Stop & Transcribe
- [ ] Lock the screen while the voice keyboard is recording: recording stops and the text is kept
- [ ] Switch apps during a take, return: the Recorder shows the live take or the result
- [ ] Switch apps during transcription: the take finishes and the "Transcript ready" notification appears when BabbleScribe is not on screen
- [ ] Notification Pause and Resume work, and the timer stays right
- [ ] Notification Stop & Transcribe ends the take once, even if tapped twice
- [ ] Swipe away the app from recents during a recording: note what happens (recording ends, audio kept) and confirm Library shows a recording that can be transcribed
- [ ] Force stop during transcription, then reopen: Library lists the recording and Transcribe finishes it without losing saved parts
- [ ] Reboot mid recording: the audio captured so far is listed in Library
- [ ] Battery saver and background restrictions on: a 5 minute recording from the app survives with the screen off
- [ ] Incoming call during a recording: recording stops or pauses, and the audio is kept
- [ ] Another app takes the microphone (voice call, camera video): the message says the microphone is busy
- [ ] Rotate on every main screen, including mid take, mid transcription and with a dialog open: no lost state, no second take
- [ ] Dark mode and light mode switch while a take is running: nothing restarts

## 8. Accessibility and display

- [ ] TalkBack: Home Record, the bottom mic, the floating mic and the keyboard mic announce a clear name and state
- [ ] TalkBack: the bottom mic can start and stop with a double tap, with no hold needed
- [ ] TalkBack reads the floating mic error panel and each of Retry, Copy, Open, Settings and Dismiss
- [ ] Font size at the largest setting and display size at the largest: no clipped buttons on Home, Recorder, Settings, the error panel and dialogs
- [ ] Dark mode: text and the Slate accent are readable on every screen listed above
- [ ] Every tappable control is at least 48dp (check with Accessibility Scanner or Show layout bounds)
- [ ] Reduce animations in Android settings: nothing relies on motion to show state
- [ ] A hardware keyboard can reach Record, Stop and the dialogs

## 9. Languages and private modes

- [ ] Tamil only dictation keeps Tamil script
- [ ] Mixed Tamil and English in one sentence keeps both scripts and does not drop words at chunk boundaries (use the 90 second passage)
- [ ] Dictionary words are respected on the on phone model and a cloud model
- [ ] A private session take is never saved, appears nowhere in History or Insights, and the audio is deleted after transcription
- [ ] A private take that fails: the floating mic panel says the audio is kept in memory only until you dismiss it, with no Open recording button
- [ ] Password fields: no recording starts from the floating mic or the voice keyboard
- [ ] Incognito browser tab with the voice keyboard behaves as a private field and discards text if the field changes

---

## 10. BW-001 to BW-005 feature steps

### BW-001 Home Record button

- [ ] With a model and the microphone allowed, Home shows one large "Record a thought" button that is visible without scrolling on a small phone
- [ ] Tap it: recording starts locked, the button changes to Open recorder, and the heading says it is listening
- [ ] Tap Open recorder: the Recorder opens on the same take
- [ ] Without a model, without the microphone, or without a speech connection, Home shows the matching setup button and never Record
- [ ] Finish a take: Home offers to open the transcript, and the copied text lands on the clipboard once

### BW-002 Opening a tapped note

- [ ] Tap a recent note on Home: that exact note opens, not the History list top
- [ ] Back returns to Home
- [ ] Tap a note that was deleted in the meantime (delete from History, then use a stale Home): History opens with a short notice, no crash
- [ ] Opening a note works after rotation and after the app was in the background

### BW-003 Guided first dictation

- [ ] Fresh install: the guided setup offers Download, then the microphone request, then a practice dictation
- [ ] The practice take is private: nothing is saved to History and no Library recording is kept
- [ ] Decline the microphone: the guide explains and offers Allow again, without a dead end
- [ ] Cancel the download: the guide offers Download again and nothing is half installed
- [ ] Low storage during the guided download shows the storage message
- [ ] Leaving the guide early leaves a usable app, and Settings, Permissions & setup still shows what is left to do
- [ ] Finishing the guide ends on Home with Record ready

### BW-004 Floating mic error panel

- [ ] Cause an offline error from the floating mic: a pill shows the message, then shrinks to a chip after a few seconds and stays until you act
- [ ] Tap the chip: the panel opens with only the actions that apply
- [ ] **Retry** (offline, nothing sent): runs once on the same audio, inserts once into the same field
- [ ] **Copy**: puts the words on the clipboard when words exist
- [ ] **Open**: opens the saved note or the saved recording, whichever exists
- [ ] **Settings**: opens the Speech settings page for a key or setup problem, Models for a missing model, or the microphone permission for a denied one
- [ ] **Dismiss**: removes the panel and the chip and leaves nothing covering the field
- [ ] The panel never takes focus from the keyboard or the field, and a touch outside closes it and still reaches the app behind
- [ ] A new recording while an error is showing replaces it cleanly

### BW-005 Reliability, privacy and diagnostics

- [ ] Settings, More, About lists "Export diagnostics"
- [ ] Opening it shows the full text first, before any file picker
- [ ] The preview lists the app version, Android SDK, device, route types, three checks and recent takes with dates with no time of day
- [ ] The preview shows no transcript text, no note titles, no dictionary words, no key, no address or host name and no provider name (set up a provider with a recognisable name and address, then search the preview for them)
- [ ] Cancel in the file picker writes nothing and shows nothing alarming
- [ ] Save writes a `.txt` file where you chose, and its content matches the preview exactly
- [ ] Airplane mode: export still works, and no network traffic is made (check with a traffic monitor if available)
- [ ] A private take made just before the export does not appear in it
- [ ] Rotate the phone or recreate the app (for example change the display size or the language) while the save picker is open, then finish saving: the file is still written
- [ ] The microphone permission, the model check and the low storage check in the preview match the phone's real state after you change each one

---

## Covered by automated tests (do not repeat by hand unless something changed)

* One session at a time across the Recorder, Home and bottom mic quick take, floating mic, voice keyboard and guided practice take, including while processing
* The microphone lease, a recreated view model sharing one runtime session, hiding the app, repeated Stop, Cancel with a late completion, repeated Retry and Retry after Dismiss
* Recovery of a recording left "transcribing", "interrupted" or "saved" through Transcribe in Library
* Notification Pause, Resume and Stop, a service that dies mid take, an old service not stopping a newer take, and the system timing out the microphone service
* The wording for a missing model, low storage, offline, a rejected key and a used up allowance
* The diagnostics file: allowlist, rounding, and the absence of seeded keys, addresses, transcripts and private takes

## Run log

| Date | Device | Android | Build | Tester | Sections done | Notes |
|------|--------|---------|-------|--------|---------------|-------|
|      |        |         |       |        |               |       |
