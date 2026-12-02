"""Tests for scripts/check_litertlm_packaging.py. Run: python3 -m unittest discover -s scripts/tests"""
import contextlib
import io
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import check_litertlm_packaging as check  # noqa: E402


def apk(directory, name, files):
    path = Path(directory) / name
    with zipfile.ZipFile(path, "w") as z:
        for f in files:
            z.writestr(f, b"x")
    return str(path)


def run(argv):
    err = io.StringIO()
    with contextlib.redirect_stderr(err), contextlib.redirect_stdout(io.StringIO()):
        code = check.main(argv)
    return code, err.getvalue()


LIB = "liblitertlm_jni.so"


class CheckLiteRtLmPackagingTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.dir = self._tmp.name
        self.addCleanup(self._tmp.cleanup)
        self.good = apk(self.dir, "release.apk", ["classes.dex", f"lib/arm64-v8a/{LIB}", "lib/arm64-v8a/libsherpa-onnx-jni.so"])
        self.spike = apk(self.dir, "spike.apk", ["classes.dex", f"lib/arm64-v8a/{LIB}", f"lib/x86_64/{LIB}"])

    def test_a_release_with_the_library_for_arm64_only_passes(self):
        self.assertEqual(run(["--release", self.good, "--spike", self.spike])[0], 0)

    def test_a_release_without_the_library_fails(self):
        # The mutation: an exclusion in the build leaves the library out, and on phone polishing cannot load.
        bare = apk(self.dir, "bare.apk", ["classes.dex", "lib/arm64-v8a/libsherpa-onnx-jni.so"])
        code, err = run(["--release", self.good, bare])
        self.assertEqual(code, 1)
        self.assertIn(f"missing lib/arm64-v8a/{LIB}", err)

    def test_a_release_with_another_abi_fails(self):
        # The mutation: widening abiFilters ships a 25 MB x86_64 copy.
        wide = apk(self.dir, "wide.apk", [f"lib/arm64-v8a/{LIB}", f"lib/x86_64/{LIB}"])
        code, err = run(["--release", wide])
        self.assertEqual(code, 1)
        self.assertIn(f"holds lib/x86_64/{LIB}", err)
        wide2 = apk(self.dir, "wide2.apk", [f"lib/arm64-v8a/{LIB}", f"lib/armeabi-v7a/{LIB}"])
        self.assertEqual(run(["--release", wide2])[0], 1)

    def test_every_library_of_the_aar_must_be_present(self):
        code, err = run(["--libs", LIB, "libfoo_runtime.so", "--release", self.good])
        self.assertEqual(code, 1)
        self.assertIn("libfoo_runtime.so", err)

    def test_a_spike_without_the_library_fails(self):
        code, err = run(["--release", self.good, "--spike", apk(self.dir, "s.apk", ["classes.dex"])])
        self.assertEqual(code, 1)
        self.assertIn("cannot run", err)

    def test_libs_come_from_the_gradle_task_lines_and_an_empty_list_fails(self):
        self.assertEqual(check.parse_libs("noise\nLITERTLM_NATIVE_LIB liba.so\nLITERTLM_NATIVE_LIB libb.so\nLITERTLM_NATIVE_LIB\n"), ["liba.so", "libb.so"])
        self.assertEqual(check.problems([self.good], [], set())[0][:30], "no LiteRT LM native library na")

    def test_other_native_libraries_do_not_count(self):
        self.assertEqual(run(["--release", self.good])[0], 0)


if __name__ == "__main__":
    unittest.main()
