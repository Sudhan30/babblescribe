# Share audio in

*   **Author:** Sudharsana
*   **Status:** Approved (owner, 2026-11-25, section by section)
*   **Date:** 2026-11-25
*   **Brief:** a brief kept outside the repo (seven zero context reviews, 2026-11-25)

--------------------------------------------------------------------------------

## Overview

BabbleScribe turns speech into text, but only speech it records itself. This design lets the user share an audio file from another app (WhatsApp voice notes first) to BabbleScribe and get it back as text in a saved note, without listening to it.

The user picks where the audio goes for that file: kept on the phone and their own paired server, or allowed into their usual speech flow, which may include cloud providers. The text arrives in the background with a progress notification. The note keeps a playable copy of the audio, and the user can polish or summarise it later with the tools notes already have.

The feature reuses the existing pieces: 30 second chunking, the encrypted recording store, the speech flow and its executor, and the note store. The only new technical piece is decoding a compressed audio file with Android's own decoder.

## The Problem

**The pain:** the owner is outside, a WhatsApp voice note arrives, and they cannot play it aloud. Today they either wait until they can listen, or hold the phone to their ear in public. They want to read the message now, silently, and keep the words.

**Why existing tools fall short (owner, 2026-11-25: languages):**

*   WhatsApp's own voice message transcripts and Android Live Caption do not cover the owner's languages, or get them wrong. This is the reason the owner gave.
*   They also keep nothing outside WhatsApp and do not use the owner's own speech models, paired server or dictionary. These are secondary.
*   So the design must reach every language the user's speech flow and phone models already cover, and let the user pick the language per file.

**What BabbleScribe cannot do today:**

*   It is not offered in Android's Share menu for audio.
*   It has no code that reads a compressed audio file (no `MediaExtractor` or `MediaCodec` use anywhere).
*   Its only processing path, `StudioController`, is shared by Studio, the floating mic and the voice keyboard, and refuses new work while busy. Any long file pushed through it would block dictation.

**What makes it harder than "transcribe a file":**

*   **The read permission is short lived.** Android lets BabbleScribe read a shared file only while the screen that received the share is alive. A file left in a queue, or picked up after the app is closed, can become unreadable.
*   **It is someone else's voice.** Every feature that assumes "this is my own voice" (Insights, Themes, personal voice samples, snippets, voice commands, automatic polishing, server library sync) must not treat a friend's voice note as the user's dictation.
*   **"Private" is already taken.** The app has three privacy terms (Private session, Phone and my server only, On this phone only) and none means "the phone or my paired server, and still save the note".
*   **The file is untrusted input** from any app on the phone.

## Goals

*   **G1. Share to read.** From WhatsApp's Share menu, a voice note of up to 2 minutes becomes readable text in BabbleScribe with one share tap plus at most one confirming tap, with no listening required.
*   **G2. First text fast.** The first words appear after the first 30 second piece finishes, not after the whole file.
*   **G3. The user decides where the audio goes, per file.** Before any audio leaves the phone, the user sees where it will go in plain words, and the choice is never one that a privacy switch will later refuse. Choosing "no cloud" guarantees no cloud provider receives the audio.
*   **G4. Dictation is never blocked.** A shared file being processed never stops the user from dictating in Studio, the floating mic or the voice keyboard, and never pushes a live dictation off the paired server.
*   **G5. Kept as a note.** The result is saved in history as a note with playable audio (a compact player on the note page, shared notes only), so the user can read it later, search it, and polish or summarise it with existing tools.
*   **G6. Not mistaken for the user's voice.** Shared notes are excluded from every feature that assumes the user's own voice, and a test pins each exclusion.
*   **G7. Safe with any file.** A malformed, mislabelled, huge or hostile file costs at most one failed share with a clear message. It never crashes the app or the keyboard, never reads BabbleScribe's own private files, and is never stored unencrypted.
*   **G8. Honest about failure.** Every failure shows a fixed message and a Retry where retrying can help, in the notification and inside the app.
*   **G9. Privacy promises stay true.** `PRIVACY.md`, the Play declarations and the Data safety answers describe shared audio accurately in the same PR that changes behaviour.

## Non-Goals

*   Video files, or audio taken out of a video.
*   Keeping the original compressed file bytes (Q3: a decoded copy is kept instead).
*   Any change to the frozen identifiers and formats listed in `AGENTS.md` (voice archive, backup and library names).
*   WhatsApp specific code. "WhatsApp first" sets test priority only; any app that shares audio works the same way.
*   New dependencies (no FFmpeg, no extra test libraries).
*   Automatic polishing, titling or summarising of shared notes.
*   Automatic resume after Android kills the app; the user taps to continue.
*   Sending the whole file to the paired server as one job (needs a change in the private server repo; may come later).
*   Picking a file from inside BabbleScribe (an "Open a file" button). Sharing is the only entry point in this design.

## Open Questions

### Decided by the owner (2026-11-25)

