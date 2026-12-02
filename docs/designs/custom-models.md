# Design: bring your own speech model (add an on phone model from a link)

## Status
Accepted (2026-11-08). The owner approved the design and chose the recommended answer for every decision.

Revision 2 (2026-11-08) folded in every MUST and SHOULD finding of the security review (verdict APPROVE WITH CHANGES). Written before any code, from `origin/main` and PR #175 (resumable background downloads). A short ADR (next free number after ADR-011) records the decisions in the docs PR.

Owner's goal: "the list is not the exhaustive list, it's some of the things that we do recommend, but they can bring in their own preferable models", "so we are not constantly updating every time an open source model comes through".

Naming: code uses `UserModel`, `UserModelRegistry`, `LinkResolver`, `ModelCheckService`. The UI says "Your models" and "Add your own model".

---

## Context

### What the code forces
* **Everything looks up `MODEL_CATALOG`.** About 15 places resolve the chosen model with `MODEL_CATALOG.firstOrNull { it.archive == model_name }` (Settings, Home, Studio, Flow screen, `SpeechFlows.phoneModelFor`, Diagnostics, First run). PR #175 adds more: `activeModels`, `resumePending`, the notification Cancel intent and the job size estimate all search the catalog. A user model needs one resolver used everywhere.
* **Detection is by file name.** `LocalTranscriber.detectModelConfig` guesses from names (`preprocess.onnx` means Moonshine; encoder, decoder and joiner mean NeMo transducer; encoder and decoder mean Whisper; anything else with `model*.onnx` is NeMo CTC). That works for a curated list and is wrong for open input: a Zipformer transducer, a NeMo transducer and Nemotron streaming have the same file names; NeMo CTC, Paraformer, SenseVoice and Zipformer CTC are all `model.onnx` plus `tokens.txt`.
* **The recognizer loads in whatever process dictates**, including the keyboard, once per take (`PhoneEngine` creates and closes a `LocalTranscriber`). sherpa-onnx ends the process (`SHERPA_ONNX_EXIT`) when a model lacks metadata it expects, so a wrong family guess kills the keyboard, not just the load. Confidence high.
* **`BabbleFlowApplication.onCreate` runs in every process.** It deletes `cacheDir/private-voice-*` and starts a `UsageSinks` writer thread. A second process would delete the cache of an active private session and start a second usage writer, so any new process must skip that work.
* **sherpa-onnx 1.13.8, offline recognizer only.** Nemotron needs `OnlineRecognizer` (tracker item 8), planned, not built.
* **Downloads are ready to share.** PR #175 resumes with Range, retries, survives process death, runs as a user initiated job or `dataSync` service. `docs/MODELS.md` does not exist on main; the docs PR creates it.

### Verified on 2026-11-08
* `GET huggingface.co/api/models/<repo>` returns `sha` (the commit), `gated`, `private`, and `cardData` with `license` and `language` (checked on the IndicConformer repo: `mit`, `["ta"]`, `library_name: sherpa-onnx`).
* `GET huggingface.co/api/models/<repo>/tree/<commit>?recursive=true` returns each file's `size`, git blob `oid` (SHA-1) and, for large files, `lfs.oid` (SHA-256). The SHA-256 matched the one pinned in our catalog. Xet backed files still carry `lfs.oid`.
* GitHub release assets carry `digest: sha256:...` only when uploaded after mid 2025: 368 of the 500 assets listed for `k2-fsa/sherpa-onnx` tag `asr-models`. Older archives (for example Moonshine Tiny) have none.

---

## Goals and non goals

### Goals
1. Paste a Hugging Face or HTTPS archive link and get a working on phone model, without an app release.
2. The curated list's bar: pinned content, hardened extraction, nothing executable on disk.
3. Ready only after a load and sample decode in a process that can die safely.
4. Works everywhere a curated model does (Models screen, Speech flow, Transcribe again, last resort).

### Non goals
* Gated or private repos, and sign in tokens (decision 1).
* Model formats other than sherpa-onnx exports (Transformers.js ONNX, ORT flatbuffers, PyTorch, GGUF, TFLite).
* Automatic updates of a user model. A pinned revision stays pinned; to update, add it again.
* Hotwords for user models (dictionary words still apply to polishing).
* Any server run by the app author, or any report of which models people add.

