# Polishing model choice, and polishing and writing in setup

* **Author:** Sudharsana
* **Date:** 2026-11-20
* **Status:** Approved by the owner on 2026-11-20 ("Looks great. Go ahead and implement the plan"), with the plan's recommendations taken for decisions D1 to D5 (section 3). Implemented through PR E (Polished on the phone for Gemma 4 E4B, results in section 5.1).
* **Builds on:** [onphone-polishing.md](onphone-polishing.md) (the "This phone" step, its downloader, gates and guards). The plan behind this doc is `reports/Polishing model options plan.md`.

---

## 1. The problem

* **One model, chosen for you.** The app picks one on phone polishing model, the largest Gemma 4 file the phone's memory allows (`LocalPolishGate.pick`). Users never see a choice. Gemma 4 E2B is 2.6 GB and E4B is 3.7 GB. Both are slow to download and heavy for a phone, while much smaller open models now run 1.5 to 7 times faster.
* **Polishing is hidden during setup.** First run sets up speech, the microphone, a practice take and the floating mic. Polishing and writing are only found later in Settings, where the owner finds the options confusing. A new user does not learn that the app can tidy their words.

## 2. Goals and non goals

**Goals**
1. The Models screen lists several downloadable polishing models, each with size, a speed label (Fastest to Slowest), the languages it passed, and the styles it may run. The user picks the one the "This phone" step uses.
2. A model enters the catalog only after it passes the test set in `tools/polish-eval/` (section 5).
3. A model allowed Polished or Custom runs that style on the phone. Others stay Light, as today.
4. First run gets a "Polishing and writing" step: pick a style, pick and download a phone model (or skip), and see where writing tools run.
5. Existing installs behave exactly as before until the user picks another model.

**Non goals**
* Training or fine tuning any model.
* Redesigning the Settings, Providers or Polishing flow screens (the owner will revisit that later).
* Writing tools on the phone model. Rewrite, drafts and voice commands keep using a connection or the paired server.
* Upgrading the LiteRT LM runtime (stays 0.19.1).

## 3. Decisions (owner approved the plan's recommendations)

| # | Decision |
|---|---|
| D1 | Gemma 3 1B and 270M are left out: gated behind a Hugging Face login, and hosting a copy would bind users to the Gemma Terms. |
| D2 | A new user's recommended model is the fastest catalog model that passed for their app language and fits their phone. Existing users keep their model. |
| D3 | LFM models may be offered if they pass. Their licence (LFM Open License, free under 10 million US dollars yearly revenue) is shown in the model sheet and on the licence screen. |
| D4 | A short list: at most 5 models in the catalog. |
| D5 | Polished and Custom run on the phone for models that passed those styles. |

## 4. Technical plan

### 4.1 Catalog fields (`LocalPolishModels.kt`)

`LocalPolishModel` gains fields, all with defaults that keep the two Gemma 4 entries behaving as today:

| Field | Type | Meaning |
|---|---|---|
| `speedRank` | Int | 1 is fastest. Drives the label and the list order. |
| `speedLabel` | enum `FASTEST, FAST, BALANCED, SLOW, SLOWEST` | Derived from rank across the catalog, never stored. |
| `licence` | enum `APACHE_2, LFM_OPEN` | Picks the licence text and the note in the model sheet. |
| `languages` | Set of language codes, empty means all | Languages the model passed. A take in another language skips the phone step for that take, original words kept, notice "Not polished on this phone: this model does not handle <language>". |
| `styles` | Set of style ids | Styles the model passed. Always contains `light`. |
| `thinkingOff` | Boolean | Send `enable_thinking = false` and strip any thinking text. |
| `freshEnginePerTake` | Boolean | Close and recreate the engine for every request (Qwen3.5 and LFM carry state across conversations in this runtime). |
| `preferredBackend` | `GPU` or `CPU` | The backend the pinned file was measured on; the other is the fallback only if the card shows it works. |

### 4.2 The saved choice

