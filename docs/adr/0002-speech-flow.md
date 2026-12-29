# ADR-002: Speech flow with automatic switching (user ordered, opt-in by adding)

> **Amendment 2026-11-19 (Proposed, takes effect when ADR-0012 is accepted).** Section 3: a route can be captured again for the recording's language when the recording ends. A phone step with no model of its own uses the pick rule. There is a new failure kind, `NO_LANGUAGE_MODEL`, and a new skip reason, `model_language`. See [ADR-0012](../adr/0012-language-at-the-end-of-the-recording.md) and the [design](../designs/language-toggle.md).

## Status
Amended 2026-12-09 by [ADR-0016](0016-simple-by-default.md) (simple by default): the way chosen on a simple card, a service or this phone, goes first, the other services stay in the flow switched off and none is deleted, and the consent sheet of a service has its own words (section 8 and the Order default). The step number on the consent sheet is the position the step really gets. "Phone and my server only" moves to the Advanced page, and the Flow screen shows its state (sections 8 and 10). That switch gets a writer of its own, the one exception to "one writer" (section 1).

Accepted (2026-10-28), revision 1 (owner requirement: customizable order, seamless, very simple). Scope: speech recognition only. Cleanup and writing routing are unchanged apart from the Phase 0 fix.

Naming: code uses `SpeechFlow` / `FlowStep` and the pref key `speech_flow`; the UI says "Flow". `Routes.kt` already means navigation, so "route" would be ambiguous in code.

---

## Context

### What the code forces
* **One choke point.** Studio, floating mic and voice keyboard all drive the single `StudioController` from `RecordingRuntime`. It captures a `StudioRoute` once at `StudioViewModel.kt:56` and calls `speech.transcribe` per chunk at `StudioViewModel.kt:100`. Switching therefore lives in `StudioRoute.capture` (`StudioTranscription.kt:15`) and the speech processor (`StudioTranscription.kt:38`); the overlay and IME need no routing change.
* **Takes are chunked.** 30 s groups plus 1 s overlap, resampled to 16 kHz (`VoiceRecordings.kt:87`). Chunk text is cached by index and reused by `retry` (`StudioViewModel.kt:99`). Silent chunks never leave the phone (`StudioViewModel.kt:98`).
* **One protocol today.** Speech profiles accept only `transcription` (`ProviderProfiles.kt:40`). `TranscriberClient` is OpenAI multipart with Bearer auth, 10 s connect and 190 s call timeouts (`TranscriberClient.kt:12`), and maps every 429 to "GPU busy" without reading Retry-After (`TranscriberClient.kt:107`).
* **Single selection, mirrored.** `selected_speech_profile` plus `use_local`, mirrored into `server_*` prefs by `activateSpeech` (`ProviderProfiles.kt:140`). Readers: `HomeScreen.kt:99`, `SetupScreen.kt:49`, `SettingsScreen.kt:57`, `StudioScreen.kt:133`, `ProvidersScreen.kt:137`, `connectionUsage` (`ProviderProfiles.kt:91`).
* **History payload is encrypted JSON** (`TranscriptHistory.kt:143`, schema v1, `onUpgrade` throws at :146), so optional `TranscriptEntry` fields need no SQL migration. Insights groups by `provider`/`model` (`Insights.kt:68`).
* **No new dependencies** (`gradle/verification-metadata.xml`, ADR-001 §1); no Room. MockWebServer and Robolectric are already test dependencies (`app/build.gradle.kts:91`).

### Why "no automatic fallback" exists
Shipped with the first public release (`e4e8191`) and stated in `PRIVACY.md:25`, `docs/PROVIDERS.md:3`, `ProvidersScreen.kt:269`, `SettingsScreen.kt:178`, `PreferenceDialogs.kt:128`. It backs the promise that audio leaves the phone only for a service the user chose. A silent fallback would send audio to a party the user did not pick and bill an account they did not expect. Confidence high on that reason; medium that nothing else drove it (history before 0.12.0 is not in this repo).

**The promise survives in a new form:** audio goes only to providers you added to your flow, in your order. Adding a provider to the flow is the opt-in, shown clearly once. Every switch produces a visible one-line notice. PRIVACY.md and the four strings change in the PR that first makes a second step possible.

