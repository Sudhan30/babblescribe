"""Tests for scripts/check_release_version.py and the argument handling of scripts/build-release.sh.
No keystore is needed. Run: python3 -m unittest discover -s scripts/tests"""
import contextlib
import io
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from unittest import mock
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(SCRIPTS))
import check_release_version as crv  # noqa: E402
import changelog_section as cs  # noqa: E402

DOC = """# Releasing

### Last Play upload

| versionCode | versionName | Date | Track |
|---|---|---|---|
{rows}

## Next section

| 999 | not | a | row |
"""
CHANGELOG = """# Changelog

## Unreleased

## 1.0.0: First

* Fixed: one thing.
* Improved: another.

## 0.9.0: Before

* Fixed: old thing.
"""
GRADLE = "defaultConfig {\n    versionCode = %d\n    versionName = \"1.0\"\n}\n"
# What CHANGELOG.md read at the previous release tag (0.9.0) in the throwaway clones below.
OLD_CHANGELOG = "# Changelog\n\n## Unreleased\n\n## 0.9.0: Before\n\n* Fixed: old thing.\n"
# Two released versions, so a block can sit between them. EM_CHANGELOG also has an old heading with an em dash, as the real file does.
OLDER = "\n## 0.8.0: Older\n\n* Fixed: oldest thing.\n"
EM = "\n## 0.7.0 \u2014 an old style heading\n\n* Fixed: ancient thing.\n"
GIT_ENV = {"GIT_AUTHOR_NAME": "t", "GIT_AUTHOR_EMAIL": "t", "GIT_COMMITTER_NAME": "t", "GIT_COMMITTER_EMAIL": "t"}


def git(root, *args):
    done = subprocess.run(["git", "-c", "commit.gpgsign=false", "-c", "tag.gpgSign=false", "-C", str(root), *args],
                          env={**os.environ, **GIT_ENV}, capture_output=True, text=True)
    assert done.returncode == 0, (args, done.stderr)
    return done.stdout.strip()


def make_clone(tmp, doc_rows="", changelog=CHANGELOG, old_changelog=OLD_CHANGELOG, tags=("v0.9.0",), version="1.0.0"):
    """A throwaway git clone that holds the release scripts, with the tags in `tags` on a first commit whose
    CHANGELOG.md is old_changelog. The second commit holds `changelog`, the gradle file and the doc. The tree is clean."""
    root = Path(tmp) / "clone"
    (root / "scripts").mkdir(parents=True)
    (root / "app").mkdir()
    (root / "docs").mkdir()
    for name in ("build-release.sh", "check-wrapper-jar.sh", "check_release_version.py", "changelog_section.py"):
        shutil.copy(SCRIPTS / name, root / "scripts" / name)
    (root / "gradle/wrapper").mkdir(parents=True)
    shutil.copy(SCRIPTS.parent / "gradle/wrapper/gradle-wrapper.jar", root / "gradle/wrapper/gradle-wrapper.jar")
    git(root, "init", "-q")
    if old_changelog is None:  # the previous tag holds no CHANGELOG.md at all
        (root / "README.md").write_text("no changelog yet")
    else:
        (root / "CHANGELOG.md").write_text(old_changelog)
    git(root, "add", "-A")
    git(root, "commit", "-q", "-m", "first")
    for tag in tags:
        git(root, "tag", tag)
    (root / "CHANGELOG.md").write_text(changelog)
    (root / "app/build.gradle.kts").write_text(GRADLE.replace('"1.0"', f'"{version}"') % 28)
    (root / "docs/RELEASING.md").write_text(DOC.format(rows=doc_rows))
    (root / ".gitignore").write_text("artifacts/\n__pycache__/\n")
    git(root, "add", "-A")
    git(root, "commit", "-q", "-m", "second")
    return root


class VersionRule(unittest.TestCase):
    def doc(self, rows=""):
        return DOC.format(rows=rows)

    def test_empty_table_has_no_last_upload(self):
        self.assertIsNone(crv.last_upload(self.doc()))

    def test_highest_row_wins_and_later_sections_are_ignored(self):
        rows = "| 27 | 0.17.0 | 2026-11-01 | internal |\n| 29 | 0.19.0 | 2026-11-09 | closed |"
        self.assertEqual(crv.last_upload(self.doc(rows)), 29)

    def test_missing_heading_fails(self):
        with self.assertRaises(SystemExit):
            crv.last_upload("# nothing here\n")

    def test_equal_or_lower_is_refused(self):
        self.assertIsNotNone(crv.check(28, 28))
        self.assertIsNotNone(crv.check(27, 28))

    def test_higher_or_empty_is_allowed(self):
        self.assertIsNone(crv.check(29, 28))
        self.assertIsNone(crv.check(1, None))

    def test_gradle_version_code(self):
        self.assertEqual(crv.gradle_version_code(GRADLE % 28), 28)
        with self.assertRaises(SystemExit):
            crv.gradle_version_code("nothing")

    def test_main_exit_codes(self):
        with tempfile.TemporaryDirectory() as tmp:
            gradle = Path(tmp) / "build.gradle.kts"
            doc = Path(tmp) / "RELEASING.md"
            gradle.write_text(GRADLE % 28)
            doc.write_text(self.doc("| 28 | 0.18.0 | 2026-11-01 | internal |"))
            self.assertEqual(crv.main(["--gradle", str(gradle), "--doc", str(doc)]), 1)
            doc.write_text(self.doc("| 27 | 0.17.0 | 2026-11-01 | internal |"))
            self.assertEqual(crv.main(["--gradle", str(gradle), "--doc", str(doc)]), 0)

    def test_shipped_doc_passes_for_current_build(self):
        self.assertEqual(crv.main([]), 0)


