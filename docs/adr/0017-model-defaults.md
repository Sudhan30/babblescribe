# ADR-017: Model defaults: a bundled preference list, a strict refusal check and one tap

## Status
Accepted (2026-12-09). The owner chose the concept "two choices, one door" on 2026-12-08 and delegated the detailed decisions. The full design is [simple-by-default.md](../designs/simple-by-default.md); this ADR records its model defaults part. The simple path it serves is [ADR-0016](0016-simple-by-default.md). Code is described by symbol, never by line number.

---

## Context

* **One fixed default per preset.** Every cloud preset carries one model id in code (`ConnectionPreset.speechModel` and `ConnectionPreset.textModel`, picked by `ConnectionPreset.modelFor`), returned by `defaultModel(connection, task)`. `defaultModel` is pure, takes no Context and runs during composition: the step sheet calls it for its hint on every recomposition.
* **A retired model fails without a way out.** Nothing changes a default until a release. A saved step whose model was retired fails with "Speech settings need attention. Check the connection, model and language." (`Problems.speech` for `BAD_REQUEST`). The floating mic "Settings" button opens Connections, not the step. `FlowNotice.Reason.SETUP` exists and is never produced.
* **The refusal signal is loose.** `OpenAiTranscriptionEngine.mentionsModel` counts any JSON error whose message, code, param or detail contains "model". That includes the common 400 "This model's maximum context length is ...". `GeminiSpeechEngine` flags a 400 or 404 whose message says "model". Only the sample test (`SpeechSample`) reads the flag (`modelHint`) today. A message, a step status or a dropped step that hangs on this signal would drop working polishing steps.
* **A wrong polishing message.** A cloud polishing 422 becomes "rejected" in `AndroidDictationCleaner.classify` and reads "Polishing changed too much, so your original words were kept", which is wrong for a refused model.
* **Owner decisions (2026-12-08).** Model lists come only from each service. No list file is hosted by the developer. The simple path never shows a model id ([ADR-0016](0016-simple-by-default.md)). `docs/designs/custom-models.md` already rejects a remote catalog the owner hosts, and PRIVACY.md says there is no developer operated server.
* **Service lists are not a safe source for a default.** Their shape and completeness differ: Anthropic pages 20 models, Gemini text asks for no page size, Deepgram never lists the bare name `nova-3`, Ollama lists tags with a suffix. A resolver that needs a match in a list would show model names to a new user on any of these.
* **Few presets have a second choice.** Only OpenRouter and Groq have a sensible second model today, for speech and for text: four lists. Only the OpenRouter and Deepgram model lists are public; the other services need a key to list, or have no list at all.
* **Save sends nothing today.** A list request after Save would send the key, and up to about 935 KB (the OpenRouter text list on 2026-12-08) on mobile data during first run.

### Latency budget

| Work | Budget |
|---|---|
| Default model on the simple path | 0 network requests; a constant read |
| The strict refusal check | runs only on a failed call, over the error body already read and capped; well under 1 ms |
| Added time per take | 0 ms |
| The one tap | user driven: one flow save and no request; the next take or Retry uses the new model |

---

## Decision

### 1. A bundled preference list for the four presets with a second choice

* **New asset** `model-defaults.json` (working name) beside `usage-prices.json`, read the same way. It holds a version and, for each of OpenRouter speech, OpenRouter text, Groq speech and Groq text, an ordered list of exact model ids. Every other preset keeps its single fixed id and gets no list.
* **Proposed entries.** A maintainer confirms each second choice on the service's pricing page as the same or a lower price class, and says so in the pull request:

