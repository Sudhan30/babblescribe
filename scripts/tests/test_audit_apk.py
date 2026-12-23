"""Tests for the manifest rules, the signature flags and the 16 KB alignment mode of scripts/audit_apk.py. Run: python3 -m unittest discover -s scripts/tests"""
import contextlib
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
import zipfile
import xml.etree.ElementTree as ET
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
        with mock.patch.object(audit.subprocess, "run", return_value=subprocess.CompletedProcess([], zip_code, "Verification successful\n")) as zipalign, \
                mock.patch.object(audit, "run", return_value=readelf):
            result = audit.alignment_checks(self.apk(libs), self.sdk)
        args = zipalign.call_args[0][0]
        self.assertEqual(["-c", "-v", "-P", "16", "4"], args[1:6])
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

ROOT = Path(__file__).resolve().parent.parent.parent
ALLOWLIST = json.loads((ROOT / "play/manifest-allowlist.json").read_text())
PANEL = '<intent><action android:name="android.support.customtabs.action.CustomTabsService"/></intent>'
GMS = "com.google.android.gms"


def manifest(flavor, queries=f"<queries>{PANEL}</queries>", extra="", drop_permission=None, change_permission=None):
    """A merged manifest with every exported component the allowlist records (Play services ones only for play)."""
    components = []
    for key, permission in ALLOWLIST["exported_component_permissions"].items():
        tag, name = key.split(":", 1)
        if flavor == "oss" and name.startswith(GMS):
            continue
        if drop_permission and name.endswith(drop_permission):
            permission = ""
        if change_permission and name.endswith(change_permission):
            permission = "android.permission.INTERNET"
        guard = f' android:permission="{permission}"' if permission else ""
        components.append(f'<{tag} android:name="{name}" android:exported="true"{guard}/>')
    return ('<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="dev.sudharsana.babblescribe">'
            f'{queries}<application android:allowBackup="false">{"".join(components)}{extra}</application></manifest>')


class InspectHarness(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = Path(tmp.name)
        (self.dir / "sdk/build-tools/36.0.0").mkdir(parents=True)
        self.apk = self.dir / "a.apk"
        with zipfile.ZipFile(self.apk, "w") as z:
            z.writestr("assets/a.txt", b"x")
        self.commands = []

    def inspect(self, xml, flavor="oss", certificate=None, signer_digest="ab" * 32, resources="", zipalign="Verification successful\n"):
        def fake_run(args, env=None):
            args = [str(a) for a in args]
            self.commands.append(args)
            if "apksigner.jar" in " ".join(args):
                return f"Signer #1 certificate SHA-256 digest: {signer_digest}\n"
            if args[1:3] == ["dump", "resources"]:
                return resources
            if "--file" in args:
                return "<paths><cache-path path='voice-exports/'/><cache-path path='recap-pictures/'/></paths>"
            return xml

        with mock.patch.object(audit, "run", side_effect=fake_run), \
                mock.patch.object(audit.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, zipalign)):
            return audit.inspect(self.apk, flavor, certificate, self.dir / "sdk", self.dir / "jdk")["checks"]

    MANIFEST_CHECKS = ("queries_pinned", "exported_component_permissions_pinned", "exported_components_within_allowlist")

    def failed(self, xml, flavor):
        checks = self.inspect(xml, flavor)
        return [name for name in self.MANIFEST_CHECKS if not checks[name]]


