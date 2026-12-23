"""Fixture tests for scripts/check_play_manifest.py. Run: python3 -m unittest discover -s scripts/tests"""
import contextlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import check_play_manifest as check  # noqa: E402

SERVICE = "dev.sudharsana.app.Overlay"
GUARDED = '<service android:name=".Tile" android:exported="true" android:permission="android.permission.BIND_QUICK_SETTINGS_TILE"/>'

MANIFEST = """<manifest xmlns:android="http://schemas.android.com/apk/res/android">
{permissions}
<application {application_attrs}>
<activity android:name=".Main" android:exported="true"/>
<service android:name="dev.sudharsana.app.Recording" android:exported="false"
    android:foregroundServiceType="{recording_types}"/>
<service android:name="{service}" android:exported="false" android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE">
<meta-data android:name="android.accessibilityservice" android:resource="@xml/a11y"/>
</service>
{extra}
</application>
{queries}
</manifest>"""

A11Y = """<accessibility-service xmlns:android="http://schemas.android.com/apk/res/android"
    android:accessibilityEventTypes="{events}"
    android:accessibilityFlags="{flags}"
    android:canRetrieveWindowContent="true"
    android:notificationTimeout="100"
    {extra}
    android:description="@string/d"/>"""

BASE = {
    "permissions": ["android.permission.INTERNET", "android.permission.RECORD_AUDIO"],
    "recording_types": "microphone|dataSync",
    "events": "typeViewFocused|typeWindowsChanged",
    "flags": "flagInputMethodEditor",
    "a11y_extra": "",
    "extra": "",
    "queries": "",
    "application_attrs": "",
}


def build(directory, **overrides):
    """Write a manifest and accessibility config; return (manifest path, xml dir)."""
    opts = {**BASE, **overrides}
    permissions = "\n".join(f'<uses-permission android:name="{name}"/>' for name in opts["permissions"])
    manifest = Path(directory) / "AndroidManifest.xml"
    manifest.write_text(MANIFEST.format(permissions=permissions, recording_types=opts["recording_types"],
                                        service=SERVICE, extra=opts["extra"], queries=opts["queries"],
                                        application_attrs=opts["application_attrs"]))
    xml_dir = Path(directory) / "xml"
    xml_dir.mkdir(exist_ok=True)
    (xml_dir / "a11y.xml").write_text(A11Y.format(events=opts["events"], flags=opts["flags"], extra=opts["a11y_extra"]))
    return manifest, xml_dir


class CheckPlayManifestTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        manifest, xml_dir = build(self.tmp.name)
        self.allowed = check.collect(manifest, xml_dir)

    def problems(self, **overrides):
        with tempfile.TemporaryDirectory() as directory:
            manifest, xml_dir = build(directory, **overrides)
            return check.diff(check.collect(manifest, xml_dir), self.allowed)

    def test_identical_manifest_passes(self):
        self.assertEqual([], self.problems())

    def test_extra_permission_fails(self):
        problems = self.problems(permissions=BASE["permissions"] + ["android.permission.SYSTEM_ALERT_WINDOW"])
        self.assertEqual(["new permission: android.permission.SYSTEM_ALERT_WINDOW"], problems)

    def test_new_foreground_service_type_fails(self):
        problems = self.problems(recording_types="microphone|dataSync|specialUse")
        self.assertEqual(["new foreground service type on dev.sudharsana.app.Recording: specialUse"], problems)

    def test_compiled_foreground_service_type_matches_names(self):
        # bundletool dump manifest prints microphone|dataSync as 0x00000081
        self.assertEqual([], self.problems(recording_types="0x00000081"))

    def test_compiled_foreground_service_type_with_new_bit_fails(self):
        problems = self.problems(recording_types="0x40000081")
        self.assertEqual(["new foreground service type on dev.sudharsana.app.Recording: specialUse"], problems)

    def test_new_foreground_service_fails(self):
        extra = '<service android:name=".Other" android:foregroundServiceType="location"/>'
        self.assertEqual(["new foreground service: .Other (location)"], self.problems(extra=extra))

    def test_new_accessibility_event_fails(self):
        problems = self.problems(events="typeViewFocused|typeWindowsChanged|typeViewTextChanged")
        self.assertEqual([f"new accessibility event type on {SERVICE}: typeViewTextChanged"], problems)

    def test_new_accessibility_flag_fails(self):
        problems = self.problems(flags="flagInputMethodEditor|flagRequestFilterKeyEvents")
        self.assertEqual([f"new accessibility flag on {SERVICE}: flagRequestFilterKeyEvents"], problems)

    def test_accessibility_tool_fails(self):
        problems = self.problems(a11y_extra='android:isAccessibilityTool="true"')
        self.assertEqual([f"new accessibility capability on {SERVICE}: isAccessibilityTool"], problems)

    def test_accessibility_tool_false_passes(self):
        self.assertEqual([], self.problems(a11y_extra='android:isAccessibilityTool="false"'))

    def test_new_exported_component_fails(self):
        extra = '<receiver android:name=".Boot" android:exported="true"/>'
        self.assertEqual(["new exported component: receiver:.Boot"], self.problems(extra=extra))

    def test_intent_filter_without_exported_counts_as_exported(self):
        extra = '<receiver android:name=".Boot"><intent-filter/></receiver>'
        self.assertEqual(["new exported component: receiver:.Boot"], self.problems(extra=extra))

    def guarded_allowlist(self):
        with tempfile.TemporaryDirectory() as directory:
            manifest, xml_dir = build(directory, extra=GUARDED)
            return check.collect(manifest, xml_dir)

    def test_exported_component_keeps_its_permission(self):
        self.allowed = self.guarded_allowlist()
        self.assertEqual([], self.problems(extra=GUARDED))

    def test_dropping_an_exported_components_permission_fails(self):
        self.allowed = self.guarded_allowlist()
        self.assertEqual(["exported component permission changed: service:.Tile (android.permission.BIND_QUICK_SETTINGS_TILE to none)"],
                         self.problems(extra=GUARDED.replace(' android:permission="android.permission.BIND_QUICK_SETTINGS_TILE"', "")))

    def test_changing_an_exported_components_permission_fails(self):
        self.allowed = self.guarded_allowlist()
        self.assertEqual(["exported component permission changed: service:.Tile (android.permission.BIND_QUICK_SETTINGS_TILE to android.permission.OTHER)"],
                         self.problems(extra=GUARDED.replace("BIND_QUICK_SETTINGS_TILE", "OTHER")))

    def test_new_meta_data_fails(self):
        extra = '<meta-data android:name="com.google.android.gms.version" android:value="1"/>'
        self.assertEqual(["new meta-data: com.google.android.gms.version"], self.problems(extra=extra))

    def test_queries_package_entry_fails(self):
        problems = self.problems(queries='<queries><package android:name="com.example"/></queries>')
        self.assertEqual(["new <queries> entry: package[name=com.example] (package visibility needs a Play declaration and an ADR)"], problems)

    def test_the_browser_panel_query_is_the_one_allowed_entry(self):
        panel = '<intent><action android:name="android.support.customtabs.action.CustomTabsService"/></intent>'
        with tempfile.TemporaryDirectory() as directory:
            manifest, xml_dir = build(directory, queries=f"<queries>{panel}</queries>")
            allowed = check.collect(manifest, xml_dir)
        self.assertEqual(["intent[action=android.support.customtabs.action.CustomTabsService]"], allowed["queries"])
        with tempfile.TemporaryDirectory() as directory:
            manifest, xml_dir = build(directory, queries=f"<queries>{panel}</queries>")
            self.assertEqual([], check.diff(check.collect(manifest, xml_dir), allowed))
        # A second intent beside the allowed one, or the same action with another category, fails.
        other = '<intent><action android:name="android.intent.action.VIEW"/><data android:scheme="https"/></intent>'
        with tempfile.TemporaryDirectory() as directory:
            manifest, xml_dir = build(directory, queries=f"<queries>{panel}{other}</queries>")
            problems = check.diff(check.collect(manifest, xml_dir), allowed)
        self.assertEqual(1, len(problems))
        self.assertIn("new <queries> entry: intent[", problems[0])
        # Dropping the entry from the manifest is a removal and passes.
        self.assertEqual([], self.problems())

    def test_repo_allowlist_holds_exactly_the_browser_panel_query(self):
        allowlist = json.loads((Path(__file__).resolve().parent.parent.parent / "play" / "manifest-allowlist.json").read_text())
        self.assertEqual(["intent[action=android.support.customtabs.action.CustomTabsService]"], allowlist["queries"])

    def test_oss_with_gms_entry_fails_even_when_allowlisted(self):
        with tempfile.TemporaryDirectory() as directory:
            extra = '<meta-data android:name="com.google.android.gms.version" android:value="1"/>'
            manifest, xml_dir = build(directory, extra=extra)
            allowlist = Path(directory) / "allow.json"
            allowlist.write_text(json.dumps(check.collect(manifest, xml_dir)))
            stderr = io.StringIO()
            with contextlib.redirect_stderr(stderr):
                code = check.main(["--manifest", str(manifest), "--allowlist", str(allowlist), "--xml-dir", str(xml_dir), "--flavor", "oss"])
            self.assertEqual(1, code)
            self.assertIn("com.google.android.gms", stderr.getvalue())

    def test_removals_pass(self):
        self.assertEqual([], self.problems(permissions=["android.permission.INTERNET"], flags="",
                                           recording_types="microphone"))

    def test_main_reports_every_addition_and_exits_one(self):
        with tempfile.TemporaryDirectory() as directory:
            manifest, xml_dir = build(directory, permissions=BASE["permissions"] + ["android.permission.CAMERA"],
                                      flags="flagInputMethodEditor|flagRequestFilterKeyEvents")
            allowlist = Path(directory) / "allow.json"
            allowlist.write_text(json.dumps(self.allowed))
            stderr = io.StringIO()
            with contextlib.redirect_stderr(stderr):
                code = check.main(["--manifest", str(manifest), "--allowlist", str(allowlist), "--xml-dir", str(xml_dir), "--flavor", "oss"])
            self.assertEqual(1, code)
            self.assertIn("android.permission.CAMERA", stderr.getvalue())
            self.assertIn("flagRequestFilterKeyEvents", stderr.getvalue())

    def test_main_passes_on_identical_manifest(self):
        with tempfile.TemporaryDirectory() as directory:
            manifest, xml_dir = build(directory)
            allowlist = Path(directory) / "allow.json"
            allowlist.write_text(json.dumps(self.allowed))
            with contextlib.redirect_stdout(io.StringIO()):
                code = check.main(["--manifest", str(manifest), "--allowlist", str(allowlist), "--xml-dir", str(xml_dir), "--flavor", "oss"])
            self.assertEqual(0, code)

    def cleartext(self, config, application_attrs='android:networkSecurityConfig="@xml/nsc"'):
        with tempfile.TemporaryDirectory() as directory:
            manifest, xml_dir = build(directory, application_attrs=application_attrs)
            if config is not None:
                (xml_dir / "nsc.xml").write_text(config)
            return check.cleartext_problems(manifest, [xml_dir])

    def test_cleartext_off_passes(self):
        self.assertEqual([], self.cleartext("<network-security-config><base-config cleartextTrafficPermitted=\"false\"/></network-security-config>"))

    def test_cleartext_on_fails(self):
        problems = self.cleartext("<network-security-config><base-config cleartextTrafficPermitted=\"true\"/></network-security-config>")
        self.assertEqual(2, len(problems))
        self.assertTrue(any("permits cleartext" in p for p in problems))

    def test_cleartext_domain_exception_fails(self):
        problems = self.cleartext("<network-security-config><base-config cleartextTrafficPermitted=\"false\"/>"
                                  "<domain-config cleartextTrafficPermitted=\"true\"><domain>x.test</domain></domain-config></network-security-config>")
        self.assertEqual(1, len(problems))

    def test_missing_base_config_fails(self):
        self.assertEqual(1, len(self.cleartext("<network-security-config/>")))

    def test_uses_cleartext_traffic_attribute_fails(self):
        problems = self.cleartext("<network-security-config><base-config cleartextTrafficPermitted=\"false\"/></network-security-config>",
                                  'android:networkSecurityConfig="@xml/nsc" android:usesCleartextTraffic="true"')
        self.assertEqual(1, len(problems))

    def test_no_network_security_config_fails(self):
        self.assertEqual(1, len(self.cleartext(None, "")))

    def test_main_play_fails_on_cleartext_config(self):
        with tempfile.TemporaryDirectory() as directory:
            manifest, xml_dir = build(directory, application_attrs='android:networkSecurityConfig="@xml/nsc"')
            (xml_dir / "nsc.xml").write_text("<network-security-config><base-config cleartextTrafficPermitted=\"true\"/></network-security-config>")
            allowlist = Path(directory) / "allow.json"
            allowlist.write_text(json.dumps(self.allowed))
            stderr = io.StringIO()
            with contextlib.redirect_stderr(stderr):
                code = check.main(["--manifest", str(manifest), "--allowlist", str(allowlist), "--xml-dir", str(xml_dir), "--flavor", "play"])
            self.assertEqual(1, code)
            self.assertIn("cleartext", stderr.getvalue())

    def test_repo_play_config_forbids_cleartext(self):
        play = check.ROOT / "app/src/play/res/xml/network_security_config.xml"
        self.assertIn('cleartextTrafficPermitted="false"', play.read_text())

    def test_xml_dirs_follow_the_merge_order(self):
        dirs = [d.parent.parent.name for d in check.flavor_xml_dirs("play", check.DEFAULT_XML_DIR)]
        self.assertEqual(["playRelease", "release", "play", "main"], dirs)

    def test_release_override_is_seen_before_the_flavor_config(self):
        with tempfile.TemporaryDirectory() as directory:
            manifest, xml_dir = build(directory, application_attrs='android:networkSecurityConfig="@xml/nsc"')
            release = Path(directory) / "release"
            release.mkdir()
            (release / "nsc.xml").write_text("<network-security-config><base-config cleartextTrafficPermitted=\"true\"/></network-security-config>")
            (xml_dir / "nsc.xml").write_text("<network-security-config><base-config cleartextTrafficPermitted=\"false\"/></network-security-config>")
            self.assertTrue(check.cleartext_problems(manifest, [release, xml_dir]))
            self.assertEqual([], check.cleartext_problems(manifest, [xml_dir]))

    def test_missing_manifest_exits_two(self):
        with contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(2, check.main(["--manifest", "/nonexistent/AndroidManifest.xml"]))


