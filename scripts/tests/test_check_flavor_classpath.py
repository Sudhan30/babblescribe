"""Tests for scripts/check_flavor_classpath.py. Run: python3 -m unittest discover -s scripts/tests"""
import contextlib
import io
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import check_flavor_classpath as check  # noqa: E402

LITERTLM = "com.google.ai.edge.litertlm:litertlm-android:0.18.1"
BROWSER = "androidx.browser:browser:1.9.0"
COMMON = ["androidx.core:core:1.13.1", BROWSER, "org.jetbrains.kotlin:kotlin-stdlib:2.2.10", LITERTLM]
PLAY_ONLY = [
    "com.google.android.gms:play-services-auth:21.6.0",
    "com.google.android.gms:play-services-auth-api-phone:18.0.2",
    "com.google.android.gms:play-services-auth-base:18.0.10",
    "com.google.android.gms:play-services-base:18.5.0",
    "com.google.android.gms:play-services-basement:18.9.0",
    "com.google.android.gms:play-services-fido:20.0.1",
    "com.google.android.gms:play-services-tasks:18.2.0",
    "org.bouncycastle:bcprov-jdk18on:1.86",
    "com.nulab-inc:zxcvbn:1.9.0",
    "com.google.android.play:review:2.0.2",
    "com.google.android.play:core-common:2.0.4",
]


def dump(oss=(), play=(), oss_debug=(), play_debug=()):
    lines = ["Starting a Gradle Daemon", "--> Retrieved no components for: x"]
    lines += [f"FLAVOR_MODULE oss {m}" for m in [*COMMON, *oss]]
    lines += [f"FLAVOR_MODULE play {m}" for m in [*COMMON, *PLAY_ONLY, *play]]
    lines += [f"FLAVOR_MODULE oss-debug {m}" for m in [*COMMON, *oss_debug]]
    lines += [f"FLAVOR_MODULE play-debug {m}" for m in [*COMMON, *PLAY_ONLY, *play_debug]]
    return "\n".join(lines)


def run(text):
    with tempfile.TemporaryDirectory() as directory:
        path = Path(directory) / "classpaths.txt"
        path.write_text(text)
        err = io.StringIO()
        with contextlib.redirect_stderr(err), contextlib.redirect_stdout(io.StringIO()):
            code = check.main(["--input", str(path)])
    return code, err.getvalue()