### Finding: an existing silent fallback in cleanup (Phase 0)
`CleanupRouting.capture` (`AutomaticCleanup.kt:36`): with `cleanup_route=="paired"` and no paired server, it falls through to `selected_cleanup_profile`, which `applyRouting` sets to the writing profile (`ProvidersScreen.kt:171`), or to the first text profile of any kind when that id is blank (`AutomaticCleanup.kt:46`). The screen still reads "Paired GPU server" (`ProvidersScreen.kt:231`). Transcripts can reach a cloud text provider the user never picked for cleanup. Confidence high from reading; not reproduced on a device (line numbers as of 0.13.1, before the Phase 0 fix). Smaller: `StudioAudio.kt:69` stamps `serverUrl` from the mirrored speech prefs, while `VoiceServerClient.kt:78` compares it with the paired server; Phase 2 stops writing the mirror.

### Latency budget (dictation, per 30 s chunk)

| Step | Budget |
|---|---|
| Resolve flow and run filters | under 5 ms (one prefs parse per take, cached ledger read) |
| Skip a cooling, used up or offline step | 0 ms of network |
| Connect timeout, private network step (paired GPU) | 2.5 s |
| Connect timeout, cloud step | 5 s |
| Response deadline after upload, when a later step exists | 8 s plus 0.5 s per audio second (23 s for a full chunk) |
| Single step flow | today's 190 s, unchanged |
| Added delay when the paired server dies | 2.5 s on the first take, then 0 ms for 60 s |
| On-phone last resort | model load; keep the model open for the whole take instead of per chunk (`StudioTranscription.kt:42`) |
| Target | p50 unchanged; routing adds at most 3 s per take at p95 |

---

## Decision

### 1. Data model

```
SpeechFlow(version=1, steps, onEmpty=STOP, cloudAllowed=true)
FlowStep(target = "phone" | profileId, enabled=true, skipInPrivate=false,
         languages: Set<String>? = null, addedAt: Long)     // addedAt is the consent record
```

* **Storage:** one JSON string `speech_flow` in `Prefs.FILE`, like `provider_profiles` (`ProviderProfiles.kt:116`). Small, read once per take.
* **One writer:** `SpeechFlows.save` rejects duplicate targets, a flow with no enabled step, missing or non-speech profiles, and cloud steps without `addedAt`.
* **One exception (amended 2026-12-09, [ADR-0016](0016-simple-by-default.md)).** `SpeechFlows.setCloudAllowed` writes the one field `cloud_allowed` directly and validates no step, in both directions. The reason: a privacy switch must never be blocked by an unrelated step, such as one whose key is missing. It is the only writer of that field. `SpeechFlows.save` writes everything else and carries the stored `cloud_allowed` over, so a save that started before the switch was turned on cannot turn it back off.
* **Migration:** absent key gives `[phone]` when `use_local` is set, else `[selected_speech_profile]`. Existing users see no change until they add a second step.
* **Last resort on the phone:** when a flow has 2 or more steps and an on-phone model is downloaded, "This phone" is appended automatically, labelled "Last resort · never leaves your phone", removable. No consent is needed because audio stays on the device. Single-step flows never get it, so existing users keep today's error and Retry.
* **Compatibility:** until every reader moves to `SpeechFlows.load().primary`, `save` also writes the legacy keys from step 0; then the mirror is removed. `connectionUsage` reports "audio" for any profile in a step. `ProviderProfiles.remove` drops that step; an empty flow becomes `[phone]`, matching `remove` today (`ProviderProfiles.kt:207`).

### 2. Protocol adapters

```kotlin
interface SpeechEngine {
    val caps: EngineCaps   // maxSeconds, maxBytes, vocabulary, forcedLanguage, languages?, network NONE|PRIVATE|CLOUD, minBilledSeconds
    suspend fun transcribe(req: SpeechRequest, deadline: StepDeadline): SpeechOutcome
    suspend fun quota(): QuotaSnapshot? = null   // never called from the dictation path
}
sealed interface SpeechOutcome {
    data class Text(val text: String, val language: String?, val reported: ReportedUsage?)
    data class Failed(val kind: FailureKind, val delivery: Delivery, val retryAfterMs: Long?, val status: Int?, val note: String)
}
enum class Delivery { NOT_SENT, MAYBE_PROCESSED }
```

Chosen by `ProviderProfile.protocol`. Every adapter keeps the existing safeguards: URL checks as in `ServerConfig.kt:15`, `privateHttpOnly()`, no redirects, key in a header only (Gemini uses `x-goog-api-key`, never `?key=`), the 2 MB response cap (`TranscriberClient.kt:115`), and `serverSays` cleaning for any provider text shown.