---

## Decision

### 1. Inputs accepted
| Input | Example | Handling |
|---|---|---|
| HF repo | `huggingface.co/<owner>/<repo>` (also `hf.co`) | resolve `main` to its commit through the API, pin that commit |
| HF repo at a revision or folder | `/tree/<rev>` or `/tree/<rev>/<folder>` | pin `<rev>` resolved to a commit; use only that folder |
| HF file | `/blob/<rev>/<path>` or `/resolve/<rev>/<path>` | an archive is treated as an archive; any other file means "use its folder" |
| Direct archive | `https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/<name>.tar.bz2`, or any public HTTPS host | download and extract; GitHub digest used when present |

**Network rules (one dedicated OkHttp client for user models):**
* HTTPS only, in both flavors, with no opt in. Port 443 only; a link with any other port or with user info (`user:pass@`) is refused.
* A custom `Dns` refuses loopback, private (RFC 1918), link local, CGNAT (100.64.0.0/10), IPv6 ULA (fc00::/7) and link local, and unspecified addresses, plus host names ending in `.local`, `.lan` or `.ts.net`. IP literal hosts are refused outright. OkHttp connects only to the addresses this `Dns` returns, so a rebinding answer cannot slip past the check.
* Every redirect hop is checked again by a network interceptor: HTTPS, port 443, no user info, and the same `Dns` rules. HTTPS to HTTP is never followed.
* No cookie jar, no cache, no `Authorization`, no `Referer`, no custom headers.
* Hugging Face handling applies only when `HttpUrl.host` equals `huggingface.co` or `hf.co` exactly (never a suffix or substring match). The GitHub digest lookup applies only when the host equals `github.com`.

**Hugging Face rules:**
* Revisions `refs/pr/*` and `refs/convert/*` (also URL encoded) are refused: pull request and conversion refs can be pushed by people other than the repo owner.
* The card always shows `owner/repo` as typed by the API, so a look alike name is visible.
* The resolved commit SHA is stored at add time and every file URL is `resolve/<commit>/<path>`, each path segment URL encoded.
* Tree paths are validated with the same name rules as archive entries (section 3); a path that fails is ignored, never fetched.
* API answers are capped at 8 MB of JSON and 2,000 entries (at most 5 pages); larger answers refuse the repo.
* Files are checked against `lfs.oid` (SHA-256) or, for small non LFS files such as `tokens.txt`, against the git blob SHA-1 (`sha1("blob <size>\0" + bytes)`). SHA-1 is acceptable here because the commit is pinned and the threat is a swapped file in transit, which needs a second preimage, not a collision. Every download stops at the size the API declared; one byte more fails the file.
* Only the files the detected family needs are downloaded (section 2), never the whole repo. When int8 and full precision files both exist, int8 is chosen, as `findFile` does today. A repo with no `tokens.txt` is refused early: "This is not a sherpa-onnx model. Look for a version whose name includes sherpa-onnx."
* **Gated or private** (`gated` not false, or HTTP 401 or 403): "This model needs a Hugging Face sign in. BabbleScribe cannot sign in to Hugging Face yet." No token support in v1.

**Direct links:**
* Archive formats `.tar.bz2` and `.tar.gz` (commons compress, no new dependency). Zip and xz are refused with a clear message (decision 5).
* Integrity: the GitHub release `digest` when the asset has one (assets are paged; the app reads pages until the name is found, at most 10). Otherwise the user may paste a SHA-256. If they do not, the app hashes what it received, stores that hash and checks against it from then on (trust on first download). The card shows the first 12 characters of that hash and says "No published checksum. BabbleScribe will check that this file never changes after today."
* Resume of an unpinned download sends `If-Range` only with a strong ETag from the first response. A weak (`W/`) or missing ETag means a resume restarts from zero.

**Size:** at most 2 GiB downloaded per model, 3 GiB extracted, the existing caps tightened. Before the download the app needs twice the download size plus 200 MB free, and the total across user models stays under the storage cap (decision 13).

