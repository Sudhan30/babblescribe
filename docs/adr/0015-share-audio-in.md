# ADR-015: Share audio in

## Status
Accepted (2026-11-25, owner approved the design section by section). The full design is [share-audio-in.md](../designs/share-audio-in.md). This ADR records the decisions of its Technical Plan sections 2 to 6 and Open Questions Q1, Q2, Q4, Q5, Q7 and Q9. Code is described by symbol, never by line number.

---

## Context

* A user can share an audio file from another app (a WhatsApp voice note first) to BabbleScribe and get it back as text in a saved note, without listening to it.
* The app has three privacy terms (Private session, Phone and my server only, On this phone only). None means "the phone or my paired server, and still save the note".
* `StudioController` is shared by Studio, the floating mic and the voice keyboard and refuses new work while busy. A long file pushed through it would block dictation.
* The read permission for a shared file ends with the screen that received the share.
* A shared file is untrusted input, and it is often someone else's voice.

---

## Decision

### 1. A destination per job that can only get stricter (Q2)

* The sheet over the sharing app offers two destinations: "On this phone or my server" and "My speech flow". The last choice is preselected. The word "private" is not used.
* The choice is stored on the job as one value, `Destination.NO_CLOUD` or `Destination.FLOW`. It is never one of the three existing privacy terms, and it does not change the user's saved settings.
* A row that a privacy switch would refuse is greyed out with the reason. It is never offered and then refused.
* The value can only get stricter. If a privacy switch is turned on while the job waits, the job follows the stricter route at its next piece. If that leaves no route, the job pauses with the reason.
* `NO_CLOUD` guarantees that no cloud provider receives the audio.
* Under `NO_CLOUD` the route is the paired server if set up and reachable, otherwise the phone if it covers the language, otherwise `WAITING_FOR_SERVER` until the server is back (Q9). This route is built on purpose and does not depend on the speech flow's automatic "phone as last resort" rule.

### 2. A runner outside the dictation controller, with `LiveWork` (Q1)

* Shared files run in a separate import lane: `ShareImportRuntime` and `ShareImportService`, built like `MeetingPassRuntime` and `MeetingPassService` (ADR-011). The service is a `dataSync` foreground service.
* Dictation comes first. Before every piece the runner checks `LiveWork` for a live take. If there is one, it releases the phone model, does not call the server, pauses, and resumes at the next piece after the take ends.
* While the runner calls the paired server it holds `LabelGate`, so a dictation that starts meanwhile waits for the server instead of moving to the cloud.
* `LiveWork` is one process wide record of every live job: the dictation take, a meeting pass, a label run and a share import. It replaces the places that ask whether the controller's session id is a given recording: Library's "interrupted" marking, the busy states and the delete rule. A running share import is never marked interrupted, and a recording in use by any live job cannot be deleted.
* After a kill, jobs that were running become `PAUSED_ASK` with a "Tap to continue" notification. Nothing resumes on its own, because Android does not allow starting a foreground service from the background.

### 3. Shared note sources and the "own voice" rule (Q5)

* `TranscriptEntry.source` gains two values: `shared` (speech flow) and `shared_local` (no cloud). The recording record gains no field, because it is sent to the server as is.
* One helper, `TranscriptSource.isOwnVoice(source)`, is false for both shared values. Every feature that assumes the user's own voice uses it: Insights, Themes and tone, the personal voice sample picker, snippets, the voice command check, automatic polishing and titling, and the Home widget's latest title. A test pins each exclusion.
* A `shared_local` note keeps its "no cloud" choice. Before Polish, Fix punctuation, Summarise, Suggest title, the language tabs or Transcribe again send it to a cloud connection, one extra Send or Cancel line is shown. Phone and paired server connections send without it.

### 4. Staged encrypted bytes at share time, decoding in a separate `:import` process

