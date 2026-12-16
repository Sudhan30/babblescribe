# Roadmap

BabbleScribe is an Android dictation app. This page says where the work is going. Details are in `CHANGELOG.md` and the pull requests.

## The current goal: simple by default

Make the app easy for a new person without removing anything that people already use. No new features.

* Two simple choices in Settings: how BabbleScribe hears you (on the phone, with a cloud key, or with your own server) and whether to polish your dictation.
* Every expert screen stays, behind one Advanced row.
* A guided way to add a cloud service or your own server.
* A slimmer first run.

The design is called Simple by default. It is in review in an open pull request and will be added to `docs/designs/` when it is approved. Work follows it in small pull requests.

## Done

* The code is open source, with a GitHub download of the app (0.33.3).
* Release checks: the release script verifies the tag, the version and the changelog before it builds.
* Many wording and layout fixes: one name for each polishing style, a shorter Insights page, a quieter note page, a first run that no longer says things that are not true.
* Public docs checked by tests: no private paths, and the privacy page is generated from `PRIVACY.md`.
* Maintainer process notes live in `docs/maintainers/`.

## Next

* The two Settings choices and the Advanced row.
* The guided way to add a cloud service or a server.
* The slimmer first run.
* More fixes found by reviewing the app screen by screen.

## Deliberately not planned

* New features while this goal is open.
* Changes to the frozen names and formats listed in `AGENTS.md`.
* Switching on the Google account backup in an ordinary release before the steps in `docs/RELEASING.md` are done.
* Adding your own speech model by link: a design exists in `docs/designs/custom-models.md`, but it is not built and not scheduled.