### 2. Model type detection
Detection uses three signals, in order, all read in Kotlin before any native code runs:
1. **File names**, as today, giving candidate families.
2. **ONNX facts** from the pre parse in section 3: `metadata_props` (sherpa exports write keys such as `model_type`, `is_multilingual`, `lfr_window_size`, `vocab_size`) and graph input names (`cache_last_time`, `cache_last_channel` or `cached_*` mean streaming).
3. **The HF card** (`library_name`, `tags` such as `nemo`, `ctc`, `whisper`) as a tie breaker only.

| Family | Files | Recognizer | v1 |
|---|---|---|---|
| Whisper | encoder, decoder, tokens | offline | yes (multilingual from `is_multilingual`) |
| NeMo CTC | model, tokens | offline | yes |
| NeMo transducer | encoder, decoder, joiner, tokens | offline, `nemo_transducer` | yes |
| Moonshine | preprocess, encode, uncached and cached decode, tokens | offline | yes |
| Zipformer transducer | encoder, decoder, joiner, tokens | offline, type "" | yes |
| Paraformer, SenseVoice, Zipformer CTC | model, tokens | offline | yes, if the 1.13.8 Kotlin config exposes them (PR 3 checks) |
| Streaming transducer (Nemotron, streaming Zipformer) | encoder, decoder, joiner, tokens, streaming inputs | `OnlineRecognizer` | after the online path from tracker item 8 ships; until then "This is a live streaming model. BabbleScribe cannot run these yet." |

* **`tokens.txt` is validated in Kotlin:** every line is a symbol and an integer, split at the last space; ids are unique and contiguous from 0; at most 1,000,000 lines; the count equals `vocab_size` from the ONNX metadata when present. Any failure refuses the model before native code reads the file.
* **Override:** the sheet shows the detected type with Change. The override list holds only the families that fit the file set. An override still has to pass the test load.
* **Test load, then ready.** After install (section 3, lifecycle), `ModelCheckService` builds the config, loads the recognizer from the final files and decodes a built in 1 second sample: low level noise generated from a fixed seed in code, so no recording, voice or language is bundled. It passes when the load and decode finish (load under 60 s, decode under 15 s) and the process survives. Empty text is fine for noise. If the first candidate kills the process, the next one is tried, at most three. The config that passed (family, exact file paths, model type, `numThreads`) is stored, and runtime uses that stored config, never the name heuristics.
* **Try it.** Once ready, "Try it" records up to 5 seconds and shows the text, so the user judges quality in their own language.
* **Failure messages** (plain, no codes), besides those above: "This link is not a model page or an archive." "BabbleScribe could not tell what kind of model this is. Choose the type and try again." "The model did not load on this phone. It may need more memory, or it may be damaged." "The download did not match its checksum and was deleted." "This model is larger than 2 GB." "The archive contains program files, so it was refused." "This link points to a private network address, which BabbleScribe does not download from."

### 3. Security and safety

**Extraction (all archive input):**
* Stage under `filesDir/usermodels/.install-<id>`, move into place only after every check (lifecycle below).
* **Names.** Each path segment matches `[A-Za-z0-9._+-]`, is at most 128 characters, and does not start with `.` (so `.`, `..` and hidden files are refused). App owned files use a leading dot (`.verified.json`, `.config.json`), so an archive can never plant a marker or a stored config. Also refused: absolute paths, any path outside the stage after canonicalising, path depth over 4, names that differ only by case, and exact duplicate entries.
* **Entry kinds.** Only regular files and directories. Refused: symlinks, hard links, devices, FIFOs, every sparse kind (`isGNUSparse`, `isOldGNUSparse`, `isPaxGNUSparse`, `isStarSparse`), and PAX or GNU long name headers over 4 KB.
* **Mode bits are never applied.** Files are created with the app's default private mode; nothing is ever marked executable.
* **Caps.** 300 archive entries, 32 written files, 3 GiB written. Per type: `.txt`, `.json` and `.vocab` at most 8 MB each, `.model` at most 16 MB, `LICENSE` at most 64 KB, `.onnx` at most 2 GiB.
* **Bomb guard.** Every decompressed byte counts, including bytes of skipped entries. Once 64 MB has been produced, a ratio over 20 to 1 against the compressed bytes read stops the extraction. The 3 GiB cap applies regardless.
* **Wall clock budget.** Extraction stops after 15 minutes, and every read checks cancel and free space.
* Model files must sit in one folder (the archive root or one top folder); the folder holding `tokens.txt` is the model.

