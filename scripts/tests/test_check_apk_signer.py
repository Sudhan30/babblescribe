"""Tests for scripts/check_apk_signer.py. A fake apksigner prints a chosen digest; no keystore or real APK is used.
Run: python3 -I -m unittest discover -s scripts/tests"""
import os
import re
import shlex
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent.parent
ROOT = SCRIPTS.parent
CHECK = SCRIPTS / "check_apk_signer.py"
sys.path.insert(0, str(SCRIPTS))
import build_site  # noqa: E402

PINNED = build_site.APP_CERT_SHA256
OTHER = "14:FD:85:CC:36:37:70:5E:A1:D1:C4:63:B1:3B:29:E7:06:A4:4D:E9:A7:F4:48:E0:2C:0C:52:CB:70:22:94:A8"  # the debug key


def digest_line(value, signer=1):
    return f"Signer #{signer} certificate SHA-256 digest: {value}"


class CheckApkSigner(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.dir = Path(self._tmp.name)
        self.apk = self.dir / "app.apk"
        self.apk.write_bytes(b"not a real apk")

    def fake(self, stdout="", exit_code=0, name="apksigner", directory=None):
        """Write a fake apksigner that prints stdout and exits with exit_code."""
        directory = directory or self.dir
        directory.mkdir(parents=True, exist_ok=True)
        path = directory / name
        # Only shell builtins: the tests run with a PATH that holds no other program.
        path.write_text(f"#!/bin/sh\nprintf '%s' {shlex.quote(stdout)}\nexit {exit_code}\n")
        path.chmod(path.stat().st_mode | stat.S_IXUSR)
        return path

    def run_check(self, *args, env=None):
        base = {"PATH": str(self.dir / "empty"), "HOME": str(self.dir)}
        base.update(env or {})
        return subprocess.run([sys.executable, "-I", str(CHECK), *args], env=base, capture_output=True, text=True)

    def test_pinned_digest_passes(self):
        signer = self.fake(digest_line(PINNED) + "\n")
        result = self.run_check(str(self.apk), "--apksigner", str(signer))
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_colons_and_lower_case_pass(self):
        plain = PINNED.replace(":", "").lower()
        signer = self.fake(digest_line(plain) + "\n")
        self.assertEqual(self.run_check(str(self.apk), "--apksigner", str(signer)).returncode, 0)
        signer = self.fake(digest_line(PINNED.lower()) + "\n")
        self.assertEqual(self.run_check(str(self.apk), "--apksigner", str(signer)).returncode, 0)

    def test_other_digest_fails_and_names_a_mismatch(self):
        signer = self.fake(digest_line(OTHER) + "\n")
        result = self.run_check(str(self.apk), "--apksigner", str(signer))
        self.assertEqual(result.returncode, 1)
        self.assertIn("not signed by the pinned release certificate", result.stderr)

    def test_a_prefix_of_the_pinned_digest_fails(self):
        signer = self.fake(digest_line(PINNED[:11]) + "\n")
        self.assertEqual(self.run_check(str(self.apk), "--apksigner", str(signer)).returncode, 1)

    def test_a_second_signer_with_another_digest_fails(self):
        signer = self.fake(digest_line(PINNED, 1) + "\n" + digest_line(OTHER, 2) + "\n")
        self.assertEqual(self.run_check(str(self.apk), "--apksigner", str(signer)).returncode, 1)

    def test_a_second_signer_line_with_trailing_text_fails_closed(self):
        for second in (digest_line(OTHER, 2) + " (lineage)", digest_line(OTHER, 2) + "x", digest_line("", 2),
                       digest_line(PINNED, 2) + " (lineage)"):
            with self.subTest(second=second):
                signer = self.fake(digest_line(PINNED, 1) + "\n" + second + "\n")
                result = self.run_check(str(self.apk), "--apksigner", str(signer))
                self.assertEqual(result.returncode, 1)
                self.assertIn("could not be checked", result.stderr)

    def test_messages_name_the_apksigner_that_ran(self):
        signer = self.fake(digest_line(PINNED) + "\n")
        ok = self.run_check(str(self.apk), "--apksigner", str(signer))
        self.assertIn(f"apksigner: {signer}", ok.stdout)
        for stdout, code in ((digest_line(OTHER) + "\n", 0), ("Verifies\n", 0), (digest_line(PINNED) + "\n", 1)):
            with self.subTest(stdout=stdout, code=code):
                bad = self.fake(stdout, exit_code=code)
                result = self.run_check(str(self.apk), "--apksigner", str(bad))
                self.assertEqual(result.returncode, 1)
                self.assertIn(f"apksigner: {bad}", result.stderr)

    def test_no_digest_line_fails(self):
        signer = self.fake("Verifies\nSigner #1 certificate DN: CN=Somebody\n")
        result = self.run_check(str(self.apk), "--apksigner", str(signer))
        self.assertEqual(result.returncode, 1)
        self.assertIn("no certificate SHA-256 digest", result.stderr)

    def test_apksigner_exiting_non_zero_fails_even_with_the_pinned_digest(self):
        signer = self.fake(digest_line(PINNED) + "\n", exit_code=1)
        result = self.run_check(str(self.apk), "--apksigner", str(signer))
        self.assertEqual(result.returncode, 1)
        self.assertIn("apksigner verify failed", result.stderr)

    def test_missing_apksigner_fails(self):
        result = self.run_check(str(self.apk))
        self.assertEqual(result.returncode, 1)
        self.assertIn("apksigner not found", result.stderr)

    def test_missing_apksigner_path_fails(self):
        result = self.run_check(str(self.apk), "--apksigner", str(self.dir / "nope"))
        self.assertEqual(result.returncode, 1)

    def test_missing_apk_fails(self):
        signer = self.fake(digest_line(PINNED) + "\n")
        result = self.run_check(str(self.dir / "gone.apk"), "--apksigner", str(signer))
        self.assertEqual(result.returncode, 1)

    def test_finds_apksigner_on_path(self):
        self.fake(digest_line(PINNED) + "\n", directory=self.dir / "bin")
        result = self.run_check(str(self.apk), env={"PATH": str(self.dir / "bin")})
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_finds_the_newest_build_tools_apksigner(self):
        sdk = self.dir / "sdk"
        self.fake(digest_line(OTHER) + "\n", directory=sdk / "build-tools" / "9.0.0")
        self.fake(digest_line(PINNED) + "\n", directory=sdk / "build-tools" / "10.0.0")
        result = self.run_check(str(self.apk), env={"ANDROID_HOME": str(sdk)})
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_pinned_fingerprint_matches_the_release_doc(self):
        doc = (ROOT / "docs" / "RELEASING.md").read_text()
        section = doc.split("### Fingerprints", 1)[1].split("* **Debug keystore**", 1)[0]
        found = re.findall(r"SHA-256 `([0-9A-F:]+)`", section)
        self.assertEqual(found, [PINNED])


class BuildReleaseWiring(unittest.TestCase):
    def test_signer_check_runs_on_the_oss_path_before_the_checksum_line(self):
        lines = (SCRIPTS / "build-release.sh").read_text().splitlines()
        code = [(i, l) for i, l in enumerate(lines) if not l.lstrip().startswith("#")]
        check = [i for i, l in code if "check_apk_signer.py" in l]
        sums = [i for i, l in code if l.startswith("(cd artifacts && sha256sum") and "SHA256SUMS" in l]
        self.assertEqual(len(check), 1)
        self.assertTrue(sums)
        self.assertLess(check[0], sums[0])
        self.assertIn('"$flavor" = oss', lines[check[0] - 1])
        self.assertIn('"artifacts/BabbleScribe-$app_version.apk"', lines[check[0]])

    def test_a_refused_apk_and_any_old_checksum_file_are_deleted(self):
        lines = (SCRIPTS / "build-release.sh").read_text().splitlines()
        code = [(i, l) for i, l in enumerate(lines) if not l.lstrip().startswith("#")]
        copy = [i for i, l in code if l.startswith("cp ") and ".apk" in l and "outputs/apk" in l]
        stale = [i for i, l in code if l.startswith("rm -f") and "-SHA256SUMS" in l]
        check = [i for i, l in code if "check_apk_signer.py" in l]
        self.assertEqual(len(copy), 1)
        self.assertEqual(len(stale), 1)
        self.assertLess(stale[0], copy[0])
        self.assertIn('rm -f "artifacts/BabbleScribe-$app_version.apk"; exit 1', lines[check[0]])

    def test_the_bundle_checksum_is_written_after_verify_bundle(self):
        lines = (SCRIPTS / "build-release.sh").read_text().splitlines()
        code = [(i, l) for i, l in enumerate(lines) if not l.lstrip().startswith("#")]
        verify = [i for i, l in code if "scripts/verify-bundle.sh" in l]
        aab = [i for i, l in code if "sha256sum" in l and ".aab" in l]
        self.assertEqual(len(verify), 1)
        self.assertEqual(len(aab), 1)
        self.assertLess(verify[0], aab[0])


if __name__ == "__main__":
    unittest.main()