| # | Question | Decision |
|---|---|---|
| Q1 | Which lane processes a shared file | **A separate import lane** that pauses for dictation and resumes from cached pieces. |
| Q2 | How the user picks where audio goes | **One sheet over the sharing app** with the last choice preselected and one Start button. The word "private" is not used. |
| Q3 | What audio the note keeps | **A decoded 16 kHz mono copy** in the existing encrypted recording format, kept until the user removes it. |
| Q4 | Server library and Google backup | **The same as the user's own recordings.** Existing sync and backup settings apply. |
| Q5 | Does "no cloud" stay with the note | **Yes.** Later cloud tools on that note show one extra Send or Cancel line. |
| Q6 | A step fails partway (speech flow mode) | **Stick with one provider, retry it up to 3 times within about 2 minutes, then move to the next step for the rest,** and say so. |
| Q7 | Transcript text in the ready notification | **Always, including the lock screen,** for shared notes only. |
| Q8 | Limits | **Lenient:** over 40 minutes keeps the first 40; several files per share, each its own job; up to 10 waiting. |
| Q9 | No cloud chosen, server out of reach | **The phone transcribes now** when it covers the language, otherwise the job waits for the server. When the phone did it, the note later offers a one tap better transcript from the server. |
| Q10 | Why existing tools are not enough | **Languages.** |

### Still open

*   **Server library features:** with Q4, shared audio reaches the server recording library without a "shared" mark (the recording record is sent as is and must not gain a field). Confirm during implementation that no server feature builds a voice profile from the library; if one does, it needs a server repo change before release.
*   **Real MIME types and decode speed** of WhatsApp, Telegram and recorder files on the reference phone (Opus in Ogg, M4A, AMR, MP3), measured in the device gate.
*   **Phone transcription speed** for 10 and 40 minute files on the reference phone, used for the estimate on the sheet.

## Critical User Journeys (CUJs)

### CUJ 1: Read a short voice note outside

*   **Given**: BabbleScribe is installed with a working speech flow; a 1 minute WhatsApp voice note is in a chat; the phone is on mobile data.
*   **When**: The user long presses the voice note, taps Share, picks BabbleScribe, and confirms where the audio goes.
*   **Then**: Within seconds the share screen closes back to WhatsApp, a notification shows progress, and tapping it opens the saved note with the text. The note has playable audio and is marked as shared.

### CUJ 2: Dictate while a long file runs

*   **Given**: A 30 minute shared recording is being transcribed in the background.
*   **When**: The user starts a dictation from the voice keyboard.
*   **Then**: The dictation starts at once and uses the paired server if it is the first step. The shared file pauses at its next piece and continues after the dictation finishes, from where it stopped.

### CUJ 3: No cloud, away from home

*   **Given**: The user chose the no cloud destination; the paired server is out of reach.
*   **When**: The share is confirmed.
*   **Then**: The phone's own model transcribes it now if it covers the language; otherwise the job shows "Waiting for your server" and starts by itself when the server is back. No cloud provider receives any audio. When the server is reachable again, a note the phone transcribed offers "Get a better transcript from your server"; tapping it keeps the first text as a version.

### CUJ 4: A bad file

*   **Given**: Another app shares a file labelled audio that is corrupt, holds video, or claims a false length.
*   **When**: BabbleScribe receives it.
*   **Then**: The share is refused with a fixed message, nothing is stored, and the app and keyboard keep working.

### CUJ 5: Shared notes stay out of "me" features

*   **Given**: Several shared notes are saved.
*   **When**: The user opens Insights, Themes, or the personal voice sample picker, or a snippet cue word appears in the friend's speech.
*   **Then**: Shared notes are not counted, not sent for Themes, not offered as voice samples, and no snippet is inserted.

## Technical Plan (Architecture)

Code is named by file and symbol. Kotlin sources are in `app/src/main/kotlin/dev/sudharsana/babbleflow/`. Patterns this plan copies on purpose: `MeetingPassRuntime` and `MeetingPassService` (ADR-0011: one background pass, request held in memory, `dataSync` service, "Tap to continue" after a kill) and `LabelRun` with `LabelGate` (dictation first; hold the server gate so a dictation waits for the paired server instead of moving to the cloud).

### Data flow

```text
 WhatsApp / any app
        | ACTION_SEND or ACTION_SEND_MULTIPLE, audio/*
        v
 ShareAudioActivity (activity-alias, translucent, exported)
   1. refuse: not content://, BabbleScribe's own authority, history off, queue full
   2. ShareSheet: destination, language, length, estimate, Start
   3. Intake: copy each file's bytes, encrypted, into import staging   (seconds; read permission still valid)
   4. ShareJobs.add(job) per file, start ShareImportService, finish()
        |
        v
 ShareImportService (dataSync foreground service, notification 45)
   for each job, oldest first:
     a. Decode    : staged bytes -> 16 kHz mono PCM in the :import process
                    -> VoiceRecordingStore staging -> commit as a recording
     b. Transcribe: 30 s pieces with 1 s overlap (existing chunker)
                    before each piece: LiveWork.busy()? pause until idle
                    route = NoCloudRoute or StickyFlowRoute
                    piece text cached; note created after piece 1, updated after each piece
     c. Finish    : note saved (source shared or shared_local), ready notification with text
        |
        v
 Note in history  ->  read, play, Transcribe again, Polish or Summarise later (Q5 confirm when shared_local)
```

### 1. Entry: the share target