class InspectTest(InspectHarness):
    def test_the_correct_manifest_of_each_flavor_passes(self):
        for flavor in ("oss", "play"):
            self.assertEqual([], self.failed(manifest(flavor), flavor), flavor)

    def test_the_query_in_the_app_manifest_is_the_pinned_one(self):
        root = ET.parse(ROOT / "app/src/main/AndroidManifest.xml").getroot()
        for flavor in ("oss", "play"):
            self.assertTrue(audit.queries_pinned(root, flavor), flavor)

    def test_any_other_queries_shape_fails(self):
        action = '<action android:name="android.support.customtabs.action.CustomTabsService"/>'
        view = '<intent><action android:name="android.intent.action.VIEW"/></intent>'
        cases = {
            "no queries": "",
            "extra intent": f"<queries>{PANEL}{view}</queries>",
            "a second block": f"<queries>{PANEL}</queries><queries>{view}</queries>",
            "the intent twice": f"<queries>{PANEL}{PANEL}</queries>",
            "package": f'<queries>{PANEL}<package android:name="com.example"/></queries>',
            "provider": f'<queries>{PANEL}<provider android:authorities="com.example"/></queries>',
            "data": f'<queries><intent>{action}<data android:scheme="https"/></intent></queries>',
            "category": f'<queries><intent>{action}<category android:name="android.intent.category.DEFAULT"/></intent></queries>',
            "second action": f'<queries><intent>{action}<action android:name="android.intent.action.VIEW"/></intent></queries>',
            "other action": f"<queries>{view}</queries>",
            "extra attribute": f'<queries><intent android:priority="1">{action}</intent></queries>',
        }
        for flavor in ("oss", "play"):
            for label, queries in cases.items():
                self.assertEqual(["queries_pinned"], self.failed(manifest(flavor, queries=queries), flavor), label)

    def test_a_missing_or_different_permission_fails(self):
        for name in ("QuickRecordTileService", "VoiceKeyboardService", "SystemJobService", "ProfileInstallReceiver"):
            for change in ("drop_permission", "change_permission"):
                xml = manifest("oss", **{change: name})
                self.assertEqual(["exported_component_permissions_pinned"], self.failed(xml, "oss"), (name, change))

    def test_a_permission_on_the_widget_fails(self):
        xml = manifest("oss", change_permission="QuickRecordWidgetProvider")
        self.assertEqual(["exported_component_permissions_pinned"], self.failed(xml, "oss"))

    def test_a_newly_exported_component_fails(self):
        for tag in ("activity", "service", "receiver", "provider"):
            extra = f'<{tag} android:name="dev.sudharsana.babbleflow.New" android:exported="true"/>'
            self.assertEqual(["exported_component_permissions_pinned", "exported_components_within_allowlist"],
                             sorted(self.failed(manifest("oss", extra=extra), "oss")), tag)

    def test_every_exported_component_in_the_allowlist_has_a_recorded_permission(self):
        self.assertEqual(set(ALLOWLIST["exported_components"]), set(ALLOWLIST["exported_component_permissions"]))

    def test_without_a_certificate_the_signature_is_not_looked_at(self):
        checks = self.inspect(manifest("oss"))
        self.assertFalse([c for c in self.commands if "apksigner.jar" in " ".join(c)])
        for name in ("signature_verified", "certificate_matches", "no_debug_certificate"):
            self.assertNotIn(name, checks)

    def test_with_a_certificate_the_signer_must_match(self):
        self.assertTrue(self.inspect(manifest("oss"), certificate="AB:" * 31 + "AB")["certificate_matches"])
        self.assertFalse(self.inspect(manifest("oss"), certificate="cd" * 32)["certificate_matches"])


class SignatureArgumentsTest(unittest.TestCase):
    def main(self, *args, checks=None):
        report = {"version_name": "1", "sha256": "s", "certificate": "c", "checks": checks or {"a": True}}
        out, err = io.StringIO(), io.StringIO()
        with mock.patch.object(audit, "inspect", return_value=report) as inspect, \
                mock.patch.object(audit, "sdk_root", return_value=Path("sdk")), \
                mock.patch.dict(os.environ, {"JAVA_HOME": "jdk"}), \
                mock.patch.object(sys, "argv", ["audit_apk.py", "--apk", "a.apk", *args]), \
                contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            with self.assertRaises(SystemExit) as raised:
                audit.main()
        return raised.exception.code, inspect, err.getvalue()

    def test_leaving_out_the_certificate_without_the_flag_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            code, inspect, err = self.main("--output", tmp + "/r.json")
        self.assertEqual(2, code)
        inspect.assert_not_called()
        self.assertIn("--no-signature", err)

    def test_the_flag_cannot_be_combined_with_a_certificate(self):
        for extra in (["--certificate", "ab"], ["--pinned-certificate"]):
            code, inspect, _ = self.main("--no-signature", *extra)
            self.assertEqual(2, code)
            inspect.assert_not_called()

    def test_no_signature_needs_no_report_file_and_passes_no_certificate(self):
        code, inspect, _ = self.main("--no-signature")
        self.assertEqual(0, code)
        self.assertIsNone(inspect.call_args[0][2])

    def test_a_release_check_needs_a_report_file(self):
        code, inspect, _ = self.main("--pinned-certificate")
        self.assertEqual(2, code)
        inspect.assert_not_called()

    def test_the_pinned_certificate_is_the_public_release_one(self):
        with tempfile.TemporaryDirectory() as tmp:
            code, inspect, _ = self.main("--pinned-certificate", "--output", tmp + "/r.json")
        self.assertEqual(0, code)
        self.assertEqual("69f9a85e0077e008b0c8fe420fbbf650cb7c3f289fc1d3584ba0d6a9eeebaf05", inspect.call_args[0][2].replace(":", "").lower())

    def test_a_certificate_flag_with_alignment_only_is_refused(self):
        for extra in (["--certificate", "ab"], ["--certificate", ""], ["--pinned-certificate"]):
            with mock.patch.object(audit, "alignment_checks", return_value=({"a": True}, [])) as aligned:
                code, _, err = self.main("--alignment-only", *extra)
            self.assertEqual(2, code, extra)
            aligned.assert_not_called()
            self.assertIn("--alignment-only", err)

    def test_a_failed_check_exits_non_zero(self):
        self.assertEqual(1, self.main("--no-signature", checks={"a": False})[0])


