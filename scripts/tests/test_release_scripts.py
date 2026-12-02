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

DOC = """# Releasing

### Last Play upload

| versionCode | versionName | Date | Track |
|---|---|---|---|
{rows}

## Next section

| 999 | not | a | row |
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

    def test_bundle_with_a_clear_version_then_needs_the_keystore(self):
        with tempfile.TemporaryDirectory() as tmp:
            doc = Path(tmp) / "RELEASING.md"
            doc.write_text(DOC.format(rows=""))
            result = self.run_script("--bundle", doc=doc)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("BABBLESCRIBE_KEYSTORE", result.stderr)


if __name__ == "__main__":
    unittest.main()