**Allowlist, and nothing executable on disk:**
* Written to disk: `.onnx`, `.txt`, `.json`, `.model` and `.vocab` (sentencepiece), and `LICENSE` as plain text. `.ort` is not accepted (a flatbuffer format the pre parse does not cover). `README.md` is not accepted and nothing from an archive is ever rendered.
* Everything else in an archive (test WAVs, images, `README.md`, `.py`, `.sh`) is skipped while streaming, never written, and counted on the sheet ("3 extra files were not installed").
* Refuse the whole model if any entry is native or managed code by name (`.so`, `.dex`, `.jar`, `.apk`, `.aab`, `.odex`, `.vdex`, `.oat`) or if an allowed file has the wrong content: an `.onnx` must pass the pre parse, `.txt` must be UTF 8, `.json` must parse, and nothing may start with an ELF (`\x7fELF`), DEX (`dex\n`) or zip (`PK`) header.

**ONNX pre parse (Kotlin, memory safe, no new dependency):**
* A streaming protobuf reader walks the **whole** file, seeking past `raw_data` and other large byte fields without reading them. It covers graph `initializer`, `sparse_initializer`, tensor attributes of `Constant` and other nodes (`AttributeProto.t` and `tensors`), and subgraphs (`AttributeProto.g` and `graphs`, as used by `If`, `Loop` and `Scan`), recursively with a depth cap of 16.
* It refuses any tensor with `data_location = EXTERNAL`. External data points weights at another file by path; sherpa exports under 2 GB never use it, and refusing it removes a path traversal class.
* It reads `metadata_props` and graph input names for detection, and refuses truncated or malformed protobuf.
* **What it does not do:** it checks structure and metadata only. It does not validate operators, shapes or tensor contents, and it does not shield the native code. ONNX Runtime treats a model as trusted input; a crafted file can still crash it or exploit a memory bug in ONNX Runtime or sherpa-onnx, running as the app's own user.

**The `:usermodel` process:**
* `ModelCheckService` runs with `android:process=":usermodel"`, `exported="false"`, bound by `Messenger`. The test load runs there, and so does every transcription with a user model (decision 9): PCM goes in over a `ParcelFileDescriptor`, text comes back over the `Messenger`. A crash, an out of memory kill or a `SHERPA_ONNX_EXIT` costs one step in the speech flow (the next step runs), never the keyboard. Cost: about 0.3 s process start on top of today's per take model load.
* **Process hygiene.** `BabbleFlowApplication.onCreate` checks the process name and does nothing in `:usermodel` (no private cache sweep, no `UsageSinks`, no export cleanup). `:usermodel` never writes SharedPreferences, the registry, history or the usage record. The main process is the only writer; `:usermodel` returns results and the main process records them.
* **Runtime watchdog.** The main process gives each take a deadline of 3 times the audio length plus 10 s. When it passes, the main process calls `Process.killProcess` on `:usermodel` and the step fails as a timeout. After 3 crashes or timeouts in a row the model is marked "Did not load" until the user runs Check model; a success resets the count.
* **Memory check.** Before each load, the total model bytes times 1.5 must be under `ActivityManager.MemoryInfo.availMem`. Otherwise the step fails with "Not enough free memory for this model right now" and the next step runs.
* **It is not a sandbox:** same user ID, same files. PR 3a tests a real sandbox (below). Until then this is residual risk.
* A stored config records the engine version; a sherpa-onnx bump re runs the test load before the next use.

**PR 3a spike: `isolatedProcess`.** An isolated process has no access to `filesDir` and no network. The spike opens the model files in the main process and passes `ParcelFileDescriptor`s (or shared memory buffers) through a small JNI entry that hands sherpa-onnx in memory buffers. Passing `/proc/self/fd/<n>` paths is the cheap variant; SELinux likely denies the reopen for isolated apps, so the spike tests it first. If the load, decode and memory numbers pass on two phones, user models move to the isolated process; if not, the design stays as above. The JNI shim is code built into the app, never downloaded.