*   **`ShareAudioActivity`**, declared once and exposed only through an `activity-alias` named `ShareAudioEntry`. The alias holds the intent filters: `ACTION_SEND` and `ACTION_SEND_MULTIPLE` with `audio/*`. Video types are not listed.
*   **Rollout switch:** the alias is `enabled` from a build type resource (`bool/share_audio_enabled`): on in debug, off in release until the owner flips it in a release PR. A Kotlin flag cannot hide a manifest share entry; the alias can.
*   **Refusals before anything is read**, each a fixed message with no file name:
    *   a link that is not `content://`, or whose authority is BabbleScribe's own `FileProvider` (stops another app from making BabbleScribe read and upload its own private files);
    *   Save notes in history is off ("Turn on Save notes in history to use Share"), with a button to that setting;
    *   the queue already holds 10 jobs;
    *   a type that resolves to video, or a file whose first audio track is missing (checked at decode, see 3).
*   Private session does not apply: it covers a live take, and a share is not one. The sheet does not mention it.

### 2. The sheet (Q2)

A Compose bottom sheet over the sharing app (translucent activity, same `AppSheet` frame as the finished look work when that has landed).

| Row | Content |
|---|---|
| Destination | Two rows. "On this phone or my server" and "My speech flow". The flow row lists its steps by connection name ("Groq, then OpenRouter, then this phone"). The last choice is preselected (pref `share_audio_destination`). |
| Under the no cloud row | "Your backup settings still apply." (Q4) |
| Language | The user's languages; preselected to the language last used for a share, or the first language. Changing it changes the estimate. |
| Length and estimate | Total length of all files; for the flow row, the price estimate from the existing estimator; for the no cloud row, "On this phone, about N minutes" when the phone would run it. Length comes from the container and is shown as "about"; the real limit is enforced on decoded samples. |
| Files | "3 voice notes" when several were shared. |
| Start | The only action. Back or a swipe closes the sheet and stores nothing. |

**Every switch against every destination.** A row that would be refused is greyed out with the reason; it is never offered and then refused.

| Switch | "On this phone or my server" | "My speech flow" |
|---|---|---|
| None on | paired server, then the phone | the user's speech flow, with Q6 rules |
| Phone and my server only on | paired server, then the phone | greyed: "Phone and my server only is on" |
| On this phone only on | the phone only | greyed: "On this phone only is on" |
| No paired server set up | the phone only; the row says "On this phone" | as above |
| No phone model for the chosen language and no server | greyed: "No model on this phone for Tamil and no server" | as above |

The choice is stored on the job as one value, `Destination.NO_CLOUD` or `Destination.FLOW`. It can only get stricter: if a privacy switch is turned on while the job waits, the job follows the stricter route at its next piece; if that leaves no route, it pauses with the reason.

### 3. Intake at share time, decode in the background

*   **Why two steps:** the read permission ends with the share screen, but decoding a 40 minute file (or several files under Q8) takes long enough that the user would stare at the sheet. Copying bytes is fast.
*   **Intake (in the activity, after Start):** for each file, stream at most 200 MB of bytes into `filesDir/import-staging/<job id>.bin`, encrypted with the same AES-GCM scheme and Keystore key as recordings. Never a plain copy (audio is never stored unencrypted), never `cacheDir` (wiped at start). Over 200 MB is refused for that file. A free space check runs first: staged size plus the decoded size estimate (1.9 MB per minute, capped at 40 minutes) plus the existing 256 MB floor.
*   **Duplicates:** a keyed hash (HMAC-SHA256 with a Keystore key) of the staged bytes is kept in a small local list of the last 200 shares. A repeat shows "Already transcribed" with Open note, and starts nothing.
*   **Decode (in the service, separate `:import` process):** a small bound service in its own process (like `:speaker` and `:polish`) runs `MediaExtractor` and `MediaCodec`, Android's own decoder. It takes the first audio track only and refuses a file that holds a video track. It downmixes to mono and resamples to 16 kHz, streaming into `VoiceRecordingStore` staging, then commits the recording in one move, so sync, archives and playback never see half a file. The 40 minute limit is counted on decoded samples, not the container's claim; past it, decoding stops and the job is marked `cutAt40` (Q8). A decoder that produces no output for 10 seconds is stopped. A crash in `:import` fails that one job with "Could not read this file" and never takes down the app or the keyboard. The staged file is deleted once the recording is committed or the job fails.
*   **Why a separate process:** a malformed file must cost one failed share at most (G7). Whether Android already parses in a separate process for `MediaExtractor` on Android 11 to 17 is not confirmed, so the plan does not rely on it.

### 4. The job list and the live work record

*   **`ShareJobs`:** a small JSON list in app private storage, one entry per job: id, staged file, recording id, destination, language, created time, pieces done, provider used so far, `cutAt40`, state, failure code. It holds no text, no file name and no sender. States: `STAGED`, `DECODING`, `QUEUED`, `RUNNING`, `PAUSED_FOR_DICTATION`, `WAITING_FOR_SERVER`, `RETRYING`, `PAUSED_ASK`, `DONE`, `FAILED`. Up to 10 jobs that are not `DONE` or `FAILED`.
*   **`LiveWork`:** one process wide record of every live job: the dictation controller's take, a meeting pass, a label run, a share import. It replaces the places that ask "is the controller's session id this recording": Library's "interrupted" marking, the busy states and the delete rule. Library then never marks a running share import as interrupted, and a recording in use by any job cannot be deleted.

### 5. The import runner (Q1)

