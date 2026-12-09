"""Tests for scripts/check_release_version.py and the argument handling of scripts/build-release.sh.
No keystore is needed. Run: python3 -m unittest discover -s scripts/tests"""
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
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
        for tag in ("v1.0.1", "1.0.0", "v1.0.0-rc1", ""):
            errors, _ = crv.release_problems("1.0.0", CHANGELOG, tag)
            self.assertTrue(any("must be v1.0.0" in e for e in errors), tag)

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
            gradle, changelog = Path(tmp) / "build.gradle.kts", Path(tmp) / "CHANGELOG.md"
            gradle.write_text(GRADLE.replace('"1.0"', '"1.0.0"') % 28)
            changelog.write_text(CHANGELOG)
            base = ["--gradle", str(gradle), "--changelog", str(changelog), "--release", "--no-play-table"]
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
            gradle, changelog = Path(tmp) / "build.gradle.kts", Path(tmp) / "CHANGELOG.md"
            gradle.write_text(GRADLE.replace('"1.0"', '"1.0.0"') % 28)
            changelog.write_text(CHANGELOG.replace("## Unreleased\n", "## Unreleased\n\n* Fixed: next.\n"))
            base = ["--gradle", str(gradle), "--changelog", str(changelog), "--release", "--no-play-table"]
            self.assertEqual(crv.main(base), 0)
            self.assertEqual(crv.main(base + ["--tag", "v1.0.0"]), 1)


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
    def run_script(self, *args, doc=None):
        env = {"PATH": os.environ["PATH"], "HOME": os.environ.get("HOME", "/")}
        if doc:
            env["RELEASING_DOC"] = str(doc)
        return subprocess.run([str(SCRIPTS / "build-release.sh"), *args], env=env, capture_output=True, text=True)

    def test_unknown_option_is_a_usage_error(self):
        result = self.run_script("--nope")
        self.assertEqual(result.returncode, 2)
        self.assertIn("usage:", result.stderr)

    def test_bundle_cannot_combine_with_play(self):
        self.assertEqual(self.run_script("--bundle", "--play").returncode, 2)

    def test_bundle_is_refused_before_the_keystore_when_versioncode_is_not_above_last_upload(self):
        with tempfile.TemporaryDirectory() as tmp:
            doc = Path(tmp) / "RELEASING.md"
            doc.write_text(DOC.format(rows="| 99999 | 9.9.9 | 2099-01-01 | production |"))
            result = self.run_script("--bundle", doc=doc)
        self.assertEqual(result.returncode, 1)
        self.assertIn("not above the last Play upload", result.stderr)

    def run_with_env(self, *args, **extra):
        env = {"PATH": os.environ["PATH"], "HOME": os.environ.get("HOME", "/"), **extra}
        return subprocess.run([str(SCRIPTS / "build-release.sh"), *args], env=env, capture_output=True, text=True)

    def test_github_build_refuses_a_wrong_tag_before_the_keystore(self):
        result = self.run_with_env(RELEASE_TAG="v0.0.1")
        self.assertEqual(result.returncode, 1)
        self.assertIn("must be v", result.stderr)
        self.assertNotIn("BABBLESCRIBE_KEYSTORE", result.stderr)

    def release_fixtures(self, tmp, unreleased=""):
        """A doc whose table would refuse any versionCode, and a CHANGELOG for the real versionName."""
        name = crv.gradle_version_name((SCRIPTS.parent / "app/build.gradle.kts").read_text())
        doc, changelog = Path(tmp) / "RELEASING.md", Path(tmp) / "CHANGELOG.md"
        doc.write_text(DOC.format(rows="| 99999 | 9.9.9 | 2099-01-01 | production |"))
        changelog.write_text(f"## Unreleased\n{unreleased}\n## {name}: Fixture\n\n* Fixed: a thing.\n")
        return name, doc, changelog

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
            name, doc, changelog = self.release_fixtures(tmp)
            result = self.run_with_env(RELEASE_TAG=f"v{name}", RELEASING_DOC=str(doc), RELEASE_CHANGELOG=str(changelog))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("BABBLESCRIBE_KEYSTORE", result.stderr)
        self.assertNotIn("last Play upload", result.stderr)
        self.assertNotIn("last Play upload", result.stdout)
        self.assertNotIn("versionCode", result.stdout)

    def test_bundle_with_the_same_fixtures_is_refused_by_the_play_table(self):
        with tempfile.TemporaryDirectory() as tmp:
            name, doc, changelog = self.release_fixtures(tmp)
            result = self.run_with_env("--bundle", RELEASE_TAG=f"v{name}", RELEASING_DOC=str(doc), RELEASE_CHANGELOG=str(changelog))
        self.assertEqual(result.returncode, 1)
        self.assertIn("not above the last Play upload", result.stderr)

    def test_github_build_with_a_line_under_unreleased_stops_before_the_keystore(self):
        with tempfile.TemporaryDirectory() as tmp:
            name, doc, changelog = self.release_fixtures(tmp, unreleased="\n* Fixed: late.\n")
            result = self.run_with_env(RELEASE_TAG=f"v{name}", RELEASING_DOC=str(doc), RELEASE_CHANGELOG=str(changelog))
        self.assertEqual(result.returncode, 1)
        self.assertIn("under '## Unreleased'", result.stderr)
        self.assertNotIn("BABBLESCRIBE_KEYSTORE", result.stderr)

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
            doc = Path(tmp) / "RELEASING.md"
            doc.write_text(DOC.format(rows=""))
            result = self.run_script("--bundle", doc=doc)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("BABBLESCRIBE_KEYSTORE", result.stderr)


if __name__ == "__main__":
    unittest.main()