class ReleaseChecks(unittest.TestCase):
    def test_matching_tag_and_heading_pass(self):
        errors, notes = crv.release_problems("1.0.0", CHANGELOG, "v1.0.0")
        self.assertEqual((errors, notes), ([], []))

    def test_no_tag_given_checks_only_the_changelog(self):
        self.assertEqual(crv.release_problems("1.0.0", CHANGELOG)[0], [])

    def test_tag_that_is_not_v_versionname_fails(self):
        for tag in ("v1.0.1", "1.0.0", "v1.0.0-rc1", "", "v1.0.0 ", "v1.0.0\n", " v1.0.0", "V1.0.0"):
            errors, _ = crv.release_problems("1.0.0", CHANGELOG, tag)
            self.assertTrue(any("must be v1.0.0" in e for e in errors), repr(tag))

    def test_missing_heading_fails(self):
        errors, _ = crv.release_problems("1.1.0", CHANGELOG, "v1.1.0")
        self.assertTrue(any("no '## 1.1.0' heading" in e for e in errors))

    def test_a_prefix_of_another_heading_is_not_a_match(self):
        errors, _ = crv.release_problems("1.0", CHANGELOG)
        self.assertTrue(any("no '## 1.0' heading" in e for e in errors))

    def test_empty_section_fails(self):
        text = "## 1.0.0: First\n\n## 0.9.0\n\n* Fixed: x.\n"
        errors, _ = crv.release_problems("1.0.0", text)
        self.assertTrue(any("nothing under '## 1.0.0'" in e for e in errors))

    def test_duplicate_heading_fails(self):
        errors, _ = crv.release_problems("1.0.0", CHANGELOG + "\n## 1.0.0\n\n* Fixed: again.\n")
        self.assertTrue(any("more than one" in e for e in errors))

    def test_unreleased_heading_below_a_released_heading_fails(self):
        text = "## 1.0.0: First\n\n* Fixed: one.\n\n## Unreleased\n\n* Fixed: late.\n"
        errors, _ = crv.release_problems("1.0.0", text, "v1.0.0")
        self.assertTrue(any("'## Unreleased' below a released heading" in e for e in errors))

    def test_lines_under_unreleased_are_only_a_note_without_a_tag(self):
        text = CHANGELOG.replace("## Unreleased\n", "## Unreleased\n\n* Fixed: next.\n")
        errors, notes = crv.release_problems("1.0.0", text)
        self.assertEqual(errors, [])
        self.assertEqual(len(notes), 1)
        self.assertIn("1 line(s)", notes[0])

    def test_lines_under_unreleased_fail_a_release_with_a_tag(self):
        text = CHANGELOG.replace("## Unreleased\n", "## Unreleased\n\n* Fixed: next.\n")
        errors, _ = crv.release_problems("1.0.0", text, "v1.0.0")
        self.assertTrue(any("still has 1 line(s) under '## Unreleased'" in e for e in errors), errors)

    def test_an_empty_unreleased_heading_passes_a_release_with_a_tag(self):
        self.assertEqual(crv.release_problems("1.0.0", CHANGELOG, "v1.0.0"), ([], []))

    def test_a_second_unreleased_heading_fails(self):
        text = "## Unreleased\n\n## 1.0.0: First\n\n* Fixed: one.\n\n## Unreleased\n\n* Fixed: late.\n\n## 0.9.0\n\n* Fixed: old.\n"
        errors, _ = crv.release_problems("1.0.0", text, "v1.0.0")
        self.assertTrue(any("more than one '## Unreleased'" in e for e in errors), errors)
        self.assertTrue(any("below a released heading" in e for e in errors), errors)

    def test_two_unreleased_headings_above_the_release_still_fail(self):
        text = "## Unreleased\n\n## Unreleased\n\n## 1.0.0\n\n* Fixed: one.\n"
        errors, _ = crv.release_problems("1.0.0", text)
        self.assertTrue(any("more than one '## Unreleased'" in e for e in errors), errors)

    def test_version_name_is_read_from_gradle(self):
        self.assertEqual(crv.gradle_version_name(GRADLE % 28), "1.0")
        with self.assertRaises(SystemExit):
            crv.gradle_version_name("nothing")

    def test_main_release_exit_codes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            gradle, changelog = Path(tmp) / "build.gradle.kts", Path(tmp) / "CHANGELOG.md"
            gradle.write_text(GRADLE.replace('"1.0"', '"1.0.0"') % 28)
            changelog.write_text(CHANGELOG)
            base = ["--gradle", str(gradle), "--changelog", str(changelog), "--release", "--no-play-table", "--git-root", str(root)]
            self.assertEqual(crv.main(base + ["--tag", "v1.0.0"]), 0)
            self.assertEqual(crv.main(base + ["--tag", "v1.0.1"]), 1)
            changelog.write_text(CHANGELOG.replace("## 1.0.0: First", "## 1.0.1: First"))
            self.assertEqual(crv.main(base + ["--tag", "v1.0.0"]), 1)

    def test_main_tag_needs_release(self):
        with self.assertRaises(SystemExit):
            crv.main(["--tag", "v1.0.0"])

    def test_current_tree_passes_without_a_tag(self):
        self.assertEqual(crv.main(["--release", "--no-play-table"]), 0)

    def test_main_fails_a_tagged_release_with_lines_under_unreleased(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            gradle, changelog = Path(tmp) / "build.gradle.kts", Path(tmp) / "CHANGELOG.md"
            gradle.write_text(GRADLE.replace('"1.0"', '"1.0.0"') % 28)
            changelog.write_text(CHANGELOG.replace("## Unreleased\n", "## Unreleased\n\n* Fixed: next.\n"))
            base = ["--gradle", str(gradle), "--changelog", str(changelog), "--release", "--no-play-table", "--git-root", str(root)]
            self.assertEqual(crv.main(base), 0)
            self.assertEqual(crv.main(base + ["--tag", "v1.0.0"]), 1)

    def test_success_line_names_the_changelog_it_read(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            gradle, changelog = Path(tmp) / "build.gradle.kts", Path(tmp) / "OTHER-CHANGES.md"
            gradle.write_text(GRADLE.replace('"1.0"', '"1.0.0"') % 28)
            changelog.write_text(CHANGELOG)
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                code = crv.main(["--gradle", str(gradle), "--changelog", str(changelog), "--release", "--no-play-table",
                                 "--tag", "v1.0.0", "--clean-tree", "--git-root", str(root)])
            self.assertEqual(code, 0)
            self.assertIn(str(changelog.resolve()), out.getvalue())
            self.assertNotIn("checked CHANGELOG.md,", out.getvalue())
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                crv.main(["--release", "--no-play-table"])
            self.assertIn("checked CHANGELOG.md,", out.getvalue())

    def test_clean_tree_and_tag_need_release(self):
        with self.assertRaises(SystemExit):
            crv.main(["--clean-tree"])


SPELLINGS = ("## unreleased", "## Unreleased changes", "## [Unreleased]", "##  Unreleased", "## UNRELEASED", "## [unreleased]: next", "##\tUnreleased",
             "## **Unreleased**", "## _Unreleased_", "## `Unreleased`", "   ## Unreleased", "## ~~Unreleased~~")


class UnreleasedSpellings(unittest.TestCase):
    def changelog(self, heading, below):
        released = "## 1.0.0: First\n\n* Fixed: one thing.\n\n"
        late = f"{heading}\n\n* Fixed: late.\n\n"
        old = "## 0.9.0: Before\n\n* Fixed: old thing.\n"
        return "# Changelog\n\n" + (released + late if below else late + released) + old

    def test_lines_under_any_spelling_above_the_release_fail_a_tagged_release(self):
        for heading in SPELLINGS:
            errors, notes = crv.release_problems("1.0.0", self.changelog(heading, below=False), "v1.0.0")
            self.assertTrue(any("still has 1 line(s) under '## Unreleased'" in e for e in errors), (heading, errors))
            errors, notes = crv.release_problems("1.0.0", self.changelog(heading, below=False))
            self.assertEqual((errors, len(notes)), ([], 1), heading)

    def test_any_spelling_below_the_released_heading_fails(self):
        for heading in SPELLINGS:
            for tag in (None, "v1.0.0"):
                errors, _ = crv.release_problems("1.0.0", self.changelog(heading, below=True), tag)
                self.assertTrue(any("below a released heading" in e for e in errors), (heading, tag, errors))

    def test_two_headings_in_different_spellings_count_as_two(self):
        text = "## Unreleased\n\n## [unreleased]\n\n## 1.0.0\n\n* Fixed: one.\n"
        errors, _ = crv.release_problems("1.0.0", text)
        self.assertTrue(any("more than one" in e for e in errors), errors)

    def test_an_empty_odd_spelling_passes_and_a_longer_word_is_not_unreleased(self):
        for heading in ("## [Unreleased]", "## Unreleasedness"):
            text = f"{heading}\n\n## 1.0.0: First\n\n* Fixed: one.\n"
            self.assertEqual(crv.release_problems("1.0.0", text, "v1.0.0"), ([], []), heading)
        text = "## Unreleasedness\n\n* Fixed: other.\n\n## 1.0.0: First\n\n* Fixed: one.\n"
        self.assertEqual(crv.release_problems("1.0.0", text, "v1.0.0"), ([], []))

    def test_the_lines_of_a_spelling_end_at_the_next_heading_of_any_kind(self):
        text = "## [Unreleased]\n\n## Notes for later\n\n* a note.\n\n## 1.0.0\n\n* Fixed: one.\n"
        self.assertEqual(crv.release_problems("1.0.0", text, "v1.0.0"), ([], []))


class GitChecks(unittest.TestCase):
    def problems(self, root, changelog=CHANGELOG, tag="v1.0.0", version="1.0.0"):
        return crv.git_problems(version, tag, changelog, root)

    def test_clean_clone_with_an_unchanged_past_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(self.problems(make_clone(tmp)), [])

    def test_a_line_added_under_a_released_heading_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            late = CHANGELOG.replace("* Fixed: old thing.", "* Fixed: old thing.\n* Fixed: merged late.")
            errors = self.problems(root, late)
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("0.9.0", errors[0])
            self.assertIn("v0.9.0", errors[0])

    def test_a_retitled_or_removed_released_section_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            self.assertTrue(self.problems(root, CHANGELOG.replace("## 0.9.0: Before", "## 0.9.0: Earlier")))
            self.assertTrue(self.problems(root, "## 1.0.0: First\n\n* Fixed: one thing.\n"))

    def test_the_new_version_and_unreleased_may_differ_from_the_old_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp, old_changelog=OLD_CHANGELOG.replace("## Unreleased\n", "## Unreleased\n\n* Fixed: was next.\n"))
            self.assertEqual(self.problems(root), [])

    def test_the_previous_tag_is_the_highest_one_below_the_new_version(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            branch = git(root, "rev-parse", "--abbrev-ref", "HEAD")
            git(root, "checkout", "-q", "--detach", "HEAD~1")
            for tag, text in (("v0.8.0", "## 0.9.0: Before\n\n* Fixed: different.\n"), ("v2.0.0", "## 0.9.0: Before\n\n* Fixed: other.\n")):
                (root / "CHANGELOG.md").write_text(text)
                git(root, "commit", "-q", "-am", tag)
                git(root, "tag", tag)
            git(root, "checkout", "-q", branch)
            self.assertEqual(self.problems(root), [])
            git(root, "tag", "-d", "v0.9.0")
            self.assertTrue(self.problems(root), "with v0.9.0 gone the previous tag is v0.8.0, whose 0.9.0 section differs")

    def test_the_previous_tag_without_a_changelog_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            errors = self.problems(make_clone(tmp, old_changelog=None))
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("cannot read CHANGELOG.md at v0.9.0", errors[0])

    def test_the_previous_tag_with_no_released_section_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            errors = self.problems(make_clone(tmp, old_changelog="# Changelog\n\n## Unreleased\n\n* Fixed: x.\n"))
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("no released section", errors[0])

    def test_a_line_under_an_old_style_heading_fails(self):
        """The real file has '## 0.11.0 \u2014 title' headings: the version heading pattern skips them, the raw compare does not."""
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp, changelog=CHANGELOG + EM, old_changelog=OLD_CHANGELOG + EM)
            self.assertEqual(self.problems(root, CHANGELOG + EM), [])
            errors = self.problems(root, CHANGELOG + EM.replace("* Fixed: ancient thing.", "* Fixed: ancient thing.\n* Fixed: merged late."))
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("0.7.0", errors[0])
            self.assertIn("frozen", errors[0])

    def test_a_heading_inserted_between_released_sections_fails(self):
        for heading in ("## Fixes", "## Notes", "## Notes for later", "## 0.8.5", "## Unreleased"):
            with tempfile.TemporaryDirectory() as tmp:
                root = make_clone(tmp, changelog=CHANGELOG + OLDER, old_changelog=OLD_CHANGELOG + OLDER)
                block = f"{heading}\n\n* Fixed: merged late.\n\n"
                errors = self.problems(root, (CHANGELOG + OLDER).replace("## 0.8.0: Older", block + "## 0.8.0: Older"))
                self.assertEqual(len(errors), 1, (heading, errors))
                self.assertIn("already released", errors[0], heading)
                self.assertIn("v0.9.0", errors[0], heading)

    def test_lines_above_the_first_heading_fail(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            errors = self.problems(root, CHANGELOG.replace("# Changelog\n", "# Changelog\n\nA new intro line.\n", 1))
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("above its first '##' heading", errors[0])

    def test_an_extra_line_after_the_last_released_section_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            errors = self.problems(root, CHANGELOG + "* Fixed: stray at the end.\n")
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("already released", errors[0])

    def test_a_stray_heading_above_or_inside_the_new_version_fails(self):
        """A heading that is neither Unreleased nor the new version keeps its lines out of the release notes."""
        headings = ("## Fixes", "## Also fixed", "## Upcoming", "## Next", "## Not yet released", "## 1.0.1", "## v1.0.1", "   ## Upcoming",
                    "## 1.0.0 \u2014 title", "##  1.0.0")
        for heading in headings:
            block = f"{heading}\n\n* Fixed: stray.\n\n"
            above = CHANGELOG.replace("## 1.0.0: First", block + "## 1.0.0: First")
            inside = CHANGELOG.replace("## 0.9.0: Before", block + "## 0.9.0: Before")
            for place, text in (("above", above), ("inside", inside)):
                with tempfile.TemporaryDirectory() as tmp:
                    errors = self.problems(make_clone(tmp), text)
                    self.assertEqual(len(errors), 1, (heading, place, errors))
                    self.assertIn(heading.strip(), errors[0], (heading, place))

    def test_unreleased_headings_and_the_new_version_heading_are_not_stray(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            text = CHANGELOG.replace("## Unreleased\n", "## [Unreleased]\n\n## **Unreleased**\n")
            self.assertEqual(self.problems(root, text), [])

    def test_main_fails_a_stray_heading_and_a_line_under_a_bold_unreleased(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            gradle, changelog = Path(tmp) / "build.gradle.kts", Path(tmp) / "CHANGELOG.md"
            gradle.write_text(GRADLE.replace('"1.0"', '"1.0.0"') % 28)
            base = ["--gradle", str(gradle), "--changelog", str(changelog), "--release", "--no-play-table", "--git-root", str(root),
                    "--tag", "v1.0.0"]
            changelog.write_text(CHANGELOG.replace("## 1.0.0: First", "## Upcoming\n\n* Fixed: next.\n\n## 1.0.0: First"))
            self.assertEqual(crv.main(base), 1)
            changelog.write_text(CHANGELOG.replace("## Unreleased\n", "## **Unreleased**\n\n* Fixed: next.\n"))
            self.assertEqual(crv.main(base), 1)
            changelog.write_text(CHANGELOG)
            self.assertEqual(crv.main(base), 0)

    def test_no_release_tag_fails_and_says_to_fetch_tags(self):
        with tempfile.TemporaryDirectory() as tmp:
            errors = self.problems(make_clone(tmp, tags=()))
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("git fetch --tags", errors[0])

    def test_tags_that_are_not_release_tags_do_not_count(self):
        with tempfile.TemporaryDirectory() as tmp:
            errors = self.problems(make_clone(tmp, tags=("pre-simple-by-default", "v0.9", "v0.9.0-rc1")))
            self.assertIn("git fetch --tags", " ".join(errors))

    def test_no_git_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            errors = self.problems(tmp)
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("cannot read git", errors[0])

    def test_a_tag_that_points_elsewhere_fails_and_one_at_head_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp, tags=("v0.9.0", "v1.0.0"))
            errors = self.problems(root)
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("not at HEAD", errors[0])
            git(root, "tag", "-f", "v1.0.0", "HEAD")
            self.assertEqual(self.problems(root), [])

    def test_require_tag_fails_a_missing_tag_and_passes_one_at_head(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            self.assertEqual(crv.git_problems("1.0.0", "v1.0.0", CHANGELOG, root), [])
            errors = crv.git_problems("1.0.0", "v1.0.0", CHANGELOG, root, require_tag=True)
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("tag v1.0.0 does not exist", errors[0])
            git(root, "tag", "v1.0.0")
            self.assertEqual(crv.git_problems("1.0.0", "v1.0.0", CHANGELOG, root, require_tag=True), [])

    def test_main_needs_a_tag_for_require_tag(self):
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as stopped:
            crv.main(["--release", "--require-tag"])
        self.assertEqual(stopped.exception.code, 2)

    def test_a_clean_tree_passes_and_any_change_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            self.assertEqual(crv.tree_problems(root), [])
            (root / "artifacts").mkdir()
            (root / "artifacts/x.apk").write_text("ignored")
            self.assertEqual(crv.tree_problems(root), [])
            (root / "app/Debug.kt").write_text("leftover")
            self.assertIn("untracked", crv.tree_problems(root)[0])
            (root / "app/Debug.kt").unlink()
            (root / "CHANGELOG.md").write_text(CHANGELOG + "\nedit\n")
            self.assertIn("1 uncommitted", crv.tree_problems(root)[0])

    def test_an_ignored_file_under_app_src_fails_and_one_elsewhere_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            (root / "app/src/main").mkdir(parents=True)
            (root / "app/src/main/Main.kt").write_text("fun main() {}")
            (root / ".gitignore").write_text("artifacts/\n__pycache__/\napp/src/main/jniLibs/\nbuild/\n")
            git(root, "add", "-A")
            git(root, "commit", "-q", "-m", "ignore jniLibs")
            (root / "build").mkdir()
            (root / "build/out.bin").write_text("ignored, not packed")
            self.assertEqual(crv.tree_problems(root), [])
            (root / "app/src/main/jniLibs/arm64-v8a").mkdir(parents=True)
            (root / "app/src/main/jniLibs/arm64-v8a/libleft.so").write_text("a local experiment")
            errors = crv.tree_problems(root)
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("ignored file(s) in a place the build packs", errors[0])
            self.assertIn("jniLibs", errors[0])

    def clone_with_ignored_jnilibs(self, tmp):
        root = make_clone(tmp)
        (root / "app/src/main").mkdir(parents=True)
        (root / "app/src/main/Main.kt").write_text("fun main() {}")
        (root / ".gitignore").write_text("artifacts/\n__pycache__/\napp/src/main/jniLibs/\n")
        git(root, "add", "-A")
        git(root, "commit", "-q", "-m", "ignore jniLibs")
        return root

    def leave_both_files(self, root):
        (root / "app/Leftover.kt").write_text("debug edit")
        (root / "app/src/main/jniLibs/x").mkdir(parents=True, exist_ok=True)
        (root / "app/src/main/jniLibs/x/l.so").write_text("a local experiment")

    def test_a_hidden_untracked_files_setting_does_not_hide_a_leftover_or_an_ignored_file(self):
        """status.showUntrackedFiles=no makes a plain git status list no untracked and no ignored file: the checks must not follow it."""
        settings = {
            "the repo config": lambda root: git(root, "config", "status.showUntrackedFiles", "no"),
            "the environment": lambda root: None,
        }
        for where, apply in settings.items():
            with tempfile.TemporaryDirectory() as tmp:
                root = self.clone_with_ignored_jnilibs(tmp)
                apply(root)
                env = {"GIT_CONFIG_COUNT": "1", "GIT_CONFIG_KEY_0": "status.showUntrackedFiles", "GIT_CONFIG_VALUE_0": "no"} \
                    if where == "the environment" else {}
                with mock.patch.dict(os.environ, env):
                    self.assertEqual(crv.tree_problems(root), [], where)
                    (root / "app/Leftover.kt").write_text("debug edit")
                    errors = crv.tree_problems(root)
                    self.assertEqual(len(errors), 1, (where, errors))
                    self.assertIn("app/Leftover.kt", errors[0], where)
                    (root / "app/Leftover.kt").unlink()
                    (root / "app/src/main/jniLibs/x").mkdir(parents=True, exist_ok=True)
                    (root / "app/src/main/jniLibs/x/l.so").write_text("a local experiment")
                    errors = crv.tree_problems(root)
                    self.assertEqual(len(errors), 1, (where, errors))
                    self.assertIn("ignored file(s) in a place the build packs", errors[0], where)
                    self.assertIn("jniLibs", errors[0], where)
                # The setting really hides both files from a plain git status, so the test above is not vacuous.
                with mock.patch.dict(os.environ, env):
                    self.leave_both_files(root)
                    plain = subprocess.run(["git", "-C", str(root), "status", "--porcelain", "--ignored", "--", "app/src"],
                                           capture_output=True, text=True, env={**os.environ}).stdout
                self.assertEqual(plain.strip(), "", (where, plain))

    def test_the_release_scripts_refuse_a_hidden_leftover_through_the_environment(self):
        hide = {"GIT_CONFIG_COUNT": "1", "GIT_CONFIG_KEY_0": "status.showUntrackedFiles", "GIT_CONFIG_VALUE_0": "no"}
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            (root / "app/Leftover.kt").write_text("debug edit")
            run = BuildReleaseArguments().run_in
            github = run(root, RELEASE_TAG="v1.0.0", **hide)
            bundle = run(root, "--bundle", RELEASE_TAG="v1.0.0", **hide)
        for result in (github, bundle):
            self.assertEqual(result.returncode, 1)
            self.assertIn("untracked change", result.stderr)
            self.assertNotIn("BABBLESCRIBE_KEYSTORE", result.stderr)

    def test_git_redirect_variables_cannot_point_the_checks_at_another_repository_or_index(self):
        """With the clone's files unchanged, a GIT_DIR or GIT_INDEX_FILE that names another repository or index would make every file look untracked."""
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            other = Path(tmp) / "other"
            other.mkdir()
            git(other, "init", "-q")
            for variable, value in (("GIT_DIR", str(other / ".git")), ("GIT_INDEX_FILE", str(Path(tmp) / "empty-index"))):
                with self.subTest(variable=variable), mock.patch.dict(os.environ, {variable: value}):
                    self.assertEqual(crv.tree_problems(root), [])
                    self.assertEqual(crv.git_problems("1.0.0", "v1.0.0", CHANGELOG, root), [])
            (root / "app/Leftover.kt").write_text("debug edit")
            with mock.patch.dict(os.environ, {"GIT_DIR": str(other / ".git")}):
                self.assertIn("app/Leftover.kt", crv.tree_problems(root)[0])

    def test_a_file_marked_assume_unchanged_or_skip_worktree_fails(self):
        for flag, undo in (("--assume-unchanged", "--no-assume-unchanged"), ("--skip-worktree", "--no-skip-worktree")):
            with tempfile.TemporaryDirectory() as tmp:
                root = make_clone(tmp)
                self.assertEqual(crv.tree_problems(root), [])
                git(root, "update-index", flag, "app/build.gradle.kts")
                (root / "app/build.gradle.kts").write_text("// a local edit that git status will not show\n")
                self.assertEqual(git(root, "status", "--porcelain"), "", flag)
                errors = crv.tree_problems(root)
                self.assertEqual(len(errors), 1, (flag, errors))
                self.assertIn("assume-unchanged or skip-worktree", errors[0])
                self.assertIn("app/build.gradle.kts", errors[0])
                git(root, "update-index", undo, "app/build.gradle.kts")
                self.assertIn("1 uncommitted", crv.tree_problems(root)[0])

    def global_excludes(self, tmp, *patterns):
        """Point git at a global config whose core.excludesFile lists `patterns`. Return the environment settings that do it."""
        excludes = Path(tmp) / "global-ignore"
        excludes.write_text("\n".join(patterns) + "\n")
        config = Path(tmp) / "global-gitconfig"
        config.write_text(f"[core]\n\texcludesFile = {excludes}\n")
        return {"GIT_CONFIG_GLOBAL": str(config)}

    def plain_status(self, root, env):
        done = subprocess.run(["git", "-C", str(root), "status", "--porcelain"], capture_output=True, text=True,
                              env={**os.environ, **env})
        return done.stdout

    def test_a_file_the_users_global_excludes_hide_still_fails_in_licenses_and_elsewhere(self):
        """licenses/ is copied into the APK assets, and a buildSrc folder would be run by Gradle: neither may be hidden by a global excludes file."""
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            env = self.global_excludes(tmp, "Extra.txt", "buildSrc/")
            with mock.patch.dict(os.environ, env):
                self.assertEqual(crv.tree_problems(root), [])
                (root / "licenses").mkdir()
                (root / "licenses/Extra.txt").write_text("not a licence")
                self.assertEqual(self.plain_status(root, env).strip(), "", "the global excludes hide the file from a plain git status")
                errors = crv.tree_problems(root)
                self.assertEqual(len(errors), 1, errors)
                self.assertIn("licenses/Extra.txt", errors[0])
                (root / "licenses/Extra.txt").unlink()
                (root / "buildSrc").mkdir()
                (root / "buildSrc/build.gradle.kts").write_text("// runs in the build")
                errors = crv.tree_problems(root)
                self.assertEqual(len(errors), 1, errors)
                self.assertIn("untracked change", errors[0])
                self.assertIn("buildSrc/build.gradle.kts", errors[0])

    def test_a_file_that_the_clones_info_exclude_hides_still_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            (root / ".git/info").mkdir(exist_ok=True)
            (root / ".git/info/exclude").write_text("# local notes\nlicenses/Extra.txt\nbuildSrc/\nNOTES.txt\n")
            self.assertEqual(crv.tree_problems(root), [])
            (root / "licenses").mkdir()
            (root / "licenses/Extra.txt").write_text("not a licence")
            self.assertEqual(self.plain_status(root, {}).strip(), "", "info/exclude hides the file from a plain git status")
            errors = crv.tree_problems(root)
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("licenses/Extra.txt", errors[0])
            (root / "licenses/Extra.txt").unlink()
            (root / "buildSrc").mkdir()
            (root / "buildSrc/build.gradle.kts").write_text("// runs in the build")
            errors = crv.tree_problems(root)
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("untracked file(s) that only a local excludes file hides", errors[0])
            self.assertIn("buildSrc/build.gradle.kts", errors[0])
            (root / "buildSrc/build.gradle.kts").unlink()
            (root / "buildSrc").rmdir()
            (root / "NOTES.txt").write_text("my notes")
            self.assertIn("NOTES.txt", crv.tree_problems(root)[0])
            (root / "NOTES.txt").unlink()
            self.assertEqual(crv.tree_problems(root), [])

    def test_a_file_the_repository_itself_ignores_fails_in_licenses(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            (root / ".gitignore").write_text("artifacts/\n__pycache__/\n*.key\n")
            (root / "licenses").mkdir()
            (root / "licenses/Real.txt").write_text("a licence")
            git(root, "add", "-A")
            git(root, "commit", "-q", "-m", "ignore keys")
            self.assertEqual(crv.tree_problems(root), [])
            (root / "licenses/EXTRA.key").write_text("planted")
            errors = crv.tree_problems(root)
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("ignored file(s) in a place the build packs", errors[0])
            self.assertIn("licenses/EXTRA.key", errors[0])
            (root / "licenses/EXTRA.key").unlink()
            # An ignored file outside every packed place is still fine.
            (root / "tools").mkdir()
            (root / "tools/x.key").write_text("not packed")
            self.assertEqual(crv.tree_problems(root), [])

    def test_tree_problems_outside_a_repository(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertIn("cannot read git status", crv.tree_problems(tmp)[0])


class ReleasedEdit(unittest.TestCase):
    """ALLOW_RELEASED_CHANGELOG_EDIT: the one way through the frozen compare."""
    EDITED = CHANGELOG.replace("* Fixed: old thing.", "* Fixed: old thing, corrected.")

    def problems(self, root, changelog, allow=None, version="1.0.0"):
        warnings = []
        return crv.git_problems(version, "v" + version, changelog, root, allow, warnings), warnings

    def test_without_the_override_the_compare_still_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            errors, warnings = self.problems(make_clone(tmp), self.EDITED)
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("already released", errors[0])
            self.assertIn("ALLOW_RELEASED_CHANGELOG_EDIT", errors[0])
            self.assertEqual(warnings, [])
        with tempfile.TemporaryDirectory() as tmp:
            errors, _ = self.problems(make_clone(tmp), self.EDITED, allow="")
            self.assertIn("already released", errors[0], "an empty value is the same as unset")

    def test_the_right_tag_passes_and_prints_where_every_line_changed(self):
        with tempfile.TemporaryDirectory() as tmp:
            errors, warnings = self.problems(make_clone(tmp), self.EDITED, allow="v0.9.0")
        self.assertEqual(errors, [])
        text = "\n".join(warnings)
        self.assertIn("- removed: old line 7, under '## 0.9.0'", text)
        self.assertIn("+ added: new line 12, under '## 0.9.0': * Fixed: old thing, corrected.", text)
        self.assertIn("2 line(s)", text)
        self.assertIn("must tell readers what was corrected", text)

    def test_a_removed_line_and_a_changed_heading_are_listed_by_place_not_by_text(self):
        text = CHANGELOG.replace("## 0.9.0: Before\n\n* Fixed: old thing.\n", "## 0.9.0: Earlier\n")
        with tempfile.TemporaryDirectory() as tmp:
            errors, warnings = self.problems(make_clone(tmp), text, allow="v0.9.0")
        self.assertEqual(errors, [])
        joined = "\n".join(warnings)
        self.assertEqual(joined.count("- removed:"), 3, joined)  # the old heading, the blank line and the bullet
        self.assertIn("+ added: new line 10, under '## 0.9.0': ## 0.9.0: Earlier", joined)
        self.assertNotIn("old thing", joined)
        self.assertNotIn("Before", joined)

    def test_a_removed_private_detail_is_never_printed_again(self):
        """The override exists to take a private detail out of a released section: neither the warning nor the failing compare may copy it."""
        secret = "Logs now live in SECRET-PRIVATE-PATH on host secret-host."
        old_with_secret = OLD_CHANGELOG.replace("* Fixed: old thing.", f"* {secret}")
        new_without = CHANGELOG
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp, old_changelog=old_with_secret)
            errors, warnings = self.problems(root, new_without, allow="v0.9.0")
            self.assertEqual(errors, [])
            shown = "\n".join(warnings)
            self.assertIn("- removed: old line 7, under '## 0.9.0'", shown)
            self.assertIn("+ added: new line 12, under '## 0.9.0': * Fixed: old thing.", shown)
            self.assertNotIn("SECRET", shown)
            self.assertNotIn("secret-host", shown)
            errors, _ = self.problems(root, new_without)
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("under '## 0.9.0', line 12", errors[0])
            self.assertNotIn("SECRET", errors[0])
            self.assertNotIn("secret-host", errors[0])
        gone = CHANGELOG.replace("## 0.9.0: Before", "## 0.8.9: Before")
        with tempfile.TemporaryDirectory() as tmp:
            errors, _ = self.problems(make_clone(tmp, old_changelog=old_with_secret), gone)
        self.assertEqual(len(errors), 1, errors)
        self.assertIn("a released heading (## 0.9.0) is gone or changed", errors[0])
        self.assertNotIn("SECRET", errors[0])

    def test_a_wrong_tag_fails_even_when_nothing_changed(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp, tags=("v0.9.0", "v0.8.0"))
            for wrong in ("v0.8.0", "0.9.0", "v0.9.0 ", "v1.0.0", "yes", "1"):
                for text in (self.EDITED, CHANGELOG):
                    errors, warnings = self.problems(root, text, allow=wrong)
                    self.assertEqual(len(errors), 1, (wrong, errors))
                    self.assertIn("previous release tag is v0.9.0", errors[0])
                    self.assertEqual(warnings, [])

    def test_the_override_skips_only_the_frozen_compare(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            stray = self.EDITED.replace("## 1.0.0: First", "## Upcoming\n\n* Fixed: next.\n\n## 1.0.0: First")
            errors, _ = self.problems(root, stray, allow="v0.9.0")
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("'## Upcoming'", errors[0])
            # A tag that already points elsewhere is still an error.
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp, tags=("v0.9.0", "v1.0.0"))
            errors, _ = self.problems(root, self.EDITED, allow="v0.9.0")
            self.assertEqual(len(errors), 1, errors)
            self.assertIn("not at HEAD", errors[0])

    def test_an_unchanged_released_part_with_the_override_set_only_warns(self):
        with tempfile.TemporaryDirectory() as tmp:
            errors, warnings = self.problems(make_clone(tmp), CHANGELOG, allow="v0.9.0")
        self.assertEqual(errors, [])
        self.assertIn("no released line changed", "\n".join(warnings))

    def test_a_correction_without_the_override_but_with_a_new_line_still_works(self):
        """The normal route: a correction is a new line under the new version."""
        with tempfile.TemporaryDirectory() as tmp:
            text = CHANGELOG.replace("* Improved: another.", "* Improved: another.\n* Fixed: the 0.9.0 note was wrong.")
            self.assertEqual(self.problems(make_clone(tmp), text)[0], [])

    def test_main_reads_the_variable_prints_the_warnings_and_exits_by_the_result(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            gradle, changelog = Path(tmp) / "build.gradle.kts", Path(tmp) / "CHANGELOG.md"
            gradle.write_text(GRADLE.replace('"1.0"', '"1.0.0"') % 28)
            changelog.write_text(self.EDITED)
            args = ["--gradle", str(gradle), "--changelog", str(changelog), "--release", "--no-play-table", "--git-root", str(root),
                    "--tag", "v1.0.0"]
            for value, code in ((None, 1), ("v0.8.0", 1), ("v0.9.0", 0)):
                env = {} if value is None else {"ALLOW_RELEASED_CHANGELOG_EDIT": value}
                err, out = io.StringIO(), io.StringIO()
                with mock.patch.dict(os.environ, env), contextlib.redirect_stderr(err), contextlib.redirect_stdout(out):
                    if value is None:
                        os.environ.pop("ALLOW_RELEASED_CHANGELOG_EDIT", None)
                    self.assertEqual(crv.main(args), code, (value, err.getvalue()))
                if value == "v0.9.0":
                    self.assertIn("warning: ", err.getvalue())
                    self.assertIn("+ added: new line 12, under '## 0.9.0': * Fixed: old thing, corrected.", err.getvalue())
                    self.assertNotIn("- * Fixed: old thing.", err.getvalue())
                    self.assertIn("edited on purpose", out.getvalue())
                    self.assertNotIn("unchanged", out.getvalue())


class ChangelogSection(unittest.TestCase):
    def test_body_of_a_version_without_heading_or_neighbours(self):
        self.assertEqual(cs.find_section(CHANGELOG, "1.0.0"), ["* Fixed: one thing.", "* Improved: another."])
        self.assertEqual(cs.find_section(CHANGELOG, "0.9.0"), ["* Fixed: old thing."])

    def test_unknown_version_is_none(self):
        self.assertIsNone(cs.find_section(CHANGELOG, "2.0.0"))

    def test_main_prints_the_section_and_fails_on_a_missing_one(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "CHANGELOG.md"
            path.write_text(CHANGELOG)
            script = str(SCRIPTS / "changelog_section.py")
            ok = subprocess.run([sys.executable, "-I", script, "1.0.0", "--changelog", str(path)], capture_output=True, text=True)
            self.assertEqual(ok.returncode, 0, ok.stderr)
            self.assertEqual(ok.stdout, "* Fixed: one thing.\n* Improved: another.\n")
            bad = subprocess.run([sys.executable, "-I", script, "3.0.0", "--changelog", str(path)], capture_output=True, text=True)
            self.assertEqual(bad.returncode, 1)
            self.assertIn("no '## 3.0.0' heading", bad.stderr)

    def test_the_real_changelog_has_a_section_for_the_latest_release(self):
        text = (SCRIPTS.parent / "CHANGELOG.md").read_text()
        self.assertTrue(cs.find_section(text, "0.33.3"))


class TableRows(unittest.TestCase):
    def test_unreadable_data_row_is_an_error(self):
        with self.assertRaises(SystemExit):
            crv.last_upload(DOC.format(rows="| twenty-nine | 0.19.0 | 2026-11-09 | closed |"))


@unittest.skipUnless(shutil.which("jarsigner") and shutil.which("keytool"), "needs a JDK")
class AabSignatureCheck(unittest.TestCase):
    def test_stripped_aab_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            aab = Path(tmp) / "app.aab"
            with zipfile.ZipFile(aab, "w") as z:
                z.writestr("base/manifest/AndroidManifest.xml", "x")
            result = subprocess.run([str(SCRIPTS / "check-aab-signed.sh"), str(aab), "00"], capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("unsigned or its signature is invalid", result.stderr)

    def test_signed_aab_with_other_certificate_fails_and_matching_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            store, aab = Path(tmp) / "k.p12", Path(tmp) / "app.aab"
            with zipfile.ZipFile(aab, "w") as z:
                z.writestr("base/manifest/AndroidManifest.xml", "x")
            env = {**os.environ, "STOREPASS": "test-only-password"}
            subprocess.run(["keytool", "-genkeypair", "-keystore", str(store), "-storetype", "PKCS12", "-alias", "t",
                            "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=test", "-validity", "2",
                            "-storepass:env", "STOREPASS", "-keypass:env", "STOREPASS"], check=True, env=env, capture_output=True)
            subprocess.run(["jarsigner", "-keystore", str(store), "-storepass:env", "STOREPASS", str(aab), "t"],
                           check=True, env=env, capture_output=True)
            printed = subprocess.run(["keytool", "-printcert", "-jarfile", str(aab)], check=True, capture_output=True, text=True).stdout
            digest = next(l for l in printed.splitlines() if l.strip().startswith("SHA256:")).split(":", 1)[1].strip()
            script = str(SCRIPTS / "check-aab-signed.sh")
            wrong = subprocess.run([script, str(aab), "ab" * 32], capture_output=True, text=True)
            self.assertNotEqual(wrong.returncode, 0)
            self.assertIn("different certificate", wrong.stderr)
            right = subprocess.run([script, str(aab), digest], capture_output=True, text=True)
            self.assertEqual(right.returncode, 0, right.stderr)


class BuildReleaseArguments(unittest.TestCase):
    def run_in(self, root, *args, **extra):
        env = {"PATH": os.environ["PATH"], "HOME": os.environ.get("HOME", "/"), **extra}
        return subprocess.run([str(Path(root) / "scripts/build-release.sh"), *args], env=env, capture_output=True, text=True)

    def run_with_env(self, *args, **extra):
        return self.run_in(SCRIPTS.parent, *args, **extra)

    def test_unknown_option_is_a_usage_error(self):
        result = self.run_with_env("--nope")
        self.assertEqual(result.returncode, 2)
        self.assertIn("usage:", result.stderr)

    def test_bundle_cannot_combine_with_play(self):
        self.assertEqual(self.run_with_env("--bundle", "--play").returncode, 2)

    def test_bundle_is_refused_before_the_keystore_when_versioncode_is_not_above_last_upload(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp, doc_rows="| 99999 | 9.9.9 | 2099-01-01 | production |")
            result = self.run_in(root, "--bundle", RELEASE_TAG="v1.0.0")
        self.assertEqual(result.returncode, 1)
        self.assertIn("not above the last Play upload", result.stderr)

    def test_github_build_refuses_a_wrong_tag_before_the_keystore(self):
        result = self.run_with_env(RELEASE_TAG="v0.0.1")
        self.assertEqual(result.returncode, 1)
        self.assertIn("must be v", result.stderr)
        self.assertNotIn("BABBLESCRIBE_KEYSTORE", result.stderr)

    def test_github_build_without_a_tag_stops_before_the_keystore(self):
        result = self.run_with_env()
        self.assertEqual(result.returncode, 1)
        self.assertIn("RELEASE_TAG", result.stderr)
        self.assertNotIn("BABBLESCRIBE_KEYSTORE", result.stderr)
        result = self.run_with_env(RELEASE_TAG="")
        self.assertEqual(result.returncode, 1)
        self.assertIn("RELEASE_TAG", result.stderr)

    def test_github_build_with_a_right_tag_skips_the_play_table_then_needs_the_keystore(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp, doc_rows="| 99999 | 9.9.9 | 2099-01-01 | production |")
            result = self.run_in(root, RELEASE_TAG="v1.0.0")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("BABBLESCRIBE_KEYSTORE", result.stderr)
        self.assertNotIn("last Play upload", result.stderr)
        self.assertNotIn("last Play upload", result.stdout)
        self.assertNotIn("versionCode", result.stdout)
        self.assertIn("checked CHANGELOG.md,", result.stdout)
        self.assertIn("tree clean", result.stdout)

    def test_bundle_with_the_same_clone_is_refused_by_the_play_table(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp, doc_rows="| 99999 | 9.9.9 | 2099-01-01 | production |")
            result = self.run_in(root, "--bundle", RELEASE_TAG="v1.0.0")
        self.assertEqual(result.returncode, 1)
        self.assertIn("not above the last Play upload", result.stderr)

    def test_github_build_with_a_line_under_unreleased_stops_before_the_keystore(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp, changelog=CHANGELOG.replace("## Unreleased\n", "## Unreleased\n\n* Fixed: late.\n"))
            result = self.run_in(root, RELEASE_TAG="v1.0.0")
        self.assertEqual(result.returncode, 1)
        self.assertIn("under '## Unreleased'", result.stderr)
        self.assertNotIn("BABBLESCRIBE_KEYSTORE", result.stderr)

    def test_github_build_with_a_line_under_a_released_heading_stops_before_the_keystore(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp, changelog=CHANGELOG.replace("* Fixed: old thing.", "* Fixed: old thing.\n* Fixed: merged late."))
            result = self.run_in(root, RELEASE_TAG="v1.0.0")
        self.assertEqual(result.returncode, 1)
        self.assertIn("already released", result.stderr)
        self.assertNotIn("BABBLESCRIBE_KEYSTORE", result.stderr)

    def test_github_build_without_release_tags_in_the_clone_stops_before_the_keystore(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp, tags=())
            result = self.run_in(root, RELEASE_TAG="v1.0.0")
        self.assertEqual(result.returncode, 1)
        self.assertIn("git fetch --tags", result.stderr)
        self.assertNotIn("BABBLESCRIBE_KEYSTORE", result.stderr)

    def test_both_release_paths_refuse_a_tree_with_a_change(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            (root / "app/Leftover.kt").write_text("debug edit")
            github = self.run_in(root, RELEASE_TAG="v1.0.0")
            bundle = self.run_in(root, "--bundle", RELEASE_TAG="v1.0.0")
            play = self.run_in(root, "--play")
        for result in (github, bundle):
            self.assertEqual(result.returncode, 1)
            self.assertIn("untracked change", result.stderr)
            self.assertNotIn("BABBLESCRIBE_KEYSTORE", result.stderr)
        self.assertNotIn("untracked change", play.stderr)

    def test_both_release_paths_refuse_an_ignored_file_under_app_src(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            (root / "app/src/main").mkdir(parents=True)
            (root / "app/src/main/Main.kt").write_text("fun main() {}")
            (root / ".gitignore").write_text("artifacts/\n__pycache__/\napp/src/main/jniLibs/\n")
            git(root, "add", "-A")
            git(root, "commit", "-q", "-m", "ignore jniLibs")
            (root / "app/src/main/jniLibs").mkdir(parents=True)
            (root / "app/src/main/jniLibs/libleft.so").write_text("a local experiment")
            github = self.run_in(root, RELEASE_TAG="v1.0.0")
            bundle = self.run_in(root, "--bundle", RELEASE_TAG="v1.0.0")
        for result in (github, bundle):
            self.assertEqual(result.returncode, 1)
            self.assertIn("ignored file(s) in a place the build packs", result.stderr)
            self.assertNotIn("BABBLESCRIBE_KEYSTORE", result.stderr)

    def test_github_build_refuses_a_tag_that_points_elsewhere(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp, tags=("v0.9.0", "v1.0.0"))
            result = self.run_in(root, RELEASE_TAG="v1.0.0")
        self.assertEqual(result.returncode, 1)
        self.assertIn("not at HEAD", result.stderr)

    def test_the_script_has_no_variable_that_redirects_the_checks(self):
        text = (SCRIPTS / "build-release.sh").read_text()
        for name in ("RELEASE_CHANGELOG", "RELEASING_DOC"):
            self.assertNotIn(name, text)
        self.assertIn("--clean-tree", text)
        self.assertIn("git rev-parse HEAD", text)

    def test_bundle_also_refuses_a_wrong_tag(self):
        result = self.run_with_env("--bundle", RELEASE_TAG="v0.0.1")
        self.assertEqual(result.returncode, 1)
        self.assertIn("must be v", result.stderr)

    def test_play_test_build_skips_the_release_checks(self):
        result = self.run_with_env("--play", RELEASE_TAG="v0.0.1")
        self.assertIn("BABBLESCRIBE_KEYSTORE", result.stderr)
        self.assertNotIn("must be v", result.stderr)

    def test_bundle_with_a_clear_version_then_needs_the_keystore(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            git(root, "tag", "v1.0.0")
            result = self.run_in(root, "--bundle", RELEASE_TAG="v1.0.0")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("BABBLESCRIBE_KEYSTORE", result.stderr)
        self.assertIn("tree clean", result.stdout)

    def test_bundle_without_a_tag_stops_before_the_keystore(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            for extra in ({}, {"RELEASE_TAG": ""}):
                result = self.run_in(root, "--bundle", **extra)
                self.assertEqual(result.returncode, 1, extra)
                self.assertIn("RELEASE_TAG", result.stderr)
                self.assertNotIn("BABBLESCRIBE_KEYSTORE", result.stderr)
                self.assertNotIn("tree clean", result.stdout)

    def test_bundle_needs_the_tag_to_exist_and_stops_before_the_keystore(self):
        """A bundle built before the tag exists could come from another commit than the one the tag later names."""
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            bundle = self.run_in(root, "--bundle", RELEASE_TAG="v1.0.0")
            github = self.run_in(root, RELEASE_TAG="v1.0.0")
            git(root, "tag", "v1.0.0")
            tagged = self.run_in(root, "--bundle", RELEASE_TAG="v1.0.0")
        self.assertEqual(bundle.returncode, 1)
        self.assertIn("tag v1.0.0 does not exist", bundle.stderr)
        self.assertNotIn("BABBLESCRIBE_KEYSTORE", bundle.stderr)
        self.assertNotIn("tree clean", bundle.stdout)
        # The GitHub APK is built before its tag exists (gh release create makes the tag): it must not need it.
        self.assertIn("BABBLESCRIBE_KEYSTORE", github.stderr)
        self.assertNotIn("does not exist", github.stderr)
        self.assertIn("BABBLESCRIBE_KEYSTORE", tagged.stderr)

    def test_a_file_planted_in_the_generated_legal_assets_is_deleted_before_gradle_runs(self):
        """app/build/generated/legalAssets is an assets folder the Copy task never cleans and git ignores: the script must empty it."""
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            (root / ".gitignore").write_text("artifacts/\n__pycache__/\nbuild/\n")
            (root / "gradlew").write_text('#!/bin/sh\nif [ -e app/build/generated/legalAssets/legal/licenses/planted.txt ]; then echo PLANTED_SURVIVED >&2; '
                                          'else echo PLANTED_GONE >&2; fi\nexit 1\n')
            (root / "gradlew").chmod(0o755)
            git(root, "add", "-A")
            git(root, "commit", "-q", "-m", "fake gradle wrapper")
            git(root, "tag", "v1.0.0")
            planted = root / "app/build/generated/legalAssets/legal/licenses/planted.txt"
            planted.parent.mkdir(parents=True)
            planted.write_text("planted")
            keys = {"BABBLESCRIBE_KEYSTORE": "unused.p12", "BABBLESCRIBE_KEYSTORE_PASSWORD": "unused"}
            result = self.run_in(root, RELEASE_TAG="v1.0.0", **keys)
            self.assertIn("tree clean", result.stdout)
            self.assertIn("PLANTED_GONE", result.stderr)
            self.assertNotIn("PLANTED_SURVIVED", result.stderr)
            self.assertFalse(planted.exists())

    def build_with_stubs(self, audit_exit, tag="v1.0.0", extra_env=None):
        """Run the whole script in a clone whose gradlew writes the APK and whose two checks are stubs that log their arguments."""
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp)
            (root / "gradlew").write_text("#!/bin/sh\nmkdir -p app/build/outputs/apk/oss/release\n"
                                          "echo apk > app/build/outputs/apk/oss/release/app-oss-release.apk\n")
            (root / "gradlew").chmod(0o755)
            stub = ("import os, sys\nprint('STUB', sys.argv[0].split('/')[-1], *sys.argv[1:])\n"
                    "print('SEEN', sorted(k for k in os.environ if 'KEYSTORE' in k))\nsys.exit(%d)\n")
            (root / "artifacts").mkdir()
            (root / "artifacts/BabbleScribe-1.0.0-audit.json").write_text("an older report")
            (root / "scripts/check_apk_signer.py").write_text(stub % 0)
            (root / "scripts/audit_apk.py").write_text(stub % audit_exit)
            (root / ".gitignore").write_text("artifacts/\n__pycache__/\nbuild/\n")
            git(root, "add", "-A")
            git(root, "commit", "-q", "-m", "stubs")
            keys = {"BABBLESCRIBE_KEYSTORE": "unused.p12", "BABBLESCRIBE_KEYSTORE_PASSWORD": "unused"}
            result = self.run_in(root, RELEASE_TAG=tag, **keys, **(extra_env or {}))
            made = sorted(path.name for path in (root / "artifacts").iterdir())
        return result, made

    def test_the_full_apk_check_runs_with_the_pinned_certificate_after_the_signer_check(self):
        result, made = self.build_with_stubs(0)
        self.assertEqual(result.returncode, 0, result.stderr)
        signer = result.stdout.index("STUB check_apk_signer.py")
        audit = result.stdout.index("STUB audit_apk.py --apk artifacts/BabbleScribe-1.0.0.apk --flavor oss --pinned-certificate "
                                    "--output artifacts/BabbleScribe-1.0.0-audit.json")
        self.assertLess(signer, audit)
        self.assertEqual(["BabbleScribe-1.0.0-SHA256SUMS", "BabbleScribe-1.0.0.apk"], made)

    def test_an_older_audit_report_is_removed_even_when_the_build_stops_early(self):
        result, made = self.build_with_stubs(0, tag="v0.0.1")
        self.assertEqual(result.returncode, 1)
        self.assertEqual([], made)

    def test_the_two_apk_checks_do_not_see_the_keystore_variables(self):
        older = {f"{prefix}_KEYSTORE{suffix}": "older" for prefix in ("BABBLEFLOW", "MURMUR") for suffix in ("", "_PASSWORD")}  # brand-legacy
        result, _ = self.build_with_stubs(0, extra_env=older)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(["SEEN []", "SEEN []"], [line for line in result.stdout.splitlines() if line.startswith("SEEN")])

    def test_a_failed_apk_check_stops_the_build_and_leaves_no_release_files(self):
        result, made = self.build_with_stubs(1)
        self.assertEqual(result.returncode, 1)
        self.assertEqual([], made)
        self.assertNotIn("Built commit:", result.stdout)

    def test_the_script_reminds_after_the_built_commit_when_a_released_section_was_edited(self):
        text = (SCRIPTS / "build-release.sh").read_text()
        built = text.index('echo "Built commit:')
        reminder = text.index('  echo "released changelog edited under ALLOW_RELEASED_CHANGELOG_EDIT=')
        self.assertLess(built, reminder)
        self.assertIn("must say what was corrected", text[reminder:])
        self.assertIn('if [ -n "${ALLOW_RELEASED_CHANGELOG_EDIT:-}" ]', text[built:reminder])

    def test_only_the_bundle_asks_for_the_tag_to_exist(self):
        text = (SCRIPTS / "build-release.sh").read_text()
        self.assertIn("else check_args+=(--require-tag); fi", text)

    def test_bundle_refuses_a_tag_that_points_elsewhere(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp, tags=("v0.9.0", "v1.0.0"))
            result = self.run_in(root, "--bundle", RELEASE_TAG="v1.0.0")
        self.assertEqual(result.returncode, 1)
        self.assertIn("not at HEAD", result.stderr)
        self.assertNotIn("BABBLESCRIBE_KEYSTORE", result.stderr)

    def test_bundle_refuses_a_line_under_a_released_heading(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp, changelog=CHANGELOG.replace("* Fixed: old thing.", "* Fixed: old thing.\n* Fixed: merged late."))
            result = self.run_in(root, "--bundle", RELEASE_TAG="v1.0.0")
        self.assertEqual(result.returncode, 1)
        self.assertIn("already released", result.stderr)
        self.assertNotIn("BABBLESCRIBE_KEYSTORE", result.stderr)

    def test_the_override_reaches_the_script_and_a_wrong_value_stops_it_before_the_keystore(self):
        edited = CHANGELOG.replace("* Fixed: old thing.", "* Fixed: old thing, corrected.")
        with tempfile.TemporaryDirectory() as tmp:
            root = make_clone(tmp, changelog=edited)
            plain = self.run_in(root, RELEASE_TAG="v1.0.0")
            git(root, "tag", "v1.0.0")
            wrong = self.run_in(root, RELEASE_TAG="v1.0.0", ALLOW_RELEASED_CHANGELOG_EDIT="v0.8.0")
            right = self.run_in(root, RELEASE_TAG="v1.0.0", ALLOW_RELEASED_CHANGELOG_EDIT="v0.9.0")
            bundle = self.run_in(root, "--bundle", RELEASE_TAG="v1.0.0", ALLOW_RELEASED_CHANGELOG_EDIT="v0.9.0")
        self.assertEqual(plain.returncode, 1)
        self.assertEqual(wrong.returncode, 1)
        self.assertIn("previous release tag is v0.9.0", wrong.stderr)
        for result in (plain, wrong):
            self.assertNotIn("BABBLESCRIBE_KEYSTORE", result.stderr)
        for result in (right, bundle):
            self.assertIn("BABBLESCRIBE_KEYSTORE", result.stderr)
            self.assertIn("+ added: new line 12, under '## 0.9.0'", result.stderr)


if __name__ == "__main__":
    unittest.main()