| Order | Protocol | Covers | Notes |
|---|---|---|---|
| 1 | `transcription` (refactor of `TranscriberClient`) | paired GPU, Groq, OpenRouter, OpenAI | Phase 1, no behaviour change |
| 1 | `phone` (wraps `LocalTranscriber`) | on-phone models | Phase 1 |
| 2 | `elevenlabs` | Scribe: multipart `file` + `model_id`, `xi-api-key` | owner asked; synchronous |
| 3 | `deepgram` | `/v1/listen`, raw WAV, `Token` auth | synchronous, key terms |
| 3 | `sarvam` | Tamil and Tamil mixed with English | if its sync limit is 30 s, 31 s chunks are pre-skipped until chunk size shrinks (research to confirm) |
| 3 | `gemini_audio` | generateContent with audio | a language model can paraphrase or translate; strict verbatim prompt plus a `PostProcessor.looksGenerated` style guard |
| no | AssemblyAI async | upload then poll | adds seconds and keeps the file at the provider until deleted; reconsider only for long recording recovery |

### 3. Executor, switching and classification

`RoutedSpeech : StudioSpeechProcessor` replaces the default `AndroidStudioSpeech` (`StudioViewModel.kt:33`, `:295`). `StudioRoute` carries resolved steps with keys captured at start, as today (`StudioTranscription.kt:20`), plus a per-take `FlowRun` holding the sticky index, trace and ledger handle.

**Per chunk, sticky.** Chunk 1 starts at step 0; later chunks start at the step that last succeeded. Finished chunks are cached, so a switch or Retry never resends one. Retry from the Recorder or the floating mic walks the flow from step 0 again for the parts not yet done, so an earlier step that works now is asked. The next take starts again at step 0 unless it is cooling.

**Filters before any request** (no network, recorded in the trace): step disabled; private take and `skipInPrivate`; cloud step while "Phone and my server only" is on; language filter mismatch; chunk over `maxSeconds`/`maxBytes`; step cooling, used up or key rejected; soft limit would be crossed; no validated network for a network step (`ConnectivityManager`; confirm `ACCESS_NETWORK_STATE` is merged).

| Failure | Signal | Action | Health |
|---|---|---|---|
| Offline or unreachable | DNS, refused, connect timeout, private HTTP refused | NEXT (not sent) | private step: cool 60 s after 1; cloud: after 2 in a row |
| Key rejected | 401/403 without a quota code | NEXT | key rejected until the profile is edited (persisted) |
| Free allowance used up | 402, or 401/429 with a quota code parsed per adapter | NEXT | used up until the allowance resets (persisted) |
| Rate limited | 429 | wait once only if Retry-After is 1.5 s or less and this is the last eligible step; else NEXT | cool until Retry-After or 60 s |
| Too long | 413, or caught by caps | NEXT | none |
| Bad request | 400/422 (model, format, language) | NEXT, flag "Setup problem" | none |
| Server error | 5xx, 408 | NEXT (maybe processed) | cool 30 s after 2 in a row |
| Deadline or bad response | read timeout, parse failure, oversize | NEXT (maybe processed) | as server error |
| Empty text | `NoSpeechRecognized` | STOP (Fine-tune option) | none |
| Cancelled | user | STOP, `call.cancel()` as at `StudioTranscription.kt:55` | none |
| All steps failed | | most informative failure | existing path keeps audio and offers Retry (`StudioViewModel.kt:139`) |

**No double billing or duplicate submission:**
* Never retry the same step within a chunk, except the short Retry-After wait above.
* `MAYBE_PROCESSED` failures are charged to the ledger as "possibly billed"; the trace says "may have been charged".
* Speech clients set `retryOnConnectionFailure(false)`: OkHttp 4 can resend a non one-shot POST after a pooled connection fails (confidence medium; covered by a test).
* `retry()` identity (`StudioViewModel.kt:227`) compares a flow fingerprint (steps, profile JSON, key hash).
* Empty results stop by default: silent chunks are already filtered locally, and resending noise doubles cost and exposure.

**Hedging rejected by default:** it doubles cost and sends every take to two third parties.

### 4. Switching notices

Switching is silent and background; the user sees one line of text at most.