class CheckFlavorClasspathTest(unittest.TestCase):
    def test_expected_classpaths_pass(self):
        self.assertEqual(run(dump())[0], 0)

    def test_litertlm_is_required_in_every_flavor_and_classpath(self):
        # The mutation: dropping the dependency (or moving it to a source set) must not pass silently.
        for key in ("oss", "play", "oss-debug", "play-debug"):
            lines = [l for l in dump().splitlines() if not (l.startswith(f"FLAVOR_MODULE {key} ") and LITERTLM in l)]
            code, err = run("\n".join(lines))
            self.assertEqual(code, 1, key)
            self.assertIn("is missing expected com.google.ai.edge.litertlm:litertlm-android", err)

    def test_the_browser_panel_is_required_in_every_flavor_and_classpath(self):
        # The mutation: dropping androidx.browser (the browser panel, ADR 0013) must not pass silently.
        for key in ("oss", "play", "oss-debug", "play-debug"):
            lines = [l for l in dump().splitlines() if not (l.startswith(f"FLAVOR_MODULE {key} ") and BROWSER in l)]
            code, err = run("\n".join(lines))
            self.assertEqual(code, 1, key)
            self.assertIn("is missing expected androidx.browser:browser", err)

    def test_a_second_google_ai_module_fails_in_both_flavors(self):
        for module in ("com.google.ai.edge.litert:litert:2.0.0", "com.google.mediapipe:tasks-genai:0.10.29",
                       "com.google.ai.edge.litertlm:litertlm-jvm:0.18.1"):
            for kwargs in ({"oss": [module]}, {"play": [module]}):
                code, err = run(dump(**kwargs))
                self.assertEqual(code, 1, module)
                self.assertIn("outside the allowlist", err)

    def test_oss_with_play_services_fails(self):
        # The mutation: moving the dependency from playImplementation to implementation puts it in oss.
        code, err = run(dump(oss=PLAY_ONLY))
        self.assertEqual(code, 1)
        self.assertIn("oss release classpath contains com.google.android.gms:play-services-auth:21.6.0", err)

    def test_play_allows_only_the_review_modules_from_google_play(self):
        for module in ("com.google.android.play:app-update:2.1.0", "com.google.android.play:integrity:1.4.0", "com.google.android.play:core:1.10.3"):
            code, err = run(dump(play=[module]))
            self.assertEqual(code, 1, module)
            self.assertIn("Google Play module outside the allowlist", err)

    def test_oss_forbids_the_review_library(self):
        for module in ("com.google.android.play:review:2.0.2", "com.google.android.play:core-common:2.0.4"):
            code, err = run(dump(oss=[module]))
            self.assertEqual(code, 1, module)
            self.assertIn("oss release classpath contains " + module, err)

    def test_play_must_keep_the_review_library(self):
        lines = [l for l in dump().splitlines() if not (l.startswith("FLAVOR_MODULE play ") and "play:review" in l)]
        code, err = run("\n".join(lines))
        self.assertEqual(code, 1)
        self.assertIn("is missing expected com.google.android.play:review", err)

    def test_oss_forbids_each_family(self):
        for module in ("com.google.firebase:firebase-common:21.0.0", "com.google.mlkit:genai-prompt:1.0.0",
                       "com.google.android.datatransport:transport-api:3.0.0",
                       "com.google.android.gms.ads:foo:1.0", "com.google.android.play:core:1.10.3",
                       "com.google.android.ump:user-messaging-platform:3.0.0",
                       "com.google.android.libraries.identity.googleid:googleid:1.1.0"):
            with self.subTest(module=module):
                self.assertEqual(run(dump(oss=[module]))[0], 1)

    def test_debug_classpaths_are_checked(self):
        code, err = run(dump(oss_debug=PLAY_ONLY[:1]))
        self.assertEqual(code, 1)
        self.assertIn("oss debug classpath contains", err)
        code, err = run(dump(play_debug=["com.google.android.gms:play-services-location:21.0.0"]))
        self.assertEqual(code, 1)
        self.assertIn("play debug classpath contains Google module outside the allowlist", err)

    def test_oss_allows_unrelated_google_modules(self):
        self.assertEqual(run(dump(oss=["com.google.android.material:material:1.14.0",
                                       "com.google.guava:listenablefuture:1.0"]))[0], 0)

    def test_play_gms_outside_allowlist_fails(self):
        for module in ("com.google.android.gms:play-services-location:21.0.0",
                       "com.google.android.gms:play-services-measurement-api:22.0.0",
                       "com.google.android.gms:play-services-ads-identifier:18.0.0",
                       "com.google.android.gms.ads:foo:1.0"):
            with self.subTest(module=module):
                code, err = run(dump(play=[module]))
                self.assertEqual(code, 1)
                self.assertIn(module, err)

    def test_play_firebase_and_datatransport_fail(self):
        for module in ("com.google.firebase:firebase-common:21.0.0",
                       "com.google.android.datatransport:transport-api:3.0.0"):
            with self.subTest(module=module):
                self.assertEqual(run(dump(play=[module]))[0], 1)

    def test_play_may_gain_mlkit(self):
        # ADR-003 plans ML Kit in the play flavor; this check only pins the Google Play services set.
        self.assertEqual(run(dump(play=["com.google.mlkit:genai-prompt:1.0.0"]))[0], 0)

    def test_missing_play_dependency_fails(self):
        text = "\n".join(line for line in dump().splitlines() if "bcprov" not in line or "play-debug" in line)
        code, err = run(text)
        self.assertEqual(code, 1)
        self.assertIn("play release classpath is missing expected org.bouncycastle:bcprov-jdk18on", err)

    def test_missing_variant_dump_fails(self):
        text = "\n".join(line for line in dump().splitlines() if "-debug" not in line)
        self.assertEqual(run(text)[0], 1)

    def test_empty_dump_fails(self):
        self.assertEqual(run("BUILD FAILED")[0], 1)


if __name__ == "__main__":
    unittest.main()
