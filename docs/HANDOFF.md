# Handoff: where BabbleScribe stands (2026-11-27)

For the next coding agent (written for Gemini taking over from Claude). Read `AGENTS.md` first for the rules. This file is the state of the work. Update it in the same PR whenever you finish something significant.

---

## Start here: the state in five lines

* `main` was at `ddc237fc` when this was written (release 0.31.1 plus three features merged since). The gap fix batch described under "Open work" is in progress, so a few small fix PRs may be open.
* Last release: 0.31.1 (version code 57), a GitHub pre-release signed with the release key. The owner has not yet uploaded 0.31.0 or 0.31.1 to Play.
* Merged since 0.31.1 and not yet released: **Finished look** (a visual pass), **Guided connection setup** (Get a key, Paste key, Sign in with OpenRouter) and **Share audio in** (off in release builds until the owner's device gate).
* A review of `main` by fresh eyes (the Neon handover) produced a list of gaps, and a batch of fixes for them is in progress. The report lives only on the owner's machine; it is described in words under "Open work".
* What is left is mostly **owner only items** and **phone checks** (section "Open work").

---

## Released

All releases are GitHub **pre-releases** (oss flavor), signed with the release key (certificate SHA-256 `69:F9:A8:5E…`). 0.15.0 is still marked Latest on GitHub.

| Version | Code | What it added |
|---|---|---|
| 0.18.0 to 0.29.0 | | Versions, Transcribe again, polishing styles, Undo, snippets, dictionary suggestions, the warm theme, polishing flow with fallback, Sarvam and Deepgram, On this phone only. See `CHANGELOG.md`. |
| 0.30.0 | 48 | Polishing on this phone (Gemma 4 E2B or E4B). First Play upload (closed test). |
| 0.30.1 to 0.30.5 | 49 to 53 | Meeting fixes, on phone timings, load the speech model once per take, warm up polishing while you talk, one Models screen, pinned model downloads |
| 0.30.6 | 54 | Gemini as a speech step, LiteRT LM 0.19.1 |
| 0.30.7 | 55 | Choose the phone polishing model; Polished style on E4B; setup step for polishing and writing |
| 0.31.0 | 56 | One Notes list (History and Library merged), shorter bar with one large record button, motion and swipe to pin, language toggle, Quick Settings tile and widget, find who spoke after a meeting (on phone and ElevenLabs), Omnilingual 300M and Nemotron 3.5 speech models, Settings in the order a recording travels, deleting a note deletes its audio |
| **0.31.1** | **57** | Fixes across recording, notes, settings and setup: tap the language name on the floating mic to switch, a Later button on the speaker count sheet, the Polish my dictation switch on the Polishing page, notifications and labels in the user's language, safer Cancel and Discard, ask before losing unsaved edits, and a rating prompt on Play. See `CHANGELOG.md`. |

### 0.31.0 details

* GitHub: `https://github.com/Sudhan30/babblescribe/releases/tag/v0.31.0`, target `75b0f8d`. The APK was downloaded back; checksum and signer both verified.
* Play bundle: `BabbleScribe-0.31.0-play.aab`, kept outside the repo. Signed with the **release** key (see "Play" below for why), verified by `scripts/verify-bundle.sh`. <!-- brand-legacy -->
* After the owner uploads it: add a row `56 | 0.31.0 | <date> | <track>` (and `57 | 0.31.1` for that upload) to the "Last Play upload" table in `docs/RELEASING.md`, ask whether 0.30.6 and 0.30.7 were ever uploaded (the table still shows only code 48), then delete the `.aab`.

---

## Play

* App "BabbleScribe: Voice Typing", `dev.sudharsana.babblescribe`, personal developer account. Closed test approved for 0.30.0. A personal account needs 12 testers for 14 days before production.
* **App signing key is our release key** (`69:F9:A8:5E`), set through PEPK, so GitHub APKs and Play installs update each other.
* An upload key was generated (`babblescribe-upload.p12`) but is **not registered** with Play: a bundle signed with it was rejected. Until the owner registers it, sign Play bundles with the release key. Code 47 was burned by that rejection.
* The owner uploads by hand in Play Console. There is no service account, so no agent can upload.
* `RELEASE_TAG=vX.Y.Z scripts/build-release.sh --bundle` needs `$JAVA_HOME/bin` on `PATH`, otherwise `verify-bundle.sh` exits 127 after the `.aab` is written.
* "What's new" text: keep it under 500 characters, user facing only.

---

## Feature status

Design records: `docs/adr/` (ADRs) and `docs/designs/` (EGM design docs). Each lists its PR sequence.

| Area | State |
|---|---|
| Navigation redesign (`docs/designs/navigation-redesign.md` plus `notes-list.md`, `notes-delete-rule.md`, `settings-and-routing.md`, `record-bar-and-motion.md`) | **Done.** All 18 code PRs merged (#273 to #298), follow ups #299 to #301. |
| Language toggle (ADR-012, `docs/designs/language-toggle.md`) | **On in release** since #290. Works on the recorder and the voice keyboard. Since 0.31.1 a tap on the floating mic's language name switches the pair (it was read only before). Open questions Q3 (change Whisper's language without a reload) and Q4 do not block. |
| Speaker labels, meeting notes (ADR-011) | M1 to M7 merged. M7 sends the whole meeting to ElevenLabs Scribe once (AAC). **DM6** (one real 60 to 120 minute call with the owner's key) decides AAC or WAV. |
| On phone polishing (`onphone-polishing.md`, `polish-model-choice.md`) | Done. Only Gemma 4 E2B and E4B passed the evaluation. Polished style runs on E4B; E2B polishes as Light. |
| On phone speed (`onphone-speed.md`) | S1 to S3a merged. **S3b** (reuse the polishing instructions between takes, #269) is merged but **debug only**: the one phone run showed reuse slower (18.9 s vs 10.2 s to first word) and free memory dropped to 2059 MB, below the 2.5 GiB rule. Needs a repeat on a cool idle phone. |
| Quick Settings tile and widget (`quick-tile-and-widget.md`) | Done (#262). |
| Connections and polishing flow (ADR-004) | PRs 0 to 6 done. PR 8 (delete keys of merged profiles) is not done. Check PR 7 (writing and voice commands use connection and model) against `WritingConnectionChooser.kt` before starting it. |
| Google account backup (ADR-008) | All code merged, **debug only** (AGENTS.md invariant 8). Owner steps in `docs/RELEASING.md` come first. |
| Add your own speech model by link (`custom-models.md`) | Design **Proposed**, not approved. Do not build. |
| Share audio in (ADR-015, `docs/designs/share-audio-in.md`) | **Merged, switched off in release.** Eight PRs (0 docs, then 1 to 6) plus security follow ups #368 (shared recordings stay shared when cleanup fails) and #369 (harden the shared origin list). `share_audio_enabled` is false on `main` and true in debug and spike builds. The owner's device gate (`docs/phone-lab.md`, "Device gate: Share audio in") comes first; then **SA PR 7** flips the flag and is the only PR that does. Parts live in `K/LiveWork.kt`, `K/TranscriptSource.kt`, `K/ImportStaging.kt`, `K/AudioImportDecoder.kt`, `K/ImportDecodeService.kt` (process `:import`), `K/ShareJobs.kt`, `K/ShareImportRuntime.kt`, `K/ShareImportService.kt`, `K/ShareRoutes.kt`, `K/ShareAudioActivity.kt` and `K/ShareSheet.kt` (`K/` is `app/src/main/kotlin/dev/sudharsana/babbleflow/`). Verify those names against the tree before relying on them. Play Console texts for it are in `docs/play-meeting-declarations.md`. |
| Finished look (`docs/designs/finished-look.md`) | **Merged**, 11 PRs: foundation components, Settings, pickers as bottom sheets, a note opens as a page, Home and the bottom bar, flows, First Run, Insights, empty states, and the cleanup of remaining strings (#367). Not yet released. |
| Guided connection setup (`docs/designs/guided-connect.md`, ADR 0013 and 0014) | **Merged**, 7 PRs: Get a key and Paste key in the browser panel, key checks per provider, the text menu action Use as connection key (#357), asset links and the sign in return page on babblescribe.com (#362), and Sign in with OpenRouter (#364). Active on `main`, not yet released. Phone checks: `docs/phone-lab.md`, "Device checks: guided connection setup". |
| Test infrastructure | #370 makes Robolectric load its native graphics once per test JVM, with a guard test, to fix the graphics mode failures seen when many UI tests share a JVM. CI runs on GitHub hosted runners; if a CI job runs out of memory, check the Gradle heap setting in `gradle.properties` first. |
| Site and privacy page | Live at `https://babblescribe.com/privacy/` (Cloudflare Worker, `scripts/build_site.py`). Redeploy when `PRIVACY.md` changes in a release. |

---

## Open work, in priority order

1. **Neon gap fix batch (in progress).** Fresh eyes reviewed `main` and wrote a report of gaps, each with a severity, the user facing symptom and the evidence in the code. The report is a local file on the owner's machine only, so it is not linked here. The fixes go in as small PRs by area (setup and connections, sharing, the player, reliability, meeting notes, strings in the eight locales, and documentation drift). Check the open PR list before starting anything in those areas, so you do not duplicate a fix.
2. **Owner only items (no action for you):**
   * Upload 0.31.0 and 0.31.1 to Play, then add rows to the "Last Play upload" table in `docs/RELEASING.md` (it shows only code 48) and ask whether 0.30.6 and 0.30.7 were ever uploaded. Delete the `.aab` afterwards.
   * Run the phone checks in `docs/phone-lab.md`: the Share audio in device gate (which unblocks SA PR 7) and the guided connection setup checks.
   * DM6: one real 60 to 120 minute ElevenLabs call with the owner's key, to decide AAC or WAV.
   * Tamil native review of polishing output and stopwords (there is no Tamil UI locale; it blocks nothing).
   * Roll the Cloudflare API token that deploys babblescribe.com.
3. **After the device gate: SA PR 7**, which turns `share_audio_enabled` on in release. Then cut the next release (it carries Finished look, Guided connection setup and Share audio in) and follow the Play Console steps in `docs/play-meeting-declarations.md`.
4. **S3b repeat on the phone.** E4B and E2B, GPU, Light and Polished, 3 runs each, phone plugged in, cool and idle. Then a docs PR with the numbers and a decision on whether `reusePrompt` leaves debug. Use a unique applicationId suffix, because other sessions uninstall the shared `.spike` app. Revert any leftover Gradle edit (applicationId suffix `.s3r`) before committing from an old worktree. <!-- brand-legacy -->
5. **Other phone checks.** The M7 encoder check against the current code, and bottom bar label screenshots at the owner's font scale (1.15) and in landscape (labels must stay at 9 sp or more, `BAR_LABEL_MIN_SP`).
6. **Accepted Lows from #301, not done:** the batch delete of leftover audio holds the repository lock for the whole batch (chunk at about 25 ids if it ever matters; it is a one time cleanup); a throw in the middle of that batch loses the count and skips `forgetKept`; no test for `save` throwing after `wrote = true`.
7. **Google backup activation** and **ADR-004 PR 8** when the owner asks.

---

## The owner's phone (Galaxy S26 Ultra)

* Reached over **wireless adb**: `$ANDROID_HOME/platform-tools/adb` (not on `PATH`). Find it with `adb mdns services`. If it is missing, the phone is asleep or Wireless debugging is off; ask the owner to turn it on (pairing codes expire in about a minute, so pair at once).
* Wireless debugging does **not** need a cable. Only measurements need the phone plugged in (heat and battery change the numbers).
* **Never install over, clear or uninstall `dev.sudharsana.babblescribe`** (the owner's daily app with their notes) or `dev.sudharsana.babblescribe.r` (their side by side test copy). Use a debug build with its own applicationId suffix.
* The phone has a Work profile (user 10). Install with `--user 0`.
* Leave settings as you found them: `svc power stayon usb` (value 2), font scale 1.15, no `wm size` or `wm density` override.
* One phone, many sessions: take a lock file before using it and release it after. Never run two phone jobs at once.
* Emulators for checks that do not need real hardware: `docs/phone-lab.md`.

---

## How the last agent worked (keep doing this)

* **Design before code** for anything with design decisions: the EGM flow in the owner's global instructions (`/egm:egm-brainstorm`, `/egm:egm-draft`, `/egm:egm-review`, `/egm:egm-resolve`). The owner runs the slash commands; tell them the exact command. The owner approves the design in a PR before code.
* **Independent review:** a separate session that did not write the code reviews every security sensitive PR, given the code and not the author's conclusions. Fix every Medium before merge.
* **CI runs on GitHub hosted runners** (checks `android` and `brand`), with the Gradle and Robolectric caches restored. A cold run takes 22 to 28 minutes; the Android jobs run in parallel. Pull requests run in parallel and a newer push cancels the older run on the same branch.
* **Merge:** once review is clean and both checks pass, `gh pr merge N --squash --match-head-commit <full sha>`. Read back the merge commit.
* **Releases:** follow `AGENTS.md` and `docs/RELEASING.md`. Run `python3 -I scripts/check_model_pins.py` first (needs the network; 35 files, 0 failed on 2026-11-23).
* **Processes:** kill only by exact PID, never `pkill -f` (it matches itself and other sessions). Never `./gradlew --stop`. The one exception is the CI workflow, which runs it on a single use GitHub hosted runner just before it saves a cache.
* **Worktrees:** make a worktree off `origin/main` per PR (`git worktree add ../<name> -b <branch> origin/main`). Never use a bare `git stash`; the stash is shared between worktrees. <!-- brand-legacy -->
* **Writing:** no dashes as separators, never the words translate or translation, no globe icon, no competitor names, they/them for the owner.

---

## Known limits (accepted and documented, not bugs to chase)

* **Google backup flooding.** Someone with write access to the owner's Google Drive can keep backups paused by re-planting junk key files. The app notifies the user, never deletes the real key pair, and the remedy is Start over (ADR-008).
* **Dictionary suggestions.** Negation lists are common forms per script, not a grammar. An unlisted negative ending, especially romanised Tamil or Hindi typed in Latin letters, can still be offered as a suggestion. The card shows exactly what will be saved, and nothing is saved without a tap (ADR-010 section 4).
* **Floating mic Undo.** Typing in the few milliseconds between Undo's last check and the edit can be overwritten. App-defined spans such as mention chips are invisible to accessibility, so a few rich fields may look plain.
* **Flaky tests (fixed and mitigated, 2026-11-07).** Reproduce by running the suite beside 16 `yes > /dev/null` CPU spinners (kill them by exact PID); the same tests never fail on an idle machine.
  * `HistoryGoogleDeleteTest` failed every time, not only under load: it asserted the "History cleared" message at once, but the clear runs on an IO thread and the message reaches the paused main looper only when the test idles it, and the message can sit below the fold. It now waits with `waitUntilIdling` and scrolls to it.
  * `UsageHardeningTest` read the SQLite rows from the test thread while the usage sink deleted on its own thread (`SQLiteException`). It now waits on the prefs mark and reads the rows once the delete is done.
  * `SuggestTitleUiTest` had an assertion straight after `waitForIdle()` that needed the looper idled, and shared `answer` and `sent` across threads without visibility.
  * What is left is a Compose and Robolectric race, seen in about 1 of 150 tests under load: a result that loaded off the main thread was assigned, the worker threads are idle, and the tree still never shows it (a wait of 60 seconds, `waitForIdle`, `idleFor` and `sendApplyNotifications` did not help). `SuggestTitleUiTest`, `PolishSampleScreenTest` and `SnippetsScreenTest`, `HomeScreenshotTest`, `KeyboardInsetsTest`, `LayoutRegressionTest`, `KeyboardUndoTest`, `PlayClientsTest`, `PlayFlavorTest` and `InsightsUiTest` therefore use `RetryOnComposeRace`, which reruns the test on a fresh compose rule on a Compose wait timeout or on a `CalledFromWrongThreadException` from the recomposer, or on Espresso `AppNotIdleException`, or on a Compose internal precondition `IllegalStateException` (top frame `InlineClassHelper`, seen once in `InsightsUiTest`, cause not reproduced; the retry prints its stack to stderr) (the rule also lifts the 60 s idling policy to 120 s) (the test interceptor can recompose on the IO worker that resumed the composition). It catches only those two. Add it to another screen test only after you see this signature (timeout with idle `DefaultDispatcher` workers in the dump), never to hide a failed assertion.
  * `waitUntilIdling` now defaults to `WAIT_MILLIS` (20 s). A passing wait returns at once, so the budget costs nothing.

---

---

## Where things are

* **Feature behaviour:** `docs/BACKUP.md`, `docs/SNIPPETS.md`, `docs/DICTIONARY.md`, `docs/HISTORY.md`, `docs/WRITING.md`, `docs/PROVIDERS.md`, `docs/ARCHITECTURE.md`.
* **Designs and decisions:** `docs/designs/`, `docs/adr/`.
* **Release and signing:** `docs/RELEASING.md`.
* **Phone and emulator checks:** `docs/phone-lab.md`.
* **Play listing text and its checker:** `play/listing/en-US/`, `scripts/check-listing.sh`.
* **Release manifest pin:** `scripts/check_play_manifest.py` with `play/manifest-allowlist.json`.
* **Paired GPU server:** separate repo `Sudhan30/babbleflow-server`, its own `AGENTS.md`. <!-- brand-legacy -->

---

## Lessons from this project (they cost real time)

* **A test passing on the JVM is not proof it works on a phone.** ICU regex and Keystore behaviour differ. When it matters, run the code on the Android emulator or the phone.
* **Treat anything read back from Google Drive or from a backup file as attacker controlled.** Bound sizes before allocating, verify before writing, and restore through an allowlist.
* **"Fail closed" has to include recovery.** A guard that refuses on a count an attacker controls also needs a way for the count to come back down, and must notify the user.
* **Never delete audio on a stale view.** Deleting a note rechecks who shares the recording right before the delete, under the repository lock, and keeps the audio if any note cannot be read (#300). Keep that rule for any new delete path.
* **Squash merges break stacked PRs.** Rebase dropping the base's commits.
* **A long poll loop in one tool call never reads incoming messages.** Keep waits in background jobs and check messages between them.
* **Background completion notices did not reliably reach worker agents.** Run long gates in the foreground and read their results.
* **A phone measurement on a warm phone in use is not a measurement.** Plug it in, let it cool, close other apps, and record battery temperature with each run.
