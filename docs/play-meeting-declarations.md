# Play Console texts for the release that ships "find who spoke" (ADR-011 M6)

These are the exact texts to paste into the Play Console for the release that contains `MeetingPassService`. They replace the Microphone text in
ADR-007 section 2 and its 2026-11-08 note, and the "Data sync declaration: unchanged" line of that note, because from this release a meeting's audio
can leave the phone after End and a meeting uses the data sync type. Source of truth: ADR-011 section 6 ("Console texts"). If the two ever differ,
the ADR wins and this file is corrected.

No new permission and no new foreground service type: the types stay `microphone` and `dataSync`. `MeetingPassService` is listed in
`play/manifest-allowlist.json` as `dataSync`.

## Foreground service: Microphone

The user starts dictation by tapping the floating mic in another app or Record in BabbleScribe, or starts a meeting recording by opening the Meeting screen in BabbleScribe and tapping Start. Recording continues while the user is in another app or has left BabbleScribe; the notification shows a timer with Pause and either Stop & Transcribe (dictation) or End (a meeting). A dictation stops when the user taps Stop. A meeting stops when the user taps End, after 4 hours of recording, or after a 2 hour pause. If interrupted, the audio captured so far is kept, and for a meeting the user is offered Continue recording or Finish. Nothing is sent while a meeting is recorded. After the user taps End, and only when the user starts it, BabbleScribe finds who spoke in the meeting, either on the phone or by sending the recording to a speech service the user added with their own key; the user is told where the audio goes before anything is sent. Dictation audio goes only to the speech service the user chose. A server the user paired with the optional recording library also receives kept recordings.

## Foreground service: Data sync

After the user taps Stop, BabbleScribe uploads the recording to the speech service the user configured (with their own key or their own paired server) and downloads the transcript, or processes the saved audio file with an on device model. It usually takes seconds and can take minutes for long recordings. A 'Transcribing your recording' notification is shown and the service stops when the transcript is ready. If interrupted, no transcript is produced and the user must retry. After the user records a meeting, taps End and starts finding who spoke, BabbleScribe does the same for the whole meeting: it processes the saved audio with an on device model, or uploads it to the speaker or speech service the user added with their own key, and downloads the result. This starts only from a screen the user is looking at, a 'Finding who spoke' notification is shown for the whole pass, and the service stops when the result is saved or the user cancels. A long meeting can take many minutes. If interrupted, nothing is lost: the audio is kept and the user can finish later with 'Finish finding speakers'.

## What "the user starts it" means

The End sheet asks how many people spoke and names where the audio goes. Tapping a number starts finding who spoke. Closing the sheet (Back, a tap outside it, a swipe or the Later button) starts nothing. When no speaker step can run, the sheet shows Get the transcript without speakers instead, with the line that names every speech step it may send to. Finish finding speakers, Retry and Get the transcript without speakers each show the line first and need one more tap. The two console texts above stay true: every start is a tap on a screen that shows the line for that start (the speaker line, or for the plain transcript the line that names every step it may send to).

## Review video

Add to the Data sync clip: a saved meeting, the End sheet with the line that names where the audio goes, a tap on a number of people, the
"Finding who spoke" notification while the pass runs, and the saved result. The Microphone clip stays as in ADR-007 (Meeting screen, Start,
switch to another app, pull down the notification, End).

## Data safety form

No new data type (confidence medium). Meeting audio is "Audio: Voice or sound recordings", collected, optional, not shared (a transfer the user
starts, to a service the user chose). Names and the on phone voice measurements never leave the phone. Re-read both answers before the release.

# Play Console texts for the release with guided connection setup, and the one that switches on Share audio in

Guided connection setup is active on `main`, so its section below applies to the next release. The Share audio in steps apply only to the release that has the Share entry on (design `docs/designs/share-audio-in.md`, ADR 0015, and ADR 0007 amendment 2026-11-25). Do not do them for a release that keeps the Share entry off.

## Foreground service: Data sync (add one sentence)

Keep the existing Data sync text above, and add this sentence at its end. It is the wording from the ADR 0007 amendment of 2026-11-25:

"BabbleScribe also transcribes an audio file the user shared to the app, in the background with a progress notification and a Cancel action. It starts only after the user taps Start on the share sheet and stops when the file is done."

No new permission and no new foreground service type: the types stay `microphone` and `dataSync`. The new service is `ShareImportService`, type `dataSync`. On Android 15 and later it shares the 6 hour daily budget; when Android calls `onTimeout` it stops after the current piece and the job shows "Tap to continue".

## Review video

Add to the Data sync clip: share a voice note from a chat app, the sheet over that app, a tap on Start, the progress notification with Cancel, and the saved note.

## Exported share entry

The app gains one exported component, the Share target `ShareAudioEntry` (an activity alias for `audio/*`, `SEND` and `SEND_MULTIPLE`). It is listed in `play/manifest-allowlist.json`. If the Console asks about it, say: it receives an audio file the user chose to share, reads it only after the user taps Start on the sheet, and refuses links that are not `content://` and the app's own files.

## Data safety form

Re-read both answers before the release.

* Audio files the user shares are still "Audio: Voice or sound recordings", collected, optional, app functionality, not shared. They are a transfer the user starts, to a speech service the user chose or to their own paired server. No new data type (confidence medium).
* The ready notification shows the transcript text, including on the lock screen. That text stays on the phone; no Data safety change (confidence medium).
* Shared recordings follow the user's own sync and Google backup settings. The backup is end to end encrypted, so the existing answer for backups does not change.
* The privacy page `https://babblescribe.com/privacy/` must carry the Share audio in text on the day of the release.

## Guided connection setup

* **Browser panel and package visibility.** The manifest has one `<queries>` entry, for the browser panel service (`android.support.customtabs.action.CustomTabsService`). If the Console asks about package visibility (QUERY_ALL_PACKAGES is not used), say: the app only checks whether a browser offers the panel, so Get a key can open a provider's key page. It lists only browsers that offer the panel and reads no other app. It is not a permission.
* **Clipboard read on tap.** Paste key reads the clipboard only when the user taps it. Nothing reads it in the background. After Save, the app clears the clipboard only if it still holds the pasted key. No Data safety change: the key stays on the phone and goes only to the provider the user chose (confidence medium).
* **Use as connection key** is an exported text menu item that exists only while a Get a key panel is open, and for at most 15 minutes. If the Console asks, say so. It is listed in `play/manifest-allowlist.json`.
* **Sign in with OpenRouter** (on `main`): babblescribe.com may receive a one time code if the app does not open. The code is useless without the phone. This is covered by the privacy page.