*   **`ShareImportRuntime` and `ShareImportService`**, built like `MeetingPassRuntime` and `MeetingPassService`. Foreground service type `dataSync` (already declared and used by four services). `mediaProcessing` is not used: ADR-0007 rejected it for now, and it exists only from Android 15. On Android 15 and later `dataSync` has a 6 hour daily budget shared with the other services; on `onTimeout` the runner stops after the current piece and the job becomes "Tap to continue".
*   **Dictation first (G4):** before every piece the runner checks `LiveWork` for a live take (recording or processing). If there is one, it releases the phone model, does not call the server, sets `PAUSED_FOR_DICTATION`, and waits until the take ends. While the runner itself is calling the paired server it holds `LabelGate`, so a dictation that starts meanwhile waits for the server instead of moving to the cloud. The runner never starts a piece while a take is live, so the server's one job slot always goes to the dictation.
*   **Pieces:** the existing 30 second chunker with 1 second overlap and overlap text removal (`VoiceRecordings`). Silent piece blanking from `StudioViewModel` is not used (street noise). Each piece's text is cached, so a pause or a "Tap to continue" resumes at the next piece.
*   **Phone model:** held loaded for the whole job through one `PhoneEngine` session instead of a load per piece, released on pause, on finish, and when a dictation starts. A partial wake lock is held only while the phone model is running, released with it.
*   **Routes:**
    *   `NoCloudRoute` (Q9): the paired server if set up and reachable, otherwise the phone if it covers the language, otherwise `WAITING_FOR_SERVER`, retried when the network changes and at most every 15 minutes, until the user cancels. It is built on purpose and does not depend on the speech flow's automatic "phone as last resort" rule (which applies only to flows of 2 or more steps).
    *   `StickyFlowRoute` (Q6): runs the user's speech flow through `FlowExecutor` with a sticky policy. The first step that works on piece 1 is used for every piece. On a failure it retries the same step up to 3 times, honouring a `Retry-After` up to a total of about 2 minutes. Then it moves to the next step for the rest of the file, writes that into the job, and the notification says "Groq stopped answering. Continuing with OpenRouter". A rejected key or used up allowance moves on at once, as dictation does.
*   **First text fast (G2):** after the first piece with text, the note is saved; each later piece updates it. A user who opens the note early sees text growing and a "Transcribing, 3 of 9" line.
*   **After a kill:** jobs in `RUNNING` become `PAUSED_ASK` at the next app start with a "Tap to continue" notification, because Android does not allow starting a foreground service from the background. Nothing resumes on its own.
*   **Notification permission:** users who only share may never have granted it. The sheet's Start shows an on screen confirmation ("Transcribing in the background. You will find it in Notes"), and Home and Notes show running and waiting jobs, so progress is visible without notifications.

### 6. The note (G5, G6, Q5, Q7)

*   **Source:** `TranscriptEntry.source` gains two values: `shared` (speech flow) and `shared_local` (no cloud). Older builds already read and write the field and keep unknown values; backups accept any value up to 80 characters. The recording record gains no field, because it is sent to the server as is.
*   **One helper, `TranscriptSource.isOwnVoice(source)`,** false for both shared values, used by every exclusion:

    | Feature | Shared note behaviour |
    |---|---|
    | Insights (totals, streaks, pace, top words) | not counted |
    | Themes and tone | not sent |
    | Personal voice sample picker | not offered |
    | Snippets | never expanded |
    | Voice command check | not run |
    | Automatic polishing and automatic title | off (`PolishChoice.Off`); title is "Shared voice note, 2:00" (the exact length) |
    | Home widget latest title | not shown |

    A test pins every row.
*   **Later cloud tools (Q5):** on a `shared_local` note, Polish, Fix punctuation, Summarise, Suggest title, the language tabs and Transcribe again add one line before sending to a cloud connection: "This note was kept off the cloud. Send it to Groq?" with Send and Cancel. Phone and paired server connections send without it.
*   **Better transcript later (Q9):** a `shared_local` note whose speech came from the phone shows "Get a better transcript from your server" once the paired server answers a health check. Tapping it runs the existing Transcribe again with a server route override; the phone text stays as a version. It is never applied automatically.
*   **Ready notification (Q7):** on the shared notes channel, `BigTextStyle` with the transcript (up to the notification limit), lock screen visibility public. Tapping opens the note. Only shared notes do this; dictations are unchanged.
*   **Recognition time:** `recognitionMs` is clamped to one hour when written, because `BackupArchive.validate` rejects more, and one slow 40 minute phone run would otherwise fail every later backup.
*   **Cut files (Q8):** a note from a file over 40 minutes starts with the line "First 40 minutes only".

### 7. Sync and backup (Q4)

Shared recordings follow the user's existing recording sync and Google backup settings, unchanged. The text follows the existing note backup. `PRIVACY.md` states that shared voice notes, including other people's voices, are synced and backed up like the user's recordings when those settings are on, even when "On this phone or my server" was chosen for the transcription.

### 8. Failures (G8)

Each failure has a short code stored in the job and in Diagnostics (no file name, no text): `SHARE_NOT_CONTENT`, `SHARE_OWN_AUTHORITY`, `SHARE_HISTORY_OFF`, `SHARE_QUEUE_FULL`, `SHARE_TOO_LARGE`, `SHARE_NO_SPACE`, `SHARE_DUPLICATE`, `DECODE_NO_AUDIO`, `DECODE_HAS_VIDEO`, `DECODE_FAILED`, `DECODE_STALLED`, `ROUTE_NONE`, `ROUTE_ALL_FAILED`, `SERVICE_TIMEOUT`. A new `shared` source key goes into Diagnostics. The notification and the job's row in Notes show a fixed sentence for each and Retry where retrying can help.

