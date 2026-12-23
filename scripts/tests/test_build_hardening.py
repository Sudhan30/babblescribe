"""Tests for the Gradle wrapper check and for how the release scripts run Gradle. Every run uses a scratch copy with a stub
gradlew and made up signing values; no keystore or password is read.
Run: python3 -I -m unittest discover -s scripts/tests"""
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent.parent
ROOT = SCRIPTS.parent
JAR = Path("gradle/wrapper/gradle-wrapper.jar")
# The variables that hold the keystore path or its password, under today's name and the older ones.
KEY_NAMES = [f"{prefix}_{suffix}" for prefix in ("BABBLESCRIBE", "BABBLEFLOW", "MURMUR")  # brand-legacy
             for suffix in ("KEYSTORE", "KEYSTORE_PASSWORD")]
# Records its arguments and the names (never the values) of the signing variables it was given.
STUB_GRADLEW = f"""#!/usr/bin/env bash
printf '%s\\n' "$@" > gradlew-args
for name in {" ".join(KEY_NAMES)}; do
  if [ -n "${{!name+set}}" ]; then echo "$name"; fi
done > gradlew-keys
"""


def scratch(tmp, *scripts):
    """A throwaway tree with the named scripts, the real wrapper jar and a stub gradlew."""
    root = Path(tmp) / "tree"
    (root / "scripts").mkdir(parents=True)
    (root / "app").mkdir()
    for name in scripts:
        shutil.copy(SCRIPTS / name, root / "scripts" / name)
    (root / JAR).parent.mkdir(parents=True)
    shutil.copy(ROOT / JAR, root / JAR)
    (root / "gradlew").write_text(STUB_GRADLEW)
    (root / "gradlew").chmod(0o755)
    return root


def run(root, *command):
    env = {"PATH": os.environ["PATH"], "HOME": str(root), **{name: "made-up" for name in KEY_NAMES}}
    return subprocess.run([str(root / command[0]), *command[1:]], cwd=root, env=env, capture_output=True, text=True)


class WrapperJar(unittest.TestCase):
    def check(self, change=None):
        with tempfile.TemporaryDirectory() as tmp:
            root = scratch(tmp, "check-wrapper-jar.sh")
            if change:
                change(root / JAR)
            return run(root, "scripts/check-wrapper-jar.sh")

    def test_the_committed_jar_passes(self):
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_a_changed_jar_fails(self):
        result = self.check(lambda jar: jar.write_bytes(jar.read_bytes() + b"x"))
        self.assertEqual(result.returncode, 1)
        self.assertIn("not the expected Gradle wrapper", result.stderr)

    def test_a_missing_jar_fails(self):
        self.assertEqual(self.check(Path.unlink).returncode, 1)

    def test_the_brand_job_checks_the_jar_before_any_other_script(self):
        workflow = (ROOT / ".github/workflows/build-apk.yml").read_text()
        brand = workflow.split("\n  brand:\n", 1)[1].split("\n  test-oss:\n", 1)[0]
        runs = [line.strip() for line in brand.splitlines() if line.strip().startswith("- run:")]
        self.assertEqual(runs[0], "- run: scripts/check-wrapper-jar.sh")
        # A failed check must turn the job red.
        self.assertNotIn("continue-on-error", brand)

    def test_the_release_build_stops_on_a_changed_jar_before_gradle_runs(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = scratch(tmp, "build-release.sh", "check-wrapper-jar.sh")
            (root / "app/build.gradle.kts").write_text('versionName = "1.0.0"\n')
            (root / JAR).write_bytes(b"not the wrapper")
            # --play skips the changelog and git checks, which need a real clone, and still signs with the key.
            result = run(root, "scripts/build-release.sh", "--play")
            self.assertEqual(result.returncode, 1)
            self.assertIn("not the expected Gradle wrapper", result.stderr)
            self.assertFalse((root / "gradlew-args").exists(), "gradlew ran")

    def test_the_owner_validation_build_stops_on_a_changed_jar_before_gradle_runs(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = scratch(tmp, "build-google-backup-validation.sh", "check-wrapper-jar.sh")
            (root / JAR).write_bytes(b"not the wrapper")
            result = run(root, "scripts/build-google-backup-validation.sh")
            self.assertEqual(result.returncode, 1)
            self.assertIn("not the expected Gradle wrapper", result.stderr)
            self.assertFalse((root / "gradlew-args").exists(), "gradlew ran")

    def test_the_bundle_check_stops_on_a_changed_jar_before_gradle_runs(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = scratch(tmp, "verify-bundle.sh", "check-wrapper-jar.sh")
            (root / JAR).write_bytes(b"not the wrapper")
            result = run(root, "scripts/verify-bundle.sh", "app.aab", "app.apk")
            self.assertEqual(result.returncode, 1)
            self.assertIn("not the expected Gradle wrapper", result.stderr)
            self.assertFalse((root / "gradlew-args").exists(), "gradlew ran")


class SignedBuildsUseNoDaemon(unittest.TestCase):
    """With the committed jar, each signing build reaches Gradle. The stub builds nothing, so the script stops afterwards."""

    def gradle_args(self, script, *args):
        with tempfile.TemporaryDirectory() as tmp:
            root = scratch(tmp, script, "check-wrapper-jar.sh")
            (root / "app/build.gradle.kts").write_text('versionName = "1.0.0"\n')
            run(root, f"scripts/{script}", *args)
            return (root / "gradlew-args").read_text().split()

    def test_the_release_build(self):
        self.assertIn("--no-daemon", self.gradle_args("build-release.sh", "--play"))

    def test_the_owner_validation_build(self):
        self.assertIn("--no-daemon", self.gradle_args("build-google-backup-validation.sh"))


class BundleClasspathLookup(unittest.TestCase):
    def test_gradle_gets_no_signing_variable_and_leaves_no_daemon(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = scratch(tmp, "verify-bundle.sh", "check-wrapper-jar.sh")
            # The stub prints no classpath, so the script stops right after the lookup.
            result = run(root, "scripts/verify-bundle.sh", "app.aab", "app.apk")
            self.assertIn("could not resolve the bundletool classpath", result.stderr)
            args = (root / "gradlew-args").read_text().split()
            self.assertIn("--no-daemon", args)
            self.assertIn(":app:printBundletoolClasspath", args)
            self.assertEqual((root / "gradlew-keys").read_text(), "")


if __name__ == "__main__":
    unittest.main()