**Install lifecycle and concurrency:**
1. Download and extract into `.install-<id>`.
2. Hash every file and run all content checks.
3. Atomically rename `.install-<id>` to `<id>`.
4. Test load on those final bytes.
5. Mark ready. The folder is never written again; Check model only reads it.
* A per model generation lock covers Remove, Check model, re add and active dictation. A dictation holds a read lease; Remove waits for it or marks the model "Removing" so no new take starts.
* Remove first renames `<id>` to `.trash-<id>`, drops the registry entry, then deletes.
* At app start the main process sweeps orphan `.install-*` and `.trash-*` folders.
* `<id>` is random (`u` plus 12 hex), never taken from the URL, so it cannot collide with a catalog name or escape the folder.

**Integrity at rest.** Per file SHA-256 is computed at install and stored. Before each load: sizes and the `.verified.json` marker match. A full re hash runs after an app update, after a restore, and from Check model.

**Storage and deletion.** Files live in `filesDir/usermodels/<id>/`, never in cache. Remove cancels any download, deletes the folder, partial files and the registry entry. The Models screen shows the total space user models use against the cap (decision 13). Uninstall removes everything.

**Untrusted strings.** The name, licence and each language come from the repo or the archive. Each is capped at 80 characters, control characters and bidi controls (U+202A to U+202E, U+2066 to U+2069, U+200E, U+200F, U+061C) are stripped, languages must be valid BCP 47 tags and at most 50 are kept. They are shown as plain text only.

**No telemetry.** Nothing reports which links are added.