### 9. Strings, privacy and Play

*   About 30 new strings, in `values/` and all eight locales, none written straight in Kotlin.
*   `PRIVACY.md` and `docs/privacy.html`: shared audio is read only after the user taps Start; where it goes for each destination; that it is stored as a decoded copy; sync and backup (Q4); notification text on the lock screen and to apps with notification access (Q7); the keyed duplicate list; the staged file and when it is deleted.
*   `play/manifest-allowlist.json`: the new exported alias and the `:import` service.
*   Play: the `dataSync` declaration text gains shared file transcription; the Data safety answers are reviewed by the owner (audio files the user shares).
*   A new ADR (next free number, 0015): a per job destination that can only get stricter; a runner outside the dictation controller with `LiveWork`; the `shared` note sources and the "own voice" rule; decoding in a separate process.

## Alternatives Considered

### Alternative A: Reuse the dictation engine (`StudioController.recover()`)

*   **Pros**: Least code. Chunking, routing and saving already work there.
*   **Cons**: While a file runs, every dictation in Studio, the floating mic and the keyboard is refused, and a share arriving during a dictation is dropped. The path behaves like Transcribe again with a route override, blanks pieces it thinks are silent (risky with street noise), refuses during a Private session, never starts a foreground service, and loads the phone model once per piece. Library would mark the job interrupted.
*   **Reason for Rejection**: Rejected by author (Q1): it breaks G4, and every long file would block dictation.

### Alternative B: Reuse the dictation engine for short files only

*   **Pros**: Small and fast to ship for the WhatsApp case.
*   **Cons**: The 40 minute requirement is not met; dictation is still blocked for up to the cutoff; the silence blanking and model reload problems remain; the queue and progress parts are rewritten when the separate lane comes later.
*   **Reason for Rejection**: Rejected by author (Q1).

### Alternative C: Two entries in the Share menu, or a saved default that starts at once

*   **Pros**: Zero extra taps.
*   **Cons**: Two entries crowd the Share menu, labels are cut short, and there is no room for length, cost or a blocked route before audio leaves. A saved default shows the destination only in a notice, and a cloud default is easy to forget.
*   **Reason for Rejection**: Rejected by author (Q2): the user should see where the audio goes on every share, at the cost of one tap.

### Alternative D: Use an existing privacy term for the no cloud choice

*   **Pros**: No new term.
*   **Cons**: Private session saves nothing and throws the audio away, which deletes the note the feature exists for. Turning on Phone and my server only for one file changes the user's saved settings. On this phone only leaves out the paired server.
*   **Reason for Rejection**: Rejected by author: none of the three means "the phone or my server, and keep the note". The destination is a per job value instead.

### Alternative E: Keep the original compressed bytes

*   **Pros**: About 10 times smaller.
*   **Cons**: A new file type that the frozen voice archive, Google backup and server library do not know; either it is left out of all three (audio silently missing on a restore) or the frozen formats change and older phones fail whole restores. Every playback decodes again.
*   **Reason for Rejection**: Rejected by author (Q3).

### Alternative F: A decoded copy that expires after 30 days

*   **Pros**: Storage stays bounded.
*   **Cons**: A rule only shared notes follow; the audio is gone when the user returns to listen or to transcribe again with a better model.
*   **Reason for Rejection**: Rejected by author (Q3).

### Alternative G: Keep shared audio on the phone only, or sync to the server on Wi-Fi only

*   **Pros**: A friend's voice never leaves the phone after transcription (phone only), or never reaches a third party cloud (server on Wi-Fi).
*   **Cons**: Phone only loses the audio with the phone. Server on Wi-Fi needs a "shared" mark on the server, which needs a private server repo change.
*   **Reason for Rejection**: Rejected by author (Q4): shared recordings follow the same sync and backup settings as the user's own. The privacy policy says so.

### Alternative H: Forget the no cloud choice after transcription, or block cloud tools on that note

*   **Pros**: Forgetting adds nothing new. Blocking gives the strongest guarantee.
*   **Cons**: Forgetting lets the text go to a cloud polisher with no reminder. Blocking adds a per note switch that is hard to find.
*   **Reason for Rejection**: Rejected by author (Q5): one extra Send or Cancel line on that note.

### Alternative I: Normal piece by piece fallback, or pause and ask on any failure

*   **Pros**: Normal fallback always finishes. Pause and ask never changes provider without the user.
*   **Cons**: Normal fallback can move most of a long file to a paid provider or the slow phone model after one blip, and mix providers in one note. Pause and ask leaves a file waiting for hours if the user is away.
*   **Reason for Rejection**: Rejected by author (Q6): retry the same provider up to 3 times within about 2 minutes, then continue with the next step and say so.

### Alternative J: No transcript in notifications, or only when unlocked

*   **Pros**: Nothing private on the lock screen, or nothing private to someone glancing at a locked phone.
*   **Cons**: Reading always needs one tap into the app.
*   **Reason for Rejection**: Rejected by author (Q7): the fastest silent read is the point of the feature. Known cost: the text shows on the lock screen and to apps with notification access, such as watch apps; the privacy policy says so.

