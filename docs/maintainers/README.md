# Maintainer notes

Process notes for anyone who works on the code, a maintainer or a coding agent. The rules are in [AGENTS.md](../../AGENTS.md) and the direction of the work is in [ROADMAP.md](../../ROADMAP.md).

The folder `docs/maintainers/local/` is ignored by git. It is where a maintainer keeps notes about their own devices and setup, and nothing in it is published. Never copy anything from it into a tracked file, a commit message, a pull request or a comment.

## How the work is tracked

* Every change is one small pull request from a branch named `feat/…`, `fix/…`, `docs/…`, `ci/…` or `chore/…`. Nothing is pushed to `main`.
* The pull request body says what changed, why, and how it was tested. The template is `.github/pull_request_template.md`.
* `CHANGELOG.md` holds one line per change a person using the app would notice, under `## Unreleased`. Nothing goes there for tests, CI or docs. Released sections are frozen (see "CHANGELOG.md" in `AGENTS.md`).
* A change that needs design decisions starts as a design in `docs/designs/` or a decision record in `docs/adr/`. The code pull request links it.
* A change that touches crypto, backup and restore, anything that leaves the phone, the accessibility service, permissions or the parsing of untrusted input gets an independent security review (see `AGENTS.md`, Workflow).

## Running the checks

The full gate is in `AGENTS.md`, Build and test. While you work, run only the test classes for what you changed and name the flavor, for example `./gradlew :app:testOssDebugUnitTest --tests '<class>'`. Notes on tests that are known to be sensitive to load are in [testing.md](testing.md). The checks that must pass on a real phone before a feature is switched on are in [device-checks.md](device-checks.md).

For docs changes:

* `scripts/check-brand.sh`
* `python3 -I scripts/render_privacy.py --check`
* `python3 -I -m unittest discover -s scripts/tests`

The brand job in `.github/workflows/build-apk.yml` runs the full list of script checks: the brand check, `py_compile`, the unit tests above, the privacy check, `scripts/check-listing.sh`, `scripts/check_test_seams.py` and `scripts/check_locales.py`. Run the ones that fit your change.

`docs/privacy.html` is generated from `PRIVACY.md` by `python3 -I scripts/render_privacy.py`. Never edit it by hand. The website is maintained separately, and the privacy page there must be updated when `PRIVACY.md` changes.

## Releases

The steps are in [docs/RELEASING.md](../RELEASING.md), with a short list in `AGENTS.md`. Run `python3 -I scripts/check_model_pins.py` first; it needs the network and is not part of CI. Before a release, the release script checks the tag, the version, `CHANGELOG.md` and a clean tree (`scripts/build-release.sh`, `scripts/check_release_version.py`). A Google Play upload is done by hand in Play Console by the maintainer.

## Where things are

* Feature behaviour: `docs/BACKUP.md`, `docs/SNIPPETS.md`, `docs/DICTIONARY.md`, `docs/HISTORY.md`, `docs/WRITING.md`, `docs/PROVIDERS.md`, `docs/INSIGHTS.md`, `docs/ARCHITECTURE.md`.
* Designs and decisions: `docs/designs/`, `docs/adr/`.
* Wording for screens and strings: `docs/GLOSSARY.md`.
* Release and signing: `docs/RELEASING.md`.
* Play listing text and its checker: `play/listing/` (one folder for each language), `scripts/check-listing.sh`.
* Release manifest pin: `scripts/check_play_manifest.py` with `play/manifest-allowlist.json`.
* Dated reports kept as history: `docs/archive/`.
* Older design documents and decision records may name files that no longer exist, such as the removed `HANDOFF.md` and phone lab pages. They record the plan as it was when written.
* Accepted limits that are not bugs to chase are recorded in `docs/adr/0008-google-account-backup.md` (backup flooding by planted key files) and `docs/adr/0010-handoff-phase2.md` (dictionary negation lists, floating mic Undo).
* The paired GPU server lives in its own repository, with its own `AGENTS.md`.

## Lessons that cost time

* A test that passes on the JVM does not prove the code works on a phone. ICU regex and Android Keystore behave differently. When it matters, run the code on a device.
* Treat anything read back from a cloud drive or a backup file as untrusted input. Bound sizes before allocating, verify before writing, and restore through an allowlist.
* A guard that fails closed also needs a way back, and must tell the user.
* Never delete audio on a stale view. A note delete checks again who else shares the recording right before it deletes, under the repository lock, and keeps the audio if any note cannot be read (`NoteDeletion.kt`). Keep that rule for any new delete path.
* Squash merges break stacked pull requests. Rebase the stacked one onto `origin/main` and drop the base's commits.
* A phone measurement on a warm phone in use is not a measurement. Plug it in, let it cool, close other apps and record the battery temperature with each run.
* Kill a process only by its exact process id, never by a name pattern: the pattern can match your own command and other sessions.
* No globe icon and no competitor names in app text, the listing or the site.
* Use one worktree per pull request off `origin/main`. Never run a bare `git stash`, which every worktree shares.
