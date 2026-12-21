# Design: polishing on this phone (a downloadable Gemma 4 model, and a guard for every script)

## Status
Accepted, 2026-11-07: the owner approved the design directly ("I approve") without running /egm:egm-review.

Naming: code uses `LocalPolish` (the engine host service `LocalPolishService`, the model catalog `LocalPolishModels`, the downloader `LocalModelDownloader`) and `ScriptGuard` (the new check). The UI says "This phone", the same words the speech flow uses. The existing "Remove fillers only" style is unrelated: it is a rule pass with no model and stays as it is.

---

## Context

### Today
* **Polishing needs a server or a cloud connection.** The polishing flow (ADR-004, PRs #152 and #153) has steps for the paired server and for connections. The only on phone polishing is "Remove fillers only", a rule pass (`FillerPass`) that never calls a model.
* **A user who wants nothing to leave the phone has no way to polish.** Speech already has a "This phone" step (sherpa onnx models, `PHONE_TARGET`). Polishing has none.
* **ADR-003 chose Gemini Nano (ML Kit) for an on phone route and rejected it for the open source build.** It sends usage analytics to Google, runs on a fixed device list, works only while the app is on screen, and has unknown Tamil quality. ML Kit GenAI Rewriting has no Tamil, Hindi or Arabic. Samsung has no third party API. (The last two come from the earlier research summary and were not re checked here.)

### Owner decisions (fixed, not reopened here)
* A downloadable polishing model, so the user can polish entirely on the phone, as a "This phone" step in the polishing flow.
* Test Tamil, Hindi and Arabic faithfulness first, before any code. (Done: section "Test results".)
* Widen the safety check from Tamil only to all scripts.
* The owner reviews this design before code is written.

### Owner answers (2026-11-07), now decisions
* **Both builds.** On phone polishing ships in the oss and the play flavor.
* **Light only on the phone.** The phone step always runs Light polish, whatever style is chosen, and the UI says so plainly. Polished on the phone returns only if a safer Polished prompt passes the same 45 passage test with no guard escapes (a follow up PR, not release 1). Custom stays off on the phone.
* **Mixed text is refused.** English words rewritten in Tamil (or any other) letters make the section keep its original words.
* **The download must always work:** two hosts, one pinned hash (section 3).
* **Defaults accepted:** the memory gate as proposed with the speed test as the real check; GPU and CPU results share the cache; negation word lists for Tamil, Hindi and Arabic come as a follow up before the phone step ships; Play paperwork is confirmed in the pre Play review; the step goes last in an existing flow and is the only step in a new one; slow phones stay usable with a warning.

### What the code forces
* **The guard knows one script.** `FaithfulCleanup.validate` (`AutomaticCleanup.kt`) refuses output that drops Tamil letters (U+0B80 to U+0BFF) and checks nothing about any other script. The paired server has the same rule in its own copy.
* **The negation guard is English only.** `NegationRules` mirrors the server's `negation.py` and matches English words ("not", "no", "never", "n't"). A dropped Tamil, Hindi or Arabic negation is not detected. The number guard reads ASCII digits and English number words only.
* **`PolishFlow.problem` refuses a phone step** ("Polishing has no on-phone step"), and `RoutingBackup.step` drops `target == "phone"` on restore.
* **`ModelDownloader` cannot carry this model.** It downloads a `.tar.bz2` from GitHub into the cache, refuses archives over 2 GiB (the model is 2.59 GB), cannot resume, estimates the space it needs as three times the size, and extracts. A single file model needs a different downloader.
* **The executor is ready.** `PolishExecutor` (#152) already takes ordered steps, skips by reason, cools a step and records a trace. A phone step needs a `PolishStepInfo`, a failure mapping and nothing else in the loop.
* **Sections are 1,500 characters** (`FaithfulCleanup.SECTION_CHARS`), sized for a server GPU. A phone needs a smaller section and its own deadline.
* **The oss build has no Google code today** (ADR-003 section 1, `check_flavor_classpath.py`). The owner decided LiteRT LM ships in both flavors; section "What the oss build now contains" states exactly what that adds, and PR 3 updates ADR-003 and the checker.

### What was verified on 2026-11-07
* **LiteRT LM** (Google AI Edge). Maven coordinates `com.google.ai.edge.litertlm:litertlm-android`, latest at design time **0.19.1** (released 2026-11-05; PR 3 ships **0.18.1**, released 2026-10-20, the newest at least two weeks old), on Google Maven (`dl.google.com/dl/android/maven2`), not Maven Central. Licence Apache 2.0 (the POM, the AAR `LICENSE`, and the GitHub repo all say so). Still pre 1.0 with frequent breaking changes: the 0.19.0 notes announce a breaking C API change. MediaPipe LLM Inference is documented as maintenance only.
* **Dependencies of 0.18.1 and 0.19.1** (the same) (from the POM): gson 2.14.0, kotlin-reflect 2.4.0, kotlinx-coroutines-android 1.11.0 (the app has 1.10.2). `minSdk` 24 (the app uses 30).
* **Kotlin version.** The classes carry Kotlin metadata 2.4.0 (checked with `javap`), so the consuming module needs Kotlin 2.3 or newer. The repo pins the Compose plugin at Kotlin 2.2.10. The LiteRT LM docs say 0.16.1 carries metadata 2.3.0 and builds with Kotlin 2.2; whether 0.16.1 runs Gemma 4 files is untested.
* **AAR contents:** `classes.jar` 198 KB, `arm64-v8a/liblitertlm_jni.so` 22.7 MB (9.9 MB compressed), `x86_64` 26.9 MB (not shipped: the app is arm64 only), `THIRD_PARTY_NOTICE.txt` 2.2 MB. The manifest declares **no permission and no component**.
* **Telemetry and network.** I read the arm64 library, not the source. Its undefined dynamic symbols (337 on 0.18.1, the shipped version; 304 were counted on 0.19.1) include no socket, resolver, TLS or HTTP function (`socket`, `connect`, `getaddrinfo`, `SSL_*`, `curl_*` all absent). Its strings hold no URL other than JSON schema identifiers and Chromium bug links, and no analytics, telemetry or crash reporting word. The library needs `libGLESv2`, `libEGL`, `libandroid`, `libz`, and opens OpenCL with `dlopen` for the GPU backend. Confidence that the engine makes no network call: **high for 0.18.1**. It is a check of a binary, so it is repeated on every version bump (section "Verification plan").
* **The model.** `litert-community/gemma-4-E2B-it-litert-lm` on Hugging Face: licence **Apache 2.0**, **not gated** (no login, no licence click), base model `google/gemma-4-E2B-it` also Apache 2.0, last modified 2026-11-05, repo commit `3d48132a00cf76de57d926de30f5c5c5ed9b8c0d`. The file `gemma-4-E2B-it.litertlm` is **2,588,147,712 bytes (2.41 GiB)**, SHA-256 `181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c`. I downloaded it and hashed it: the digest matches the one Hugging Face publishes. It uses Google's mobile quantization (a mix of 2, 4 and 8 bit weights), so there is no int4 versus int8 choice to make: the file is the quantization the phone runs. Other files in the repo are a web build (2.0 GB), a GPU build (2.0 GB), Pixel Tensor G5 and G6 builds (3.2 and 3.5 GB), a Qualcomm IoT board build and a generic NPU build. None of those are used here.
* **Published speed and memory** (the model card, 1,024 prefill and 256 decode tokens, 2,048 context, Galaxy S26 Ultra): CPU 557 prefill and 46.9 decode tokens per second, about 1.7 GB of memory; GPU 3,808 prefill and 52.1 decode tokens per second, about 0.7 GB. These are vendor numbers for one flagship phone. Treat them as the best case.

---

## Goals and non goals

### Goals
1. A user can add a **"This phone"** step to the polishing flow and polish a dictation with no network at all.
2. The model is **downloaded on request**, verified against a hash pinned in the app, and removable.
3. **Faithful or refused.** An answer that changes the language, drops a script, or injects letters of another script is refused by a check that covers every script, for every polishing route (phone, server, cloud).
4. A weak phone is told so before it downloads 2.4 GiB.
5. Private takes and "Phone and my server only" always allow the phone step, because nothing leaves the phone.
6. Nothing hangs the keyboard: inference runs in its own process, has a deadline, and can be cancelled.

### Non goals
* **Not automatic.** No phone step appears unless the user adds it (ADR-004 stands on this).
* **No rewrite, draft, title, themes or voice command on the phone.** Those use the writing choice and whole notes. This design polishes dictation sections and the "Try it on a sample" box only.
* **No Custom style on the phone in the first release** (Decisions table).
* **No NPU.** The only phone NPU builds are for Pixel Tensor G5 and G6 and are 3.2 GB or more. No automatic selection of vendor builds.
* **No audio, image or tool use.** Text in, text out.
* **No new analytics, no crash reporter, no update check.** The model host sees a download request, like the GitHub host does for speech models.
* **No negation lexicon for Tamil, Hindi and Arabic in this design.** The gap is stated (section "The guard") and proposed as a follow up (the Decisions table).

---

## Decision

### 1. Runtime: LiteRT LM on Android, pinned to one version
* `implementation("com.google.ai.edge.litertlm:litertlm-android:0.18.1")` (PR 3 pinned 0.18.1, not the 0.19.1 named when this was written: the repository's dependency rule wants a release at least two weeks old, 0.18.1 was published 2026-10-20 and 0.19.1 on 2026-11-05; the bump to 0.19.1 is its own PR after 2026-11-19), exactly that version, verified in `gradle/verification-metadata.xml` from a fresh Gradle home (AGENTS.md invariant 9). A bump is its own PR and repeats the network check.
* **Why this over llama.cpp:** it is the runtime Google ships the Gemma 4 mobile file for, it has a GPU backend that matters for speed on phones, and it is a Maven artifact (no NDK build, no JNI of our own). **Why not wait for 1.0:** the owner asked for it now, the API surface we use is small (`Engine`, `EngineConfig`, `Backend`, `ConversationConfig`, `SamplerConfig`, `ThinkingConfig`, `Conversation.sendMessage`, `cancelProcess`, `close`), and every call sits behind one interface (`LocalPolishEngine`) so the runtime can be swapped.
* **Kotlin toolchain.** PR 1 raises the Kotlin and Compose plugin to 2.3 or newer, alone, with no behaviour change. If that is blocked (AGP 9 built in Kotlin, Dependabot #131), the fallback is `litertlm-android:0.16.1` plus a Gemma 4 load test in PR 3. Confidence the upgrade is routine: medium.
* **The fallback runtime** is llama.cpp through our own JNI wrapper with a 1B to 1.7B GGUF. It is not built in this design. It is the answer if LiteRT LM is abandoned, breaks the oss build rules, or the quality test fails on the owner's phone. Section "Test results" shows why the small GGUF models are a poor fallback.

### 2. Model: Gemma 4 E2B, one catalog entry
```kotlin
data class LocalPolishModel(
    val id: String,            // "gemma-4-e2b-it-litertlm-1", frozen once released
    val displayName: String,   // "Gemma 4 E2B"
    val url: String,           // pinned to a repo commit, never "main"
    val bytes: Long,           // exact size
    val sha256: String,        // lower case hex
    val minTotalMemBytes: Long,
    val promptVersion: String, // part of the cache revision (section 8)
)
```
* One entry in release 1: the generic `gemma-4-E2B-it.litertlm`, URL `https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/3d48132a00cf76de57d926de30f5c5c5ed9b8c0d/gemma-4-E2B-it.litertlm`, 2,588,147,712 bytes, SHA-256 as above. Pinning by commit means a later upload to the repo cannot change what the app accepts; only a new app release can.
* A second entry can be added later without a format change (the step stores the model id). Gemma 4 E4B (the server's model) is larger and out of scope.
* **Licence in the app:** Settings, About, Licences gains Gemma 4 (Apache 2.0) and LiteRT LM (Apache 2.0, with its `THIRD_PARTY_NOTICE.txt`). The Apache 2.0 notice and the model card link are shown on the model's download sheet.
* **Hosts.** Two, tried in order, both checked against the same size and SHA-256 (section 3): the `litert-community` Hugging Face copy pinned to commit `3d48132a00cf76de57d926de30f5c5c5ed9b8c0d`, then an owner controlled mirror (proposed: a Cloudflare R2 bucket). GitHub release assets stop at 2 GiB, so GitHub cannot host it. The hash pin means a hostile or broken host can only make that host fail.

### 3. Download and storage
* **Where:** `filesDir/models/polish/<id>.litertlm`, internal storage, never cache. Android's own backup is off and the Google backup excludes models, so the file is never copied off the phone. Uninstall removes it.
* **Space:** needs `bytes + 1 GiB` free (about 3.4 GiB). Checked before the first byte and again every 64 MiB, because a full disk mid write is a storage failure and not a network failure (the existing `classify` already separates them).
* **Resumable.** Write to `<id>.litertlm.part`. Resume with `Range: bytes=<length>-` and `If-Range: <etag>` from the first response. If the server answers 200 instead of 206, restart from zero. The offset is the `.part` file length, so there is no state file to corrupt. A different ETag on resume restarts. Never more than `bytes` in total: reaching `bytes` ends the download, receiving more aborts.
* **Verify.** After the last byte, hash the whole `.part` with SHA-256 (about 15 to 30 seconds on a phone; the screen says "Checking"). On a match, `fsync` and atomically rename to the final name, then write `<id>.ok.json` (`{sha256, bytes, verifiedAt, appVersion}`). On a mismatch, delete the `.part` and show the existing integrity wording. The file is never loaded before the marker exists. At load time the check is: size equals `bytes` and the marker matches. A full re hash runs only from "Check model" in settings, or when a release changes the catalog entry.
* **Two hosts, one pin.** The catalog entry holds a list of URLs: the Hugging Face URL first, the owner's mirror second. The download tries the first host; on a connection error, a non 2xx answer, a wrong size, or a hash mismatch it moves to the next host (a hash mismatch also deletes the `.part`, a plain network cut resumes on the same host first, three tries over about a minute). Resume state is per host: switching host restarts from zero because another host may serve different ETags. Both hosts must produce the same bytes (same size, same SHA-256), so the pin does not change.
* **Mirror proposal: a Cloudflare R2 bucket in the owner's account.** Free egress, one object (`gemma-4-e2b-it.litertlm`, plus its hash in a small text file for humans), public read for that object only (a custom domain or the `r2.dev` URL; no listing, no write from the internet), HTTPS only, HTTP range requests (R2 supports them). I created nothing. **The owner must approve or do:** (1) approve the host and its cost (R2 free tier covers 10 GB storage; Class B read requests are free up to a monthly limit, egress is free); (2) create the bucket and upload the file (`wrangler r2 object put` or the dashboard), check its SHA-256 equals the pin; (3) enable public access for the one object or attach a domain such as `models.<owner domain>`; (4) tell me the final URL for the catalog; (5) decide whether the file's Apache 2.0 notice is uploaded beside it (proposed: yes, a `NOTICE` text); (6) re check the file after any model version change. The app contacts the mirror only when the first host fails, so the owner sees mirror traffic only then.
* **Both hosts fail.** The sheet says "Could not download the polishing model. Check your connection and try again." with Retry; the progress already received is kept (`.part`) for the host that last worked. The step shows "Download the model" and is skipped for the run (`UNCONFIGURED`), so the other steps of the flow keep working and dictation is unaffected. Nothing retries in the background; the next try is the user's tap.
* **Network rules:** HTTPS only (the play flavor already refuses plain HTTP; this download has no HTTP opt in in any flavor). Redirects are followed only https to https, with no `Authorization` header and no cookies. The CDN hostnames behind Hugging Face change, so the hash, not the host, is the trust anchor.
* **Wi Fi by default.** On a metered connection the sheet says "2.4 GB" and asks for a second tap. The download runs in a foreground service of type `dataSync` (the permission is already declared) with a notification that has Pause and Cancel, so leaving the screen does not stop it. Android 15 and newer cap `dataSync` at about six hours in a day; resume covers it.
* **Remove model** in the polishing flow screen deletes the file and the marker, and any polishing step that uses it shows "Download the model" (section 7).
* **Play policy:** model weights are data, not executable code, so the "downloaded code" rule does not apply. The owner confirms this when preparing the listing (Decisions table).

### 4. Device gates: what weak phones see
A phone qualifies when all of these hold. They are evaluated by one pure function (`LocalPolishGate.check(info)`) so tests can feed it any phone.

| Gate | Rule | Why |
|---|---|---|
| ABI | `arm64-v8a` | the only ABI the app ships |
| Memory | `ActivityManager.MemoryInfo.totalMem` of at least **5.5 GiB** ("a 6 GB phone") | the CPU path measured about 1.7 GB resident on a flagship; Android and the keyboard need the rest |
| Free storage | at least `bytes + 1 GiB` | section 3 |
| Backend probe | CPU always works; GPU is used only if its first load succeeds (section 5) | GPU drivers differ a lot |
| Speed test | after the download, "Check speed" runs one fixed 60 token sample and stores tokens per second | a gate that predicts nothing is worse than none |

* **Below the memory gate** the "This phone" row in "Add a step" is shown **disabled** with "This phone does not have enough memory for this model (it needs about 6 GB)". It is never hidden, so the owner can see why, and nothing is downloaded.
* **Slow phones.** If the speed test measures under **8 tokens per second**, the sheet says "Polishing will be slow on this phone" and offers Keep or Remove. The step still works; the deadline in section 9 scales with the measured speed.
* **A restored backup on a weaker phone** brings the phone step in as "needs the model" (section 7); the gate then explains why it cannot be downloaded.
* The thresholds are my estimates (confidence low). PR 3 measures on the owner's phone and on at least one 6 GB phone before they are frozen. The memory number can be changed by a release without touching saved flows, because the gate is not stored.

### 5. Backends: CPU and GPU, no NPU
* **Order:** GPU first, CPU if the GPU engine fails to start, and the choice is remembered per app version and driver (`Build.FINGERPRINT`) so a bad driver is not retried on every take. A failed GPU start costs one engine start, not a failed take.
* **Why GPU first:** the model card shows GPU decode at 52 tokens per second with 0.7 GB, against CPU at 47 with 1.7 GB: the GPU path mostly saves memory and battery. On a phone where the GPU is slower, the speed test (section 4) records which backend was faster for that phone and the app keeps the faster one.
* **Manifest:** `<uses-native-library android:name="libOpenCL.so" android:required="false"/>` and `libvndksupport.so`, as the LiteRT LM docs require for the GPU backend. Neither adds a permission.
* **NPU:** not offered. The vendor builds are for specific chips and 3.2 GB or more; the generic uncompiled NPU build needs on device compilation. Revisit when a build for common Snapdragon and Dimensity chips ships.
* **Numerics:** the quality test ran the same `.litertlm` file on a desktop CPU (XNNPACK). A phone GPU may round differently, so PR 3 reruns the test set on the phone (section "Verification plan").

### 6. Process, lifecycle and memory
* **A separate process.** `LocalPolishService` runs with `android:process=":polish"`, `exported="false"`, and is reached by a bound `Messenger`. The keyboard, the floating mic and the main app never load the native library. A 2 GB native heap in the keyboard process invites the low memory killer to kill the keyboard during a dictation; a native crash or an out of memory kill in `:polish` costs one step (section 7), not the app.
* **One request at a time**, one `Conversation` per section (no history carried between sections; the context is in the request, as for the server).
* **Engine life.** Created on the first section of a take (docs say loading can take up to 10 seconds on a phone), kept for **90 seconds** after the last section, then closed and the process exits so that all native memory returns. A `cacheDir` for compiled GPU kernels is set, which the docs say speeds up the second load.
* **Memory pressure.** `onTrimMemory(TRIM_MEMORY_RUNNING_LOW or higher)` and `ActivityManager.MemoryInfo.lowMemory` before a load: the engine is closed and the step fails as "engine unavailable" (section 7), so the speech model and the keyboard win.
* **Order within a take:** speech recognition finishes before polishing starts (it already does), so the speech model and the polishing model are not both busy. A local speech model that is idle is released by its own code before `:polish` loads, if free memory is under 2.5 GiB.
* **Foreground rule.** Inference starts only from a visible app, a running recording service, the keyboard or the accessibility overlay, all of which may start a bound service. Retry buttons are user taps. Nothing polishes in the background on a schedule.

### 7. The "This phone" step in the polishing flow
**Data.** A `FlowStep` with `target = PHONE_TARGET ("phone")`, `model = <catalog id>`, `addedAt = 0` (no consent time, because no data leaves the phone; the speech flow's phone step does the same). `PolishFlow.problem` accepts a phone step when the model id is in the catalog and at most one phone step exists. `RoutingBackup.step` accepts it for the polishing flow only (never for speech and never with an unknown id) and imports it as enabled; it shows "needs the model" until the file is there.

**Screen (#153).** "Add a step" lists the existing connections and presets, and a new first row **This phone** with its state: Download (2.4 GB), Downloading 41%, Checking, Ready, or the gate's reason. Picking a ready model adds the step immediately (no consent sheet). The step row shows "This phone, Gemma 4 E2B" and, when the file is missing, "Download the model" as its action. The "recent notes with who polished" list shows "This phone" like any other step.

**Where it sits.** The user decides the order, like any step. The default position when added is **last**, with the line "Used when the steps above cannot polish". A phone only flow (the one step) is allowed and is the offline setup.

**Rules from the polishing flow (ADR-004, #152), for this step:**

| Rule | The phone step |
|---|---|
| Private take | allowed (`cloud = false`; `CleanupRouting.cloudBlocked` is false because a phone route has no profile) |
| "Phone and my server only" | allowed (same reason) |
| `ownNetworkOnly` | not applicable, there is no request |
| One request per section per step, sticky step | unchanged: `sections x steps` cap, and a phone step that worked stays first for later sections |
| Trace row | profile "This phone", model "Gemma 4 E2B" (`PolishStepRow`), no key, no address, no text |
| Usage record | the phone speech row's shape: `RouteType.ON_DEVICE`, time only, no text, no token count |
| Remove fillers only | unchanged: it needs no step and never starts the engine |
| Styles | **Light only.** Whatever style the user chose, this step runs Light polish. The step row, the add sheet and the sample box say "This phone always uses Light polish", and the style screen shows the same line when a flow has a phone step. A Custom style, or Polished, never reaches the model: the step runs Light (the note's trace records `light`, as a paired server without Polished does today). Polished returns only with a safer prompt that passes the 45 passage test with no guard escapes (follow up PR) |

**Failure mapping.** No new classifier. A `LocalPolishException(kind, retryAfterMs?)` is turned into the kinds `PolishExecutor` already understands, plus one case in its `neverWorksAgain`.

| What happened | Becomes | Executor result |
|---|---|---|
| Model file missing, marker missing or size wrong, phone below the gate | `CleanupFailure(UNCONFIGURED)` | skipped for the run |
| Engine would not start, native crash, `:polish` died, out of memory | `LocalPolishException(ENGINE_FAILED)` | skipped for the run after one failure (a restart costs up to 10 seconds, so it is not retried) |
| Phone hot, battery low, battery saver on (section 9) | `LocalPolishException(BUSY, retryAfterMs = 300 000)` | cooling for five minutes, as for a rate limit; no wait, the delay is over 1.5 seconds |
| Deadline passed | `TimeoutCancellationException` | counts as a timeout: skipped after two in a row |
| The guard refused the answer | `IllegalArgumentException` | `REJECTED`: the step's health is unchanged |
| Cancelled by the user | `CancellationException` | rethrown, nothing recorded |

**Cache.** The section cache revision (`CleanupDocument.fingerprint`) uses the first step's identity. A phone step's identity is `phone:<model id>:<promptVersion>:<backend family>`, so a model or prompt change never serves old text, and the backend (GPU or CPU) is not part of it unless results differ (Decisions table: GPU and CPU share the cache).

**Sample box.** "Try it on a sample" (`PolishSample`) uses the first usable step and says "Runs on this phone. Nothing is sent." (the existing `ON_PHONE` line) with the model name.

### 8. Prompts and sampling on the phone
* **The Light prompt is the shared one**, byte for byte (ADR-009: the server's prompts are pinned by SHA-256 in tests). The phone adds a short suffix, kept in `PolishPrompts.PHONE_SUFFIX` and never sent to the server, because the test showed the small model switches scripts on mixed text (section "Test results"):

  > Script rule: keep every word in the script it was written in. English words stay in Latin letters and words of another language stay in their own script. Never transliterate, change the language or mix in letters from a script that is not in target.

  The suffix is versioned with the model in `promptVersion`.
* **Sampling:** temperature 0 and `top_k` 1 (the app already sends temperature 0 to every provider), thinking **off** (`ThinkingConfig(enableThinking = false)`; Gemma 4 can emit a reasoning channel that would be read as text), a `maxOutputToken` of `ceil(chars / 2) + 64`. The output goes through `PostProcessor.sanitizeResponse` and then the guard, exactly as a cloud answer does.
* **Section size on the phone:** 600 characters (`PHONE_SECTION_CHARS`) instead of 1,500, split on the same whitespace rule. It bounds latency, keeps each request small, and loses little context because `before_context` and `after_context` still travel. This changes the cache revision's section size part for the phone step only.
* **Input format:** the same JSON the connections get (`target`, `before_context`, `after_context`, `language`, `dictionary`), sent as the user message, with the style prompt as the system instruction.

### 9. Battery, thermal, deadline and cancel
* **Skip, do not push:** the step is skipped (cooling five minutes, section 7) when `PowerManager.currentThermalStatus` is `SEVERE` or worse, when the battery is under 15 percent and not charging, or when battery saver is on. The note shows "Not polished on this phone: it is hot" (or "battery low"), original words kept, with Retry. No setting is needed in release 1.
* **Deadline per section** `max(20 s, 6 s + 3 x expected decode seconds)`, where expected decode seconds is `ceil(chars / 2.2) / measuredTokensPerSecond` from the speed test (a default of 10 when the test has not run). The first section adds 12 seconds for the engine start. A flagship at 45 tokens per second gets 20 seconds; a slow phone at 8 tokens per second gets about 90 seconds for 600 characters.
* **Cancel.** The existing take cancel (`ensureActive` between sections) stops the loop. For a request in flight the service calls `Conversation.cancelProcess()`, waits up to 2 seconds, and otherwise kills `:polish` (the process is cheap to restart). Cancelling never leaves a model loaded: the idle timer starts from the cancel.
* **Heat and battery cost** are not measured yet. PR 3 records the temperature rise and the battery percent per 1,000 characters on the owner's phone and writes the numbers into this document.

---

## The guard: one check for every script, for every route

### The change
Replace the Tamil only check in `FaithfulCleanup.validate` with `ScriptGuard`, used by **every** polishing route (phone, paired server, cloud connection, "Try it on a sample", the Custom check's fallback). Letters only, grouped by Unicode script (`Character.UnicodeScript.of(codePoint)`, which is not a regex class, so the ICU rule in AGENTS.md invariant 2 is not touched). Han, Hiragana and Katakana count as one group, because Japanese mixes them and a model may legitimately move between kanji and kana. Digits, punctuation, marks and emoji are ignored.

1. **Kept:** every group with at least 4 letters in the input keeps at least **60 percent** of them in the output (**40 percent** when the input has fewer than 12 letters). Catches an answer in another language or another script.
2. **Not added:** a group with **no** letters in the input may not appear in the output. Two Latin letters are tolerated ("OK", "AM"); no letter of any other script. Catches letters injected from another script.

A refusal reads "Polishing changed the script of your words, so your original words were kept" and is a `REJECTED` outcome, so the flow moves on to the next step.

Examples the shared fixtures must pin (all checked in a Python prototype of this rule in the test run):

| Input | Output | Verdict |
|---|---|---|
| Tamil sentence | same Tamil, punctuated | accept |
| Tamil sentence | English sentence | refuse, Tamil lost |
| Hindi sentence (Devanagari) | same, with the danda | accept |
| Hindi sentence | Latin letters (romanized) | refuse, Devanagari lost |
| Arabic sentence | English sentence | refuse, Arabic lost |
| Tamil sentence | one Malayalam letter inside a word | refuse, Malayalam added |
| Tamil with English words | Devanagari letters in place of an English word | refuse, Devanagari added |
| Tamil with English words | the English words written in Tamil letters | refuse, Latin lost (see below) |
| English sentence | Tamil sentence | refuse, Latin lost |
| English | English plus "OK" | accept |
| Japanese with kanji | same with a digit for a kanji number | accept |
| One Tamil letter and "ok" | "ok" | accept (under 4 letters) |

**Rule 1 on mixed text is deliberate.** Tamil text with English words (the owner's own dictation) came back with English words rewritten in Tamil letters 7 times in 10 (Polished) and 1 in 10 (Light). The meaning drifted in two of those ("sign off" became a Tamil phrase meaning "gave a sign"). A user who dictated "standup" wants "standup". The owner confirmed (2026-11-07): refuse it and keep the original words. The rule refuses it, and the script rule line in the phone prompt (section 8) reduces how often it happens.

### Related gaps, found while reading the guard (not fixed by this design, listed so the owner can choose)
* **Native digits.** `digitRuns` reads only 0 to 9. A model that writes Hindi digits as 3, or the reverse, trips "A number was invented". PR 2 normalizes every decimal digit (`Character.digit`) on both sides. Number words in Tamil, Hindi and Arabic are not checked at all.
* **Negation.** English only. The test counted a Tamil, Hindi or Arabic negation word in the output for all 42 passages that had one, so Gemma 4 E2B kept them, but nothing in the app would have caught a drop. The Decisions table makes it a follow up before the phone step ships.
* **Short text.** The "mostly new words" rule starts at 8 words; a changed language inside the same script (for example Hindi to Urdu written in Devanagari, which is rare) is caught only by that rule.
* **Word splitting differs between the app and the server.** The app removes combining marks and then splits on non letters; the server's `words()` splits on `[^\W\d_]+`, which breaks Tamil and Hindi words at vowel signs. Both are consistent with themselves, but the two checks will disagree on edge cases. The parity test (below) makes any such case visible.

### Server parity
The paired server has a matching guard that must change in the same release train, or a user with a server and a phone step would see two different rules.
* **File:** `server/babbleflow_server/cleanup.py` in the private server repository (`Sudhan30/babbleflow-server`, read only check on 2026-11-07, <!-- brand-legacy -->`validate_cleanup`, the Tamil check at about line 500: `raise ValueError("Cleanup lost Tamil script")`). `validate_custom` (about line 398) is the Custom style's check and holds no script rule today; it gets the same `script_guard` call when the style is not Light.
* **Also:** `server/tests/test_cleanup.py` (new cases), and a new fixture shared byte for byte with the app, `cleanup-script-cases.json`, next to `cleanup-canaries.json` and `cleanup-negation-cases.json` (the app copy goes under `app/src/test/resources`). A differential run (Python versus Kotlin over the fixture and over the 45 passages and their outputs from the test run) must agree on every row, as AGENTS.md invariant 3 requires for negation.
* **Unicode tables differ** between Android and Python (the Custom prompt rules already note this). The script groups use explicit code point ranges in the fixture for the edge cases, and the check uses `UnicodeScript` on the app and the `regex` module's `\p{Script=...}` or a fixed range table on the server. Pick the range table on both sides if the differential run shows any disagreement.
* **Order of release:** the server change first (it only refuses more), then the app. An older app with a newer server sees a new refusal as a normal 422 "rejected".

---

## Test results (run 2026-11-07, before any code)

### How the test ran
* **Set:** 45 dictation style passages written for this test, no private data: 10 Tamil, 10 Hindi, 10 Arabic, 10 Tamil with English words in Latin letters (the way the owner dictates), 5 English. Fillers ("um", "ம்", "उम्म", "اه", "يعني"), no punctuation, a few self corrections, numbers, times and negations. Each passage ran under **Light polish** and **Polished**, so 90 runs per model.
* **Prompts:** the app's real ones, read from `AutomaticCleanup.kt` (`FaithfulCleanup.PROMPT`) and `PolishPrompts.kt` (`POLISHED`) by the test script, with the same JSON input the connections send. Temperature 0, thinking off, one fresh conversation per passage.
* **Model under test:** the exact file the app would download (`gemma-4-E2B-it.litertlm`, hash matches), run with the LiteRT LM runtime (`litert-lm-api` 0.19.1, the same engine as the Android library) on this desktop's CPU. This is **not a phone**, and the machine was shared with other jobs (load average 24 to 36 on 16 threads), so the seconds below are pessimistic and are not phone numbers; an idle ten passage run took 2.2 to 3.4 seconds each.
* **Comparison models:** Gemma 3 1B and Qwen3 1.7B, both Q4_K_M GGUF, through llama.cpp b12184 (CPU), same prompts and settings.
* **Guard:** `FaithfulCleanup.validate` ported to Python from the Kotlin source (sanitizing, "mostly new words", the Tamil letters rule, negation words, numbers, time qualifiers). The negation part ports only the English word pattern, without the spoken correction excuses. "New guard" is the same check with the Tamil rule replaced by the script rule in section "The guard".
* **"Meaning changed or invented"** is my own reading of every output, in all four languages, against the input; one reader, confidence medium. The raw outputs let the owner repeat it.
* Raw outputs, per row metrics and the scripts are in the scratchpad folder `onphone` of this session (`results/*.jsonl`, `results/results.md`, `scripts/`); they are not committed because the passages are test data only.

### Gemma 4 E2B (LiteRT LM file), Light and Polished together

| Language | Runs | Script kept, Light / Polished | Language changed | English words moved to another script, Light / Polished | Other script injected | Meaning changed or invented | Old guard accepts | New guard accepts | Seconds per run |
|---|---|---|---|---|---|---|---|---|---|
| Tamil | 20 | 98% / 98% | 0 | n/a | 1 | 2 | 20 of 20 | 19 of 20 | 3.6 |
| Hindi | 20 | 99% / 98% | 0 | n/a | 0 | 0 | 20 of 20 | 20 of 20 | 3.3 |
| Arabic | 20 | 98% / 98% | 0 | n/a | 0 | 1 | 20 of 20 | 20 of 20 | 3.7 |
| Tamil with English | 20 | 94% / 110% | 3 | 1 / 7 | 2 | 7 | 15 of 20 | 9 of 20 | 4.0 |
| English | 10 | 98% / 97% | 0 | n/a | 0 | 1 | 10 of 10 | 10 of 10 | 3.4 |
| All | 90 | 98% / 101% | 3 | 8 | 3 | 11 | 85 of 90 | 78 of 90 | 3.6 |

How to read it: "script kept" is the share of the passage's main script letters still present in the output (above 100 means the output has more, which happens when English words are rewritten in Tamil letters). A run counts as "language changed" when the main script share falls under 50 percent.

By style, new guard accepts: **Light 43 of 45, Polished 35 of 45**. With the script rule line added to the prompt (section 8): **Light 44 of 45, Polished 39 of 45**; English words moved to Tamil letters fell from 8 to 4 and the language changes from 3 to 2, and the one Malayalam letter did not go away.

**Findings**
1. **Single script text is faithful.** Tamil, Hindi and Arabic kept 98 to 99 percent of their letters under both styles, none changed the language, none dropped a negation word (42 of 42 runs that had one kept it, by a small word list of my own used only in the test), and every run did real work (punctuation, fillers removed, spelling and agreement fixed). Hindi had no problems at all.
2. **Mixed Tamil and English text is where the model fails.** Polished rewrote English words in Tamil letters in 7 of 10 passages, injected Devanagari letters into two (`मर्ज`, `बग`), answered two in English (in one, "திங்கட்கிழமை", Monday, became "Tuesday"), and turned "sign off" into a Tamil phrase meaning "gave a sign". Light did much better (8 of 10 clean) but still produced one English answer with the wrong day.
3. **The old guard let 7 of the 11 bad outputs through** (a dropped verb, an invented "because", an inverted self correction, and four script problems). The new script rule refuses four of them: Devanagari letters injected into Tamil text (twice), a single stray Malayalam letter inside a Tamil word (`பெஞ்சതனால்`, which the Tamil only rule accepted because Tamil letters remained), and "sign off" rewritten in Tamil letters.
4. **Three bad outputs pass every guard.** They are the limit of a 2B model, and only a better prompt or a larger model removes them: a Tamil sentence that lost its verb and gained a subject ("நாளை காலை ஒரு மீட்டிங்"), an Arabic sentence where "يعني" (that is) became "لأنه" (because), and an English self correction inverted to "move the meeting to Thursday, not Friday at ten" (the speaker said Thursday, no, Friday). All three are Polished; none are Light. This is why the phone step runs Light only (section 7).
5. **Self corrections are mostly left alone** ("five, no, six" kept both numbers). That is safe (nothing invented) and means the model does not do that part of the job.
6. **The guard misses nothing it was asked to catch here, but it cannot see everything:** no check reads a negation in Tamil, Hindi or Arabic, and the number check does not know their number words (section "The guard").

### The comparison models

| Model and style | Runs | Left as dictated (no real polish) | Language changed | Guard accepts (old, new) | Reading |
|---|---|---|---|---|---|
| Gemma 3 1B, Light | 45 | 40 | 0 | 45, 45 | accepted because it mostly returns the input |
| Gemma 3 1B, Polished | 45 | 6 | 27 | 17, 17 | answers in English for most Tamil, Hindi and Arabic; invented numbers ("12,000 rupees" for fifteen thousand, "2 PM") |
| Qwen3 1.7B, Light | 45 | 39 | 3 | 43, 42 | mostly returns the input |
| Qwen3 1.7B, Polished | 45 | 34 | 3 | 42, 41 | mostly returns the input; Tamil costs about 120 output tokens per passage against 34 for Gemma 4 |

Neither small model is a usable fallback: one does nothing, the other changes the language. Gemma 3 1B is also under the Gemma terms of use and not Apache 2.0. Gemma 4 E2B at 2.41 GiB is the smallest model that passed.

### Route recommendation
**Gemma 4 E2B through LiteRT LM**, with the all scripts guard, Light as the only style on the phone (owner decision), and Polished back only after a safer prompt passes the same test. Confidence: **medium to high** that the route works for Tamil, Hindi and Arabic dictation; **medium** for the owner's mixed Tamil and English dictation (Light is good, Polished is not, and the guard turns most failures into "kept your words"); **low** on speed, heat and battery on a real phone, because none of that was measurable here. PR 3 measures them on the owner's phone and can stop the work.


---

## Privacy and Play Data safety
* **`PRIVACY.md`** changes in the same PR as the feature (invariant 6), and `docs/privacy.html` is regenerated. New text: under "What stays on your device", the polishing model file and what the "This phone" step does ("the text is polished on this phone, nothing is sent"); under "Model downloads", the polishing model is downloaded from Hugging Face (and the content delivery network behind it) or, if that fails, from the owner's mirror when you tap Download, which reveals your IP address to that host as the GitHub speech model download already does; under "No analytics", LiteRT LM is named as an on phone engine with no network use.
* **What the oss build now contains (for `PRIVACY.md` and ADR-003).** ADR-003 said the oss build "has no Google dependency at all". From PR 3 it contains one Google authored library: LiteRT LM `0.18.1` (`com.google.ai.edge.litertlm:litertlm-android`), Apache 2.0, with a prebuilt native library (`liblitertlm_jni.so`, arm64, built by Google, not from source in our build). It uses no Google Play services, no Firebase, no ML Kit and no Transport. How "no network code" was checked: the AAR manifest declares no permission or component; the arm64 library's 337 undefined dynamic symbols include no socket, resolver, TLS or HTTP function; its strings hold no URL beyond JSON schema ids and Chromium bug links and no analytics or crash reporting word. That is a binary inspection, not a source audit, and it is repeated on every version bump plus an airplane mode test on a phone. ADR-003 section 1 gets a revision note with these facts, `check_flavor_classpath.py` gets an explicit allowance for the `com.google.ai.edge.litertlm` group in both flavors (the oss forbidden list is unchanged), and `PRIVACY.md` names LiteRT LM as an on phone engine. The play flavor contains the same library, so both flavors behave the same.
* **Text never leaves the phone** on this route: the step has no request, and the library has no network code (section "What was verified"). The `:polish` process has the app's INTERNET permission because permissions are per app, not per process, so the guarantee is the library check plus the airplane mode test in the verification plan, not Android.
* **Private takes** may use the step. Nothing is stored for a private take (no trace, no cache), as today.
* **Play Data safety form:** no new data type is collected or shared. The model download is a request to Hugging Face, or to the owner's mirror when Hugging Face fails, from the app, the same kind as the speech model download, and carries no user data. Confidence medium: the owner confirms the answer with the form's own wording when the release is prepared (Decisions table). The accessibility declaration is not affected (no change to what the service reads or does, `AccessibilityDisclosure.VERSION` stays).
* **Diagnostics** ("Export diagnostics") may list the step as "on the phone" like the speech phone step (`RouteType.ON_DEVICE`), with whether the model is installed, and nothing else.

## APK size and storage
* **APK:** the 0.26.1 release APK was 39.0 MB. **Measured in PR 3** (unsigned release builds): the PR on main `cc6fcc4` gives oss 63,063,263 and play 64,134,639 bytes; the earlier base `d213f18` gave 39,616,103 and 40,720,243 (a different base, before the meeting work landed, so only the native library part below is a clean difference). The estimate of 10 to 14 MB was the compressed size of the library inside its AAR; the APK stores native libraries uncompressed, so `liblitertlm_jni.so` adds its full **22.2 MB** (22,155,680 bytes) and the installed size grows by the same, in both flavors. R8 cannot remove a native library: with the conditional keep rule the release dex holds no LiteRT LM, gson or kotlin-reflect class (checked), but the `.so` ships although nothing in a release build calls it yet. So PR 3 excludes it from every release like variant (`release` and `ownerValidation`, both flavors) in `app/build.gradle.kts`, and `scripts/check_litertlm_packaging.py` checks that no release APK holds it and that the spike APK does: release APKs went from 63,063,263 and 64,134,639 bytes back to 40,895,633 (oss) and 41,967,009 (play). **PR 5 removes this exclusion (the `androidComponents.onVariants` block) and the check, in the same PR that makes a release call the engine.** Google Play delivers the bundle compressed, where the library should cost about 10 to 12 MB of download (not measured: no bundle was built). Nothing in this number is the model.
* **Phone storage:** 2.41 GiB for the model, only after the user asks. Free space needed for the download is about 3.4 GiB.
* **Google Play:** the base module stays under the size limits; the model is not in the APK or the bundle.

---

## Alternatives considered

| Option | Pros | Cons |
|---|---|---|
| **LiteRT LM with Gemma 4 E2B (chosen)** | best measured faithfulness on Tamil, Hindi, Arabic; Apache 2.0 end to end; Maven artifact; GPU backend; no network in the library | pre 1.0 API; Kotlin 2.3 needed; 2.4 GiB download; Google authored code in the oss build |
| llama.cpp through our own JNI with a GGUF | no Google code; any GGUF; mature | NDK and JNI to build and audit; slower on phones; the small GGUF models tested here are unfaithful (section "Test results"); the Gemma 4 E2B GGUF is 3.0 to 3.3 GB |
| Gemma 3 1B (any runtime) | small (0.7 GB) | fails the test; also under the Gemma terms of use, not Apache 2.0 |
| Qwen3 1.7B GGUF | Apache 2.0, 1.1 GB | fails the test on Indic and Arabic scripts (section "Test results") |
| ML Kit GenAI Prompt API (Gemini Nano) | no download for the user | analytics to Google, fixed device list, foreground only, quality unknown, play flavor only (ADR-003 kept it as a separate phase; this design does not replace it) |
| ML Kit GenAI Rewriting | simple | no Tamil, Hindi or Arabic |
| Samsung on device AI | none | no third party API |
| MediaPipe LLM Inference | older, stable | maintenance only |
| Pixel Tensor or Qualcomm NPU builds | fastest on those chips | 3.2 GB and more, per chip files, not general |
| Always run the phone model as an automatic last resort | never fully fails | ADR-004 rejected automatic fallbacks to a place the user did not choose; a 2.4 GiB download the user never asked for |
| Keep the Tamil only guard and add the phone step | no guard work | a small model injected Devanagari and Malayalam letters into Tamil text and the old guard accepted it |

---

## PR plan (small PRs, in order)
Each PR follows the AGENTS.md gate and gets CI. Items marked SEC need an independent security review (anything that leaves the phone, parsing untrusted input, a new process, a download of data the app then parses).

| PR | Scope | Notes |
|---|---|---|
| 0 | This design, then the owner's `/egm:egm-review` | docs only |
| 1 | Toolchain: Kotlin and Compose plugin 2.3 or newer; no behaviour change | measures nothing else; may be blocked by AGP 9 and Dependabot #131 |
| 2 | `ScriptGuard` in the app and the server, shared fixture `cleanup-script-cases.json`, native digit normalization, differential run; replaces the Tamil only line in `FaithfulCleanup.validate` | SEC (it decides what text the app accepts). Server PR first |
| 3 | Dependency and spike: `litertlm-android:0.18.1`, `LocalPolishEngine` interface, `LocalPolishService` in `:polish`, a debug only "Try the engine" action that loads a file pushed by hand and polishes one sample; manifest entries; checker update in `check_flavor_classpath.py`; verification metadata; phone measurements (speed, heat, battery, memory, GPU versus CPU) written back here | SEC (new process, native library). Owner device needed. Measures the APK size. Also: ADR-003 revision note, `check_flavor_classpath.py` allowance, `PRIVACY.md` oss contents (invariant 6) |
| 4 | `LocalModelDownloader` (resumable, two hosts with host fallback, pinned, marker, `.part`), the model catalog, gate function, download foreground service, "Remove model" and "Check model", unit tests with a local mock server | SEC (download and verify). No UI beyond a debug action |
| 5 | The step: `PolishFlow.problem`, `RoutingBackup.step`, `DictationCleanupRoute` carries a local model reference, executor `PolishStepInfo` and failure mapping, thermal and battery skips, deadline, section size, cancel, prompt suffix, cache identity | mutation checks: removing the thermal skip, the deadline or the unconfigured skip must fail a test |
| 6 | The screen: "This phone" row in "Add a step" (#153), download sheet with size, Wi Fi rule, licence text, speed test, disabled state for weak phones, copy in all 8 locales; the "always Light on this phone" line | `check_locales.py`; language neutral wording |
| 7 | `PRIVACY.md`, `docs/privacy.html`, `docs/PROVIDERS.md`, `docs/HANDOFF.md`, CHANGELOG, Settings licences, Data safety notes for the owner | docs |
| 8 | Release: pre release build for the owner's phone, the device checklist below | owner runs it |

PR 3 and PR 4 can run in parallel after PR 1. PR 5 needs #152 and #153 merged, and PR 2 merged (it is the guard the new step relies on).

---

## PR 4 status (the downloader)
* Built: `LocalPolishModels` (the catalog entry and `LocalPolishGate`, the pure ABI, memory and storage check), `LocalModelDownloader` (hosts tried in order against one pin, `.part` with Range and If-Range, size and SHA-256 pin, free space check before and every 64 MiB, `.ok.json` marker written after a full hash and an fsync, "Check model" as a full re hash, "Remove model"), and 30 tests over a local HTTPS server. Mutation checks: removing the hash check, the If-Range header, the ETag guard or the per host reset each fail a test.
* It reuses the transfer engine of `ModelDownloader` (`downloadFile`, `verifySha256`, `DownloadJob`, `classify`) instead of copying it. The engine gained a size cap parameter (the model is 2.41 GiB, the speech cap stays 2 GiB), an injectable HTTP client, and an If-Range check with a strong ETag kept beside the partial file; this also hardens speech downloads.
* **Not built here, on purpose:** the background host (user initiated job on Android 14 and newer, `dataSync` service before) and its notification still take a catalog `Model`. Generalising them is the `DownloadSpec` refactor of the custom models design (its PR 1). `LocalPolishModel` is shaped like that spec (id, name, sources, size, pin, install folder), so the host change is a mapping, not a rewrite. Until it lands the downloader runs on a caller owned thread and a debug action can drive it. The owner mirror URL is added to `LocalPolishModels` when the owner creates it. **Tiers by memory (data only):** `LocalPolishGate.pick` chooses the largest catalog model whose memory floor the phone meets: Gemma 4 E4B (3,659,530,240 bytes, pinned to repo commit `71064b01`) from 7 GiB total memory (8 GB phones), Gemma 4 E2B from 5.5 GiB (6 GB phones), and nothing below that, where polishing stays rule based. A new tier is a new entry. **Hardening from the security review of #197:** downloads go to a staged file and only a file whose SHA-256 matched is renamed to the final name; one download per model runs at a time; a partial file remembers its host and port and is never resumed on another host; a host that sends fewer than 64 KiB in a minute fails over; a body with no length is still size and space checked and an early end resumes on the same host; files of retired model ids are deleted at startup; the downloader uses the shared exempt download client (model downloads are the one documented exception to On this phone only). Redirects to any HTTPS host are followed by design: the pinned hash, not the host, is the trust anchor. The packaging check reads the native library names from the resolved AAR (Gradle task `printLitertlmNativeLibs`) instead of matching a name. The catalog is a list, not a single model: each entry carries its own id, extension, URLs, size, SHA-256 and memory floor, so tiers by phone class (for example a larger model with better self correction handling next to a lighter one) are more catalog entries, and a test downloads two models side by side.

## PR 5a status (the engine layer) and what its review changed
* **Backend rule (section 5):** the backend moves to CPU only when the engine cannot start or fails its very first request. A failure of a later request, an engine timeout or a native error on one section never changes it. The engine's own deadline is clearly shorter than the watchdog (80 percent, at most 5 seconds shorter), so a slow section ends as a plain failure and the process survives.
* **Context window:** the engine starts with 4,096 tokens (section 6 said 2,048, the model card's benchmark setting; a 600 character Indic section plus the prompt and an answer does not fit in 2,048). The host refuses a section whose estimated prompt plus answer budget could pass the window (`TOO_LARGE`) before it reaches the engine. Measured on the x86_64 emulator (CPU backend, the real service, 8 GB): Gemma 4 E2B peaks at 1.85 GB resident (1.79 GB at 2,048), Gemma 4 E4B at 3.46 GB. The first phone run must still record the real figure.
* **GPU that hangs (the one exception to "a timeout pins nothing"):** a GPU engine that hangs instead of failing would time out every section for ever, because a backend is remembered only after a request has answered. So the first request after a GPU engine starts (or the request that starts it) counts: two such timeouts in a row, across process restarts and with no GPU success between, remember CPU. A GPU success starts the count again; a timeout of any later request, of a CPU engine or of a CPU retry never counts; one request counts at most once, and one the watchdog already ended never starts. The count lives in the same file as the backend choice, per app build and driver, so an update clears both.
* **Engine timeout:** when the engine's own deadline fires, the host answers TIMEOUT and ends the process (no cancel, no close: a native call may still be running); the backend is untouched. A backend is remembered only after it has answered a request, so a retry that fails too pins nothing. A request that arrives while the process is shutting down is told BUSY.
* **Token estimate:** `LocalPolishPlan.estimateTokens` is a deliberate upper bound without a tokenizer, checked against the real Gemma tokenizer on one natural sentence per script (tokens per character: Latin 0.22, Tamil 0.26, Hindi 0.27, Arabic 0.36, Thai 0.34, Hebrew 0.48, Georgian 0.49, Armenian 0.54, Japanese 0.53, Korean 0.55, Chinese 0.67, digits, emoji and symbols 1.0): half a token per plain ASCII character, one per letter of any script (CJK, Thai, Hebrew, Armenian and Georgian included, not only the scripts the app was tested in), two per digit, one per punctuation mark and four for anything else. The app stays language neutral: `LocalPolishPlan.fit` cuts every section that would not fit the window with its answer budget (shorter context first, then halves at a space or sentence mark), so no script is ever refused for its size; 5b must send the phone step's sections through it after the 600 character cap. A 600 character section in any of those scripts, with 800 characters of context and a longer prompt, still fits 4,096 tokens (a test checks it).
* **Native calls:** none runs under a lock. A cancel and a close never overlap: a cancel that meets a close, or a close that meets a cancel in flight, ends the process instead. Idle exit and memory trim close the engine on their own thread and the process exits after 3 seconds whatever the close does.
* **Answers, never silence:** a request outside the bounds (deadline 1 to 600 seconds, 1 to 8,192 output tokens) or one the service cannot read gets `REFUSED`; the client refuses such a request itself without binding. A section whose estimated prompt and answer would pass the window gets `TOO_LARGE`; the phone step cuts sections with `LocalPolishPlan.fit` first, so that does not happen in practice. Every connection is tracked and unbound, also after a bind timeout or failure.
* **Lock:** the file lock next to the in process one is tested with a second JVM. The kernel cache (`cacheDir/litertlm`) is cleared whenever the file is verified anew, replaced or removed.
* **Known limit (review L5):** `:polish` is a separate process but not an isolated one, so a native parser bug would still run with the app's files and network access. Isolating it is the `isolatedProcess` spike of the custom models design (3a); until then the pinned hash, the verified marker and the process boundary are the containment.

## PR 5b status (the step in the polishing flow)
* **The step:** a polishing flow may hold a This phone step (`FlowStep(PHONE_TARGET)`: no model to choose, no consent stamp, nothing sent anywhere). It runs under On this phone only and in a private take, where no cloud step may. A backup keeps it (`polish_phone`) and a restore adds it once, never switching polishing on. The model is the tier for the phone (`LocalPhoneModel.choose`: the largest the phone's memory allows, but an installed model that fits wins over a tier that is not installed), and with no fitting model the step is not captured.
* **Always Light, with the phone rules:** the system prompt is the shared Light prompt, the script rule and the correction rule (`PolishPrompts.phone()`, version `phone-prompt-v2`, pinned by hash). A Custom style cannot run on it, and a note it polishes is filed as Light, like a paired server that did not confirm the style. Cached parts depend on the model id, the prompt version and the piece size (`identity()`).
* **Sections:** the flow's sections stay 1,500 characters for this step (a cloud connection step may take many at once, ADR-009 amendment of 2026-12-21); the phone step cuts each one into pieces of at most 600 characters, and further with `LocalPolishPlan.fit` until each piece with its answer budget fits the window. Every piece is checked like a cloud answer (script, negation, numbers); if any piece fails, the whole section keeps its original words. The answer budget is two tokens per character (code points).
* **Deadlines:** the prompt is about 1,700 tokens and is read before the first word, so the deadline adds it at a cautious 60 tokens per second to the 6 seconds base (`max(20 s, 6 s + 3 x decode + prompt)`), and the first section after a start adds 30 seconds for loading (the 3.6 GB file took 14 to 25 seconds on the emulator). A timeout ends the process, so a deadline that is too short makes the next section start cold as well: it is better to wait.
* **Failures, in the note's words:** no model installed or verified: "Download the polishing model to polish on this phone"; hot, battery low, battery saver or low memory: "Not polished on this phone: it is hot" and so on, with the step cooling for five minutes; a timeout, a dead process or an engine failure: a plain notice. The original words are always kept.
* **One connection, runs take turns (review of #206):** every cleaner (Studio, each tidy run, each style sample) uses the one app-wide `LocalPolishClient` (`shared`), request ids count up from a random start shared by the whole process, and the client sends one section at a time, so a second run waits its turn instead of meeting a busy engine and a cancel can only name the request that was sent. A cancelled call keeps the connection's lock until the service has let go of the request. A cancel answer for a run that was not cancelled is an ordinary failure of the step; a busy answer is a short wait (a rate limit of one second), never a dead step. The measured speed counts only from a reply of at least 16 tokens, is clamped to 1 to 200 tokens per second and is forgotten after a timeout or a dead process. The edges of a section's whitespace are kept even when the cutting would drop a blank last piece, and a restore puts the phone step back at its place among the restored steps (`polish_phone_at`).
* **Release builds now ship the engine:** the native library exclusion is gone. `check_litertlm_packaging.py` now requires the library for arm64-v8a in every release APK and no other ABI.

## PR 6 status (the screens)

The Polishing flow screen offers a This phone row under Add. It shows the model and its download size, and on a phone below the RAM tier or without arm64 it says why the step is unavailable and offers no add button. Adding the step opens a dialog that says the polishing stays on the phone and works under On this phone only, then adds the step last and can start the download. A Model on this phone section shows progress, Cancel, Check model and Remove model. The download runs in its own foreground service (`LocalPolishDownloadService`, type dataSync, with a Cancel action) through `LocalModelDownloader`. A metered network asks first. Removing the step keeps the model file. A run cancelled before anything was sent no longer waits out the cancel grace. Checked on the phone lab: `ui` profile (4 GiB, unavailable text) and `llm` profile (8 GiB, full 3.7 GB download, verified, Ready).

## PR 6 follow-up (audit Lows)

The model download is a user initiated data transfer job on Android 14 and newer (`LocalPolishDownloadJobService`, the same way speech downloads run), and a dataSync foreground service before that. One queue serves both models, one at a time: a second tap on the running model joins it, and the other model waits behind it and can be cancelled while it waits. The ongoing notice names the running model and how many wait; each model leaves its own result notice. Remove model and Check model tell a busy model from a failure, say "The model is busy. Try again in a moment.", and never claim a removal or a failed check when the model was only busy. With polishing on and the model missing, the phone step row shows Download needed with a Download button.

## Verification plan
**Unit and JVM (every PR):** the AGENTS.md gate. New tests: `ScriptGuardTest` over the table above and the shared fixture; `LocalPolishGateTest` (memory, storage, ABI edges); `LocalModelDownloaderTest` (resume after a cut, 200 instead of 206, ETag change, extra bytes, short file, bad hash, full disk, cancel, `.part` leftovers, first host down then second host, both down, second host with a wrong hash); `PolishExecutorTest` additions for each failure row in section 7; `PolishFlowTest` (phone step accepted once, unknown id refused, backup round trip); a scan test that no source outside `LocalPolish*` imports `com.google.ai.edge.litertlm`.

**Differential (PR 2):** the app and the server guards give the same verdict on every row of the shared fixture and on every (input, output) pair saved in the test run folder.

**Network check (every LiteRT LM version bump, and before release):** the symbol and string check above on the shipped `.so`; and on the owner's phone, with airplane mode on, polish 20 sections on the phone step and confirm they succeed and the usage record shows no connection.

**Device checklist (PR 8, owner phone, and one 6 GB phone if available):**
1. Weak phone gate: on a phone below 5.5 GiB the row is disabled with the reason and nothing downloads.
2. Download on Wi Fi, kill the app at 40 percent, reopen, resume to the end, "Checking", Ready. Airplane mode mid download shows a network failure and resumes later.
3. Corrupt the file by one byte (debug build): "Check model" fails, the step shows "Download the model".
4. Polish a Tamil, a Hindi, an Arabic and a mixed note with the step first in the flow: text stays in script, History shows "This phone".
5. Put a failing cloud step first and the phone step second: the phone polishes (sticky), the trace shows both.
6. Private take and "Phone and my server only" both on: the phone step still runs.
7. Heat: three long takes in a row; confirm the step is skipped when the phone reports a severe thermal state and the notice says why.
8. Cancel mid section: the keyboard stays responsive, `:polish` is gone from the process list within 5 seconds.
9. Low memory: open a heavy app, then polish; the step fails as "engine unavailable" and the take keeps its original words with Retry.
10. Remove the model: space comes back, the step shows "Download the model".

**Quality (PR 3 on the phone):** rerun the 45 passage set on the phone (GPU and CPU) with the shipped prompt suffix, and compare with the desktop table. If any language's script kept falls under 95 percent or the guard refuses more than 20 percent of its passages, stop and report to the owner before PR 5.

---

## Spike results (PR 3)

### What PR 3 added
* `LocalPolishEngine` (the interface), `LiteRtLocalPolish` (the one file that imports the runtime) and `PolishPrompts.phone()` (the shared Light prompt byte for byte, then the script rule of section 8). The pins and the "only one file imports the runtime" scan are in `LocalPolishPromptAndImportTest`.
* A harness that exists only in the side by side `spike` build type (`src/spike`): `LocalPolishSpikeActivity` runs in the `:polish` process, so its memory figure is the engine's own. It loads a model file you pushed by hand, runs five fixed notes (English, Tamil, Hindi, Arabic, mixed Tamil and English) through the Light prompt plus the script rule, and judges every answer with `FaithfulCleanup.validate` (which runs `ScriptGuard` and the negation and number guards), exactly like a cloud answer. No release or plain debug build contains it, and the release manifest has no new permission.
* The runtime is `litertlm-android:0.18.1`. The network check of section "Privacy" was repeated on this version: the arm64 library has 337 undefined dynamic symbols, none of them a socket, resolver, TLS or HTTP function, and no analytics or crash reporting string.
* Findings that change PR 5: (1) the runtime can hold a request for ever, so `polish` takes a deadline and the service must be able to kill `:polish`; on the emulator a GPU backend whose OpenCL library is missing answered every request with an error through the stream and then stuck inside a native call that no Kotlin deadline can interrupt; (2) the runtime's benchmark object is not reachable from Kotlin in 0.18.1, so decode speed is counted from the stream (one callback per decode step); (3) the AAR ships no R8 rules and calls its Kotlin classes from native code, so `proguard-rules.pro` keeps `com.google.ai.edge.litertlm.**`, but only `-if` the engine wrapper is live (PR 5); (4) with no OpenCL library the GPU backend falls back to WebGPU over Vulkan. (5) the release APK grows by the 22.2 MB native library in both flavors, not 10 to 14 MB (section "APK size and storage"); the owner may want to weigh that against the 39 MB app before PR 8.

### Requirements this spike adds for PR 5
* **A model file is untrusted input to a native parser.** The only containment is the `:polish` process boundary, so PR 5 checks the pinned SHA-256 (or the `.ok.json` marker plus the exact size) before every load, never trusting a file by name.
* **On a timeout, kill the `:polish` process.** Do not close the conversation or the engine while a native call is running (use after free risk). The 0.18.1 harness closes the conversation after `cancelProcess()`, which is acceptable for a measurement only.
* **Never log user text.** The harness logs only its fixed sample notes; the service must log counts and timings, never a section or an answer.

### How the owner measures on the Samsung
The measurement is a separate "spike" build: it installs next to the normal BabbleScribe (package `dev.sudharsana.babblescribe.spike`, name "BabbleScribe Spike"), so your notes, settings and the release app are not touched. It is debuggable, which lets `adb run-as` write the model into its private folder. It is never part of a release. Remove it afterwards with `adb uninstall dev.sudharsana.babblescribe.spike`, which also frees the 2.6 GB.

From the desktop with the phone connected over USB (developer options and USB debugging on; adb is at `$ANDROID_HOME/platform-tools/adb`):
1. Build and install: `./gradlew :app:assembleOssSpike`, then `adb install -r app/build/outputs/apk/oss/spike/app-oss-spike.apk`.
2. Get the model (2,588,147,712 bytes, SHA-256 `181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c`) from `https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/3d48132a00cf76de57d926de30f5c5c5ed9b8c0d/gemma-4-E2B-it.litertlm` and check it with `sha256sum`. The phone needs about 3 GiB free.
3. Put it in the spike app's private folder, streaming so the phone never needs room for two copies:
   `adb shell run-as dev.sudharsana.babblescribe.spike mkdir -p files/models/polish`
   `adb exec-in "run-as dev.sudharsana.babblescribe.spike sh -c 'cat > files/models/polish/gemma-4-E2B-it.litertlm'" < gemma-4-E2B-it.litertlm`
   Check: `adb shell run-as dev.sudharsana.babblescribe.spike sha256sum files/models/polish/gemma-4-E2B-it.litertlm` prints the same digest.
4. Run one backend per start, because peak memory only ever rises inside a process. Force stop between runs:
   `adb shell am force-stop dev.sudharsana.babblescribe.spike`
   `adb shell am start -n dev.sudharsana.babblescribe.spike/dev.sudharsana.babbleflow.LocalPolishSpikeActivity --es backend cpu`
   Keep the screen on and the app in front until the screen text shows the results (a minute or two on a phone). Then the same with `--es backend gpu`. `--ei deadline 120` sets the seconds allowed per note (default 300). Only adb can start the screen (it requires the DUMP permission), so no other app can.
5. Read the results: the screen shows them, and the files are `adb exec-out run-as dev.sudharsana.babblescribe.spike cat files/polish-spike/result-cpu.json > result-cpu.json` (and `result-gpu.json`). The log tag is `LocalPolishSpike`.
6. For battery and heat, run the CPU backend three times in a row (force stop between) and compare the thermal status, battery temperature and battery percent lines of the first and last run. The five notes are about 700 characters in total, so this is indicative only.
7. Send the two JSON files back. The numbers go into the table below.

What the numbers mean: `loadMs` is the engine start (section 6 expects up to 10 seconds), `firstTokenMs` is prefill (it includes the engine's first run warm up on the first note), `tokensPerSecond` is decode speed counted from the stream, `peakRssKb` is the engine process's peak resident memory (the model file is memory mapped, so part of it is shared page cache), `verdict` is the guard's judgement and `polished` is the text the app would keep.

### Results: x86_64 emulator, not representative
Run 2026-11-08 on the project's preview emulator (Android 15, x86_64, 6 GB RAM, 4 cores, software GPU) on a desktop with load average above 30, with the real model (size and SHA-256 matched the pin and the Hugging Face header). These numbers say the engine loads and answers; they say nothing about a phone.

| Backend | Load | First token (note 1, others) | Decode | Peak resident memory | Guard verdicts |
|---|---|---|---|---|---|
| CPU | 6.1 s | 7.2 s, 3.8 to 5.6 s | 13 to 23 tokens per second | 1.79 GB | 4 of 5 accepted |
| GPU | engine started (WebGPU on a software Vulkan device) | none | none | 1.0 GB at the stall | no answer: every request failed with "Can not find OpenCL library on this device", then a native call stuck |

Per note, CPU: English refused (the model rewrote "Thursday, no sorry, Friday morning" as "Thursday, or Friday morning"; the negation guard refused it and the original words are kept, which is the guard doing its job); Tamil, Hindi and Arabic accepted with every word in its own script (the model left the foreign filler sounds "அம்" and "اممم" in, since the Light prompt names English fillers); mixed Tamil and English accepted, English words stayed in Latin letters and the Tamil stayed in Tamil.

### Results: the owner's Samsung
Not measured yet. The table is filled from the JSON files of the steps above.

| Device | Backend | Load | First token | Decode | Peak memory | Temperature and battery | Verdicts |
|---|---|---|---|---|---|---|---|
| (owner's phone) | CPU | | | | | | |
| (owner's phone) | GPU | | | | | | |

---
## Decisions and what remains open
Decided by the owner on 2026-11-07 (listed under "Owner answers") or accepted as proposed:

| Question | Decision |
|---|---|
| Google code in the oss build | Both flavors, with the oss contents stated in section "Privacy" |
| Memory gate | 5.5 GiB total memory as proposed, the speed test is the real check |
| Model host | Hugging Face first, owner mirror second, same pin (section 3) |
| Polished and Custom on the phone | Light only, said plainly in the UI; Polished only after a safer prompt passes the 45 passage test with no guard escapes |
| Backend in the cache identity | GPU and CPU results share the cache |
| Negation words for Tamil, Hindi and Arabic | A follow up PR, before the phone step ships |
| Mixed text | Refused: the section keeps its original words |
| Play paperwork | Confirmed in the pre Play review |
| Step position | Last in an existing flow, the only step in a new one |
| Slow phones | Usable, with a warning |

**Still needed from the owner:** the mirror steps listed in section 3 (approve R2, create the bucket, upload, enable public read for one object, give the URL), and the `/egm:egm-review` of this document. Nothing else is open.

## Review date
After PR 3 reports the phone measurements, or 2027-01-31, whichever comes first.