### Alternative K: Strict limits (refuse over 40 minutes, one file per share, 5 waiting)

*   **Pros**: Least to build and test.
*   **Cons**: Forwarding a batch of voice notes takes several shares; a 41 minute file gets nothing.
*   **Reason for Rejection**: Rejected by author (Q8): keep the first 40 minutes, accept several files, allow 10 waiting. Intake copies bytes at share time and decodes later, so a batch does not hold the sheet open.

### Alternative L: When the server is out of reach, phone only and otherwise fail

*   **Pros**: A clear answer at once.
*   **Cons**: A voice note in a language with no phone model is never transcribed unless the user remembers to retry.
*   **Reason for Rejection**: Rejected by author (Q9): wait for the server when the phone cannot do the language, and offer a better server transcript later when the phone did it.

### Alternative M: Decode inside the share screen

*   **Pros**: No staged file; the recording exists before the sheet closes.
*   **Cons**: Several long files would keep the user on the sheet for many seconds, and a decoder crash would take down the share screen.
*   **Reason for Rejection**: Rejected by author: an encrypted copy of the bytes takes seconds, and decoding in a separate background process limits a bad file to one failed job.

### Alternative N: Queue the shared links, or copy the raw file to cache

*   **Pros**: Simple.
*   **Cons**: The read permission expires with the share screen, so a queued link can become unreadable. A cache copy is unencrypted (audio is never stored unencrypted) and the cache is wiped at every start.
*   **Reason for Rejection**: Rejected by author: intake copies encrypted bytes into app storage while the permission is valid.

### Alternative O: FFmpeg or a hand written container parser

*   **Pros**: More formats.
*   **Cons**: A large new native dependency and a bigger attack surface for untrusted files.
*   **Reason for Rejection**: Rejected by author: Android's own decoder covers the formats messaging apps send.

### Alternative P: WorkManager for the long job

*   **Pros**: Android manages retries and constraints.
*   **Cons**: Adds its own foreground service to the manifest and needs an extra test library; the app already runs this kind of work as a foreground service (meeting passes).
*   **Reason for Rejection**: Rejected by author: follow the existing `MeetingPassService` pattern.

### Alternative Q: Send the whole file to the paired server, or the whole compressed file to cloud providers

*   **Pros**: Best accuracy and least data.
*   **Cons**: A whole file job on the server needs a private server repo change. A whole file upload to cloud providers loses per piece fallback and runs into call time limits.
*   **Reason for Rejection**: Deferred by author to Future Improvements.

### Alternative R: Rely on WhatsApp transcripts or Live Caption

*   **Pros**: No work.
*   **Cons**: They do not cover the owner's languages.
*   **Reason for Rejection**: Rejected by author (Q10).

### Future Improvements

*   A whole file job on the paired server (needs the private server repo).
*   An "Open a file" button inside BabbleScribe, reusing the same intake.
*   Automatic language detection on the first piece where the route supports it.

--------------------------------------------------------------------------------

## Non-Functional Requirements

*   **Security and privacy:** the share entry and the decoder take untrusted input; PR 3 and PR 5 get the independent `@security-auditor` review required by `AGENTS.md`. No file name, sender or text in logs, Diagnostics, job records or paths. Audio is stored only encrypted. The privacy policy changes in the same PR as the behaviour (PR 5 and PR 6).
*   **Performance:** intake must finish within 5 seconds for a 40 minute Opus file on the reference phone; first text within one piece plus network or phone time; the phone model is loaded once per job.
*   **Rollout and rollback:** the share entry is an `activity-alias` off in release until PR 7. Rollback is a fix release with the alias off. That release and older builds still read `shared` and `shared_local` sources (unknown values are kept today) and the recordings (unchanged format).

## Detailed Implementation Plan

Kotlin sources are under `app/src/main/kotlin/dev/sudharsana/babbleflow/` (shortened to `K/`), tests under `app/src/test/kotlin/dev/sudharsana/babbleflow/` (`T/`). Each group is one PR, in order, each passing the full gate in `AGENTS.md` with the alias off in release. Sonnet coders write the code; Opus reviews. User facing changelog lines go in the PR body, not `CHANGELOG.md`. Every new string goes in `values/` and the eight locales with real wording.

### Target Files to Create/Modify

#### PR 0: docs

1.  `docs/designs/share-audio-in.md` (Create): this design, approved by the owner in its PR.
2.  [`docs/adr/0015-share-audio-in.md`](../adr/0015-share-audio-in.md) (Create): the per job destination that can only get stricter; a runner outside the dictation controller with `LiveWork`; `shared` and `shared_local` sources and the "own voice" rule; decoding in a separate `:import` process; staged encrypted bytes at share time.
3.  `docs/adr/0007-play-closed-test.md` (Modify): dated amendment: `dataSync` now also covers shared file transcription; `mediaProcessing` still not used.
4.  `docs/maintainers/README.md` (Modify): one paragraph on the share feature and where its parts live.

#### PR 1: live work record (no behaviour change)