RESOURCES = """    resource 0x7f14000c xml/network_security_config
      () (file) res/8G.xml type=XML
    resource 0x7f14000d xml/other
      () (file) res/j2.xml type=XML
"""
VARIANT = RESOURCES.replace("res/8G.xml type=XML\n", "res/8G.xml type=XML\n      (v31) (file) res/8H.xml type=XML\n")


class StrictReadingTest(unittest.TestCase):
    def facts(self, **overrides):
        with tempfile.TemporaryDirectory() as directory:
            return check.collect(*build(directory, **overrides))

    def test_only_a_literal_false_is_private(self):
        for value in ("@ref/0x7f050001", "@bool/yes", "TRUE"):
            facts = self.facts(extra=f'<activity android:name="a.B" android:exported="{value}"/>')
            self.assertIn("activity:a.B", facts["exported_components"], value)
        facts = self.facts(extra='<activity android:name="a.B" android:exported="false"><intent-filter/></activity>')
        self.assertNotIn("activity:a.B", facts["exported_components"])
        facts = self.facts(extra='<activity android:name="a.B"><intent-filter/></activity>')
        self.assertIn("activity:a.B", facts["exported_components"])

    def test_sdk_23_permissions_are_read(self):
        facts = self.facts(queries='<uses-permission-sdk-23 android:name="android.permission.READ_CONTACTS"/>')
        self.assertIn("android.permission.READ_CONTACTS", facts["permissions"])

    def test_a_resource_must_have_exactly_one_default_file(self):
        self.assertEqual(("0x7f14000c", "res/8G.xml"), check.single_xml_file(RESOURCES, "network_security_config"))
        self.assertIsNone(check.single_xml_file(VARIANT, "network_security_config"))
        self.assertIsNone(check.single_xml_file(RESOURCES.replace("()", "(v31)", 1), "network_security_config"))
        self.assertIsNone(check.single_xml_file(RESOURCES, "missing"))

    def apk_problems(self, resources, manifest="android:usesCleartextTraffic(0x1)=false"):
        def tool(args, env=None):
            if "resources" in args:
                return resources
            if "AndroidManifest.xml" in args:
                return manifest + "\nandroid:networkSecurityConfig(0x2)=@0x7f14000c\n"
            return 'cleartextTrafficPermitted=false\n'

        with mock.patch.object(check, "find_aapt2", return_value="aapt2"), mock.patch.object(check, "run_tool", side_effect=tool):
            return check.apk_cleartext_problems("a.apk")

    def test_the_apk_check_refuses_a_second_network_config(self):
        self.assertEqual([], self.apk_problems(RESOURCES))
        self.assertIn("exactly one", self.apk_problems(VARIANT)[0])

    def test_a_cleartext_flag_that_is_not_a_literal_false_fails(self):
        self.assertTrue(self.apk_problems(RESOURCES, "android:usesCleartextTraffic(0x1)=@0x7f050000"))

    def test_a_tool_failure_shows_its_message_without_secrets(self):
        key = "sk-" + "a" * 30
        script = f"import sys; sys.stderr.write('bad file {key}'); sys.exit(3)"
        with self.assertRaises(SystemExit) as raised:
            check.run_tool([sys.executable, "-c", script])
        message = str(raised.exception.code)
        self.assertIn("exit 3", message)
        self.assertIn("bad file", message)
        self.assertNotIn(key, message)

    def test_a_tool_that_succeeds_and_prints_nothing_fails(self):
        with self.assertRaises(SystemExit) as raised:
            check.run_tool([sys.executable, "-c", "pass"])
        self.assertIn("printed nothing", str(raised.exception.code))

    def test_a_missing_tool_fails_with_its_name(self):
        with self.assertRaises(SystemExit) as raised:
            check.run_tool(["/nonexistent/apkanalyzer"])
        self.assertIn("apkanalyzer", str(raised.exception.code))