* At share time the activity copies each file's bytes, at most 200 MB, into `filesDir/import-staging/<job id>.bin`, encrypted with the same AES-GCM scheme and Keystore key as recordings. This takes seconds and happens while the read permission is still valid. Audio is never stored unencrypted, and never in `cacheDir`.
* Decoding runs later in the service, in a small bound service in its own process `:import` (like `:speaker` and `:polish`), using Android's own `MediaExtractor` and `MediaCodec`. It takes the first audio track only, refuses a file with a video track, and writes 16 kHz mono audio into the recording store in the existing encrypted format, committed in one move.
* A malformed file costs at most one failed job. A crash in `:import` fails that job with a fixed message and never takes down the app or the keyboard.
* The design does not rely on Android parsing in a separate process for `MediaExtractor`, because that is not confirmed on Android 11 to 17.

### 5. Privacy consequences (Q4 and Q7)

* **Q4.** Shared recordings follow the user's existing recording sync and Google backup settings, unchanged, so a friend's voice note can reach the server library and Google backup like the user's own recordings. This holds even when "On this phone or my server" was chosen for transcription. `PRIVACY.md` says so.
* **Q7.** The ready notification for a shared note always shows the transcript text, including on the lock screen, and that text is visible to apps with notification access, such as watch apps. Only shared notes do this. `PRIVACY.md` says so.

---

### 6. Accepted risk: `:import` separates crashes, not privileges

* `ImportDecodeService` runs as the app's own user. It stops a parser crash or hang from taking down the app or the keyboard. It is **not** a sandbox.
* `MediaExtractor` parsing may run inside this process (not confirmed on Android 11 to 17). A memory bug in a parser could then reach the app's Keystore key, files and network access.
* Accepted, because the parsers are the platform's own Mainline updated code, and the app side bounds what `:import` returns (40 minutes of audio, a checked reply, an overall deadline, a silence stop).
* Follow up: try `android:isolatedProcess="true"` with `readAt` served to the process over Binder, after proving `MediaCodec` works in an isolated process on the supported Android versions.
* `:import` does none of the app's startup work (`BabbleFlowApplication` returns early for it, as for `:speaker` and `:polish`), so it cannot sweep the staging folders it is writing for.

---

## Alternatives rejected

* **Reuse the dictation engine (`StudioController.recover()`), for all files or for short files only.** It blocks dictation while a file runs (Q1).
* **An existing privacy term for the no cloud choice.** None of the three means "the phone or my server, and keep the note".
* **Decode inside the share screen.** Several long files would hold the sheet open, and a decoder crash would take down the share screen.
* **Queue the shared links, or copy the raw file to cache.** The read permission expires with the share screen, and a cache copy is unencrypted.
* **Keep the original compressed bytes.** The frozen voice archive, Google backup and server library do not know that file type (Q3).
* **WorkManager for the long job.** It adds its own foreground service and an extra test library.
* **FFmpeg or a hand written container parser.** A large native dependency and a bigger attack surface.
* **Forget the no cloud choice after transcription, or block cloud tools on that note.** One Send or Cancel line was chosen instead (Q5).

Each is argued in the design under Alternatives Considered.

---

## Consequences

* The manifest gains an exported `activity-alias` named `ShareAudioEntry`, off in release (`bool/share_audio_enabled`) until a release PR turns it on, and a non exported `ImportDecodeService` in process `:import`. `play/manifest-allowlist.json` is updated.
* No new dependencies.
* `LiveWork` replaces several session id checks, so code that decides "is this recording in use" must ask it.
* `PRIVACY.md` and `docs/privacy.html` change in the same PRs as the behaviour. The Play `dataSync` declaration text gains shared file transcription (see the 2026-11-25 amendment in [ADR-0007](0007-play-closed-test.md)), and the owner reviews the Data safety answers for audio files the user shares.
* Rollback is a fix release with the alias off. That release and older builds still read `shared` and `shared_local` sources and the recordings, whose format does not change.
* Known limit: where a recording came from (`shared` or `shared_local`) is kept in a small list on this phone, because the recording record gains no field. On a restored or new phone, a shared recording WITHOUT a note is therefore treated as the user's own voice. Notes keep their shared source in history and in backups, and a recording that has a note is always treated by its note. The list never drops an entry by inference (a recording can return from the server library or a restore); an entry goes only when the recording is deleted for good, or with Delete all history.
