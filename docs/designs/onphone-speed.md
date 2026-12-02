# Faster on-phone speech and polishing: measure, load once, warm up

> **Amendment 2026-11-19 (Proposed, takes effect when ADR-0012 is accepted).** The preload key ignores the language except for multilingual Whisper. When the language changed, the held recognizer is closed after any running load and before the next load. For slice 4, pieces decoded while talking are keyed by `RecognizerKey` and dropped when the key differs from the final route. See [ADR-0012](../adr/0012-language-at-the-end-of-the-recording.md) and the [design](language-toggle.md).

*   **Author:** Sudharsana
*   **Status:** Approved by the owner on 2026-11-14 (PR #222)
*   **Date:** 2026-11-13, revised 2026-11-14 after review

--------------------------------------------------------------------------------

## Overview

BabbleScribe can turn speech into text and polish it without anything leaving the phone. Users who choose these phone paths wait longer than users of cloud steps, because the phone starts almost all of its work only after the user taps Stop, and it loads the speech model again for every 30 second piece. This design makes the phone paths faster in a measured order: first record where the time goes, then load the speech model once per take and use more cores, then warm the polishing model before it is needed, and only then consider doing work while the user is still talking.

It changes no model and sends nothing new off the phone. It keeps today's accuracy. On-phone speaker labels exist in code but are not wired until [ADR-011](../adr/0011-meeting-notes.md) M6, so meetings and speaker labels are out of scope.

This text replaces the earlier RFC text of this file ([PR #222](https://github.com/Sudhan30/babblescribe/pull/222)). It also replaces section 6 of the [on-phone polishing design](onphone-polishing.md) on when the polishing model is loaded.

### Background and terms

*   **Flow and step.** The user sets up a speech flow and a polishing flow. Each flow is an ordered list of steps (This phone, the user's own server, or a cloud provider). The app tries the steps in order and falls back to the next one when a step fails or is skipped.
*   **First eligible step.** The first step of a flow that is switched on and allowed for this take. A cloud step is not eligible when "Phone and my server only" is on or the take is private. This design starts work early only when the first eligible step is This phone.
*   **Private take.** A take the user marks as private. Under [ADR-006](../adr/0006-versions-titles-usage.md) it writes no usage row and no latency, and this design keeps that rule.
*   **Piece.** A slice of audio of at most 30 seconds. The speech model decodes one piece at a time. A 30 second dictation is one piece.
*   **Polishing request.** One call to the polishing model with up to 600 characters of text (`LocalPolishPlan`). Each request reads the fixed polishing instructions, about 1,700 tokens, before it writes.
*   **The guard and "left as dictated".** The guard is the set of checks that refuses a polished output that drops or adds meaning (`FaithfulCleanup.validate` with `NegationRules` and `ScriptGuard`). When the guard refuses, the text is left as dictated.
*   **Speech models.** Phone speech runs on sherpa-onnx 1.13.8. The models include Parakeet 0.6B (about 671 MB), Whisper Small (639 MB) and Whisper Turbo (563 MB).
*   **Polishing models and backends.** Polishing runs Gemma 4 E2B (2.41 GiB download) or E4B (3.41 GiB, 3.66 GB) with LiteRT LM 0.18.1 in a separate process, `:polish`. Today `LocalPolishGate.pick` gives E4B to phones reporting 7 GiB or more of total memory (the 8 GB class) and E2B from 5.5 GiB. The model runs on the graphics chip when it can and on the main processor otherwise. The host remembers the last backend that worked (`backends.remember`). After `GPU_FIRST_TIMEOUT_LIMIT` timeouts on a first graphics chip request, it uses the main processor.

## The Problem

A user dictates 30 seconds on the phone path and taps Stop. Today the app then:

1.  decrypts the recording and converts it to 16 kHz;
2.  for each 30 second piece, loads the speech model from storage, writes the dictionary words to a hotword file, transcribes the piece and closes the model (`PhoneEngine.transcribe`);
3.  uses 2 processor cores for that, on every phone and model (`LocalTranscriber`);
4.  starts `:polish` and loads a polishing model of 2.41 to 3.41 GiB, which the code allows up to 30 seconds for on first use (`LocalPolishPlan.ENGINE_START_MS`);
5.  reads about 1,700 tokens of fixed instructions before every polishing request.

Phone speech already records each piece's time, model load included (`SpeechUsage`), and each note keeps its total recognition and polishing time (`recognitionMs`, `textProcessingMs`). Nothing records:

*   on-phone polishing per request (the usage row promised in section 7 of the polishing design was never built: `AutomaticCleanup.usageSpec` returns null for the phone model);
*   the time from Stop to speech done, or from Stop to polished text;
*   whether a model was already loaded (warm) or had to load (cold);
*   which backend polishing used.

The results table for the owner's Samsung in the polishing design is still empty. From the code path alone, users wait for model loads that start only after Stop, and for a speech model reload on every piece. How long each part takes on a real phone is not yet measured.

**Proposed solution in one line:** measure every take, load the speech model once per take while the user talks, choose the core count per phone, warm the polishing model during the take on phones that have the memory, reuse the polishing instructions if the runtime allows, and decide on any live work from the measurements.

## Goals

*   **G1. Every on-phone dictation is measured.** For every non-private dictation that ends with a user Stop, the app keeps, on the phone only and with no text or audio:
    *   Stop to speech done, and Stop to polished text;
    *   speech model load time, warm or cold, and cores used;
    *   for each on-phone polishing request: engine start time, first token time, total time, tokens per second, warm or cold, and backend.
*   **G2. The numbers are visible on the phone.** A note's breakdown sheet shows its two Stop times. The Usage screen's This phone card shows the median polishing request time, split by warm and cold.
*   **G3. Speech done target (hypothesis).** On the owner's Galaxy S26, the median time from Stop to speech done for a 30 second English dictation with Parakeet is under 1 second. On the reference 6 GB phone, under 2 seconds.
*   **G4. Polished text target (hypothesis).** On the S26, with E4B (the model it already runs) on the graphics chip and warm, the median time from Stop to polished text for the same dictation is under 3 seconds. On the reference 6 GB phone, with E2B, under 8 seconds.
    *   **Budget behind the S26 target:** about 1 s to speech done, about 0.5 s of instruction reading, about 2 s of writing at 52 tokens per second. That is 3.5 s, so 3 s needs instruction reuse (slice 3) or stays a hypothesis.
    *   After slice 1, the owner sets both phones' targets from the baseline in a docs PR.
*   **G3b. Release gate.** The reference 6 GB phone numbers are the release gate. The S26 numbers are the stretch goal.
    *   A slice does not ship if it makes the reference phone's median Stop to speech done or Stop to polished text more than 10% slower than the slice 1 baseline. Both medians are over 20 takes on the same phone, at normal heat, with the battery above 50%.
    *   The design counts as done when the reference phone meets its targets as set after slice 1.
    *   **Reference phone:** any 6 GB class phone (total memory 5.5 to 7 GiB) the owner can test on. Its model name goes into the results. Until one is available, the S26 stands in, with on-phone polishing forced to E2B on the main processor in a debug build, and the 6 GB targets stay hypotheses.
*   **G5. The speech model is loaded at most once per take.**
*   **G6. Accuracy does not drop.** Slices 2 and 3 do not change what the speech model hears. Only the core count changes. So the check is: the same transcripts at 2 cores and at the new count, on a fixed set of 20 owner recordings (English, Tamil, mixed) kept outside the repo. A word error harness is built only if slice 4 changes where the audio is cut. No polishing model or prompt changes in this design.
*   **G7. No new data leaves the phone,** and no model loads before Stop unless the first eligible step of that flow is This phone.
*   **G8. The speed changes can be switched off in the app** without shipping a new version.

## Non-Goals

*   **Streaming speech models.** Every speech model in the app decodes a whole piece. Streaming models would add downloads and drop phone speech for Tamil and mixed dictation.
*   **Polishing while the user is still talking.** Parked until the measurements show that one warm pass at Stop cannot meet G4.
*   **Meeting speed and speaker labels.** ADR-011 D6 and M6 own them, including `speaker_phone_rtf`.
*   **A built-in synthetic speed test.** Real takes are measured instead.
*   **Cloud steps.** No speed target and no change to how they run.
*   **New models or a new default model,** NPU builds, a custom small polishing model, rule-based polishing for short dictations. E2B as the default everywhere is deferred (Decision D2).
*   **On-phone polishing on phones under 5.5 GiB of total memory** (unchanged from today).
*   **Sending timing data anywhere.** The measurements stay on the phone. There are no analytics.

## Decisions

Recorded by the author with the reasons. Options not chosen are also in Alternatives Considered.

*   **D1. Speech model life (Q4).**
    *   On 2026-11-13 the author chose to keep the speech model in the main app process. The other option was its own process.
    *   On 2026-11-14 the author narrowed this to one recognizer per take: it loads once at take start, serves every piece and closes when speech is done.
    *   Keeping it loaded between takes is deferred. On the release phone, every speech model is over 300 MB and would be released after each take anyway. It is reconsidered only if slice 1 shows repeated cold loads matter on phones with 7 GiB or more.
*   **D2. Polishing model (Q3).**
    *   On 2026-11-13 the author chose E2B everywhere behind a quality gate.
    *   On 2026-11-14 the author deferred it. 6 GB class phones already get E2B from today's memory tiers. E2B everywhere would only serve the S26 stretch goal, and it brings a quality gate, a model chooser and a desktop script.
    *   If slice 4 shows a warm E4B misses the S26 target, the polishing design is amended.
*   **D3. Timing records (2026-11-14).** The existing records are extended rather than adding a table: a usage row for each on-phone polishing request, warm and backend columns on that table, and two new times on each note.
*   **D4. Switches (2026-11-14).** One user switch, with per-change flags that only tests and debug builds change.
*   **D5. Polishing warm-up (2026-11-14).** The warm-up is an ordinary polishing request with a one token answer, not a new message type. It is sent only during a take, on 8 GB class phones.
*   **D6. Reference phone (2026-11-14).** The fallback rule in G3b.

## Open Questions

*   **Q2. Pause detection** (only if slice 4 adds pause-cut decoding): the Silero voice detector in sherpa-onnx, which needs a new pinned model file and a check that 1.13.8 exposes it in Kotlin, or a simple loudness detector written in Kotlin.
*   **Q5. Instruction reuse:** answered by the spike on 2026-11-16. LiteRT LM 0.18.1 cannot do it from Kotlin. 0.19.0 and later can, through `Conversation.clone()`. See "Spike finding" under PR S3b.

## Technical Plan

The work ships in four slices. Each slice is a set of small PRs. Slice 4 decides from measurements whether anything more is built.

### Where the time goes today, and what each slice removes

```text
Tap Stop
  │
  ├─ decrypt + convert to 16 kHz ...................... unchanged
  ├─ per 30 s piece:
  │     load speech model, write hotword file ........ slice 2: loaded once per take, during recording
  │     decode on 2 cores ............................ slice 2: cores chosen per phone
  │     close model .................................. slice 2: closed once, at speech done
  ├─ speech done
  ├─ start :polish, load 2.41 to 3.41 GiB model ...... slice 3: warmed during the take on 8 GB class phones
  ├─ per request: read ~1,700 instruction tokens ..... slice 3: read once, if the runtime allows
  └─ polished text shown (READY)
```

Slice 1 measures Stop to speech done, Stop to READY, the speech load and each polishing request.

### Components and where measurements land

```text
Main app process                                   :polish process
──────────────────────────────────────            ─────────────────────────
StudioController (keyboard, floating mic, Studio)
  │ marks Stop, speech done, READY
  │ owns the take's TakeRecognizer ──► PhoneEngine (each piece)
  │ sends the warm-up (slice 3) ─────► LocalPolishClient ──► LocalPolishHost
  │                                     (callMutex)          engine, watchdog,
  │                                                          backend memory
  ├─► note: stopToSpeechMs, stopToPolishedMs (history, encrypted)
  └─► usage db `calls`: speech rows (today), phone polishing rows (new),
                        warm and backend columns (new)
```

`StudioController` is the one path the keyboard, the floating mic and Studio share. It is the only place that decides what loads early. Speech runs in the main process. Polishing stays in `:polish`.

### Slice 1: measure

**Which takes are measured.** A take is measured only when a live recording ends through a user Stop. These are not measured:

*   Transcribe again, `recover()`, `retry()` and `retryCleanup()`;
*   stops caused by a refusal, and stops from `RecordingService.onDestroy`;
*   cancelled takes;
*   private takes.

**Marks.** `StudioController` sets three marks with its existing `now` clock:

*   Stop, in `stop()`;
*   speech done, at the end of the piece loop in `process()`, just before `finishCleanup`;
*   READY, when the polished text is shown.

When polishing is off, speech done and READY are the same moment. Today no screen shows raw text before polishing, so there is no "raw text shown" mark (see Alternatives).

**Speech facts.** `PhoneEngine` returns load time, warm or cold, and cores used in a new optional `engine` field on `SpeechOutcome.Text`. The take's speech load is the first piece's load.

**Polishing facts.**

*   `LocalPolishHost` adds `engineStartMs` and `warm` to its result and to the reply bundle. The host knows whether it had to start the engine, so it, not the client, reports warm or cold.
*   `LocalPhoneStep.polish` returns these with `firstTokenMs`, `totalMs`, `tokensPerSecond` (already in `LocalPolishReply`) and the backend.
*   `AutomaticCleanup` writes one `calls` row per on-phone request with feature `polish` and route `ON_DEVICE`. This builds the row the polishing design promised.

**Where it is kept.**

*   `calls` gains two nullable columns, `warm INTEGER` and `backend TEXT`, through `MIGRATIONS[2]` (`ALTER TABLE`). Speech rows fill `warm`; polishing rows fill both.
*   Each note gains `stopToSpeechMs` and `stopToPolishedMs`, next to `recognitionMs`, inside the encrypted history entry. They are left out of the `.babbleflow` backup, whose format is frozen.
*   The usage database is already excluded from Android backups and from the app's own backup file. Its retention, the `MAX_CALLS` cap and Clear history apply to the new rows unchanged.
*   **Private takes write neither**, the same rule ADR-006 applies to latency today.

The stored values are durations, model ids, language, backend, heat level and the switch state. No text and no audio.

**Where it is shown.** The note's breakdown sheet (`DictationBreakdown`) shows its two Stop times. The Usage This phone card shows the median polishing request time over the last 20 requests, split by warm and cold.

**Baseline.** The owner records 20 dictations of about 30 seconds on the S26 and on the reference phone (G3b). The results go into a Results section of this design, and G3 and G4 are confirmed or rewritten in the same docs PR before slice 2 merges.

### Slice 2: load speech once per take, and use more cores

**One recognizer per take.** A new `TakeRecognizer` holds at most one loaded `LocalTranscriber` for one take. `StudioController` creates it.

*   **Preload at take start.** `StudioController.start` starts loading on `Dispatchers.IO` while the user talks, when all of these hold:
    *   the first eligible speech step is This phone, using the same flow resolution as `RoutedSpeech`;
    *   the take is not a meeting;
    *   `ActivityManager.MemoryInfo.lowMemory` is not set (read through `LocalPolishConditions.read`);
    *   the speed switch is on.
*   **Use.** `PhoneEngine` takes the recognizer from the take when the model, language and dictionary match. Otherwise it loads one as today. If the preload is still running when the first piece needs it, the piece waits for that load rather than starting a second one.
*   **Close.** The recognizer closes when speech is done, before polishing starts, so the speech and polishing models are not both loaded at Stop. A cancelled take also closes it, and if a load is still running, the result is closed when that load finishes.
*   A cold load writes the hotword file as today. `LocalTranscriber.create` is not split.

**Cores.** A new pure function picks the core count when the recognizer loads:

*   count the cores outside the lowest `cpuinfo_max_freq` group, with a minimum of 2 and a maximum of 4;
*   use 2 if the files cannot be read;
*   use 2 when `PowerManager.currentThermalStatus` is `THERMAL_STATUS_MODERATE` or higher. Slice 1 can revise that level.

The count is read once per load and passed through a new `threads` parameter on `LocalTranscriber.create`, down to the four places that set `numThreads = 2` today.

**Accuracy check.** After this slice, the owner runs the 20 fixed recordings at 2 cores and at the new count. The transcripts must be identical (G6).

### Slice 3: warm polishing

**The warm-up is an ordinary request.** It goes through `LocalPolishClient.polish` like any polishing request:

*   it sends the real phone prompt (`PolishPrompts.phone()`) and a fixed one word user message with no user text;
*   it sets `maxTokens` to 1, and uses the first request deadline, which already includes the load;
*   the answer is thrown away, never logged, never cached and never written as a usage row.

Because it is a normal request, it gets the existing watchdog and process kill, the graphics chip timeout count, `backends.remember` and `verifyForLoad`. A real request that arrives during the warm-up waits on `callMutex` instead of getting BUSY. The step deadline in `PolishExecutor` must start when the request gets the mutex, not while it waits.

**When it is sent.** Only at take start, only by `StudioController`, and only if all of these hold:

*   total memory is 7 GiB or more (8 GB class);
*   the speech preload has finished;
*   free memory (`availMem`) is at least 2.5 GiB at that moment;
*   the first eligible polishing step is This phone, and This phone polishing is allowed for this take (it is allowed in private takes, because nothing leaves the phone);
*   `LocalPolishPlan.skip` returns nothing (heat, battery, battery saver, low memory);
*   the take is not a meeting, and the speed switch is on.

Phones under 7 GiB send no warm-up. Their engine loads at the first request, as today. This means:

*   no warm-up is ever sent at Stop;
*   no phone has both models loading at once;
*   a phone on the main processor never pays the double instruction read at Stop. Without instruction reuse, the warm-up reads the instructions once and the real request reads them again: about 0.5 s on the graphics chip, about 3 s on the main processor. Sent at take start, that read happens while the user talks.

A fresh install warms too, because the warm-up does not need a remembered backend.

**Instruction reuse (Q5).** A spike checks whether LiteRT LM 0.18.1's Kotlin API can read the instructions once and start each request from that saved point. The saved state must be taken before any user text.

*   **If it can:** PR S3b is planned in a docs PR from the spike's finding, then built.
*   **If it cannot:** write a shorter phone-only prompt as a separate amendment to the polishing design, checked with that design's 45 passage method.
*   **Result (2026-11-16):** it cannot at 0.18.1 but can at 0.19.0 and later. The plan is to raise LiteRT LM first (PR S3b0), then build S3b. The shorter prompt stays the fallback if the raised version fails its phone checks. See "Spike finding" under PR S3b.

### Slice 4: measure again, then decide

The slice 1 measurements are repeated with slices 2 and 3 on. Then, in this order:

*   **Speech done still misses G3:**
    1.  First, decode each finished 30 second piece while the user is still talking. The cut points do not change, so G6 is not at risk. Results stay in memory and are dropped on cancel.
    2.  If that is not enough, design pause-cut decoding: cut the audio at pauses and run today's model on each finished part. Answer Q2 first. It needs a word error harness, because cut points change what the model hears.
*   **Polished text still misses G4 with a warm graphics chip:** first consider E2B on the S26 (D2), then reopen live polishing as a separate design.

### Switch (G8)

*   **User switch.** Settings gets a new `Section("Advanced")`, placed before About, with one switch: "Speed up on-phone processing". It is on by default from the release that ships slice 2. Turning it off restores today's behaviour on the next take.
*   **Per-change flags.** A `SpeedFlags` object, in the style of `MeetingFlags`, holds one `@Volatile` flag per change: preload, cores, warm-up and instruction reuse. All are true by default except `reusePrompt`, which is true in debug builds only until the phone measurements (PR S3b) say it wins on both processors. Tests and debug builds can set them; release builds never change them. Each change reads both the switch and its flag where it runs.
*   **Not covered.** Slice 1's measurements are not switchable. They only add rows and fields.
*   There is no remote control, because the app has no server of its own to read switches from.

### Privacy and safety rules this plan keeps

*   No model loads before Stop unless the first eligible step of that flow is This phone. A unit test builds a flow whose first eligible step is a cloud or server step, and fails if any preload or warm-up starts.
*   No preload or warm-up runs for a meeting.
*   Timing rows and fields hold no text, no audio and no voice data. They are never sent, and they are not written for private takes.
*   Speech always finishes, and the recognizer closes, before polishing starts. Only the polishing warm-up overlaps the recording.
*   Polishing still runs only from a visible app, the recording service, the keyboard or the overlay.

Files are listed per PR in Detailed Implementation.

## Risks and limits

| Risk | Mitigation |
|---|---|
| The speech model now sits in memory during recording, in the process that also runs the keyboard. | It loads only when This phone is first, not when memory is low, and closes at speech done. At startup, count `REASON_LOW_MEMORY` exits from `getHistoricalProcessExitReasons` and show the count in the Diagnostics dialog. If keyboard kills rise, revisit its own process (Alternatives). |
| More cores mean more heat and battery use. | At most 4 cores, and 2 from `THERMAL_STATUS_MODERATE`. The G3b gate is measured at normal heat. |
| A cancelled take wastes a load. | The load runs on a background thread and is closed when it finishes. Slice 1 counts cold loads, so waste shows in the data. |
| The polishing warm-up holds about 2 to 4 GB in `:polish` during recording. | 8 GB class phones only, with 2.5 GiB free, after the speech preload, never for meetings. |
| `:polish` exits after 90 s idle (`IDLE_MS`), so in a take longer than about 90 s plus load time, the warm engine is gone at Stop. | A known limit. The warm column shows how often it happens. Keeping `:polish` alive for the whole take is listed in Alternatives. |
| LiteRT LM is before version 1.0, so the instruction reuse API may change. | Reuse is behind its own flag and the user switch, and is planned only after the spike. |
| Raising LiteRT LM from 0.18.1 to 0.19.x for instruction reuse changes the native engine that runs polishing on every phone, with or without reuse. | Its own PR (S3b0) with no other change, checked on an arm64 phone on both the main processor and the graphics chip before merge. The shorter prompt is the fallback if it fails. |
| A graphics chip hang now costs the user about twice the wait: the warm-up hangs first, then the real request waits on the same watchdog. | The existing watchdog and process kill still end both, and the graphics chip timeout count moves the next load to the main processor. A known limit, found in the S3a security audit (L6). |
| The stored timing data is private data about the user's use of the app. | No text or audio, never sent, not written for private takes, kept out of backups, deleted by Clear history. `PRIVACY.md` says so. |

## Alternatives Considered

### Streaming speech models

Replace today's models with streaming ones (for example the sherpa-onnx online recognizer with a streaming zipformer), so text appears while the user talks.

**Rejected by author:** every speech model in the app decodes a whole piece. Switching would add new downloads and remove phone speech for Tamil and mixed dictation, which no streaming model in the library covers. Decoding finished pieces during recording (slice 4) may recover part of the benefit; slice 4 measures it.

### Showing the raw text at speech done, then the polished text

Show the transcript as soon as speech is done, then replace it with the polished text.

**Deferred by author to slice 4:** it changes how the keyboard commits text (committing twice, or holding a composing span). Slice 1 shows whether the wait from speech done to READY is worth that change.

### Polishing sentence by sentence while the user talks

Polish each finished sentence during the recording, so little is left at Stop.

**Rejected by author for now:** it reads the 1,700 instruction tokens again for every sentence, keeps the speech and polishing models busy at the same time, and weakens the guard, which behaves differently on short text. One warm pass at Stop may already meet G4. Reopened only if slice 4 shows it does not.

### Keeping the speech model loaded between takes (D1)

Keep one recognizer loaded across takes, with an idle timer and release rules.

**Deferred by author:** on the release phone every speech model is over 300 MB and would be released after each take. A 30 second dictation is one piece, so the gain is limited to bigger phones and quick second takes. It needs idle timers, release rules, borrow counting and a memory check against `:polish`. The trim callbacks it relied on are no longer sent from Android 14. Reconsidered if slice 1 shows repeated cold loads matter on phones with 7 GiB or more.

### Moving speech into its own process

Run phone speech in a separate process, as polishing (`:polish`) does, so a crash or low memory kill costs one take and not the keyboard.

**Rejected by author:** it adds a third bound service, a message protocol for audio and results, and a second copy of sherpa-onnx in memory, for a model of a few hundred MB. A recognizer that lives only for the take keeps the memory risk short. Revisit if the low memory exit count (Risks) rises.

### E2B as the default polishing model on every phone (D2)

Make `LocalPolishGate.pick` return E2B for every phone, behind a hand-scored quality gate against E4B.

**Deferred by author:** 6 GB class phones already get E2B. The change helps only the S26 stretch goal, and needs a quality gate, a desktop gate script and a model chooser. Reconsidered if slice 4 shows a warm E4B misses the S26 target.

### Letting the phone pick E2B or E4B by measured speed

Measure each phone's speed and pick the model per phone.

**Rejected by author:** it needs a speed test the app does not have (and this design excludes a synthetic one), and the same phone would use different models from week to week as heat and memory change, which makes results hard to compare.

### A load-only warm-up message (D5)

Add a `MSG_WARMUP` message that loads the engine without a request.

**Rejected by author:** to be safe, it needs a shared load that a real request can attach to, its own watchdog, graphics chip timeout counting, `backends.remember` and `verifyForLoad`, plus security review of a new message into `:polish`. An ordinary request gets all of these from existing code. The cost of an ordinary request, the second instruction read, is avoided by sending it only during the take.

### Warming the polishing model at Stop

Send the warm-up at Stop on smaller phones.

**Rejected by author:** it overlaps the speech model and the polishing model in memory on the phones with the least memory, and on the main processor it would add about 3 s of instruction reading before the real request.

### Keeping `:polish` alive for the whole take

Hold the polishing engine from the warm-up until Stop, however long the take.

**Rejected by author for now:** it keeps several GB in memory for long recordings. The warm column in slice 1 shows how often long takes lose the warm engine. Reconsidered from that data.

### Loading the polishing model on every recording

Send the warm-up at the start of every take, whatever the flow.

**Rejected by author:** about 2 to 4 GB would sit in `:polish` on takes where polishing is off or not on the phone. The plan sends the warm-up only when This phone is the first eligible polishing step and the checks pass.

### Loading the speech model whenever the floating mic is shown

Load the speech model as soon as the floating mic bubble appears on screen.

**Rejected by author:** the bubble stays on screen for long periods, so the model would sit in memory in the process that also runs the keyboard, and Android would be more likely to kill it. The plan loads at take start instead.

### A separate timing table and speed card (D3)

Add a `take_timings` table and a speed card in Settings.

**Rejected by author:** most of the timing is already recorded in `calls` and in notes. A new table needs a database version, a cap, Clear history handling and its own card in 9 locales. Two columns, one new row type and two note fields cover the gaps.

### One switch per change (D4)

A separate Settings switch for each speed change.

**Rejected by author:** covering every change takes seven switches, each in 9 locales, in a section that does not exist yet. One user switch plus debug flags still allows comparing changes.

### Measuring the core count on the phone

Time a short decode at 2, 3 and 4 cores on first use, and keep the fastest.

**Rejected by author for now:** it adds a timing run on first use and results that move with heat. The fixed rule is compared with 2 cores in slice 1 and slice 2 data, and can be replaced if the data shows it picks badly.

### A built-in synthetic speed test

A "Check speed" button that runs fixed audio and grades the phone.

**Rejected by author:** real takes reflect what users do, the planned test was never built, and it would add bundled audio and a grading scale to maintain.

### Remote switches for the speed changes

Turn the changes on or off from a server, so a bad change can be stopped without a release.

**Rejected by author:** the app has no server of its own to read switches from and sends nothing for analytics. The Settings switch is the off button.

## Detailed Implementation

Paths are repo relative. Kotlin sources are under `app/src/main/kotlin/dev/sudharsana/babbleflow/` and tests under `app/src/test/kotlin/dev/sudharsana/babbleflow/`; both prefixes are shortened to `main/` and `test/` below.

*   Each PR passes the full gate in `AGENTS.md` and needs green CI.
*   Any new user-facing string goes into all 9 locale files: `res/values/strings.xml`, `res/values-es/strings.xml`, `res/values-fr/strings.xml`, `res/values-it/strings.xml`, `res/values-ja/strings.xml`, `res/values-pt-rBR/strings.xml`, `res/values-ru/strings.xml`, `res/values-tr/strings.xml`, `res/values-zh-rCN/strings.xml` (under `app/src/main/`). They are written "the 9 locale files" below.
*   PR S1b and PR S2a get an independent security review: S1b adds stored data, and S2a holds the rule that decides what loads before Stop.

### PR S1a: carry the timing facts (no storage yet)

| File | New or Modify | Change and why |
|---|---|---|
| `main/StudioViewModel.kt` (`StudioController`) | Modify | Hold a small per-take timing record. Set Stop in `stop()`, speech done before `finishCleanup` in `process()`, READY when the polished text is shown, using the existing `now`. Create it only for measured takes (Slice 1 list). |
| `main/SpeechEngine.kt` | Modify | Add an optional `engine: EngineFacts?` (load ms, warm, threads) to `SpeechOutcome.Text`. |
| `main/PhoneEngine.kt` | Modify | Fill `engine` on the first piece. Always cold in this PR. |
| `main/FlowExecutor.kt` | Modify | Pass `engine` through unchanged when This phone answers. |
| `main/StudioTranscription.kt` (`RoutedSpeech`) | Modify | Hand the first piece's `engine` back to `StudioController`. |
| `main/LocalPolishHost.kt` | Modify | Add `engineStartMs` and `warm` to `Result`. Warm is true when the engine was already running. |
| `main/LocalPolishService.kt` (`LocalPolishProtocol`) | Modify | Carry `engineStartMs` and `warm` in the reply bundle. No new message. |
| `main/LocalPhoneStep.kt` | Modify | Return `LocalReplyTimings` (engine start, first token, total, tokens per second, warm, backend) with the text. Replace the client-side `warm` guess with the host's answer for the deadline. |
| `test/TakeTimingsTest.kt` | New | Marks are set in order with a fake `now`; Transcribe again, retry, cancel and private takes create no record; speech done equals READY when polishing is off. |
| `test/LocalPolishProtocolTest.kt` | Modify | The new reply fields round trip and carry no text. |
| `test/LocalPhoneStepTest.kt` | Modify | Timings are returned; warm comes from the host. |

### PR S1b: store and show the timings

| File | New or Modify | Change and why |
|---|---|---|
| `main/UsageLog.kt` | Modify | `MIGRATIONS[2]`: `ALTER TABLE calls ADD COLUMN warm INTEGER` and `ADD COLUMN backend TEXT`. `VERSION` 1 to 2, and `onCreate` creates `calls` with both columns for fresh installs. `TABLES` needs no change: a downgrade drops and recreates the usage tables, as it does today. Add a query for the median request time of the last 20 phone polishing rows, split by warm. |
| `main/AutomaticCleanup.kt` | Modify | `usageSpec` returns a spec for the phone model: feature `polish`, route `ON_DEVICE`. Write one row per request from `LocalReplyTimings`. No row for private takes. |
| `main/SpeechUsage.kt` | Modify | Write `warm` on phone speech rows from `engine`. |
| `main/StudioViewModel.kt` | Modify | Save `stopToSpeechMs` and `stopToPolishedMs` on the note when the take ends. |
| `main/TranscriptHistory.kt` | Modify | Store the two fields in the encrypted entry, next to `recognitionMs`. Old entries read as null. `withoutInsights` clears them. `TranscriptEntry.json()` also feeds the backup, so the backup path must drop the two keys (proved by `BackupArchiveTest`). |
| `main/NoteVersions.kt`, `main/NoteVersionOps.kt` | Modify | Keep the two fields across versions, as `recognitionMs` is kept. |
| `main/BackupArchive.kt` | None | Not changed. The `.babbleflow` archive format is frozen, so the two fields stay out of backups and a restored note reads them as null. |
| `main/DictationBreakdown.kt` | Modify | Show "Stop to text" and "Stop to polished" when present. |
| `main/UsageScreen.kt` and the This phone card builder | Modify | Show the median polishing request time, warm and cold, when there are phone polishing rows. |
| the 9 locale files | Modify | Breakdown and card strings. |
| `PRIVACY.md` | Modify | The app keeps how long each on-phone step took, whether the model was already loaded and which processor ran it, with no words or audio, on the phone only, not for private takes, never sent. |
| `docs/privacy.html` | Modify | Regenerated with `scripts/render_privacy.py`. |
| `CHANGELOG.md` | Modify | "The usage screen now shows how long on-phone polishing takes." |
| `test/UsageLogTest.kt` | Modify | Rewrite the check at lines 188 to 189 that `MIGRATIONS` is empty; upgrade from version 1 keeps old rows with null columns; a downgrade from 2 to 1 recreates the tables; median warm and cold on a fixed set. |
| `test/PhoneStepFlowTest.kt` | Modify | One usage row per phone request; none for a private take; none for a cloud step's timings. |
| `test/TranscriptHistoryTest.kt` | Modify | The two fields round trip; old entries read as null. |
| `test/BackupArchiveTest.kt` | Modify | A backup written after S1b is byte for byte the same shape as before: the two fields are not in it. |

**Owner step after S1b:** the baseline recordings (Slice 1). Results go into a new "Results: the owner's Samsung and the reference phone" section of this design, and G3 and G4 are confirmed or rewritten in the same docs PR.

### PR S2a: one recognizer per take, preload, and the switch

| File | New or Modify | Change and why |
|---|---|---|
| `main/TakeRecognizer.kt` | New | Holds at most one `LocalTranscriber` for one take, with its key (model id, language, dictionary hash). `preload(key, load)` starts one load on `Dispatchers.IO`; `get(key)` returns the loaded recognizer, waits for a running load of the same key, or returns null; `close()` closes it now, or when a running load finishes. The loader is injected so tests need no native library. |
| `main/StudioViewModel.kt` (`StudioController`) | Modify | In `start`, create the take's `TakeRecognizer` and preload when the Slice 2 conditions hold. Close it when speech is done, and on cancel. |
| `main/StudioTranscription.kt`, `main/PhoneEngine.kt` | Modify | Pass the take's recognizer down; `PhoneEngine` uses it when the key matches and does not close it; otherwise it loads and closes as today. Report warm when the recognizer was preloaded. |
| `main/SpeedFlags.kt` | New | `internal object SpeedFlags` with `@Volatile` flags `preload`, `cores`, `warmUp`, `reusePrompt`, in the style of `MeetingFlags`; all true except `reusePrompt`, which is `BuildConfig.DEBUG`. |
| `main/SettingsScreen.kt` | Modify | New `Section("Advanced")` before About with the "Speed up on-phone processing" switch, pref key `speed_on_phone`, on by default. |
| `main/Diagnostics.kt`, `main/DiagnosticsDialog.kt` | Modify | Count `REASON_LOW_MEMORY` exits of the main process from `getHistoricalProcessExitReasons` when the dialog opens, and show the count. Read only; nothing is stored or sent. |
| the 9 locale files | Modify | Section title, switch label and its one line description. |
| `CHANGELOG.md` | Modify | "On-phone speech starts loading while you talk." |
| `test/TakeRecognizerTest.kt` | New | One load per take; a piece during preload waits and does not load twice; a different key loads its own; close during a load closes when it finishes; cancel closes. |
| `test/SpeechPreloadTest.kt` | New | A flow whose first eligible step is a cloud or server step starts no preload (the G7 test; it must fail if the check is removed); a meeting starts none; low memory starts none; switch off starts none; This phone first does start one. |

### PR S2b: cores

| File | New or Modify | Change and why |
|---|---|---|
| `main/SpeechThreads.kt` | New | Pure `pick(maxFreqs: List<Long>?, thermal: Int): Int` per the Slice 2 rule, and an Android reader of `/sys/devices/system/cpu/cpu*/cpufreq/cpuinfo_max_freq` that returns null when unreadable. |
| `main/LocalTranscriber.kt` | Modify | `create` gains `threads: Int = 2`, passed to the four `numThreads` settings. |
| `main/PhoneEngine.kt`, `main/TakeRecognizer.kt` | Modify | Pass the picked count when `SpeedFlags.cores` and the switch are on; 2 otherwise. |
| `test/SpeechThreadsTest.kt` | New | 1+3+4 and 2+6 layouts give 4 and 4 (capped); a single group gives its count, at least 2; unreadable gives 2; MODERATE heat gives 2. |

**Owner step after S2b:** the 20 recording accuracy check (G6).

### PR S3a: polishing warm-up

| File | New or Modify | Change and why |
|---|---|---|
| `main/LocalPolishWarmup.kt` | New | Pure `shouldWarm(totalMem, availMem, speechReady, firstEligibleIsPhone, allowed, skip, meeting, switchOn): Boolean` per the Slice 3 rules. |
| `main/StudioViewModel.kt` (`StudioController`) | Modify | After the speech preload finishes, call `shouldWarm`; when true, send the warm-up through `LocalPolishClient.polish` on a background coroutine and ignore the result. |
| `main/LocalPhoneStep.kt` or `main/PolishExecutor.kt` | Modify | Start the step deadline after the request holds `callMutex`, so time spent waiting behind a warm-up does not count. |
| `main/LocalPolishPlan.kt` | Modify | A constant for the warm-up user message and `maxTokens` 1. |
| `CHANGELOG.md` | Modify | "On phones with 8 GB or more, the on-phone polishing model starts loading while you talk." |
| `test/LocalPolishWarmupTest.kt` | New | Each condition; under 7 GiB returns false; a cloud first eligible step returns false; a meeting returns false. |
| `test/SharedPolishClientTest.kt` | Modify | A request sent during a warm-up waits and then runs, and does not get BUSY. |
| `test/LocalPhoneStepTest.kt` | Modify | The deadline does not include mutex wait time. |
| `test/PhoneStepFlowTest.kt` | Modify | A warm-up writes no usage row. |

### PR S3b: instruction reuse (planned after the spike)

The spike is a scratch program outside the repo. Its finding goes into this design in a docs PR, which then fixes:

*   the LiteRT LM calls `LiteRtLocalPolish.kt` uses;
*   a `reused` field on `LocalPolishReply` and in the reply bundle, for the timing row;
*   how `SpeedFlags.reusePrompt` and the switch travel in the request;
*   the tests in `test/LocalPolishPromptAndImportTest.kt`.

The unit test checks only that the saved state is taken before any user text. Equal output with and without reuse is checked by a desktop run on the fixed set, attached to the PR. If the spike fails, a shorter phone-only prompt is written instead as an amendment to the polishing design.

**Spike finding (2026-11-16).**

*   **0.18.1 cannot.** Its Kotlin API (`Conversation`, `Session`, `LiteRtLmJni`) has no clone, fork, checkpoint or rewind call, and the JNI library exports none. The native engine has session cloning inside, but Kotlin cannot reach it.
*   **`prefillPrefaceOnInit` is not enough.** It exists in 0.18.1, but it only reads the instructions when a conversation is created. The app creates a new conversation for each request, so the read still happens every time. Reusing one conversation would carry the previous take's text into the next, and there is no reset call.
*   **0.19.0 and later can.** `Conversation.clone()` and `Session.clone()` were added upstream on 2026-10-19 (commit a8b25358) and shipped in 0.19.0 (2026-11-02). A clone is independent of the original and keeps its history and saved state ([source, v0.19.1](https://github.com/google-ai-edge/LiteRT-LM/blob/v0.19.1/kotlin/java/com/google/ai/edge/litertlm/Conversation.kt)). The only other Kotlin change from 0.18.1 is an optional `speculativeDecodingConfig` field.

**PR S3b0: raise LiteRT LM.** It changes only `litertlmVersion` in `app/build.gradle.kts`, plus anything `scripts/check_litertlm_packaging.py` reports. Pin 0.19.1. The owner approved raising it on 2026-11-17, before the usual two week age (it was released 2026-11-05). Before the release that carries it goes to Play, it needs an arm64 phone check on both the main processor and the graphics chip: polishing works, and the time to first word is no worse than 0.18.1 on the same passage. It ships in 0.30.6 together with the build tool updates; if the phone check fails, 0.30.6 is not uploaded to Play and a revert ships instead.

**How S3b uses it.**

1.  After the engine loads, create one template conversation with `prefillPrefaceOnInit = true` and never send it a message. Its saved state then holds only the instructions, which meets the "before any user text" rule by construction.
2.  For each request, under the existing client lock, call `template.clone()`, send the take's text to the clone, and close the clone when the reply ends or is cancelled. A cancel affects only that clone.
3.  If `clone()` throws, use today's path (a new conversation) and record `reused = false`. The template is rebuilt at the next engine load.

**As built (PR S3b).**

*   Templates are kept per instruction text, at most 4 per engine (the oldest is closed). In practice 2 are reachable: Light, and Polished on E4B. The warm-up sends the take's own style, so the template it builds is the one the take copies.
*   A copy that fails before its first token turns reuse off for that engine and the request is tried once on a plain conversation, so the host never reads a clone only fault as a broken processor and pins CPU. A cancelled request is not retried.
*   The template carries the same `enable_thinking` setting as each message. The request deadline covers the template build.
*   The reply carries `prepareMs` (the time to get the conversation, a template build included) apart from the first token and total times, so timing rows with reuse off keep their meaning. `reused` is in the reply, the timing record and the usage row (usage schema 3).
*   `reusePrompt` is true in debug builds only. It stays off in release until the measurements below are attached.

**Still to measure, in the S3b PR:**

*   equal output with and without reuse on the fixed set (expected under greedy decoding, about 85% confidence, because a split read can change float rounding on the graphics chip);
*   the memory of the template plus one clone, checked against the 2.5 GiB free memory rule for the warm-up.

**Phone measurement (2026-11-22, Galaxy S26 Ultra, `tools/polish-eval/phone-reuse/run.sh` harness, LiteRT LM 0.19.1).** Result: **S3b is not shown to be faster.** One usable run exists, so this is a failed measurement and not a verdict on the idea.

*   **What ran.** Gemma 4 E4B, graphics chip, Light style, 24 passages, each polished twice on one loaded engine, once on a plain conversation and once on a copy of the saved instructions, in alternating order. Engine load took 11.6 s. The template build request took 1.0 s to the first word and 2.1 s in total.
*   **Numbers.** Median time to first word: plain 10.2 s, reuse 18.9 s. Median total: plain 11.2 s, reuse 20.0 s. Reuse had the faster first word in 1 of 24 passages. Output was equal on 19 of 24 passages; 4 of the 5 differences had a different answer length (one to three more tokens with reuse), and the `reused` flag was true on every reuse request.
*   **Why this does not settle it.** The first word took about 10 s in plain mode as well, against 1.0 s for the template build request in the same run. The phone was slowed by something outside the test (heat or other load), and the slowdown was not even: the first two passages were equal at 9.2 to 10.4 s, then every reuse request ran at about 19 s while plain stayed at 10 s. The run has no repeat to tell a real effect from that.
*   **Runs lost.** The other 5 of the 6 planned graphics chip runs (three of Light, three of Polished) failed with "model file not found": the 3.6 GB model file was missing from the spike app's data when the service started, even right after a checked copy. The cause was not found.
*   **Not measured this round.** The main processor (CPU) was skipped because one E4B CPU run takes about 24 minutes. Gemma 4 E2B and the Polished style have no usable result either.
*   **Memory (same run).** Free memory at the lowest point: 2494 MB during a plain request, 2486 MB with the template plus one copy, 2059 MB with two templates plus one copy. The rule for the warm-up is 2.5 GiB free; with two templates the phone dropped below it. The first template and copy cost about 8 MB of free memory, the second template about 425 MB.
*   **Consequence.** `reusePrompt` stays true in debug builds only. Nothing here supports turning it on in release. The measurement needs a repeat on a cool, idle phone: at least 3 runs, Light and Polished, graphics chip and main processor.

### Docs PRs

| File | New or Modify | Change and why |
|---|---|---|
| `docs/designs/onphone-speed.md` | Modify | This design, replacing the RFC text at the same path. Later: the Results section after S1b, the spike finding (added 2026-11-16), and the slice 4 decisions. |
| `docs/designs/onphone-polishing.md` | Modify | Section 6 states that this design replaces its engine load rule with the warm-up rules here. Section 7 notes that the phone polishing usage row is built by S1b. The empty results table points to "Results: the owner's Samsung and the reference phone" in this design. |
| `play/listing/en-US/full_description.txt` | None | No change. Speed claims stay out of the listing until measured. |

### Release and rollback

*   Slices ship in normal releases (next versionCode 50 or later), each as a pre-release first.
*   Rollback of slices 2 and 3 is the Settings switch, or a debug flag while testing.
*   Slice 1 only adds nullable columns and fields. A downgrade still works: the usage tables are dropped and recreated, as on any downgrade today, and older app versions ignore the two note fields.
*   Slice 4 is a docs PR with the new measurements and the decisions they trigger.