* The "This phone" polishing step stores the chosen model id in its existing `FlowStep.model` field. Empty means "automatic" (today's rule).
* `LocalPhoneModel.choose` order: the saved model if it is in the catalog, fits the phone and is installed; else today's rule (installed fitting model first, then the largest that fits).
* An unknown saved id (a model removed from a later catalog) reads as automatic.
* `LocalPolishChoice.recommended(device, language)` returns the fastest catalog model that fits the phone and passed that language (D2). It is used by setup and by the Models screen's "Recommended" badge, never to change a saved choice.

### 4.3 The runtime (`LiteRtLocalPolish.kt`, host and service)

* For `thinkingOff` models, every message is sent with `extraContext = mapOf("enable_thinking" to false)` (the LiteRT LM 0.19.1 template variable; `ThinkingConfig` can be a silent no op, issue 3415). The reply has any `<think>...</think>` block and any thought channel text removed before the guards see it.
* For `freshEnginePerTake` models, the host closes the engine and loads it again for every request, because each section is its own conversation and the request carries no take boundary. Every section gets the engine start allowance in its deadline, since every section pays the load.
* The service passes the model's `preferredBackend` to the loader.

### 4.4 Styles on the phone (`LocalPhoneStep.kt`)

* Before PR E the step always sent `PolishPrompts.phone()` (Light plus the phone rules). Now: when the chosen style is Polished and `PolishStyles.POLISHED` is in `model.styles`, the step sends the shared Polished prompt, then `PHONE_SUFFIX`, then `PHONE_CORRECTIONS` (`PolishPrompts.phonePolished()`). Every other case sends `phone()`. When Polished or Custom was chosen and Light ran instead, the take's note says "Polished as Light on this phone" or "Custom as Light on this phone".
* Custom stays off the phone for every model.
* The output guards are the ones the server path already uses for Polished (`FaithfulCleanup.validate`), so they are unchanged.
* The cache revision includes the style the phone sent and the model id.

### 4.5 The Models screen

```
Polishing models                          runs on this phone, nothing is sent
  Gemma 4 E2B      Fastest   2.6 GB   Light            Recommended  [Download]
  Gemma 4 E4B      Slowest   3.7 GB   Light, Polished  Needs 8 GB of memory
```

* One row per catalog model, ordered by `speedRank`.
* A model the phone cannot run shows the gate reason and no Download.
* Tapping a downloaded model makes it the "This phone" step's model (writes `FlowStep.model`). If the flow has no phone step, the existing "Use it for polishing" row stays.
* The row opens a sheet: size, speed (measured on this phone once it has run, else the published figure), languages, styles, licence, Remove.
* Settings, About gets "Model licences": the licence text of each downloaded polishing model.

### 4.6 First run: "Polishing and writing" step

`SetupStage` gains `POLISH("Polishing and writing")` after `MODEL` and before `MIC`; `COUNT` becomes 6. It appears on the phone path of guided setup, which is the path that stays in setup.

```
Step 3 of 6 · Polishing and writing

Tidy your words
After you speak, BabbleScribe can remove fillers like "um", fix punctuation
and capitals, and keep your meaning.

Style
  ( ) Off
  (•) Light      fillers, punctuation, capitals        (recommended)
  ( ) Polished   also fixes grammar and smooths sentences

Polish on this phone
  LFM2.5 350M · 249 MB · Fastest · Recommended       [Download]
  Choose another model
  Nothing is sent anywhere.

Writing tools
  Rewrite, reply drafts and voice commands use your own server or a
  cloud key. Set them up any time in Settings, Writing.

                                         [Back]  [Continue]
```

* **Style:** writes `PolishStyles.PREF_STYLE`. Off disables the polishing flow (`PolishFlow.enabled = false`). Polished is offered even if the recommended model is Light only; the step note under it says "On this phone, <model> uses Light polish."
* **Download:** starts the background download of the recommended model (the existing `startPhoneModelDownload`, with the metered network question) and adds the "This phone" step to the polishing flow with that model id. Downloading continues while the user goes on to the microphone step. Choosing a model in setup is the user's explicit choice, so adding the step here is consistent with "downloading on the Models screen never adds a step".
* **Choose another model:** opens the same list as the Models screen.
* **Not now:** Continue without downloading changes nothing in the polishing flow.
* **Writing tools:** text only when no writing connection exists; if one exists it names it ("Writing uses <name>").
* Back from MIC returns to POLISH; Back from POLISH returns to MODEL.
* A phone that fits no model (off arm64 or too little memory) shows the reason and skips the model block; style still shows (it applies to the server or cloud steps added later).

## 5. Which models enter the catalog

Measured with `tools/polish-eval/` (100 passages, the phone Light prompt, LiteRT LM 0.19.1, thinking off):

1. **Safe:** all of numbers kept and not invented, negation kept and not added, names kept, script kept, on at least 95 percent of the passages of each language it is offered for.
2. **Useful:** changes at least 60 percent of the dictation passages, and leaves at least 8 of the 10 clean passages unchanged.
3. **Per language:** `languages` lists only the languages that met 1 and 2.
4. **Styles:** Polished and Custom each need their own run at the same safety bar.
5. **Phone check:** loads and answers on the owner's S26 Ultra with the pinned file and backend.

Every new entry is pinned by Hugging Face commit URL, exact bytes and SHA-256, and only `litert-community` repositories are used. The Qwen3.5 file `*_dynamic_wi8_afp32.litertlm` is excluded by name (it needs runtime 0.20).

### 5.1 Results (2026-11-20)

Light, phone prompt, passed of 100:

| Model | Passed |
|---|---|
| Gemma 4 E2B | 99 |
| Gemma 4 E4B | 99 |
| Qwen3 1.7B | 98, but it returned the input unchanged on 74 of 90 dictation passages |
| Qwen2.5 1.5B | 87 |
| Qwen3 0.6B | 38 |
| LFM2.5 1.2B | 33 |
| LFM2.5 350M | 10 |
| Qwen3.5 0.8B | 4 |
| Qwen3.5 2B | 2 |

Qwen3.5 does not stop on runtime 0.19.1.

Self corrections resolved, of 18, and median seconds per passage on a desktop CPU:

| Model | Resolved | Median seconds |
|---|---|---|
| Gemma 4 E2B | 1 | 1.9 |
| Gemma 4 E4B | 11 | 4.7 |

Polished, passed of 100:

| Model | Passed |
|---|---|
| Gemma 4 E2B | 94 |
| Gemma 4 E4B | 97 |

The failures were almost all Tamil with English words, which the script guard refuses. E2B is below the 95 percent bar.

Custom, passed of 30 each:

| Model | Shorter | Bullets | Formal |
|---|---|---|---|
| Gemma 4 E2B | 27 | 30 | 25 |
| Gemma 4 E4B | 28 | 30 | 22 |

The shorter and formal instructions dropped negations and numbers.

Speed on the owner's S26 Ultra (spike build, Light prompt, 5 notes, 2026-11-20):

| Model | Runs on | Tokens per second | Seconds per note | Load seconds |
|---|---|---|---|---|
| Gemma 4 E2B | GPU | 45 to 47 | about 1 | 9.6 |
| Gemma 4 E2B | CPU | 13 to 18 | 5 to 6 | 4.3 |
| Gemma 4 E4B | GPU | 20 to 21 | 2 to 3 | 17.8 |
| Gemma 4 E4B | CPU | 10 to 13 | 11 to 13 | not measured |

E4B on the GPU kept all 5 notes and fixed every self correction. On the CPU one mixed note timed out at 300 seconds while the screen was off, so the app keeps the GPU first. The measured speed matches the catalog labels: E2B is the faster model.

Outcome: only the two Gemma 4 models enter the catalog. E4B runs Light and Polished. E2B runs Light. Custom stays off the phone.

## 6. Alternatives considered

* **Keep one automatic model, switch the default to a smaller one.** Rejected by author: the owner asked to see and choose models with speed labels.
* **Offer Gemma 3.** Rejected by author: gated download, Gemma Terms duties (D1).
* **Train our own small model.** Rejected by the owner on 2026-11-20 ("skip the plan to retrain entirely").
* **Run writing tools on the phone model.** Deferred: larger change to the rewrite paths; revisit with the Settings cleanup.

## 7. Security and privacy

* New downloads keep the existing trust anchor: HTTPS, pinned commit URL, size and SHA-256 checked before the file is used. `@security-auditor` reviews the catalog PR and the runtime PR.
* No text leaves the phone for the "This phone" step. Setup adds no network call beyond the model download the user starts.
* Licence texts ship inside the app (no fetch).

## 8. Detailed implementation plan

PRs merge one at a time after CI and, where marked, a security audit.

| PR | Title | Files | Why |
|---|---|---|---|
| A | docs: polishing model choice design | `docs/designs/polish-model-choice.md`, `docs/designs/onphone-polishing.md` (link) | This doc |
| B | feat: per model runtime options for phone polishing | `LocalPolishModels.kt` (new fields, defaults), `LiteRtLocalPolish.kt` (thinking off, strip thinking text, backend), `LocalPolishHost.kt` / `LocalPolishService.kt` (fresh engine per take), new `ThinkingText.kt` (pure stripper), tests `LocalPolishModelsTest`, `ThinkingTextTest`, host tests | Lets non Gemma models run correctly. Audit. |
| C | feat: choose the phone polishing model | `LocalPhoneStep.kt` (`choose` reads the saved model), new `LocalPolishChoice.kt` (`recommended`, speed labels), `ModelsPolishing.kt` (list and sheet), `PolishFlowScreen.kt` (phone step shows the model), `ModelLicences.kt` + licence texts in `res/raw`, `SettingsScreen.kt` (About row), strings and locales, tests | The chooser |
| D | feat: polishing and writing step in setup | `GuidedSetup.kt` (stage, back order, count), new `SetupPolishStep.kt` (the screen), `PolishFlow.kt` (helper to add the phone step with a model), strings and locales, tests `GuidedSetupTest`, `SetupPolishStepTest` | Setup visibility |
| E | feat: Polished and Custom on the phone for capable models | `LocalPhoneStep.kt`, `PolishPrompts.kt` (phone variant per style), `AutomaticCleanup.kt` (note text), tests | D5 |
| F | Folded into PR E | The results table is section 5.1 | No new models entered the catalog, so there was nothing else to ship. |

Verification for every PR: `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`, `python3 scripts/check_locales.py`, `./scripts/check-brand.sh`, CI green. After F: a pre-release build tested on the S26 Ultra (setup on a fresh install, each model downloads, verifies, polishes English and Tamil, speed labels match measured speed).
