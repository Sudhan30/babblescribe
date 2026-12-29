# Language toggle for bilingual dictation

*   **Author:** Sudharsana
*   **Status:** Approved (2026-11-19, PR #247)
*   **Date:** 2026-11-19
*   **Replaces:** `concepts_brief.md` (2026-11-19)
*   **ADR:** [ADR-0012](../adr/0012-language-at-the-end-of-the-recording.md) (written in PR D)

--------------------------------------------------------------------------------

## Overview

Many people dictate in two languages: work notes in English, a family message in Tamil or Spanish. Each recording is usually in one language. No single on-phone speech model is good at every language, so the right model depends on the language of the recording.

This design adds an optional language toggle. A user who turns it on picks two languages, Language 1 and Language 2, in first-run setup or in the existing Dictation languages setting. The recorder and the voice keyboard then show a toggle with both language names. It opens on the language used last and can be flipped until the recording ends. The language selected when the recording ends is the language of the whole recording: it chooses the installed on-phone model for that language, and it is the language later steps use (polishing, the note title, history, and server or cloud speech steps).

The feature is off by default. With it off, the app behaves exactly as it does today. The work ships in seven PRs: F (an independent fix, before the rest), then D, P1 to P4, and R, listed in the Detailed Implementation Plan.

## Background and terms

*   **Speech flow, step, route, last resort.** Defined in [ADR-002](../adr/0002-speech-flow.md). A flow is the user's ordered list of speech steps; each step is This phone (an on-phone model), the paired server, or a cloud connection. The app tries the steps in order and moves on when one fails. A route is the flow resolved for one recording. The last resort is a This phone step the app adds at the end of a flow of two or more steps when a phone model is installed. A step can carry its own language and a language filter (it runs only for listed languages).
*   **Phone only.** A switch that skips every step except This phone. **Cloud off** skips cloud steps. **Private recordings** skip steps marked "skip for private takes", polish only on the phone or paired server, and keep no history.
*   **Paired server.** The owner's own speech server, paired to the app.
*   **Preload and warm-up.** Defined in [onphone-speed.md](./onphone-speed.md): the phone speech model starts loading when recording starts (preload), and the phone polishing model may load while the user talks (warm-up).
*   **Take.** One recording. Code names such as `takeLanguage` use this word. **Quick take** is a recording started from the notification.
*   **When the recording ends.** The moment the app hands the recorded audio to processing (the audio capture completion callback), after the existing checks for a discarded recording (saving disabled) and for no speech. Stop, releasing a hold, the keyboard hiding and the recording service ending all reach it. Cancel, a discarded recording and a silent recording do not: their language is never used.
*   **Route capture versus recording start.** "Route capture" (`StudioRoute.capture`) builds the route. "Recording start" means the microphone has started (`capture.start` in the audio code succeeded).
*   **The pair is active** means `LanguagePair.state` is not null (the flag is on, the switch is on, and exactly two valid languages are set). **The switch** is the `language_pair_on` setting; **the toggle** is the control on the recorder and keyboard.
*   **Saved** means the recording is kept in history (`policy.enabled`); private and history-off recordings are not saved.

## Decisions

| Id | Decision | Date | By |
|---|---|---|---|
| D1 | The recording's stored manifest gains an optional `language` field (the archive name `kural-voice-archive-v1` stays frozen) | 2026-11-19 | owner | <!-- brand-legacy -->
| D2 | The toggle shows even for a pair one model covers (for example English and Spanish on Parakeet 0.6B) | 2026-11-19 | owner |
| D3 | The two languages have an order: Language 1 starts the very first recording and downloads first | 2026-11-19 | owner |
| D4 | Missing models download when the pair is set, on an explicit tap, never when a recording ends | 2026-11-19 | owner |
| D5 | First-run setup offers one optional, skippable row "I dictate in two languages". Amended 2026-12-09 by [simple-by-default.md](simple-by-default.md): the row leaves the first run chooser. It stays on the phone model stage and in Settings, Speech, Languages | 2026-11-19, amended 2026-12-09 | owner |
| D6 | The floating mic follows the toggle's current language and shows a label. Amended 2026-11-23 (owner): the label can be tapped to flip the pair, exactly like the keyboard toggle | 2026-11-19, amended 2026-11-23 | owner |
| D7 | A flow step's own fixed language wins over the toggle; a step's own chosen model is never replaced by `pick` (it is skipped when it does not list the recording's language) | 2026-11-15, kept 2026-11-19 | owner |
| D8 | Every surface, with or without a toggle (including quick take), starts on the same language: the one chosen for the next recording, else the last used | 2026-11-19 | owner |
| D9 | An explicit on/off switch, so existing users with two languages ticked do not see the toggle until they turn it on | 2026-11-19 | owner |
| D10 | Model pick rule: the active model if it lists the language and is not multilingual Whisper; otherwise the most specialised installed model | 2026-11-19 | owner, after review |

## The Problem

**Today one speech model serves every recording.** The app reads a single active model (`model_name`). Parakeet 0.6B covers English, Spanish and 23 other European languages. IndicConformer covers Tamil. Only the multilingual Whisper models cover Chinese, Japanese, Korean and most other languages. A user who speaks English and Tamil must open Settings and change the active model every time they move from an English recording to a Tamil one. In practice they leave one model active, and recordings in the other language come back as confident nonsense, which is then polished and inserted.

**One multilingual model is not good enough for every pair.** On 10 FLEURS test clips per language, decoded on a desktop with sherpa-onnx 1.13.8: IndicConformer got 5.4% of Tamil letters wrong; Whisper Small and Turbo, told to expect Tamil, got about 19% and 20% wrong after the 0.30.4 fix (which stopped Whisper cutting off the end of Tamil text), and were slower. For English, Parakeet 0.6B got 7.5% of words wrong at a fraction of Whisper Turbo's time. So for pairs like English and Tamil, the app has to pick a different model per recording.

**The language also matters after speech.** Polishing, the note title and history use the recording's language. When a user has two languages set today, the app treats the recording as "auto". Parakeet, IndicConformer and Moonshine report no detected language (multilingual Whisper does), so a Tamil recording on IndicConformer can then be polished with no language at all.

**Who gains the most.** The toggle changes the speech model only when the two languages need different models, for example English with Tamil, or English with Chinese. For a pair one model covers, such as English and Spanish on Parakeet 0.6B, the speech result is the same either way: Parakeet works out the language itself and cannot be told which one to use. There the toggle only sets the language later steps use (D2).

## Goals

*   **G1. One tap language choice.** With the feature on, a user can choose the language of a recording in one tap on the recorder and on the voice keyboard, until the recording ends. During a hold-to-talk recording a flip sets the next recording instead.
*   **G2. Never the wrong phone model.** No path, including Phone only and the last resort, runs a phone model whose language list does not include the recording's language, unless the user picked it in Transcribe again. If no step produces text because no phone model covers the language, the recording's audio is kept with a message that names the language. A test proves a Tamil recording with only an English model installed never reaches the English model.
*   **G3. One language for the whole recording.** The language selected when the recording ends is stored with the recording and used for speech, polishing, the title, history, Retry and recovery.
*   **G4. Flipping is cheap and safe.** Flipping between two languages served by the same model never reloads that model, except a multilingual Whisper model, which must reload to change language (Q3). Two speech models are never in memory at once.
*   **G5. A missing model is visible before speaking.** If a language's model is not downloaded, the toggle marks that side before and during recording; the marker opens the Models screen for that language.
*   **G6. One rule for the starting language.** Every surface starts on the language chosen for the next recording, else the last used; Language 1 starts only the very first recording (D3, D8).
*   **G7. Easy to set up.** First-run setup offers one optional row (D5); the Dictation languages setting offers the same for existing installs. Missing models download on an explicit tap, Language 1 first, with the combined size shown (D4).
*   **G8. Language neutral.** No language pair is hard coded. Models are chosen from each model's own language list. All new text exists in the default strings and all 8 locales, uses no globe icon, and never reads as changing words into another language.
*   **G9. Safe to switch off.** One feature flag turns the toggle and every new surface off in a release. With it off, routing, requests and billing are exactly today's, and stored pairs and each recording's stored language are left alone. Two changes apply to every user outside the flag: PR F (one server prompt for Tamil-only users) and the recognizer key change in item 12, which never changes which model loads, only whether a loaded one is reused.

## Non-Goals

*   **Splitting one recording across two languages or two models.** A flip during recording relabels the whole recording, including what was already said.
*   **Mixed-language sentences.** No on-phone model handles them well today.
*   **Two speech models in memory at once.**
*   **Automatic language detection** by a separate model.
*   **Three or more languages** in the toggle.
*   **Remembering a language per destination app.**
*   ~~A tap control on the floating mic in v1~~ (D6). Built 2026-11-23: see D6 and Future Improvements.
*   **Meetings.** Meeting recordings do not go through the recorder's start path and are unchanged.
*   **Transcribe again with a chosen route.** Unchanged: its own language and model choice win, and a model the user picks there is never refused.
*   **New speech models.**
*   **Sending the language to the paired server** in v1 (see section 7).

## Open Questions

*   **Q2. Whisper told the wrong language. ANSWERED 2026-11-20: it writes wrong text, so item 30 is needed and built in P2.** Measured on a desktop with sherpa-onnx 1.13.8 (the version the app bundles) and the exact Whisper Base, Small and Turbo files the speech model catalog pins (the sha256 of every int8 file equals the catalog pin; `scripts/check_model_pins.py` passes), the same decoding the app uses (greedy search, task transcribe, int8, the `WhisperCap` window and token cap retry mirrored). Data: google/fleurs test clips, 20 English (`en_us`) and 20 Tamil (`ta_in`), each with a different sentence, 4 to 15 seconds. Each clip was decoded with the right language, the wrong language and auto. Numbers are character error rate against the FLEURS text (lower is better); the script columns count how many of the 20 outputs are Latin letters, Tamil letters or a mix.

    | Model | English, told en | English, told ta | scripts of that output (20 clips) | English, auto | Tamil, told ta | Tamil, told en | scripts of that output | Tamil, auto |
    |---|---|---|---|---|---|---|---|---|
    | Base | 5.4% | 74.8% | 8 tamil, 8 mixed, 4 latin | 5.4% | 45.4% | 95.9% | 20 latin | 58.5% |
    | Small | 4.2% | 85.5% | 14 tamil, 4 mixed, 2 latin | 4.2% | 19.6% | 93.8% | 20 latin | 21.8% |
    | Turbo | 3.1% | 43.1% | 13 latin, 7 mixed | 3.1% | 19.1% | 97.8% | 20 latin | 19.1% |

    *   **English speech told Tamil** does not come out as English words in Tamil letters. Whisper writes unrelated Tamil words, often a phrase repeated in a loop, or leaves some sentences in English and breaks others half way into Tamil letters (Base 74.8%, Small 85.5%, Turbo 43.1%, against 3.1% to 5.4% when told English).
    *   **Tamil speech told English** does not come out as Tamil, and not as a faithful English rendering either. Whisper writes fluent English that is loosely related to the sentence or unrelated, and with Turbo a repeated phrase (93.8% to 97.8%, against 19.1% to 45.4% when told Tamil). All 60 of these outputs are Latin letters.
    *   **Auto** on English matches the forced result exactly on all three models. Auto on Tamil is as good as forced on Turbo (19.1% both), 2.2 points worse on Small (21.8% against 19.6%) and 13.1 points worse on Base (58.5% against 45.4%), and far better than the wrong language on every model.
    *   **Decision.** A wrong language gives text that is wrong and looks fluent, with nothing that tells the user. Item 30 is therefore built: when the frozen language differs from the language the recording started in and the phone model is multilingual Whisper, the take asks Whisper to detect the language. The cost is visible in the table: on Base a flipped Tamil take is read at 58.5% instead of 45.4%, which is why the fallback applies only to a flipped recording, never to one that kept its language. Whether to force the new language instead (better when the flip was right, worse when it was wrong) is a product choice; this table is the evidence for it.
*   **Q3. Changing Whisper's language without a reload.** sherpa-onnx may allow changing `whisper.language` on a loaded recognizer (`OfflineRecognizer.setConfig`). If it works, a flip between two languages on one Whisper model could avoid a reload. A spike decides; not blocking.
*   **Q4. Value for pairs without Tamil.** No other pair has been measured. A short check of one more pair (for example English and Hindi on IndicConformer, or English and Chinese on Whisper) would show whether the gain holds beyond Tamil. Not blocking.

## Critical User Journeys (CUJs)

### CUJ 1: Turning it on in first-run setup

*   **Given**: a new install, phone language English.
*   **When**: the user opens the optional "I dictate in two languages" row, keeps Language 1 as English, picks Tamil as Language 2, and taps Download.
*   **Then**: the app shows the combined size, asks before using mobile data, downloads the English model and, when that finishes, IndicConformer, and the recorder shows the toggle with English selected.

### CUJ 2: Dictating in each language

*   **Given**: the toggle is on with English and Tamil, both models downloaded, last recording in English.
*   **When**: the user opens the voice keyboard, taps Tamil, dictates a message, and taps Stop.
*   **Then**: the recording is decoded by IndicConformer, polished as Tamil, and inserted. The next time the user opens the keyboard, the toggle shows Tamil.

### CUJ 3: Correcting a wrong start

*   **Given**: the toggle shows English; the user starts speaking Tamil.
*   **When**: the user flips to Tamil during the recording and then taps Stop.
*   **Then**: the app has shown "The whole recording will be read as Tamil, including what you already said". The whole recording is decoded as Tamil. The English model, if preloaded, finished loading and was fully closed before the Tamil model started loading.

### CUJ 4: A missing model

*   **Given**: the toggle is on with English and Tamil; the Tamil model is not downloaded; the flow is This phone only.
*   **When**: the user opens the recorder.
*   **Then**: the Tamil side shows "not downloaded"; tapping it opens the Models screen for Tamil. If the user records in Tamil anyway, recording starts normally; when it ends, no step can produce text, so the recording is kept with "No speech model for Tamil is downloaded". After downloading, the user transcribes it from Recordings, which uses the stored language.

### CUJ 5: One model covers both languages

*   **Given**: the toggle is on with English and Spanish; Parakeet 0.6B is the active model.
*   **When**: the user flips from English to Spanish and dictates.
*   **Then**: Parakeet is not reloaded. The words come from Parakeet's own detection. Polishing and the title use Spanish, and the note stores Spanish as the requested language, not as the detected one.

### CUJ 6: Transcribing a saved recording days later

*   **Given**: a saved Tamil recording failed in a cloud step on Monday; on Wednesday the toggle shows English.
*   **When**: the user opens Recordings and taps Transcribe on Monday's recording.
*   **Then**: the recording is processed as Tamil, the language stored with it. If that fails and the user taps Retry, Retry also uses Tamil.

### CUJ 7: A private recording with a flip

*   **Given**: Private session is on; the flow has a cloud step marked "skip for private takes" and This phone; the toggle shows English.
*   **When**: the user flips to Tamil during the recording and stops.
*   **Then**: the cloud step is skipped, polishing stays off the cloud, nothing is written to history, and the recording is decoded on the phone as Tamil.

--------------------------------------------------------------------------------

## Technical Plan (Architecture)

### How a recording runs today

```text
start()                                   recording ends                        process()
  routeProvider() -> StudioRoute            phoneOnlyRefresh(selected)           FlowExecutor tries each step
    languages = transcription_languages     (captures again only when Phone        StepFilters skip rules
    steps = resolve(flow): phone step         only was switched on mid take,       PhoneEngine: recognizer?.get(key)
      model = step.model or model_name        keeping privateTake)                   then its own load
  privacy gate: privateTake, polishing gate
  preloadFor(route), warmUpFor(route)
```

The route, and with it the phone model, is fixed when recording starts. `StudioRoute.languages` is the saved `transcription_languages` set. A phone step runs its own model, or the active model `model_name`. With two saved languages the recognizer gets "auto". `start()` marks a private recording's route and gates its polishing after capturing it; `phoneOnlyRefresh` keeps that marking when it captures again.

### How a recording runs with the toggle

```text
idle, ready, error:  flip -> nextLanguage = code
recording:           flip -> takeLanguage = code  (during a hold: nextLanguage = code)

start()                                   recording ends (freeze point)          process()
  takeLanguage = nextLanguage ?: last       lang = takeLanguage                    FlowExecutor as today
  nextLanguage = null                       if lang == startLanguage and Phone
  route = gate(capture(c, lang), priv)        only was not turned on: keep route
  manifest.language = lang (saved only)     else: route = gate(capture(c, lang,
  preloadFor(route), warmUpFor(route)          run = setup-discarding run), priv)
                                              with route.run = start route's run
                                            manifest.language = lang (saved only)
                                            held model: get(finalKey) on IO
Retry:   compares with capture(c, selected.pairLanguage) (fresh run, no gate)
Recover: capture(c, stored language) when the pair is active, else capture(c)
priv = the start route's privateTake (private session or ephemeral recording)
```

When the pair is not active, every line above is exactly today's: route capture is today's `capture(c)`, no language fields are set, and the end of the recording runs only today's `phoneOnlyRefresh`, byte for byte.

### 1. The pair setting (`LanguagePair`)

| Value | Where it lives | Backed up |
|---|---|---|
| On or off (D9) | pref `language_pair_on` | in a new top-level backup object `language_pair` |
| The two languages | the existing `transcription_languages` set | yes, as today |
| Which is Language 1 (D3) | pref `language_pair_first` | in `language_pair` |
| Last used | pref `language_pair_last`, this phone only | no |

*   **One reader, any writer.** The Dictation languages dialog, first-run setup and backup restore write these prefs. `LanguagePair` reads them through a preference listener installed at process start (in `BabbleFlowApplication.onCreate` and the startup initializer, exactly like `PhoneOnly.install`), and exposes `state: StateFlow<PairState?>` that updates on any write from any writer.
*   **The read rule is the whole validity rule.** `PairState` is null when the flag is off, `language_pair_on` is false, or the set does not hold exactly two codes, each in `TranscriptionLanguages.CODES`. If `language_pair_first` is not one of the two, the order is `TranscriptionLanguages.ordered`. `last` is `language_pair_last` if it is one of the two, else Language 1. No repair writes.
*   `LanguagePair.setPair(c, first, second)` writes the set, `language_pair_first` and `language_pair_on = true` in one `commit()`, refusing the same code twice. Setup and the dialog use it.
*   The pair prefs are not added to the backup's `settingNames` allowlist, so they never enter `preferences`; apps 0.18 to 0.20 reject a backup whose `preferences` holds an unknown key. They travel in the `language_pair` object instead (section 7).

### 2. Picking the model for a language (`ModelForLanguage`)

A pure function `pick(language, installed, active): Model?` (D10):

1.  If the active model is installed, lists the language, and is not multilingual Whisper, return it.
2.  Otherwise return the installed model listing the language with the fewest languages (the most specialised), ties broken by catalog order.
3.  Null when no installed model lists the language.

Examples: English with Parakeet 0.6B active picks 0.6B even with Parakeet 110M installed; Tamil with 0.6B active picks IndicConformer; Tamil with Whisper Base (multilingual) active still picks IndicConformer; English and Spanish with 0.6B active use one model for both, so flips never reload.

*   **What to download for a language:** nothing when `pick(language, installed, active)` is not null; otherwise `pick(language, MODEL_CATALOG, active)`.
Rules for a phone step when route capture has a language (they never apply when the pair is not active):

*   **Own model installed, listing the language:** runs it.
*   **Own model installed, not listing the language:** skipped with the skip reason `model_language` (D7).
*   **Own model not installed:** today's setup skip.
*   **No own model:** `pick`; when `pick` is null, the refusing step (section 4).
*   **Phone only fallback:** with a language, `phoneOnlyFlow` leaves the step's model blank instead of writing a fallback model into it, so the step falls under "no own model" and uses `pick`.
*   **No step left:** the refusing step, never a throw.

### 3. The end of the recording

**The route.** `StudioRoute` gains `pairLanguage: String?`, set only when the route was captured with a pair language, null otherwise. Route capture with a non-null language sets `languages = setOf(language)` and `pairLanguage = language` and applies the rules in section 2 (Phone only fallback and the last resort included). With no language it is today's capture, unchanged. The exact overloads are in item 13.

**The privacy gate.** The lines in `start()` that mark a private recording's route and gate its polishing become one helper, `gate(route, privateTake)`, where `privateTake` is the private session or ephemeral flag `start()` already computes; the controller keeps it as `startRoute.privateTake`. Every route a recording is processed with passes through it: the start route and any route captured when the recording ends. (Retry's comparison route is only compared, never processed, so it is not gated.) This keeps "skip for private takes", the private polishing rule and the no-history rule for a private recording whatever its language.

**The toggle's state** (`StudioState`):

*   `nextLanguage`: the language chosen for the next recording, or null. Set by a flip in IDLE, READY and ERROR, and by a flip during a hold-to-talk recording. Cleared when a recording starts (it is consumed), and when the pair becomes null or stops containing it.
*   `takeLanguage`: the language of the recording in progress, set at start and by a flip during a non-hold recording. After the recording ends it holds the frozen language, which the result screen shows.
*   `startLanguage`: the language the recording started in; `flipNoticeShown`: whether the first-flip notice was shown for this recording. Both are set at start.
*   `loadingLanguage`: the language whose model is loading after the recording ended (section 5), or null.
*   `pair`: collected from `LanguagePair.state` by the controller for its whole life (the controller is a process-wide singleton), so a dialog edit or a restore reaches an open keyboard at once.
*   Every construction of `StudioState` goes through one helper that carries `pair` over at all eight sites (start, cancel, recover, setup failure, four meeting rebuilds) and carries `nextLanguage` over at every site except start, which consumes it.

**`setLanguage(code, forNext)`.** Accepts only a code in the current pair; does nothing in PROCESSING. In RECORDING it sets `takeLanguage`, unless `forNext` is true (the keyboard passes true while its hold gesture is active, which `MicGesture` already tracks), when it sets `nextLanguage`. In every other phase it sets `nextLanguage`. It changes state only: no model release and no file write.

**At start,** when the pair is active: `takeLanguage = startLanguage = nextLanguage ?: pair.last`, `nextLanguage = null`, and the route is `gate(capture(c, takeLanguage), privateTake)`. When it is not active: today's route capture and gate.

**When the recording ends,** when the start route has a `pairLanguage`, the controller runs these steps in order, after the existing discard and no-speech checks and only for a recording that goes on to processing:

1.  sets the phase to PROCESSING, keeps the audio (`audio = pcm`), clears the audio source, and arms the existing stuck-processing timer, so a late flip is refused and a hang is caught;
2.  reads `takeLanguage` once as `lang`;
3.  if `lang` equals `startLanguage` and Phone only was not turned on during the recording (today's `phoneOnlyRefresh` condition), keeps the start route;
4.  otherwise captures `gate(capture(c, lang, run = a new setup-discarding run), startRoute.privateTake)` and sets its `run` to the start route's run, so the note's trace keeps one set of setup rows; if this route capture throws (a connection removed during the recording), the state becomes ERROR with fault `NOT_CONFIGURED`, the existing message "Choose your speech connection first", the audio and session kept and Retry offered; the start route is never used for a different language;
5.  writes `lang` to the manifest when the recording is saved (section 7), and calls `LanguagePair.remember(lang)`;
6.  handles the held model on `Dispatchers.IO` (section 5), checks the recording was not cancelled meanwhile, then calls `process()`.

When the start route has no `pairLanguage`, the end of the recording is today's, byte for byte.

**Retry** compares the route it is retrying (`selected`) with a fresh route capture, `capture(c, selected.pairLanguage)` (or `overrideRoute(override, selected.pairLanguage)` in a Transcribe again session), with a fresh run and no gate, exactly as today compares; it then processes the stored, already gated `selected`. When only an API key was replaced (same service, address and model), or only the model changed on the same connection and key after the service refused the old one, Retry instead copies the new key or model from the fresh capture into the stored route, gates it again and processes that. Each Retry starts the flow of the stored route at its first step again. The language travels with the route, so Retry after a recovery or after Transcribe again uses the right one. A recording whose audio was kept because no phone model covered its language refuses Retry as for any changed setting; after the download it is transcribed from Recordings, using the stored language.

**Transcribe again** with a chosen route (`override.speech` set) is unchanged and never uses the pair language. Without a chosen route, and only when the pair is active, it captures with the recording's stored language; otherwise it is today's.

### 4. When no phone model covers the language

*   The refusing step is a phone `RouteStep` named "This phone" with model `""`, engine caps `network = NONE`, whose engine returns `FailureKind.NO_LANGUAGE_MODEL` with `Delivery.NOT_SENT` without doing anything. No usage row is written: the usage figures builder returns null for this failure kind, as it does for an address refusal today.
*   It ranks 0, below every other failure, so if any other step also failed, that step's message wins; if it is the only failure, its message shows.
*   Later steps the user added to the flow still run, as ADR-002 section 3 defines.
*   If no step ran and at least one phone step was skipped with `model_language`, the result is mapped to `NO_LANGUAGE_MODEL`, ahead of the Phone only and cloud off notes, not the generic "Speech settings need attention".
*   **The message**, built where the failure is turned into the error state (in `process()`), from string resources with `TranscriptionLanguages.displayName(selected.pairLanguage)` in the phone's locale: "No speech model for {language} is downloaded" when `pick` finds no installed model for the language, else "Your phone step's model does not cover {language}. Change it in the speech flow." `Problems.speech(NO_LANGUAGE_MODEL)` returns the generic "No speech model for this language is downloaded." for callers with no language.
*   The floating mic classifies it as a configuration problem with the English sentence "No speech model for this language. Download one in Models.", whose action opens the Models screen; History labels the failure "No speech model for this language" and the skip "Model does not cover this language" (English literals, like the labels next to them). Flow notices map it to "unavailable", like a missing model today.

### 5. Loading the model early, and flips

*   **The key.** `RecognizerKey.of` stores the language only when `LocalTranscriber.multilingualWhisper` is true for the model (looked up with `ModelDownloader.find(archive)`, because the key holds the archive name); for every other model the language part is empty, because their recognizer config already ignores it. A flip between two languages served by the same non-Whisper model keeps the loaded recognizer.
*   **The preload** starts at start for the start route's model, as today. A flip does nothing to it.
*   **When the recording ends,** on `Dispatchers.IO`: the final key is `RecognizerKey.of(c, SpeechPreload.phoneModel(final, PhoneOnly.isOn()), lang)`. If that model is not null (the first eligible step is a real phone model, not the refusing step), the controller calls `held.get(finalKey)`; that existing method waits for a load still running and, when the key differs, closes the held model before it returns. If the first eligible step is not This phone, it calls `held.awaitLoaded()` then `held.closeNow()`. Either way the next model loads only after the old one has finished loading and closing. The asynchronous release in `process()` is not used for a recording whose language changed.
*   **The status.** Only when the final first eligible step is a phone model and the held key (exposed by a new `TakeRecognizer.heldKey` accessor) differed from the final key, `process()` sets `StudioState.loadingLanguage` from its first update until the first part returns. The recorder shows "Loading the {language} model"; the keyboard maps it in `KeyboardPanel.mapCore` to a new `StatusId`; the floating mic's `OverlayPill` shows the same text.
*   **The polishing warm-up** is unchanged.

### 6. The recording's language in later steps

*   The final route's `languages = {lang}`. Polishing, the title and the note read it as they already do.
*   **One order** where the language is chosen for polishing and for the note's requested language: the first step's non-`auto` language (today's source, D7), then `pairLanguage`, then today's rule.
*   When the pair is active, the one title path that falls from the detected language straight to "auto" (`HistoryScreen`) uses the requested language before "auto". Otherwise it is unchanged. Tidy's language is not changed.
*   Server and cloud steps receive the route's languages as today; a step's own fixed language wins (D7).
*   No change to the Deepgram engine and no change to Insights.

### 7. The language stored with the recording

*   `VoiceRecording` gains an optional `language` field in its manifest JSON (D1). Old manifests without it still parse.
*   The language is written twice, both through a new locked store method `setLanguage(id, code)` that reads, changes and writes the record under the same lock the capture thread's audio writes use, so neither overwrites the other. It runs on `Dispatchers.IO`. The first write follows a successful capture start, when the recording is kept (`policy.enabled`); the second follows the end of the recording. Private and history-off recordings write nothing. Write failures are ignored.
*   `VoiceManifest.validate` accepts a blank `language` or one in `TranscriptionLanguages.CODES`; that one check covers archive import and manifests returned by the paired server.
*   **Server sync leaves the field out in v1.** `VoiceServerClient.sync` strips `language` before sending. A recording restored from the server recovers with today's behaviour.
*   **Recover:** when the pair is not active, today's behaviour; otherwise the stored language, else today's behaviour.
*   **Backup object** `language_pair` = `{ "on": true|false, "first": "<code>" }`, written when `language_pair_first` exists. On read it must be an object with exactly those two keys, `on` a boolean and `first` a code in `CODES`; otherwise it is dropped, `BackupSnapshot.languagePairDropped` is set, and the restore says "Two-language setting skipped (not valid)", as an invalid `polishing` object is reported today. Built by `BackupArchive.languagePair(prefs)` and held as `BackupSnapshot.languagePair: LanguagePairBackup?`; `applySettings` gains a `languagePair` parameter and writes it in the same `commit()` as the settings, only when preferences are being restored. The play flavor's Google backup carries the same object.

### 8. Screens

*   **The toggle.** One shared composable, `LanguageToggle`, on the recorder and the voice keyboard, shown only when the pair is on: both language names (never codes), the selected side filled (`takeLanguage` while recording, else `nextLanguage ?: last`), no globe icon, a 48dp target, TalkBack text "I'm speaking {language}". Disabled while the phone is locked (the same `keyguardLocked` condition the Phone only pill uses) and during PROCESSING.
*   **When the toggle is off for the user.** Owner rule: the toggle is disabled, and its marker cannot be tapped, in password fields and in fields that asked for no microphone (`field.password || field.noMic`), while the phone is locked, and while a recording is processing. The marker opens the app, so it is also not tappable during a recording, and the keyboard session rechecks all of this live on every tap, not only from the last drawn panel.
*   **Incognito fields.** The toggle keeps working in an incognito field, because choosing the language of a private take is useful. A language chosen for the next recording while an incognito field is open is dropped when that field closes, so the choice never carries over to a normal field and never reaches `LanguagePair.remember` (a private take already leaves no trace of its language).
*   **A flip during a hold** sets the next recording, so the toggle shows one extra line under it, "Next recording: {language}", until the take ends.
*   **The marker.** A side with no model shows "not downloaded". Tapping it opens the Models screen filtered to that language (a new filter value that shows only models whose language list contains the code): in the app through the route `models?language={language}` with a `navArgument`, from the keyboard through an intent to the app with the extra `language`, which `MainActivity` accepts only when it is in `TranscriptionLanguages.CODES` (no download inside the keyboard). During a keyboard recording the marker is shown but not tappable, so it cannot end the recording.
*   **The first flip during a recording** shows one line on the recorder and the keyboard: "The whole recording will be read as {language}, including what you already said."
*   **The badge** ("this recording goes to") uses `firstRunnable(c, language)`, which applies the step language filters and the language rule, and recomputes when the shown language changes.
*   **Floating mic.** A small read-only label with `takeLanguage` while recording, else `nextLanguage ?: last` (D6). Criterion, checked in P4 and recorded in the P4 PR description: the label comes from controller state only, with no new accessibility event types, node reads or actions. If that does not hold, `AccessibilityDisclosure.VERSION` is bumped (users agree again) and the Play accessibility declaration is updated (AGENTS.md invariant 7).
*   **Dictation languages dialog.** With the flag on, it adds a "Show a language toggle" switch (enabled only when exactly two languages are ticked), a choice of which is Language 1, and a link to the Models screen filtered to the missing language. While the switch is on, a third language cannot be ticked; unticking one of the two turns the switch off.
*   **First-run setup.** With the flag on, one collapsed optional row "I dictate in two languages" on every setup route (D5). Language 1 defaults to the phone language. Opening it shows two pickers (the same language twice is refused), the combined download size, and Download; Skip is the most visible choice. Language 2 is not added to the pending downloads; it is stored as "queued after Language 1" (pref `speech_download_queued`, holding both archive names), and the download code starts it when Language 1 finishes, including after a restart, when `resumePending` resumes Language 1 only.
*   **Models screen.** With the flag on, deleting a model that `pick` gives for a pair language asks first.
*   **Home.** With the pair on, "ready" means both pair languages have a route that can run (`firstRunnable(c, language)` for each); the model shown is the one for the last used language.

### 9. Switching it off (`BilingualFlags`)

One flag, `BilingualFlags.feature`. Its default is `BuildConfig.DEBUG` until PR R sets it to true for release, so debug builds used for the phone check have it on and release builds have it off. Unit tests set it explicitly. With it off, `LanguagePair.state` is null, the toggle, the dialog switch, the setup row and the Models delete question are hidden, every route capture is today's `capture(c)`, and stored pair values and stored recording languages are left alone.

### 10. What is recorded for diagnosis

*   The skip reason `model_language` and the failure `NO_LANGUAGE_MODEL`, with History labels.
*   Diagnostics adds two lines from its closed word set, `PAIR_L1_MODEL: yes|no` and `PAIR_L2_MODEL: yes|no` (whether `pick` finds a model for each pair language), with no language codes or model names, so its privacy allowlist is unchanged.
*   The existing "Loaded model" log line in `LocalTranscriber.create` already marks every cold load; a same-model flip produces no new line, which is how the phone check confirms it.

### Security and privacy

*   **Where audio goes.** A flip can change the first eligible step when a flow step has a language filter. Every route passes through `gate` (private recordings) and capture (Phone only, cloud off). P1, P2 and P4 get an independent security review covering this, the manifest field and its validation.
*   **Stored data.** The pair settings, the `language_pair` backup object (local and Google backup) and the manifest's language field. `PRIVACY.md` and the regenerated `docs/privacy.html` describe them in P1.
*   **Sent data.** Unchanged in v1: the language is not sent to the paired server, and server and cloud steps receive the route's languages as they do today.

## Risks and Mitigations

| Risk | Mitigation |
|---|---|
| The wrong phone model runs for a language | `pick` rule D10 used in every route capture with a pair language; a mutation check for `routeStep`, the Phone only fallback and the last resort |
| A flip moves audio to a step a private recording must skip | `gate` applied to every route; CUJ 7 test; security review |
| Two speech models in memory | `get(finalKey)` or `awaitLoaded` then `closeNow` before the next load; test with the preload still loading |
| Recovery in the wrong language | Language written at start and at the end under the store lock; validated on import |
| Whisper told the wrong language writes wrong text | Q2 answered before P2; item 30 fallback |
| Older apps reject a new backup | Pair kept out of `preferences`; own object; a test that a backup written now passes validation with the 0.20 `settingNames` set |
| Behaviour changes with the flag off | Every new routing path keyed on a non-null pair language; flag-off tests; the two exceptions named in G9 |
| **Accepted limit:** the user forgets to flip | The language shows on the result; Transcribe again picks another |
| **Accepted limit:** a crash after a flip recovers in the start language | Transcribe again picks another |

## Alternatives Considered

### Alternative A: Split the recording at each flip and decode each part with its own model

*   **Pros**: a user who switches language partway through gets each part decoded by the right model.
*   **Cons**: a tap rarely lands at a pause, so a cut can split a word; two models load and decode one after the other; Retry and recovery would store every cut point; polishing would get one note in two languages; server and cloud steps receive the whole recording, so the split helps only on the phone.
*   **Reason for Rejection**: the cut points and double load cost more than they give when recordings are in one language each. Rejected by author, 2026-11-19.

### Alternative B: Fix the language when recording starts and lock the toggle while recording

*   **Pros**: the route is fixed in one place, as today.
*   **Cons**: a user who starts in the wrong language must cancel and lose what they said.
*   **Reason for Rejection**: it removes the only way to correct a wrong start without losing audio. Rejected by author, 2026-11-19.

### Alternative C: Handle mixed-language sentences

*   **Pros**: covers people who switch within one sentence.
*   **Cons**: no on-phone model in the catalog does this well.
*   **Reason for Rejection**: it would promise something no available model delivers. Rejected by author.

### Alternative D: Detect the language automatically for each recording

*   **Pros**: no toggle to remember.
*   **Cons**: needs another model, adds delay before decoding, and can guess wrong with no easy fix.
*   **Reason for Rejection**: extra model, delay and wrong guesses for a choice the user can make in one tap. Rejected by author for now.

### Alternative E: Preload the new model once a flip has settled

*   **Pros**: CUJ 3 (correcting a wrong start) avoids a cold load after the recording ends.
*   **Cons**: it needs a wait for the old model's close (the end-of-recording load does not run on the preload thread), a new holder per settled flip, a delay timer, a privacy check per flip and cancel handling, all for a correction path whose cost equals today's cold load.
*   **Reason for Rejection**: deferred to Future Improvements until phone testing shows the cold load hurts.

### Alternative F: A saved map from language to model

*   **Pros**: the user chooses exactly which model serves each language.
*   **Cons**: a second record that goes stale when models are added or removed.
*   **Reason for Rejection**: the D10 rule over the catalog's language lists gives the same result without a record to keep in step. Rejected 2026-11-15.

### Alternative G: Two phone steps in the speech flow, one limited to each language

*   **Pros**: reuses the flow's language filter.
*   **Cons**: phone steps are not kept in routing backups; a flow like [phone English, cloud, phone Tamil] sends Tamil audio to the cloud first; every recording writes a "skipped" row.
*   **Reason for Rejection**: it can send audio to the cloud before the right phone model. Rejected 2026-11-15.

### Alternative H: A separate ordered pair setting next to `transcription_languages`

*   **Pros**: order and languages in one value.
*   **Cons**: two records of the user's languages; a new key in `preferences` makes apps 0.18 to 0.20 reject the backup.
*   **Reason for Rejection**: breaks older restores and duplicates state. Rejected in review, 2026-11-19.

### Alternative I: Download a language's model the first time it is picked

*   **Pros**: nothing downloads until needed.
*   **Cons**: the download would start when a recording ends, often right after a flip.
*   **Reason for Rejection**: it fails at the worst moment (D4).

### Alternative J: Other model pick rules

*   **Most specialised first, always.** Picks Parakeet 110M (17.8% English word errors) over an active 0.6B (7.5%), and 110M is the recommended first download, so this is the normal case. Rejected after review in favour of D10.
*   **A ranked list per language.** Best measured model per language, but the ranks are data that goes stale as models change. Rejected.

### Alternative K: Capture a fresh route at the end of every recording

*   **Pros**: one code path whatever the language.
*   **Cons**: it changes behaviour with the pair off (a fresh capture where today there is none), writes setup rows twice, and needs the private gate re-applied (revision 2 missed this).
*   **Reason for Rejection**: capture again only when the language changed; otherwise keep today's path (revision 3).

--------------------------------------------------------------------------------

## Non-Functional Requirements

*   **Security and privacy**: see "Security and privacy" above; independent review of P1, P2 and P4.
*   **Performance**: a flip that keeps the model adds no load. A flip that changes the model adds one cold load after the recording ends, the same as today's load without a preload.
*   **Storage**: two models can be up to about 1.7 GB; the combined size is shown before download.
*   **Rollout and rollback**: one flag (section 9). All stored changes are additive; a downgrade ignores the new prefs, the backup object and the manifest field.

## Future Improvements

*   Preload the new model once a flip has settled (Alternative E).
*   "Polish as {other language}" on the result.
*   A tap control on the floating mic. DONE 2026-11-23 (owner: the floating mic label can be tapped to flip). While recording, a tap on the name in the HUD flips the take's language; on the idle bubble only the chip corner, clear of the bubble centre (so a tap to start dictation can never flip), flips, and screen readers get "Switch to {language}" as an action on the bubble. A tap on the HUD name or the chip calls the same `setLanguage` and `LanguageToggleRules.toggle` as the keyboard, so it is disabled while the phone is locked, during processing, in a meeting, and on a recording another surface owns. The first flip of a take shows the same notice. It only changes our own overlay view and app state: no new accessibility read or action on other apps.
*   Changing Whisper's language without a reload (Q3).
*   Sending the recording's language to the paired server.

--------------------------------------------------------------------------------

## Detailed Implementation Plan

Paths are relative to the repository root. `S` is `app/src/main/kotlin/dev/sudharsana/babbleflow`, `T` is `app/src/test/kotlin/dev/sudharsana/babbleflow`, `TO` is `app/src/testOss/kotlin/dev/sudharsana/babbleflow`, `TP` is `app/src/testPlay/kotlin/dev/sudharsana/babbleflow`, `P` is `app/src/play/kotlin/dev/sudharsana/babbleflow`. Seven PRs: F (independent, before P1), then D, P1, P2, P3, P4 and R in that order. Each passes the full gate in AGENTS.md ("Build and test") before it is pushed. CHANGELOG lines are added only in PR F and PR R, because nothing else is visible with the flag off.

### PR F: Tamil-only server prompt fix

#### 1. `S/TranscriberClient.kt` (Modify)
*   **Proposed Changes**: `languageHint(languages)`: when the set is exactly `{ta}`, return today's Tamil prompt with the words "English and " and ", hello" removed (so it no longer tells the server the speaker mixes in English). Every other set returns exactly what it returns today: `{en, ta}` and any other set containing `ta` keep today's prompt; one code other than `ta` returns null; two or more codes without `ta` keep today's "The speaker uses these languages: …" text, in English names, in `TranscriptionLanguages.ordered` order. This affects every user whose only dictation language is Tamil, outside the flag, and needs a CHANGELOG line.

#### 2. `T/TranscriberClientTest.kt` (Modify)
*   **Proposed Changes**: exact expected text for `{}`, `{ta}`, `{es}`, `{en, ta}`, `{ta, hi}`, `{en, es}`, `{en, es, fr}`.

### PR D: design and decision records (docs only)

#### 3. `docs/designs/language-toggle.md` (Modify; it is added before PR D as part of this review)
*   **Proposed Changes**: final text after approval.

#### 4. `docs/adr/0012-language-at-the-end-of-the-recording.md` (Create)
*   **Proposed Changes**: records capture with a pair language at start, at the end of the recording only when the language changed, in Retry and in recover; the `gate` helper on every route; the stored pair; the manifest field; the `NO_LANGUAGE_MODEL` failure. Links this design.

#### 5. `docs/adr/0001-voice-keyboard.md`, `docs/adr/0002-speech-flow.md` (Modify)
*   **Proposed Changes**: dated amendment notes. ADR-001: the panel gains a language toggle that can be tapped while recording. ADR-002 section 3: a route can be captured again for the recording's language when it ends; a phone step with no model of its own uses `pick`; the new failure kind and skip reason.

#### 6. `docs/designs/onphone-speed.md` (Modify)
*   **Proposed Changes**: amendment note: the preload key ignores the language except for multilingual Whisper; when the language changed, the held recognizer is closed (after any running load) before the next load. For slice 4: pieces decoded while talking are keyed by `RecognizerKey`, and the end of the recording drops pieces whose key differs from the final route.

#### 7. `docs/HANDOFF.md` (Modify)
*   **Proposed Changes**: the feature, its PR order, Q2 to Q4.

### PR P1: pair, model rule, end-of-recording path, stored language (flag off in release)

#### 8. `S/BilingualFlags.kt` (Create)
*   **Proposed Changes**: `internal object BilingualFlags { @Volatile var feature: Boolean = BuildConfig.DEBUG }`.

#### 9. `S/LanguagePair.kt` (Create)
*   **Proposed Changes**: `data class PairState(first, second, last)`; `install(c)` registers a preference listener held in a field and fills `state: StateFlow<PairState?>` per section 1; `current(c)`; `setPair(c, first, second)`; `setOn(c, on)`; `setFirst(c, code)`; `remember(c, code)`; the three pref key constants.

#### 10. `S/BabbleFlowApplication.kt`, `S/PhoneOnlyInitializer.kt` (Modify)
*   **Proposed Changes**: call `LanguagePair.install(c)` next to `PhoneOnly.install`.

#### 11. `S/ModelForLanguage.kt` (Create), `S/ModelsScreen.kt` (Modify)
*   **Proposed Changes**: `pick(language, installed, active)`; `toDownload(c, language)` = null when `pick(language, installed(c), active)` is not null, else `pick(language, MODEL_CATALOG, active)`; `installed(c)`. Move `fitsLanguages` and `missingLanguages` from `ModelsScreen.kt` into this file; `ModelsScreen.kt` imports them.

#### 12. `S/TakeRecognizer.kt` (Modify)
*   **Proposed Changes**: `RecognizerKey.of` looks the model up with `ModelDownloader.find(archive)` and stores `""` as the language unless `LocalTranscriber.multilingualWhisper(model.architecture, model)` is true. `TakeRecognizer.heldKey: RecognizerKey?` accessor.

#### 13. `S/StudioTranscription.kt` (Modify)
*   **Proposed Changes**: `StudioRoute` gains `pairLanguage: String? = null` and, only if item 30 is built, `flipped: Boolean = false`. The route capture overloads become exactly two: `capture(c: Context, language: String? = null, run: FlowRun? = null)` and `capture(c: Context, override: RouteOverride, language: String? = null, run: FlowRun? = null)` (non-null `override`; callers pass `language` and `run` by name). With no `run`, each builds `FlowRun(prefs.getLong("history_epoch", 0))` as today. A non-null language sets `languages` and `pairLanguage` and is passed to `SpeechFlows.effective(c, language)` and `resolve`. An override with `speech` set ignores the language. `FlowRun.discardingSetup()` builds a run whose setup records are dropped, for the end-of-recording route capture.

#### 14. `S/SpeechFlow.kt` (Modify)
*   **Proposed Changes**:
    *   `resolve(c, flow, run, language: String? = null)` and `routeStep(c, step, connections, language)`: a phone step with a blank model and a language uses `pick`; when `pick` returns null it builds the refusing step (item 15); a phone step with its own model keeps it.
    *   `effective(c, language)`, `phoneOnlyFlow(c, flow, language)` and the last resort (`phoneModelAvailable(c, language)`) use `pick` when a language is given; with null they are today's.
    *   `firstRunnable(c, language)` and `stepCanRun(..., language)`: apply the step language filters and `model_language` for the given language.
    *   A test seam `SpeechFlows.nativeAvailable: () -> Boolean`, defaulting to `LocalTranscriber.nativeEngineAvailable`, read in both places that check it today (`phoneModelAvailable` and `routeStep`).
    *   With a language, `phoneOnlyFlow` leaves a step's model blank instead of writing its fallback model, per section 2.

#### 15. `S/SpeechEngine.kt`, `S/FlowExecutor.kt`, `S/Problems.kt`, `S/OverlayErrors.kt`, `S/HistoryScreen.kt`, `S/FlowNotice.kt` (Modify)
*   **Proposed Changes**: `FailureKind.NO_LANGUAGE_MODEL`; `NoLanguageModelEngine` and the refusing `RouteStep` values in section 4; rank 0 in `FlowExecutor`'s failure ranking; the usage figures builder (`SpeechUsage.kt`) returns null for it; `StepFilters.skip` reason `model_language`, active only when `route.pairLanguage` is not null; when no step ran and at least one phone step was skipped with `model_language`, the result is `NO_LANGUAGE_MODEL`, ahead of the Phone only and cloud off notes; `Problems.speech(NO_LANGUAGE_MODEL)` returns the generic sentence in section 4; `OverlayErrors` gives it its own class entry, English sentence and a Models action; `HistoryScreen` `failureLabel` and `skipLabel` English entries; `FlowNotice.reasonOf` maps it to UNAVAILABLE. Files: also `S/SpeechUsage.kt`.

#### 16. `S/VoiceRecordings.kt`, `S/VoiceArchive.kt`, `S/VoiceServerClient.kt` (Modify)
*   **Proposed Changes**: `VoiceRecording.language: String = ""`, written only when not blank, read with `optString`; `@Synchronized fun setLanguage(id, code)` on the store, using the same lock as `append`; `VoiceManifest.validate` accepts blank or a code in `CODES`; `VoiceServerClient.sync` removes `language` from the JSON it sends.

#### 17. `S/StudioViewModel.kt` (Modify)
*   **Proposed Changes**:
    *   The existing seams `routeProvider: () -> StudioRoute` and `overrideRoute: (RouteOverride) -> StudioRoute` keep their types, so existing tests are untouched. Two new seams with defaults are added beside them and used only on the language paths: `languageRoute: (language: String, run: FlowRun?) -> StudioRoute` (default: route capture with that language and run) and `languageOverrideRoute: (RouteOverride, String) -> StudioRoute`. The `StudioViewModel` constructor gains the same two defaulted parameters.
    *   `gate(route, privateTake)` extracted from `start()`; called as `gate(route, privateTake)` at start and `gate(route, startRoute.privateTake)` at the end of the recording, exactly as in section 3.
    *   `StudioState` gains `nextLanguage`, `takeLanguage`, `startLanguage`, `flipNoticeShown`, `loadingLanguage`, `pair`; one construction helper used at all eight sites carries `pair`, and `nextLanguage` except at start; the controller collects `LanguagePair.state` and clears `nextLanguage` when the pair no longer holds it.
    *   `setLanguage(code, forNext)` per section 3; the `StudioViewModel` wrapper exposes it; the first flip in RECORDING sets `flipNoticeShown`.
    *   Start: per section 3; the manifest write runs on IO after recording start succeeds, only when the recording is saved.
    *   End of recording: steps 1 to 6 of section 3, in that order, after the discard and no-speech branches; the held-model handling with `ticket == generation` checked after the wait; `loadingLanguage` per section 5. When the start route has no `pairLanguage`, unchanged.
    *   `retry()`: per section 3, reading `selected.pairLanguage`.
    *   `recover()`: per section 7.
    *   The `process()` catch builds the two messages in section 4 with `context.getString(...)` and `TranscriptionLanguages.displayName(selected.pairLanguage)`.
    *   Polishing language and the note's requested language use the order in section 6.

#### 18. `S/HistoryScreen.kt` (Modify)
*   **Proposed Changes**: when the pair is active, the title language falls back to the requested language before "auto".

#### 19. `S/BackupArchive.kt`, `S/BackupViewModel.kt`, `P/GoogleBackupRuntime.kt`, `P/GoogleRestore.kt`, `P/GoogleCloudBackup.kt` (Modify)
*   **Proposed Changes**: `LanguagePairBackup(on: Boolean, first: String)`; `BackupArchive.languagePair(prefs)` builder called where backups are written (`BackupViewModel`, `GoogleBackupRuntime`); `BackupSnapshot.languagePair` and `languagePairDropped`; read rules per section 7; `applySettings(..., languagePair)` called by `BackupViewModel` and `GoogleRestore`; the dropped message in `BackupViewModel` and `GoogleCloudBackup`, and a field on the Google restore summary. `settingNames` unchanged.

#### 20. `S/Diagnostics.kt` (Modify)
*   **Proposed Changes**: `SKIP_CODES` gains `model_language`; the two `PAIR_L1_MODEL` and `PAIR_L2_MODEL` lines per section 10. (The failure name needs no change; it comes from `FailureKind.values()`.)

#### 21. `app/src/main/res/values/strings.xml` and the 8 locale files (Modify)
*   **Proposed Changes**: `speech_no_language_model` ("No speech model for %1$s is downloaded"), `speech_step_model_language` ("Your phone step's model does not cover %1$s. Change it in the speech flow."), `speech_loading_language_model` ("Loading the %1$s model"). The History labels and floating mic sentence stay English literals like their neighbours.

#### 22. `PRIVACY.md`, `docs/privacy.html` (Modify)
*   **Proposed Changes**: the pair settings, the `language_pair` backup object (local and Google), and the recording's stored language (not sent to the paired server). Regenerate the HTML with `scripts/render_privacy.py`.

#### 23. Tests for P1
*   `T/ModelForLanguageTest.kt` (Create): the four D10 examples (expected model named in each); null when none lists the language; `toDownload` is null when an installed non-active model serves the language.
*   `T/LanguagePairTest.kt` (Create): `state` is null for flag off, switch off, a set of one or three codes, or a code not in `CODES`; order fallback; `last` fallback; a write by another writer (the dialog's prefs, a restore) updates `state`.
*   `T/RouteCaptureLanguageTest.kt` (Create; sets `SpeechFlows.nativeAvailable = { true }` and writes each fixture model's expected files under the app's model folder so `ModelDownloader.isInstalled` is true): capture with null equals today's capture field by field; a missing model gives the refusing step, not a throw; `[cloud, phone]` captured for a language whose model exists keeps the phone step; the last resort is added for a language whose model exists; Phone only, English start, Tamil capture with IndicConformer installed picks IndicConformer; a step with its own non-matching model is skipped with `model_language` only when `pairLanguage` is set; the four section 2 rules for a phone step, each with its expected outcome; mutation checks: removing the language test in `routeStep`, in the Phone only fallback, or in the last resort each makes the Tamil-with-English-only case pick the English model and fail.
*   `T/StudioLanguageTest.kt` (Create, Robolectric): an idle flip is used by start; `setLanguage` in each phase, including `forNext` during RECORDING; each ending freezes the language; Cancel leaves last used; same language at the end keeps today's path (no second capture); a private recording with a flip never reaches a "skip for private takes" step, never polishes in the cloud and writes no history (CUJ 7); Phone only turned on during a recording with a flip gives a phone-only final route; Phone only turned on during a recording without a flip, Tamil with IndicConformer installed, picks IndicConformer, and with only English installed gives the refusing step; the end-of-recording route capture writes setup rows once; a route capture failure at the end gives ERROR with `NOT_CONFIGURED`, the audio kept and Retry offered; a discarded or silent recording writes no language and does not change last used; recover with a stored language, failure, then Retry goes ahead in that language; a capture failure at the end keeps the recording with the setup message; manifest writes happen only when kept; a same-model flip keeps the recognizer; a model-changing flip while the preload is still loading waits for the load and the close before the next load starts; Retry after a flip goes ahead; Retry after the toggle moves still uses the frozen language; recover uses the stored language; `NO_LANGUAGE_MODEL` keeps the audio and shows the exact message; no step ran and a phone step was skipped with `model_language` shows the step-model message when another model covers the language, and the download message when none does, including the mixed case where a cloud step was skipped as private; Transcribe again with no chosen route uses the stored language only when the pair is active; the pair turned off after a flip makes start give today's route; a pair change while idle clears an invalid `nextLanguage`.
*   `T/TakeRecognizerTest.kt` (Modify; Robolectric context for `RecognizerKey.of`): the key ignores the language for a non-Whisper model and keeps it for multilingual Whisper.
*   `T/VoiceRecordingsTest.kt` (Modify): manifest round trip with and without `language`; `setLanguage` concurrent with `append` loses neither.
*   `T/VoiceManifestLanguageTest.kt` (Create): `validate` accepts an old manifest (blank) and a known code, refuses an unknown code.
*   `TO/VoiceServerClientTest.kt` (Modify): sync never sends `language`.
*   `T/BackupPairTest.kt` (Create): round trip of `language_pair`; a backup without it restores; an invalid object is dropped, `languagePairDropped` set and the message shown; the pair prefs never appear in `preferences`; a backup written now passes `BackupArchive.validate` with the 0.20 `settingNames` set; not applied when preferences are not restored.
*   `TP/GoogleRestoreTest.kt` (Modify): the object round trips through the Google backup and restore path.
*   `T/OverlayErrorsTest.kt`, `T/ProblemsTest.kt`, `T/DiagnosticsTest.kt` (Modify): the new kind's class, sentence and Models action; `Problems.speech(NO_LANGUAGE_MODEL)` text; the new skip code and the two pair lines; a usage sink receives nothing for the refusing step.
*   `T/NoteTitleLanguageTest.kt` (Create): the `HistoryScreen` title fallback with and without an active pair; the section 6 order at both read sites.
*   Existing tests are not modified for the seams: `routeProvider` and `overrideRoute` keep their types.

### PR P2: the toggle on the recorder and the voice keyboard

#### 24. `S/LanguageToggle.kt` (Create)
*   **Proposed Changes**: the composable in section 8, with the marker behaviour.

#### 25. `S/StudioScreen.kt`, `S/Routes.kt`, `S/BabbleFlowApp.kt`, `S/MainActivity.kt`, `S/ModelsScreen.kt` (Modify)
*   **Proposed Changes**: the toggle above the record control; the first-flip notice; the badge from `firstRunnable(c, language)`, recomputed when the shown language changes; the loading status; the result shows `takeLanguage`. The `models?language={language}` route with its `navArgument` in `BabbleFlowApp.kt`, matched by the `Routes` helpers; the `language` intent extra handled by `MainActivity` and checked against `CODES`; `ModelsScreen` takes the initial language filter value per section 8; the first-flip notice from `flipNoticeShown`; `loadingLanguage` shown. New text uses string resources.

#### 26. `S/VoiceKeyboardPanel.kt`, `S/VoiceKeyboardService.kt`, `S/VoiceKeyboardSession.kt`, `S/VoiceKeyboardPolicy.kt` (Modify)
*   **Proposed Changes**: `LanguageToggle` replaces `LanguageChip` only when the pair is on (the chip stays as today otherwise), driven from controller state; locked with the same `keyguardLocked` condition as the Phone only pill; `setLanguage(code, forNext = MicGesture hold active)`; the marker sends the intent and is not tappable during a recording; a new `StatusId.LOADING_LANGUAGE_MODEL` mapped from `StudioState.loadingLanguage` in `KeyboardPanel.mapCore`; the first-flip notice from `flipNoticeShown`.

#### 27. `S/SpeechPreview.kt` (Modify)
*   **Proposed Changes**: `read(c, language)` using `firstRunnable(c, language)`; the Studio and keyboard previews are keyed on the shown language, not only the session id.

#### 28. `app/src/main/res/values/strings.xml` and the 8 locale files (Modify)
*   **Proposed Changes**: toggle labels, TalkBack text, the first-flip notice, "not downloaded", the result language label. No wording about converting words between languages and no language-learning wording (AGENTS.md invariant 4).

#### 29. Tests for P2
*   `T/LanguageToggleTest.kt` (Create): both names; missing-side marker and its route; TalkBack announcement; disabled when locked and in PROCESSING.
*   `T/StudioUiTest.kt` (Modify): the toggle shows while idle when the pair is on and not when off; the notice appears once per recording; the badge changes on a flip.
*   `T/VoiceKeyboardServiceTest.kt`, `T/VoiceKeyboardSessionTest.kt` (Modify): keyboard and recorder show the same selection; a flip during a hold sets the next recording; the chip stays when the pair is off; the marker cannot end a recording.

#### 30. Conditional on Q2: `S/SpeechEngine.kt`, `S/PhoneEngine.kt`, `S/StudioTranscription.kt`, `S/StudioViewModel.kt` (Modify)
*   **Proposed Changes**: Q2 showed wrong text, so this item is built in P2. `StudioRoute.flipped` is set at the end of the recording when the frozen language differs from `startLanguage`; `RoutedSpeech.speak` copies it into `SpeechRequest.flipped`; each `PhoneEngine` step then uses `""` for the key and the load when its own model is multilingual Whisper (so a phone step that runs after a failed server or cloud step is treated the same), and section 5's final key uses `""` too. Crash recovery has no start language (only the final one is stored), so a recovered recording keeps its stored language forced. Test in `T/StudioLanguageTest.kt` and `T/PhoneEngineTest.kt`.

### PR P3: setup, the Dictation languages dialog, Models screen, Home

#### 31. `S/FirstRun.kt`, `S/GuidedSetup.kt`, `S/SetupScreen.kt`, `S/PhoneModelUi.kt`, `S/ModelDownloader.kt` (Modify)
*   **Proposed Changes**: the optional row per section 8, behind the flag; `PhoneMeteredDialog` gains a title parameter, with a speech-model title string; the "Language 2 after Language 1" order per section 8 (pref `speech_download_queued` in `ModelDownloader`, started when Language 1 finishes, including after `resumePending`); test in `T/ModelDownloaderQueueTest.kt` (Create). The existing "Speak another language?" row points to the same choice. New text in these files uses string resources; existing hard-coded strings are not moved in this PR.

#### 32. `S/PreferenceDialogs.kt` (Modify)
*   **Proposed Changes**: the switch, the Language 1 choice and the Models link per section 8, behind the flag, writing through `LanguagePair.setPair`, `setOn` and `setFirst`.

#### 33. `S/HomeScreen.kt` (Modify)
*   **Proposed Changes**: the readiness rule and model name per section 8.

#### 34. `S/ModelsScreen.kt` (Modify)
*   **Proposed Changes**: the delete confirmation per section 8, behind the flag.

#### 35. `app/src/main/res/values/strings.xml` and the 8 locale files (Modify)
*   **Proposed Changes**: the setup row, the dialog switch and choice, the speech download dialog title, the delete question.

#### 36. Tests for P3
*   `T/FirstRunTest.kt`, `T/FirstRunUiTest.kt`, `T/SetupContentTest.kt` (Modify): the row is hidden with the flag off, optional and skippable on every route with it on; Language 1 defaults to the phone language; combined size shown; same language twice refused; the download order.
*   `T/PreferenceDialogsTest.kt` (Create): hidden with the flag off; the switch is enabled only with exactly two languages; a third is refused while on; unticking one turns it off.
*   `T/HomeScreenTest.kt` (Modify, or Create if absent): ready only when both pair languages can run.
*   `T/ModelsScreenTest.kt` (Modify, or Create if absent): the delete question appears only for a model that serves a pair language, only with the flag on.

### PR P4: floating mic label

#### 37. `S/DictationOverlayService.kt`, `S/OverlayPill.kt` (Modify)
*   **Proposed Changes**: the read-only label per section 8, behind the flag; `OverlayPill` shows `loadingLanguage`. The accessibility criterion in section 8 is checked and recorded in the PR description; only if it fails, `S/AccessibilityDisclosure.kt` (Modify, bump `VERSION`) and a `docs/HANDOFF.md` owner step for the Play declaration are added.

#### 38. `T/OverlayPillTest.kt` (Modify, or Create if absent)
*   **Proposed Changes**: the label shows the shown language when the pair is on and nothing when off.

### PR R: turn the feature on

#### 39. `S/BilingualFlags.kt`, `CHANGELOG.md` (Modify)
*   **Proposed Changes**: `feature = true`, in a release PR, only after the owner's phone check passes; the user-facing CHANGELOG lines for the toggle.

### Verification Plan

*   **Build and tests**: the full gate exactly as in AGENTS.md ("Build and test"), plus `python3 -I -m unittest discover -s scripts/tests`.
*   **Mutation checks**: the language test in `routeStep` (`RouteCaptureLanguageTest`) and the wait before the next load (`StudioLanguageTest`) each make a test fail when removed.
*   **Security**: independent review of P1, P2 and P4. Fix every Medium or higher before merge.
*   **Gate**: Q2 answered before P2 merges.
*   **On the phone** (owner, after P4, with a debug build, where the flag defaults to on):
    1.  Set English and Tamil in the Dictation languages dialog and turn the switch on.
    2.  Dictate in English, then flip to Tamil and dictate; each note's breakdown names the right model.
    3.  Flip during a recording; the notice shows and the result is in Tamil.
    4.  Delete the Tamil model; the marker shows; a Tamil recording is kept with the message naming Tamil.
    5.  Flip to English, then transcribe a failed saved Tamil recording from Recordings; it runs as Tamil.
    6.  With Private session on, flip during a recording; no "skip for private takes" step runs.
    7.  Set English and Spanish with Parakeet 0.6B active and flip; `adb logcat` shows no new "Loaded model" line.
    8.  Check the floating mic label follows the toggle.

--------------------------------------------------------------------------------

<!-- Provenance: Indicates initial structural drafting via EGM. -->

*Drafted with EGM*