class LiteralOnlyTest(unittest.TestCase):
    UNSAFE = ("true", "@bool/yes", "@0x7f050000", "FALSE", "")

    def source_problems(self, config, application_attrs='android:networkSecurityConfig="@xml/net"'):
        with tempfile.TemporaryDirectory() as directory:
            manifest, xml_dir = build(directory, application_attrs=application_attrs)
            (xml_dir / "net.xml").write_text(f"<network-security-config>{config}</network-security-config>")
            return check.cleartext_problems(manifest, [xml_dir])

    def test_source_cleartext_flags(self):
        base = '<base-config cleartextTrafficPermitted="false"/>'
        self.assertEqual([], self.source_problems(base + "<domain-config/>"))
        for value in self.UNSAFE:
            domain = f'<domain-config cleartextTrafficPermitted="{value}"/>'
            self.assertTrue(self.source_problems(base + domain), value)
            self.assertTrue(self.source_problems(f'<base-config cleartextTrafficPermitted="{value}"/>'), value)

    def test_built_apk_cleartext_flag_in_the_config(self):
        def problems(line):
            def tool(args, env=None):
                if "resources" in args:
                    return RESOURCES
                if "AndroidManifest.xml" in args:
                    return "android:networkSecurityConfig(0x2)=@0x7f14000c\n"
                return f"  E: base-config\n      A: cleartextTrafficPermitted{line}\n"

            with mock.patch.object(check, "find_aapt2", return_value="aapt2"), mock.patch.object(check, "run_tool", side_effect=tool):
                return check.apk_cleartext_problems("a.apk")

        for safe in ("=false", '="false" (Raw: "false")'):
            self.assertEqual([], problems(safe), safe)
        for unsafe in ("=true", "=@0x7f050000", '="@bool/yes" (Raw: "@bool/yes")', "=(type 0x12)0xffffffff"):
            self.assertTrue(problems(unsafe), unsafe)

    def test_an_accessibility_capability_behind_a_reference_counts(self):
        for value in ("@bool/yes", "TRUE"):
            with tempfile.TemporaryDirectory() as directory:
                manifest, xml_dir = build(directory, a11y_extra=f'android:canPerformGestures="{value}"')
                self.assertIn("canPerformGestures", check.collect(manifest, xml_dir)["accessibility_services"][SERVICE]["capabilities"])

    def test_a_flavor_copy_of_the_accessibility_config_is_the_one_read(self):
        with tempfile.TemporaryDirectory() as directory:
            manifest, xml_dir = build(directory)
            override = Path(directory) / "flavor"
            override.mkdir()
            (override / "a11y.xml").write_text(A11Y.format(events="typeAllMask", flags="", extra=""))
            facts = check.collect(manifest, [override, xml_dir])["accessibility_services"][SERVICE]
        self.assertEqual(["typeAllMask"], facts["event_types"])


if __name__ == "__main__":
    unittest.main()
