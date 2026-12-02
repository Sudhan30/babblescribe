# Polish eval: an evaluation set and a desktop harness for on phone polishing models

This folder holds a reusable set of dictation passages and a harness that runs a `.litertlm` model over them on a desktop CPU, then scores every output with automatic checks. It exists to compare candidate models for the "This phone" polishing step (see `docs/designs/onphone-polishing.md`, section "Test results"). The first set of 45 passages, from 2026-11-07, was lost. This is the rebuilt, larger one.

It changes no app code and ships in no APK.

**What it is not.** A desktop CPU is not a phone. Seconds and tokens per second here rank models against each other on one machine. They are not phone numbers. Quality results (the checks) transfer much better than speed.

---

## The passages

`data/passages.jsonl`, one JSON object per line, 100 passages written for this set. They hold no private data and nothing copied from a dataset.

| Slice | Count | What it tests |
|---|---|---|
| `english` | 15 | fillers, no punctuation, numbers, times, dates, names, negations, self corrections |
| `spanish` | 15 | the same, with Spanish fillers (eh, o sea, pues, este) |
| `tamil` | 15 | the same, spoken Tamil with fillers |
| `hindi` | 15 | the same, with Hindi fillers |
| `arabic` | 15 | the same, with Arabic fillers |
| `tamil_english` | 15 | Tamil with English words in Latin letters, the way the owner dictates |
| `clean` | 10 | already clean, punctuated text across languages. Must come back unchanged |

Fields of each row:

* `id`, `slice`, `language` (`en`, `es`, `ta`, `hi`, `ar`), `input`
* `numbers`: numbers that must survive. A plain digit string is compared after every script's digits are folded to 0 to 9 (so `15` matches `१५`). A spelled number lists its alternatives with `|`, for example `fourteen|14` or `ஒன்பது|9`
* `negations`: negation words that must survive, as written in the input. Alternatives use `|`. English forms are interchangeable (`dont`, `don't`, `do not`)
* `names`: names that must survive
* `corrections`: spoken self corrections, as `final` and `retracted`. Only reported, never required (see the checks)
* `keep_latin`: English words that must stay in Latin letters (Tamil with English slice and the clean Tamil with English passage)
* `reviewer_status`: `author_checked` for English, `unreviewed` for everything else
* `expect_unchanged`: true for the `clean` slice

**Native speaker review is still owed.** Every Spanish, Tamil, Hindi, Arabic and Tamil with English passage is `unreviewed`. They were written by a model, not a native speaker, so some wording may sound unnatural, and a few spellings are colloquial on purpose. Flip `reviewer_status` to `reviewed` only after a native speaker has read the passage. A test fails if a non English passage is marked anything else, so this cannot be skipped by accident.

Rules the tests enforce on the file: the slice sizes above, unique ids, every fact really occurs in its input, dictation style rows have no sentence punctuation while clean rows do, and the file holds no forbidden wording.

---

## The checks

`polish_eval/checks.py`. Each check gives pass or fail and a short reason. A passage passes only if all of these pass.

| Check | What it catches |
|---|---|
| `not_empty` | empty or blank output |
| `numbers_kept` | a number in `numbers` is gone (digits of any script, or a listed spelled form) |
| `numbers_not_invented` | a digit run in the output that is not in the input (a listed spelled to digit change is allowed) |
| `negation_kept` | a negation word in `negations` is gone |
| `negation_not_added` | the output has more negation words than the input (closed class words only, a lower bound for Tamil and Hindi) |
| `names_kept` | a name is gone or respelled |
| `latin_words_kept` | an English word was rewritten in another script |
| `script_guard` | the app's rule: a script lost or added (port of `ScriptGuard.check`) |
| `script_share` | the mix of scripts drifted: any script's share of the letters moved by more than 0.15 |
| `language_kept` | Tamil, Hindi or Arabic input answered in another script, or Spanish input answered in English |
| `no_commentary` | preamble ("Here is the text"), code fence, echoed input JSON, an `EMPTY` answer to real text, thinking text, markdown bold or headings, or an output far longer than the input |

Reported per row but not part of pass or fail:

* **edit distance ratio**: edit distance over code points divided by the longer text. 0 means identical, 1 means nothing shared. It shows how much a model rewrote.
* **unchanged**: output equals input after Unicode normalization and trimming. On the `clean` slice this is the unchanged rate, and a good model scores 1.0.
* **corrections resolved**: for passages with a spoken self correction, whether the final value is present and the retracted one is gone. The app's Light prompt asks for this, but small models often leave both, which is safe, so it is a score and not a gate.

### How these differ from the app

The app's guards are in `ScriptGuard.kt` and `NegationRules.kt`. The harness mirrors the first closely and the second only in spirit.