5.  `K/LiveWork.kt` (Create): process wide set of live job ids with a kind (`TAKE`, `MEETING_PASS`, `LABEL_RUN`, `SHARE_IMPORT`); `register(id, kind)`, `unregister(id)`, `isLive(id)`, `takeLive()`, and a `StateFlow` for screens.
6.  `K/RecordingRows.kt` (Modify): `staleReconciled(record, liveSessionId)` becomes `staleReconciled(record, live: (String) -> Boolean)`, so any live job keeps its recording from being marked interrupted.
7.  `K/NoteDeletion.kt` (Modify): a recording in use by any live job cannot be deleted (today it checks only status).
8.  `K/StudioViewModel.kt` (Modify): register and unregister the take with `LiveWork` where the session id is set and cleared.
9.  `K/MeetingPassService.kt`, `K/LabelRun.kt` (Modify): register their runs.
10. `K/NotesIndex.kt`, `K/HistoryScreen.kt` (Modify): read `LiveWork` instead of the controller's session id.
11. `T/LiveWorkTest.kt` (Create), `T/RecordingRowsTest.kt` (Modify): a live share import is not marked interrupted; a dead one is; delete refuses a live recording; existing behaviour unchanged for takes.

#### PR 2: shared sources and the own voice rule (no entry point yet)

12. `K/TranscriptSource.kt` (Create): constants `SHARED = "shared"`, `SHARED_LOCAL = "shared_local"`; `isOwnVoice(source)`; `isKeptOffCloud(source)`.
13. `K/Insights.kt`, `K/InsightsPace.kt` (Modify): skip entries where `isOwnVoice` is false.
14. `K/ThemesToneHost.kt`, `K/LabelRun.kt` (Modify): never send shared notes for Themes or tone.
15. `K/PersonalVoiceScreen.kt` (Modify): do not offer recordings whose note is shared as voice samples.
16. `K/StudioViewModel.kt`, `K/SnippetMatcher.kt` (Modify): snippet expansion and the voice command check are skipped for shared sources; automatic polishing and automatic title are off for them (`PolishChoice.Off`).
17. `K/QuickShortcuts.kt` (Modify): the widget's latest title skips shared notes.
18. `K/TranscriptHistory.kt` (Modify): `recognitionMs` clamped to one hour when written.
19. `T/OwnVoiceExclusionTest.kt` (Create): one test per row of the exclusion table in Technical Plan section 6, each mutation checked; `T/RecognitionClampTest.kt` (Create): a 70 minute value is stored as 60 and a backup with it validates.

#### PR 3: staging and decoder (independent security review)

20. `K/ImportStaging.kt` (Create): encrypted write of up to 200 MB from an `InputStream` into `filesDir/import-staging/<id>.bin` with the recordings' AES-GCM scheme; delete; free space check (staged + 1.9 MB per minute up to 40 minutes + 256 MB floor); keyed HMAC of the bytes; the 200 entry duplicate list.
21. `K/AudioImportDecoder.kt` (Create): interface `decode(staged, sink, limits): DecodeResult` with results `Ok(durationMs, cutAt40)`, `NoAudio`, `HasVideo`, `Failed`, `Stalled`. Real implementation on `MediaExtractor` and `MediaCodec`: first audio track, refuse a video track, downmix to mono, resample to 16 kHz, stop at 40 minutes of decoded samples, stop after 10 seconds without output.
22. `K/ImportDecodeService.kt` (Create): bound service in process `:import` running the decoder and streaming PCM into `VoiceRecordingStore` staging over a `Messenger`; the caller treats a dead binder as `Failed`.
23. `K/VoiceRecordings.kt` (Modify): a commit from staging for imports, reusing `VoiceRecordingStore.staging`, so half a file is never visible.
24. `app/src/main/AndroidManifest.xml` (Modify): declare `ImportDecodeService`, not exported, `android:process=":import"`.
25. `play/manifest-allowlist.json` and its test (Modify): the new service.
26. `T/ImportStagingTest.kt`, `T/AudioImportDecoderTest.kt` (Create): encryption round trip, 200 MB cap, space check, HMAC duplicates; the decoder against small checked in fixtures (Opus in Ogg, M4A, MP3, AMR, a file with a video track, a truncated file, a file that lies about its length) using Robolectric where the platform decoder is unavailable and a fake decoder for the runner tests.

#### PR 4: job list and runner (debug entry only)

27. `K/ShareJobs.kt` (Create): the job list in app private storage, states as in Technical Plan section 4, cap 10, no text or names.
28. `K/ShareImportRuntime.kt`, `K/ShareImportService.kt` (Create): built like `MeetingPassRuntime` and `MeetingPassService`; `dataSync`; notification id 45 (progress) and 46 (ready), PendingIntent codes 41 and 42; channel "Shared voice notes". Pause for `LiveWork.takeLive()` before each piece; hold `LabelGate` while calling the paired server; `onTimeout` and app start make running jobs `PAUSED_ASK` with "Tap to continue".
29. `K/ShareRoutes.kt` (Create): `NoCloudRoute` (server if reachable, else phone if it covers the language, else `WAITING_FOR_SERVER` retried on network change and every 15 minutes) and `StickyFlowRoute` (Q6 rules).
30. `K/FlowExecutor.kt` (Modify): an optional sticky policy parameter (keep the working step; retry it up to 3 times within about 2 minutes honouring `Retry-After`; then next step for the rest; report the switch). Default behaviour for dictation unchanged.
31. `K/PhoneEngine.kt` (Modify): a session that keeps one model loaded across pieces until closed; a partial wake lock while it runs.
33. `app/src/debug/kotlin/dev/sudharsana/babbleflow/ShareImportDebugReceiver.kt` and `app/src/debug/AndroidManifest.xml` (Create and Modify): a debug only receiver, like `SpeakerBenchmarkReceiver`, that feeds a bundled fixture through `ShareJobs` so the runner can be exercised before the share entry exists. Never in release builds.
34. `T/ShareImportRuntimeTest.kt`, `T/ShareRoutesTest.kt`, `T/StickyFlowPolicyTest.kt` (Create): pause while a take is live and resume at the next piece; no server call while a take is live; Q6 retry then switch; Q9 phone then wait; kill then `PAUSED_ASK`; first text saved after piece 1; model loaded once per job.