| Event | Notice |
|---|---|
| First take after the top step's free allowance is used | "Switched to Groq · ElevenLabs free minutes used up" |
| First take after the top step returns | "Back on ElevenLabs" |
| Transient switch (offline, rate limit, 5xx) | "Used Groq · My GPU unreachable", at most once per hour per step |
| Key rejected | "Skipped Groq · key rejected. Fix in Flow", plus a dot on the Flow row in Settings |
| All failed | today's error with Retry |

* Studio: an `InlineStatus` line under the result. Floating mic: the existing `PillKind.NOTICE` (`OverlayPill.kt:44`) after delivery. Voice keyboard: one new localised string pair, `flow_switched` and `flow_back`, in all 9 locale sets (ADR-001 §6.3, `check_locales.py`), in the panel status after insertion.
* Shown only when the producing step changes from the previous take. No dialog, sound, vibration or new notification during dictation. Every switch is in the trace.

### 5. Local usage ledger

`babbleflow-usage.db` via `SQLiteOpenHelper` in the style of `TranscriptDatabase`, no Room:
* `usage(profile_id, window_start, audio_ms, billed_ms, maybe_billed_ms, requests, failures, est_cost_micros)`, primary key `(profile_id, window_start)`, 13 months kept.
* `allowance(profile_id, source PRESET|PROVIDER|USER, unit audio_min|requests|credits|usd, amount, window month|day|hour, reset_day, switch_pct=95, price_per_min_micros, min_billed_s)`
* `health(profile_id, state, until, reason)`
* `reported(profile_id, fetched_at, remaining, limit, unit, resets_at)`

**Never holds** transcript text, audio, keys or per-take rows.

**Allowance defaults, highest priority first:** provider usage endpoint (also supplies the reset date); user edit under Fine-tune; preset "typical free allowance" from the research catalogue (`ProviderPreset` gains `free = FreeTier(amount, unit, window, resetRule, minBilledSeconds)`, `dataUse`, `pricePerMinute`, labelled "Typical free allowance · check your plan"); none, for paid or custom providers, which switch only on provider errors. Paired GPU and phone have no allowance.