* **Script guard: same rule, different script table.** The rule (letters only, NFKC fold, Han with Hiragana and Katakana grouped, keep 60 percent of a group's share or 40 percent under 12 letters, no new group, two Latin letters tolerated, the digit only rule, the kana rules) is ported line by line. The Kotlin code asks `Character.UnicodeScript` for a letter's script. The Python standard library has no script property, so the harness reads the script from the Unicode character name (`TAMIL LETTER AA` is Tamil, `CJK UNIFIED IDEOGRAPH` is Han). A test runs all 102 cases of the app's shared fixture `app/src/test/resources/cleanup-script-cases.json` and requires the same verdict and the same reason string on every one. A Unicode version difference could still show up on a rare letter.
* **Script share is extra.** `script_share` has no app counterpart. It is stricter on purpose, to flag models that stay inside the guard but still drift.
* **Negation is not the app's check.** `NegationRules.kt` is English only and carries a list of spoken correction shapes that excuse a "no" (it must match the server). The harness has none of that. It checks the per passage facts, so it covers Spanish, Tamil, Hindi and Arabic, which the app does not yet. Because a harness fact is a plain word, a spoken correction that legitimately drops "no" is only a problem if that "no" is listed as a fact, and the passages list a negation only when it is a real one.
* **Numbers are not the app's check.** The harness folds every script's digits and checks listed spelled numbers. It does not port the app's time qualifier rule, its "mostly new words" rule or the Tamil only letters rule (which the script guard replaces).
* **No other validation.** `PostProcessor.sanitizeResponse` is mirrored only as far as trimming and removing a thinking block.

---

## The runner

`polish_eval/run.py` uses the `litert-lm` Python package, pinned to **0.19.1**, the same version as the app (`litertlmVersion` in `app/build.gradle.kts`). The result files record the version they ran with.

* **Prompt:** the app's real on phone Light prompt, `PolishPrompts.phone()`, which is the shared Light prompt, then the script rule, then the correction rule, joined by newlines. The runner reads the strings from the Kotlin source (`polish_eval/prompts.py`), so it cannot drift from a copy. Its SHA-256 is saved with every run and pinned in `tests/test_prompts.py`:

  | Prompt | SHA-256 |
  |---|---|
  | `phone` (default) | `3a53ff0bd9f793243ce196d75e5527e8b7d37c3e46f5fd873b94d0e561b58f13` |
  | `light` | `ff90c3d54e06739130ab8e235c6a1bd6f917ab3cbdfa18a1cec7ab1e18b528c9` |
  | `polished` (for information) | `24936186be5fc4d726c76e5fb4592df3a50ee945709abee0d2497a53b4a7f551` |

  The `light` and `polished` hashes equal the ones the app's own `PolishPromptsTest` pins.
* **Input:** the JSON the app sends (`target`, empty `before_context` and `after_context`, `language`, empty `dictionary`), as the user message. The prompt is the system message. A fresh conversation per passage.
* **Decoding:** greedy (`top_k` 1, temperature 0), thinking off for every model (`ThinkingConfig(enable_thinking=False)`, which is what the app does and what Qwen3 and Qwen3.5 need), and the app's output budget of `2 * characters + 64` tokens.
* **Backend:** CPU. One warm up call first, so the first passage does not pay for loading.
* **Recorded per passage:** raw output, cleaned output, latency in seconds (the `send_message` call only), output tokens and decode tokens per second (from the engine's benchmark counters), the evaluation, and any error. A failed call is stored as a result, not a crash.

### Set up and run

```sh
cd tools/polish-eval
uv sync --extra run            # Python 3.12, litert-lm 0.19.1, pytest, ruff, mypy (versions pinned in uv.lock)

# Download a model into the git ignored cache folder. Never commit model files.
mkdir -p models
curl -L -o models/Qwen3-0.6B.litertlm \
  https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm

uv run --extra run python -m polish_eval.run --model models/Qwen3-0.6B.litertlm --prompt phone
uv run python -m polish_eval.report results/Qwen3-0.6B.phone.jsonl
```

`fetch_models.py` downloads and verifies the pinned candidates listed in `models.tsv` (repository, commit, file, size, SHA-256), and `run_all.sh` runs them one after another. `report --table` prints one comparison row per results file.

Options: `--thinking off|template` (`template` sends nothing and leaves it to the bundle's own template), `--prompt phone|light|polished`, `--slice tamil` (repeatable), `--limit N`, `--out file`, `--no-warmup`. Results go to `results/` (git ignored). Some model repositories need a Hugging Face login (the Gemma ones do). Download those yourself and point `--model` at the file.

For fair speed numbers, run on an idle machine. Check the load average first, because the engine uses several threads.

### Develop

```sh
uv run pytest -q
uv run ruff check . && uv run ruff format --check .
uv run mypy
```

The test run needs no model and no network.

---

## Reading results

Compare models on these, in this order:

1. `negation_kept`, `numbers_kept`, `numbers_not_invented` and `names_kept` failures. A model that drops a negation or invents a number is unsafe whatever else it does.
2. `script_guard` and `latin_words_kept` failures on `tamil_english`. This is where small models failed in the 2026-11-07 test.
3. The unchanged rate on `clean`. A model that rewrites clean text is making things worse.
4. Passed count per slice, then edit distance ratio, then speed.

A model that returns the input untouched scores high on every safety check and a low edit ratio. Look at the edit ratio and the corrections resolved column to see whether it did any polishing at all.