class StrictInspectTest(InspectHarness):
    def test_a_resource_reference_in_exported_counts_as_exported(self):
        extra = '<activity android:name="a.B" android:exported="@ref/0x7f050001"/>'
        self.assertIn("exported_component_permissions_pinned", self.failed(manifest("oss", extra=extra), "oss"))
        provider = '<provider android:name="a.P" android:exported="@ref/0x7f050001"/>'
        self.assertFalse(self.inspect(manifest("oss", extra=provider))["file_provider_private"])

    def test_a_missing_exported_with_an_intent_filter_counts_as_exported(self):
        extra = '<receiver android:name="a.B"><intent-filter/></receiver>'
        self.assertIn("exported_components_within_allowlist", self.failed(manifest("oss", extra=extra), "oss"))

    def test_an_sdk_23_permission_must_be_allowed(self):
        xml = manifest("oss", queries=f'<queries>{PANEL}</queries><uses-permission-sdk-23 android:name="android.permission.READ_CONTACTS"/>')
        self.assertFalse(self.inspect(xml)["permissions_within_allowlist"])

    def test_a_second_variant_of_a_security_xml_fails(self):
        provider = ('<provider android:name="a.P" android:exported="false"><meta-data '
                    'android:name="android.support.FILE_PROVIDER_PATHS" android:resource="@ref/0x7f140003"/></provider>')
        xml = manifest("oss", extra=provider)
        one = "    resource 0x7f140003 xml/file_paths\n      () (file) res/8K.xml type=XML\n"
        self.assertTrue(self.inspect(xml, resources=one)["compiled_file_provider_paths_narrow"])
        two = one + "      (v31) (file) res/8L.xml type=XML\n"
        self.assertFalse(self.inspect(xml, resources=two)["compiled_file_provider_paths_narrow"])

    def test_zipalign_must_say_it_succeeded(self):
        self.assertTrue(self.inspect(manifest("oss"))["zip_alignment_16k"])
        self.assertFalse(self.inspect(manifest("oss"), zipalign="")["zip_alignment_16k"])

    def add(self, name, data):
        with zipfile.ZipFile(self.apk, "a") as z:
            z.writestr(name, data)

    def test_a_credential_in_the_resource_table_fails(self):
        self.assertTrue(self.inspect(manifest("oss"))["no_credential_pattern_matches"])
        self.add("resources.arsc", b"x AIza" + b"a" * 35)
        self.assertFalse(self.inspect(manifest("oss"))["no_credential_pattern_matches"])

    def test_native_code_is_found_by_its_content(self):
        for name in ("assets/liby.dat", "assets/liby.so", "lib/arm64-v8a/liby.so.1", "lib/arm64-v8a/liby.SO", "lib/x86/liby.SO",
                     "lib/arm64-v8a/sub/liby.so", "res/raw/blob"):
            with zipfile.ZipFile(self.apk, "w") as z:
                z.writestr(name, b"\x7fELF\x02\x01")
            self.assertFalse(self.inspect(manifest("oss"))["native_code_only_in_arm64_libraries"], name)
        with zipfile.ZipFile(self.apk, "w") as z:
            z.writestr("lib/arm64-v8a/liby.so", b"\x7fELF\x02\x01")
            z.writestr("assets/a.txt", b"not ELF")
        self.assertTrue(self.inspect(manifest("oss"))["native_code_only_in_arm64_libraries"])



