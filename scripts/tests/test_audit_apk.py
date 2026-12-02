"""Tests for the 16 KB alignment mode of scripts/audit_apk.py. Run: python3 -m unittest discover -s scripts/tests"""
import contextlib
import io
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import audit_apk as audit  # noqa: E402

READELF_16K = "  LOAD 0x0 0x0 0x0 0x1000 0x1000 R E 0x4000\n  LOAD 0x1000 0x1000 0x1000 0x10 0x10 RW 0x4000\n"
READELF_4K = "  LOAD 0x0 0x0 0x0 0x1000 0x1000 R E 0x1000\n"


class AlignmentChecksTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = Path(tmp.name)
        (self.dir / "sdk/build-tools/36.0.0").mkdir(parents=True)
        self.sdk = self.dir / "sdk"

    def apk(self, libs):
        path = self.dir / "a.apk"
        with zipfile.ZipFile(path, "w") as z:
            z.writestr("classes.dex", b"x")
            for name in libs:
                z.writestr(name, b"x")
        return path

    def check(self, libs, zip_code=0, readelf=READELF_16K):
        with mock.patch.object(audit.subprocess, "run", return_value=subprocess.CompletedProcess([], zip_code)) as zipalign, \
                mock.patch.object(audit, "run", return_value=readelf):
            result = audit.alignment_checks(self.apk(libs), self.sdk)
        args = zipalign.call_args[0][0]
        self.assertEqual(["-c", "-P", "16", "4"], args[1:5])
        return result

    def test_an_aligned_apk_with_native_libraries_passes(self):
        checks, bad = self.check(["lib/arm64-v8a/libsherpa-onnx-jni.so", "lib/arm64-v8a/liblitertlm_jni.so"])
        self.assertTrue(all(checks.values()), checks)
        self.assertEqual([], bad)

    def test_a_zip_that_zipalign_rejects_fails(self):
        checks, _ = self.check(["lib/arm64-v8a/libx.so"], zip_code=1)
        self.assertFalse(checks["zip_alignment_16k"])

    def test_a_library_with_4k_load_segments_fails_and_is_named(self):
        checks, bad = self.check(["lib/arm64-v8a/libold.so"], readelf=READELF_4K)
        self.assertFalse(checks["native_load_alignment_16k"])
        self.assertEqual(["lib/arm64-v8a/libold.so"], bad)

    def test_an_apk_with_no_native_libraries_fails(self):
        checks, _ = self.check([])
        self.assertFalse(checks["native_libraries_present"])
        self.assertFalse(checks["native_load_alignment_16k"])

    def test_the_command_exits_non_zero_when_a_check_fails(self):
        failing = ({"zip_alignment_16k": False, "native_libraries_present": True, "native_load_alignment_16k": True}, [])
        with mock.patch.object(audit, "alignment_checks", return_value=failing), mock.patch.object(audit, "sdk_root", return_value=self.sdk), \
                mock.patch.object(sys, "argv", ["audit_apk.py", "--alignment-only", "--apk", str(self.dir / "a.apk")]), \
                contextlib.redirect_stdout(io.StringIO()):
            with self.assertRaises(SystemExit) as raised:
                audit.main()
        self.assertEqual(1, raised.exception.code)


if __name__ == "__main__":
    unittest.main()