| Preset and task | First (today's default) | Second |
|---|---|---|
| OpenRouter speech | `openai/whisper-large-v3` | `openai/whisper-large-v3-turbo` |
| OpenRouter text | `meta-llama/llama-3.3-70b-instruct` | `openai/gpt-oss-120b` |
| Groq speech | `whisper-large-v3` | `whisper-large-v3-turbo` |
| Groq text | `llama-3.3-70b-versatile` | `openai/gpt-oss-120b` |

* **Exact ids only.** Never "newest", never "cheapest", never a pattern across families, never an id that ends in `:free`. A new model becomes a default only when a maintainer adds its id in a release. The text list serves polishing and writing, which both read the text default.

### 2. `defaultModel` stays pure

* `ConnectionPreset.speechModel` and `ConnectionPreset.textModel` stay plain text and stay equal to the first entry of their list. `defaultModel` keeps its signature, takes no Context and reads no storage, so it can keep running during composition.
* A unit test pins each preset field to the first entry of its list in the asset. The duplication is accepted so that `defaultModel` stays pure, while the asset is the one file the weekly check and the iOS app read.
* The second choice is read from the asset only when a refusal needs it (section 5), outside composition.

### 3. No list request on the simple path

* The simple path always uses the first entry. It never asks a service for its list and never shows a model id. Save stays free of network requests.
* The full list stays where it is today: behind Advanced, in the step sheet's "Choose from latest models", requested only on that tap.

### 4. The strict rule for calling a failure a refused model

A failed call counts as a refused model only when one of these holds:

| # | Signal |
|---|---|
| 1 | HTTP 404, and the JSON error mentions the model (`error.message`, `error.code`, `error.param` or `detail` contains "model") |
| 2 | the JSON `error.code` is exactly `model_not_found` |
| 3 | the JSON `error.param` is exactly `model` |
| 4 | a Gemini call answers 404 and its error message mentions the model |
| 5 | a Deepgram call answers 400 or 404 and its `err_msg` mentions the model |

* **Never a refusal:** a plain text or HTML body; any body that says "maximum context length", whatever its other fields say; a language error; any 422 that meets neither signal 2 nor 3; every other failure. These keep today's generic text, and the step's health does not change.
* **One shared function holds the rule** (working name `ModelRefusal`). `OpenAiTranscriptionEngine.classify`, `GeminiSpeechEngine`, `DeepgramSpeechEngine` and the polishing path's `httpFailure` all call it. It replaces `mentionsModel`.
* **No new failure kind.** The flag stays `modelHint` on `SpeechOutcome.Failed`, now strict, and the kind stays `BAD_REQUEST`. No new trace code, so History and Export diagnostics need no change. The sample test (`SpeechSample`) gets the same strict answer.
* **Polishing.** A strict refusal marks the step as never working again for the run (`PolishExecutor.neverWorksAgain`), and nothing else does. A 422 from a cloud polishing step that is not a refusal reads as a setup problem, no longer "Polishing changed too much". A 422 from the paired server keeps its meaning: the server's own guard refused the words.

### 5. One tap replaces a refused model, and nothing switches silently

* **The notice names the service:** "(service) did not accept the model this step uses.", with exactly one action:
  * a preset with a second choice: "Use (name)", where the name is `friendlyModelName` of the first entry in the list that is not the refused model;
  * any other preset, or no other entry: "Choose a model" (`rerun_choose_model`), which opens that step's model sheet behind Advanced. The route table gains an argument that names the step.
* **The tap changes only that step's model**, through `SpeechFlows.updateStep` or `PolishFlows.updateStep`. Changing a step's model needs no new consent (docs/PROVIDERS.md). The Recorder keeps the audio and its Retry, so the path is "Use (name)", then Retry.
* **Nothing switches silently.** No step changes model without that tap. The flow keeps moving to the next step the user agreed to (ADR-0002 section 3, "Bad request"). There is no persisted skip.
* **Words reused:** the switch notice uses `flow_reason_setup` ("%1$s needs setup") through `FlowNotice.Reason.SETUP`; the trace keeps `trace_fail_bad_request` ("setup problem"). Cloud errors avoid the words "speech model", which already mean a phone model and would send people to Models. New strings ship in all nine languages.

### 6. A weekly check in the repository, honest about what it covers

* **New workflow** (working name `model-freshness.yml`): a weekly schedule plus `workflow_dispatch`, a GitHub hosted runner, actions pinned by SHA, `contents: read`, no secrets. It never writes files, pins, defaults or pull requests.
* **New stdlib script** (working name `scripts/check_model_defaults.py`) reads the asset and:
  * fetches OpenRouter's public speech and text lists with no key, and fails when an entry of an OpenRouter list is missing, or the first entry has an `expiration_date` within 30 days;
  * fetches Deepgram's public list with no key, and fails when no Nova 3 name is listed for the Deepgram default;
  * reads a small table in the repository of known upstream retirement dates, kept by hand from the services' notices, and fails when any preset default retires within 30 days;
  * warns when `usage-prices.json` is more than 120 days old.
* **What it covers, said plainly** in the script header, the workflow and docs/RELEASING.md: live checks for 2 of 8 cloud services (OpenRouter and Deepgram). Groq, OpenAI, Gemini and Together need a key to list, and ElevenLabs and Sarvam have no list, so those six are covered only by the hand kept retirement table. OpenRouter shows no retirement date for some models whose upstream date is known, so the table covers those too.
* `scripts/check_key_pages.py` stays out of this failing job: bot blocks on key pages would be noise that hides the real warning.
* **Who hears about it.** A failed scheduled run emails whoever last changed the schedule line. GitHub turns schedules off after 60 days with no repository activity. docs/RELEASING.md says both and how to turn it back on.

### 7. Parked

| Item | Why parked |
|---|---|
| A stored model list cache | offline browsing is a new capability; a cached list can offer the model that was just refused; it needs drop rules for a key change and an address change. Today's behaviour stays: the list lives only while the sheet is open |
| Learning what a model can do (word times, the language field, the Gemini thinking setting) | each is a new capability, and the Gemini change reverses a deliberate rule that no model is sent a setting it rejects |
| Prices, "new" badges or retirement dates in the picker | OpenRouter mixes price units (per second, per hour, per token); dates are missing for some models whose retirement is known, so a missing date would look like safety |
| Preference lists for other presets | no candidate has been checked by a maintainer |
| Picking the second choice from a list already in hand (the `/models` answer of a key check) | helps only Groq at first use; the weekly check warns before a default goes away |

---

## Alternatives Considered

| Option | Pros | Cons | Latency impact |
|---|---|---|---|
| A list file hosted by the developer | defaults change without a release | the owner said no on 2026-12-08; every phone reveals its address to the host; a supply chain and kill switch target; breaks "no developer operated server" | one request at app start |
| A list request after Save, then the first preference the list contains | the default follows the service | a new request that carries the key; up to about 935 KB on mobile data in first run; incomplete lists give no match and put model names in front of a new user | up to 5 s on Save |
| A silent switch to the next model on a refusal | zero taps | the user gets a model they never saw, with possibly different accuracy (the Groq second choice is less accurate) or price; a false positive switches a working step | none |
| Keep the loose "mentions model" rule | catches more refusals | the context length 400 would drop working polishing steps and tell the user to change model | none |
| Turn `speechModel` and `textModel` into lists in code | one source | breaks `textOnly`, the editor's reads and six test files; gives the weekly check and iOS no JSON to read | none |
| A new `FailureKind` for a refused model | explicit | History shows an unknown code and Export diagnostics drops it; more files change | none |
| Repository secrets for keyed services in the weekly job | covers more services | not approved by the owner; secrets in a public repository's schedule; billing exposure | none |

---

## Consequences

* **New files:** the asset with its test, the workflow, the script and its offline fixture tests under `scripts/tests` (run by the existing brand job, as `test_check_key_pages.py` is). No new dependency. Nothing new is stored on the phone, and the app sends no new request, so PRIVACY.md does not change for this ADR.
* **Tests that change:** `OpenAiTranscriptionClassifyTest` and `GeminiSpeechEngineTest` (oss) where they assert the loose `modelHint`; the `SpeechSample` cases; `PolishExecutorTest` and the polishing notice tests for the cloud 422 text.
* **Docs:** docs/PROVIDERS.md (what happens when a model is refused); docs/RELEASING.md (the weekly check, its coverage and the 60 day rule).
* **Upgrade:** saved steps keep their model. Nothing changes until a refusal, and then only by the user's tap. **Downgrade:** nothing is stored; an older build ignores the asset.
* **iOS:** the asset and the refusal cases, written as a table, are the spec.
* **Risks that remain:** maintainers must keep the lists current; the weekly check is blind to six of eight services except through the hand kept table; GitHub can turn the schedule off; a service that changes its error shape falls back to the generic text, which is the safe direction.

---

## Testing

* **Classifier cases from real bodies:** the context length 400 is not a refusal; a `model_not_found` 404 is; a 400 with `param` `model` is; a Gemini 404 that names the model is; a Deepgram 400 whose `err_msg` names the model is; a language 400 is not; an HTML 404 is not; a cloud polishing 422 that is not a refusal never reads "Polishing changed too much". Mutation check: put the loose rule back and the context length case must fail.
* **Asset:** exactly four lists; exact ids; no `:free`; no duplicates; each first entry equals its preset field.
* **The one tap:** it offers the first entry that is not the refused model; a preset without a list offers "Choose a model"; the tap saves only that step's model and never another step; dismissing saves nothing.
* **The simple cloud path** makes no list request (a local server stub sees zero list calls).
* **Weekly script fixtures, offline:** an OpenRouter list with each entry, without one, with an expiry in 10 days; a Deepgram list with and without a Nova 3 name; a retirement table hit; an old price table.

---

## Review Date
2027-03-31, or the first time the weekly check fails, whichever comes first.