class LiteralOnlyTest(InspectHarness):
    """Android resolves a resource reference on the phone, so only the literal safe value may pass."""
    UNSAFE = ("true", "@ref/0x7f050001", "@bool/yes", "FALSE", "")

    def with_app(self, attribute, value):
        xml = manifest("play")
        if value is None:
            return xml.replace(f' android:{attribute}="false"', "")
        xml = xml.replace(f' android:{attribute}="false"', "")
        return xml.replace("<application", f'<application android:{attribute}="{value}"')

    def test_application_flags(self):
        for attribute, check_name, absent in (("debuggable", "not_debuggable", True), ("testOnly", "not_test_only", True),
                                              ("allowBackup", "platform_backup_disabled", False)):
            for value in self.UNSAFE:
                self.assertFalse(self.inspect(self.with_app(attribute, value))[check_name], (attribute, value))
            self.assertTrue(self.inspect(self.with_app(attribute, "false"))[check_name], attribute)
            self.assertEqual(absent, self.inspect(self.with_app(attribute, None))[check_name], attribute)

    def policy(self, config, uses=None):
        provider = ""
        xml = manifest("play", extra=provider).replace("<application", '<application android:networkSecurityConfig="@ref/0x7f14000c"')
        if uses is not None:
            xml = xml.replace("<application", f'<application android:usesCleartextTraffic="{uses}"')
        resources = "    resource 0x7f14000c xml/network_security_config\n      () (file) res/8G.xml type=XML\n"

        def fake_run(args, env=None):
            args = [str(a) for a in args]
            if args[1:3] == ["dump", "resources"]:
                return resources
            return config if "--file" in args else xml

        with mock.patch.object(audit, "run", side_effect=fake_run), \
                mock.patch.object(audit.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, "Verification successful\n")):
            return audit.inspect(self.apk, "play", None, self.dir / "sdk", self.dir / "jdk")["checks"]

    def config(self, value, tag="base-config"):
        return f'<network-security-config><{tag} cleartextTrafficPermitted="{value}"/></network-security-config>'

    def test_cleartext_in_the_network_config_and_the_manifest(self):
        for value in self.UNSAFE:
            for tag in ("base-config", "domain-config"):
                self.assertFalse(self.policy(self.config(value, tag))["play_blocks_cleartext"], (value, tag))
            self.assertFalse(self.policy(self.config("false"), uses=value)["play_blocks_cleartext"], value)
        self.assertTrue(self.policy(self.config("false"), uses="false")["play_blocks_cleartext"])
        self.assertTrue(self.policy("<network-security-config><base-config/></network-security-config>")["play_blocks_cleartext"])

    def test_only_the_file_provider_grants_uri_access(self):
        name = "uri_grants_only_on_file_provider"
        file_provider = ('<provider android:name="androidx.core.content.FileProvider" android:exported="false" '
                         'android:grantUriPermissions="true"/>')
        self.assertTrue(self.inspect(manifest("oss", extra=file_provider))[name])
        for body in ('android:grantUriPermissions="true"/>', 'android:grantUriPermissions="@bool/yes"/>', '><grant-uri-permission/></provider>'):
            extra = f'<provider android:name="a.P" android:exported="false" {body}' if body[0] != ">" else \
                f'<provider android:name="a.P" android:exported="false"{body}'
            self.assertFalse(self.inspect(manifest("oss", extra=extra))[name], body)

    def test_the_accessibility_config_must_be_one_default_file(self):
        service = ('<service android:name="a.S" android:exported="false"><meta-data android:name="android.accessibilityservice" '
                   'android:resource="@ref/0x7f140000"/></service>')
        xml = manifest("oss", extra=service)
        one = "    resource 0x7f140000 xml/accessibility_service_config\n      () (file) res/-N.xml type=XML\n"
        name = "compiled_accessibility_config_single"
        self.assertTrue(self.inspect(xml, resources=one)[name])
        self.assertFalse(self.inspect(xml, resources=one + "      (v31) (file) res/-O.xml type=XML\n")[name])
        self.assertFalse(self.inspect(xml.replace("0x7f140000", "0x7f140009"), resources=one)[name])


class MissingToolTest(unittest.TestCase):
    def test_a_missing_zipalign_gives_a_plain_message(self):
        with self.assertRaises(SystemExit) as raised:
            audit.zip_aligned(Path("/nonexistent"), "a.apk")
        self.assertIn("could not run zipalign", str(raised.exception.code))


if __name__ == "__main__":
    unittest.main()