**Reset:** provider date, else preset rule (for example daily), else the day the step was added. **Switch point:** 95% by default, editable only in Fine-tune. **Soft limit:** skip when `used + billed(chunk) > amount × switch_pct`, where billed = `max(min_billed_s, chunk seconds including overlap)` (Groq's 10 s minimum is a preset value, confidence medium).

**Private takes** add to the aggregate counters (otherwise the soft limit undercounts) but leave no per-take trace. PRIVACY.md sentence (owner decision): "Private sessions skip history, Insights and the dictation trace, and add only their audio seconds to the monthly usage totals."

**Backup and export:** excluded from backups (`BackupArchive.kt:39` allowlist already excludes provider settings). The Flow screen offers a plain text "Share usage summary" like `InsightStats.summary`.

**Extended by [ADR-006](0006-versions-titles-usage.md):** the ledger also keeps per-call rows for 90 days (never for private takes, which add to daily totals only), monthly rollups and balance snapshots, and replaces the "no per-take rows" rule above.

### 6. Provider-reported usage

`quota()` only where available: ElevenLabs `GET /v1/user/subscription`; OpenRouter `GET /api/v1/key`; Groq passively from `x-ratelimit-*` headers on successful responses (no extra request); Deepgram later (needs a project id).

**When:** Flow screen open if older than 1 h; manual refresh; at most once a day on app open over unmetered network. Never from `RoutedSpeech`, the IME or the overlay.

**Reconcile:** remaining = provider remaining minus local billed since `fetched_at`; provider `resets_at` replaces the local reset; a provider "used up" sets health. Restricted keys show "Balance not available with this key".

**Narrowed by [ADR-006](0006-versions-titles-usage.md):** until phase 4, balance checks run only when the user taps "Check balance" on the Usage screen.

### 7. "What happened" trace

`TranscriptEntry` gains `speech_steps` in its encrypted payload: chunk range, profile name, model, outcome (`ok`/`skipped`/`failed`), failure kind, HTTP status, ms, audio ms, maybe billed. Consecutive identical rows merge; cap 64 rows. Never a key, URL query, raw provider body or transcript text. `provider`/`model` become the step that produced the most audio, with a "mixed" marker, so `Insights.kt:68` stays meaningful.

Shown in History detail ("How this was transcribed") and on the Flow screen (last 5, "See all" for 20). Studio and overlay progress add the step name (`StudioViewModel.kt:111`).

### 8. Privacy and consent

* **Adding a provider to the flow is the opt-in, shown once.** Saving a speech provider ends with an "Add to your flow" sheet: title "{Name} joins your flow as step {n}"; one line "When the steps above can't take a dictation, your audio goes to {Name} ({host}). Their terms apply."; a data-use chip ("May use audio to improve their models" for `TRAINS`, "Terms unknown" for custom); the prefilled free allowance; primary "Add to flow", secondary "Save without adding". The tap stores `addedAt`.
* **A service placed first (amended 2026-12-09, [ADR-0016](0016-simple-by-default.md)).** {n} is the position the step really gets. On the simple path the sheet has no step number: title "Use {Name} for dictation?"; one line "When you dictate, your audio goes to {Name} ({host}). Their terms apply." (own server: "When you dictate, your audio goes to {Name} ({host}), your own server."; Gemini: "When you dictate, your audio goes to {Name} ({host}) with your own Google key. Their terms apply."); the data-use chip; primary "Use for dictation", secondary "Not now". A step that will be the first active step from the Flow screen (no step above its place is switched on and not held; amended 2026-12-10, decided on 2026-12-10, the owner delegated the decision) gets the same line under its "joins your flow as step {n}" title, so a step behind only switched off or held steps reads the first line with its real number, while a step behind an active step keeps "When the steps above can't take a dictation", even when that step cannot run right now. Nothing is saved before the primary tap.
* Nothing joins the flow without that tap. Existing profiles appear as "Not in your flow · Add", which opens the same sheet. Changing a step's host shows the sheet again.
* **Private takes follow the flow by default**, matching today (a private session still sends audio to the selection). "Skip in private and incognito fields" is under Fine-tune.
* **"Phone and my server only"** is a visible switch on the Advanced page, with its own setter that changes only that value (amended 2026-12-09, [ADR-0016](0016-simple-by-default.md)); the Flow screen shows its state. It is enforced in `RoutedSpeech`, not only in the UI.
* **Password fields:** unchanged; refused before routing (`DictationOverlayService.kt:1248`, `FieldPolicy`).
* **Tamil:** hints mapped per adapter; the Fine-tune language filter lets Sarvam or ElevenLabs go first only for Tamil takes.
* **New PRIVACY.md wording:** "Audio goes only to the providers in your flow, in the order you set. When one is unavailable or its free allowance is used up, BabbleFlow moves to the next and tells you. There is no fallback to a provider you did not add." The four UI strings change in the same PR.

Trade-off accepted: consent happens once at add time rather than per use. Protections: the sheet names the condition, shows the data-use chip, and every switch shows a notice.

### 9. Cleanup

Stays separate, no chain now. A failed cleanup already keeps the original words (`raw_fallback`), so failure costs polish, not the dictation; a chain would send transcript text to more parties for little gain. The adapter, ledger and add-sheet pattern can be reused later (Phase 7). Phase 0 fixes the silent fallback first.

**Superseded by [ADR-004](0004-connections-and-polishing-flow.md):** the optional cleanup flow (Phase 7) is replaced by a polishing flow with its own steps, models and fallback.

### 10. UI

**Settings and Providers:** the speech row reads "Flow · ElevenLabs, then Groq, then this phone" and opens the Flow screen. Home shows one line: "ElevenLabs · 62% of free minutes left".

**Flow screen, default view (no knobs):**
* "Phone and my server only" state, read only; the switch is on the Advanced page (amended 2026-12-09, [ADR-0016](0016-simple-by-default.md)).
* Ordered step rows: number, name, model; one status word ("Ready", "Paused until Nov 1", "Key rejected", "Unreachable"); a usage bar only when there is an allowance; a switch; Remove in the row menu.
* Reorder by drag handle (Compose pointer gestures, no dependency), with Move up and Move down in the menu for TalkBack. If drag slips, ship the buttons first.
* "Add a provider": the normal add flow ending in the "Add to your flow" sheet.
* "Recent dictations": last 5 traces, one line each.

**Fine-tune (collapsed, per step):** allowance amount and unit, window, reset day, "Switch at %", price per minute, languages, "Skip in private fields", "Check balance with provider". **Whole flow:** "If a provider hears nothing" (Stop or Try next).

**Copy rule:** the default view never says threshold, quota, window or breaker.

### Defaults

| Setting | Default | Where set |
|---|---|---|
| Order | order added, except a choice on a simple card: the chosen service or this phone goes first, and the other services stay switched off (amended 2026-12-09, [ADR-0016](0016-simple-by-default.md)); phone last resort appended for 2+ steps | user |
| Switch point | 95% of free allowance | Fine-tune |
| Free allowance | provider, else preset, else none | auto |
| Reset | provider date, else preset rule, else day added | auto |
| Private takes | follow the flow | Fine-tune |
| Empty result | stop | Fine-tune |
| Transient cooldown | 60 s, or Retry-After | fixed |
| Usage refresh | Flow screen open (older than 1 h), daily on unmetered | fixed |

---

## Alternatives Considered

| Option | Pros | Cons | Latency impact |
|---|---|---|---|
| Single selection (status quo) | simplest; promise unchanged | no free tier stacking; a dead server fails the take | none |
| Switch per take (restart whole take) | simpler trace | resends finished chunks: double billing and exposure | adds a full take |
| Parallel hedging | best tail latency | 2x cost; audio to two providers | lowest p95 |
| Fallback to any configured profile | zero setup | breaks the privacy promise | none |
| Consent dialog per fallback use | strongest consent | breaks "seamless and very simple"; dialogs mid-dictation | user wait |
| Ledger in Room | typed access | new dependencies, KSP, verification churn | none |
| Ledger in SharedPreferences | trivial | JSON read-modify-write, no atomic increments | none |
| Trace in its own table | survives history off | take timing outside history deletion and private rules | none |

## Consequences
* One take can mix providers; casing and punctuation may differ at chunk joins, and `removeSpeechOverlap` (`StudioViewModel.kt:103`) assumes one engine.
* The ledger is an estimate; billing granularity and free tier terms change, presets go stale. Provider endpoints and Fine-tune correct them.
* Shorter deadlines can cut a slow paired GPU cold start; single-step flows keep 190 s.
* Nothing new runs in the IME or overlay except one notice string pair.

## Testing
* **JVM:** migration matrix (`use_local` × selection × missing profile); flow validation; classifier table per adapter from recorded fixtures; soft limit window and time zone maths; health transitions with a fake clock; notice rules (state change only, hourly cap).
* **MockWebServer:** request shape per adapter, no key in URL; redirect refusal; 401, 402, 413, 429 with Retry-After; socket dropped after the body arrives (assert exactly one request reached the server); deadlines.
* **Controller with fake engines:** sticky index; Retry never calls an engine for a cached chunk; cancel stops the flow; `skipInPrivate`; "Phone and my server only" makes zero cloud calls (mutation check: removing the filter must fail the test).
* **Trace serialisation:** grep the JSON for the fixture key, URL query and body.
* **Robolectric:** Flow screen reorder, add sheet required before a step exists, copy strings, locale check for the new keyboard strings.
* **Device:** the user's server out of reach (at most 2.5 s on the first take, 0 afterwards); long take against Groq's rate limit; notice appears once.

## Phased delivery
* **P0** `fix: cleanup never falls back from the paired server to a text profile`
* **P1** `SpeechEngine`, OpenAI-compatible and phone adapters; no behaviour change.
* **P2** `SpeechFlow`, migration, `RoutedSpeech`, trace in History, mirror removed; UI still one step.
* **P3** Flow screen, "Add to your flow" sheet, phone last resort, switch notices (keyboard strings land here), doc copy. First phase where audio can reach a second provider.
* **P4** Ledger, preset allowances, soft limits, persisted health, Fine-tune.
* **P5** ElevenLabs adapter and usage check.
* **P6** Deepgram, Sarvam, Gemini, one PR each.
* **P7** (optional) cleanup flow.

## Owner decisions (2026-10-28)
1. The on-phone last resort is appended automatically for flows of 2 or more steps (removable).
2. Private takes follow the flow by default; "Skip in private fields" stays a Fine-tune option.
3. Build order approved: P0, then P1 to P3; P4 and P5 follow.

## Still open (defaults apply until the owner says otherwise)
* Notices: state changes only, transient switches at most hourly.
* 2.5 s connect timeout to the paired GPU over cellular.
* Allowances per profile in v1.
* Empty result stops by default.
* Private takes add their audio seconds to the aggregate usage totals.
* Whisper hallucination detection as a switching trigger: deferred.
* Real clip bake-off (English, Tamil, Tanglish) decides the recommended default order before P5.

## Review Date
After P4 ships, or 2027-01-31, whichever comes first.