### 4. Privacy and policy
* **What the app contacts, only when the user taps Check link or Download:** `huggingface.co` (API and files, then its CDN through redirects), `api.github.com` and `github.com` (for GitHub release links, then GitHub's asset CDN), or the host in the pasted link. Each request reveals the phone's IP address and which model was asked for. No account, key or app data is sent.
* **URLs stay out of everything else.** No URL appears in notifications (they show the model name only), in persisted download job data (PR #175's pending list holds the model id only), in Diagnostics, in the usage record or in crash and log text. The usage record and Diagnostics label a user model as "Your model (Whisper)".
* **Stored and backed up as host plus path only.** A query string is used for that one download and never stored. If a link needed it, a later download (after a restore, or a Remove and re add) asks for the link again.
* **PRIVACY.md**, "Model downloads": add the paragraph above, "BabbleScribe cannot check models you add yourself", and that the list of your models (names, hosts and paths) is part of backups unless left out. Regenerate the published page so the daily live policy check stays green.
* **Warning on the add sheet, every time:** "This model comes from someone else. BabbleScribe cannot check what it does, how well it works, or its licence. Add models only from people you trust."

**Google Play:**
* An ONNX model is data run by the ONNX Runtime bundled in the app, with no access to Android APIs. The app never downloads or writes dex, JAR or `.so` code, which keeps it inside the Device and Network Abuse policy. Confidence medium high; the pre Play review confirms.
* Allowing any public HTTPS host is low review risk: the feature downloads model data the user asked for, like any file downloader. A build flag keeps the fallback ready (Hugging Face and GitHub only in the play flavor) if review objects.
* **Data safety: unchanged.** No user data is collected or shared; a download request is not user data under Play's definitions. Confidence medium; the pre Play review re checks.
* No new permission (the download job from #175 covers it) and no new foreground service type. ADR-007 gains a note.

### 5. UX
**Models screen.** Two sections: "Recommended" (the catalog, unchanged) and "Your models". Under "Your models" is an "Add your own model" row, also shown when the section is empty with one line: "Paste a link to a sherpa-onnx model on Hugging Face or to a model archive."

**Add sheet.**
1. Link field with Paste. Optional "Checksum (SHA-256)" behind "More options" for direct links. Button: Check link.
2. "Looking up the model" while resolving, then a summary card: name (editable), source with `owner/repo` and the short commit ("huggingface.co, csndhanasekar/sherpa-onnx-indicconformer-ta-int8, version a41ba03"), or the host and the hash prefix for a direct link; type detected with Change; download size; languages (from the card, or "Languages not stated" with an optional picker); licence ("Licence: MIT", or "Licence not stated. Check the model page."); files to install and any skipped; the warning line.
3. Download. Progress, notification, Cancel and resume come from the shared engine.
4. "Checking the model" (test load), then Ready with Use this model and Try it, or the failure message with Remove.

**Rows in "Your models":** name, type, size, state (Downloading, Checking, Ready, Needs download, Needs the link again, Did not load), and Use, Try it, Check model, Leave out of backup, Remove (today's Remove dialog).

**Speech flow.** The phone step's model picker lists recommended models, then a "Your models" heading with ready user models. The language fit warning is skipped when a model's languages are not stated. Transcribe again and the on phone last resort resolve user models through the same resolver.

All user text is plain, language neutral, has no dashes and never uses the word translate.

### 6. Data model and migration
* **Shared lookup.** `SpeechModels.find(ctx, id)` returns a common `SpeechModelRef` (catalog `Model` or `UserModel`) and replaces every `MODEL_CATALOG.firstOrNull` lookup. The download engine from PR #175 takes a `DownloadSpec` (id, display name, sources, pins, total bytes, install folder, verify step) instead of searching the catalog; the curated catalog maps to specs with no behaviour change.
* **Registry:** a private prefs file `user_models`, key `registry`, JSON with `schemaVersion: 1`, written with `commit()` by the main process only. Each entry: `id`, `name`, `source` (`hf` or `url`), `host`, `path`, `repo`, `folder`, `commit`, `files` (name, size, `sha256`, `pinKind`), `family`, `modelType`, `languages`, `licence`, `addedAt`, `state`, `crashCount`, `generation`, `checkedEngineVersion`, `backup` (true by default).
* **Why not the encrypted store:** nothing here is secret once URLs are host plus path, and a lost Keystore key (common after a device move) would orphan installed models for no gain. Integrity comes from the pinned hashes, not from encryption.
* **Versioning:** a newer `schemaVersion` than the app knows is read only and never overwritten, so a downgrade cannot destroy it. Every field is validated on read like `RoutingBackup` does, including the string rules in section 3; a bad entry is dropped, not crashed on.
* **Backup and restore:** metadata only, never weights. User models ride in the settings allowlist (decision 8), except those marked Leave out of backup. The backup screen says "Includes the list of your own speech models, not the models." After a restore each model shows "Needs download"; Download fetches the pinned commit or host and path and must match the stored hashes. A flow step that names a missing user model waits, as a missing curated model does today.

---

## Alternatives considered
| Option | Pros | Cons | Verdict |
|---|---|---|---|
| Remote catalog JSON the owner hosts | owner curates without a release | a server run by the author (privacy policy says none), still owner work | rejected |
| Import an archive from phone storage only | no network code, works for gated models signed in through a browser | clumsy, no pin from the source | follow up (decision 11) |
| HF token support | gated models | stores a credential that often has write scope | rejected for v1 |
| Refuse a whole archive with any extra file | strictest | breaks real k2-fsa archives that ship test WAVs and READMEs | rejected; skip and count instead |
| Test load in the dictating process | no new process | a bad guess kills the keyboard | rejected |
| Rely on ONNX Runtime to reject bad files | no pre parse to write | ONNX Runtime treats models as trusted input | rejected |
| Generic ONNX speech models | wider choice | each export has its own inputs; sherpa cannot run them | rejected |

---

## Consequences and risks
* A memory safety bug in ONNX Runtime or sherpa-onnx remains reachable by a file the user chose. Until PR 3a lands, the process split limits crashes, not exploitation.
* Detection will miss some exports. The override and the test load keep a wrong guess from being marked ready.
* Unpinned direct links protect against change after day one, not against a bad first download.
* The `Dns` rules block models hosted on the user's own home network or tailnet. That is deliberate in v1; file import (decision 11) is the route for those.

---

## Rollout: small PRs
| PR | Content | Tests |
|---|---|---|
| 1 | refactor: `SpeechModels` resolver and `DownloadSpec` in the #175 engine; no behaviour change. Starts after #175 merges | existing download and resume tests pass unchanged; one test per migrated call site that a catalog id still resolves |
| 2 | feat: hardened extractor (names, kinds, caps, bomb guard, wall clock, magic checks, `.tar.gz`), ONNX pre parse, `tokens.txt` check | adversarial fixtures: `../`, absolute path, leading dot, reserved marker name, symlink, hard link, each sparse kind, 5 KB PAX name, exact and case duplicates, mode 4755 entry, 10 GB bz2 bomb, bomb hidden in a skipped entry, 301 entries, 9 MB `tokens.txt`, `.so` and `.dex` by name, ELF inside `.onnx`, external data in an initializer, a sparse initializer, a `Constant` attribute and a `Loop` subgraph, truncated protobuf, `tokens.txt` with a gap or duplicate id; fuzz the reader for 60 s in CI |
| 3 | feat: `:usermodel` process, process name gate in `onCreate`, detection, stored config, test load, watchdog, memory check, generation lock | Robolectric for detection tables and the `onCreate` gate (no private cache deleted, no second usage writer); instrumented: each v1 family loads; a model missing metadata kills only `:usermodel` and the step falls through; a hung decode is killed at the deadline; 3 crashes mark Did not load; Remove during a dictation waits |
| 3a | spike: `isolatedProcess` with descriptors or buffers through a small JNI entry | load and decode on two phones; `/proc/self/fd` reopen result recorded; adopt only if it passes |
| 4 | feat: `LinkResolver` (HF API, GitHub digest, direct), dedicated client with `Dns` rules, registry with pins | MockWebServer: commit pinning, `refs/pr` refused, blob SHA-1 and LFS SHA-256 checks, oversize file stops at declared size, 9 MB API JSON refused, gated 401, no `tokens.txt`; `Dns` refuses each blocked range, IP literals, `.ts.net`, port 8443, user info; a redirect to a private address refused; weak ETag restarts |
| 5 | feat: Models screen section, add sheet, Try it, Check model, Speech flow picker | Compose tests for each state and message; bidi and control characters stripped; wording check against the section 5 rule; no URL in the notification |
| 6 | feat: user models in backup and restore | restore with missing weights, host plus path only, Leave out of backup honoured, newer schema read only |
| 7 | docs: PRIVACY.md, rendered page, `docs/MODELS.md`, ADR, ADR-007 note, CHANGELOG | privacy live check passes |
| 8 | feat (later): streaming user models, after the online recognizer ships; file import | per their own tests |

Every PR gets a `security-auditor` review; PRs 2, 3, 3a and 4 are security sensitive.

---

## Decisions
Chosen by the owner on 2026-11-08. Each line gives the answer, then the alternative it replaced.

1. **Gated or private Hugging Face models:** not supported in v1. The app says so plainly; file import (decision 11) is the route. Alternative: Hugging Face token support.
2. **Direct links with no published checksum:** allowed, with trust on first download, the hash prefix on the card and the plain notice. A pasted SHA-256 makes the check strict. Alternative: require a checksum for every direct link.
3. **Hosts:** any public HTTPS host. A build flag keeps Hugging Face and GitHub only in the play flavor ready, used only if Play review objects. Alternative: Hugging Face and GitHub only everywhere.
4. **Flavors:** both, play and oss, after the pre Play review confirms the policy reading. Alternative: oss first.
5. **Archive formats:** `.tar.bz2` and `.tar.gz`. Zip is added only if users ask. Alternative: zip and xz too.
6. **Size cap per model:** 2 GB download, 3 GB installed. Alternative: the existing 2 GiB and 4 GiB caps.
7. **Extra files in an archive:** skipped and counted; the model is refused only for executable code. Alternative: refuse any archive with an extra file.
8. **Backup:** the list of user models is backed up as metadata only (host plus path, never query strings) in the settings allowlist, with Leave out of backup per model. Weights are never backed up. Alternative: leave user models out of backups.
9. **Process:** every dictation with a user model runs in `:usermodel` (about 0.3 s more per take). Curated models stay as they are. Alternative: only the test load in `:usermodel`.
10. **Streaming models such as Nemotron:** refused with a clear message until the online recognizer from tracker item 8 ships, then enabled without a new design. Alternative: build the online path first.
11. **Import an archive from phone storage:** yes, as a follow up PR using the same extractor. It is also the route for models on a home network. Alternative: links only.
12. **sherpa-onnx upgrade (1.13.8 to 2.x):** not a prerequisite; its own PR later. Alternative: upgrade first for more families.
13. **Total storage cap across all user models:** 8 GB. Adding a model that would pass it says how much to remove first. Alternative: no total cap.