#### PR 5: share entry and sheet (independent security review)

35. `K/ShareAudioActivity.kt` (Create): translucent; refusals (not `content://`, own authority, history off, queue full); reads `EXTRA_STREAM` for one or many; shows the sheet; on Start stages each file, adds jobs, starts the service, shows the on screen confirmation and finishes.
36. `K/ShareSheet.kt` (Create): the sheet in Technical Plan section 2, with the switch table applied by a pure function `shareOptions(state): ShareOptions` and the price estimate from `K/PriceTable.kt`.
37. `app/src/main/AndroidManifest.xml` (Modify): the activity (not exported) and `activity-alias` `ShareAudioEntry` (exported, `enabled="@bool/share_audio_enabled"`) with `SEND` and `SEND_MULTIPLE` filters for `audio/*`.
38. `app/src/main/res/values/bools.xml` (Create, `false`) and `app/src/debug/res/values/bools.xml` (Create, `true`).
39. `play/manifest-allowlist.json` and its test (Modify): the alias.
40. `PRIVACY.md`, `docs/privacy.html` via `scripts/render_privacy.py` (Modify): the sentences in Technical Plan section 9.
41. `app/src/main/res/values*/strings.xml` (Modify, all 9): sheet, refusals, confirmation, notifications.
42. `T/ShareAudioActivitySecurityTest.kt` (Create), modelled on `AddToDictionarySecurityTest.kt`: refuses `file://`, the app's own authority, history off, a full queue; never logs a name; the alias is disabled in release resources. `T/ShareOptionsTest.kt` (Create): every row of the switch table.

#### PR 6: note behaviour and visibility

43. `K/TextTools.kt`, `K/NoteActions.kt`, `K/PolishedInTabs.kt`, `K/TitleSuggester.kt`, `K/TranscribeAgainSheet.kt` (Modify): the Q5 Send or Cancel line before a cloud connection on a `shared_local` note.
44. `K/HistoryScreen.kt` (Modify): "First 40 minutes only" line; "Transcribing, 3 of 9" line; the Q9 "Get a better transcript from your server" action when the note's speech came from the phone and the server answers its health check.
45. `K/HomeScreen.kt`, `K/NotesIndex.kt` (Modify): running and waiting share jobs shown with state, Cancel and Retry.
46. `K/ShareImportService.kt` (Modify): the ready notification with `BigTextStyle` and public lock screen visibility (Q7).
47. `K/Diagnostics.kt` and `T/DiagnosticsTest.kt` (Modify): the failure codes in Technical Plan section 8 and the `shared` source key.
48. `PRIVACY.md`, `docs/privacy.html` (Modify): lock screen notification text (Q7), Q5 confirm line.
49. `app/src/main/res/values*/strings.xml` (Modify, all 9).
50. `T/SharedNoteToolsTest.kt` (Create): the confirm line shows for cloud only and only on `shared_local`; `T/ShareNotificationTest.kt` (Create): text present, visibility public, shared notes only.

#### PR 7: device gate and release

51. `docs/maintainers/device-checks.md` (Modify): the device gate: real WhatsApp Opus, M4A, MP3 and AMR files; a 10 and a 40 minute file on the phone model with times recorded; several files in one share; a dictation during an import; a kill partway; notifications denied; Android 14 to 16. Results written into this design's Open Questions.
52. `app/src/main/res/values/bools.xml` (Modify): `share_audio_enabled` to `true`.
53. `CHANGELOG.md` (Modify): one release line.
54. `docs/RELEASING.md`, `docs/play-meeting-declarations.md` (Modify): the owner's Play steps (service declaration text, Data safety answers for shared audio files).
55. `docs/designs/share-audio-in.md` (Modify): status "Shipped" with the release.

### Verification Plan

*   **Compilation/Build:** `./gradlew :app:assembleOssDebug :app:assemblePlayDebug` and both release variants in CI.
*   **Unit Tests:** `./gradlew :app:testOssDebugUnitTest :app:testPlayDebugUnitTest`, including every test listed above.
*   **Static Analysis & Linting:** `./gradlew :app:lintOssDebug :app:lintPlayDebug`; `scripts/check-brand.sh`; `python3 -I scripts/check_locales.py`; `python3 -I scripts/check_test_seams.py`; `python3 -I scripts/render_privacy.py --check`; `scripts/check_play_manifest.py`.
*   **Proven checks:** each guard (refusals, own voice exclusions, pause for dictation, no server call during a take, cap and clamp) is mutation checked and listed in its PR body.
*   **Security:** `@security-auditor` reviews PR 3 and PR 5 before merge.
*   **Device:** the PR 7 gate on the reference phone before the alias is switched on in release.

--------------------------------------------------------------------------------

*Drafted with EGM*
