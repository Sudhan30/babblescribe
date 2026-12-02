"""The share audio entry (design share-audio-in, PR 5): the source manifest, the allowlist and the release switch agree.

Run: python3 -I -m unittest discover -s scripts/tests
"""
import json
import re
import sys
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
sys.path.insert(0, str(ROOT / "scripts"))
import check_play_manifest as check  # noqa: E402

ANDROID = "{http://schemas.android.com/apk/res/android}"
PACKAGE = "dev.sudharsana.babbleflow"
ALIAS = f"activity-alias:{PACKAGE}.ShareAudioEntry"


def manifest():
    return ET.parse(ROOT / "app/src/main/AndroidManifest.xml").getroot()


def alias():
    return next(n for n in manifest().find("application") if n.tag == "activity-alias" and n.get(ANDROID + "name") == ".ShareAudioEntry")


class ShareAudioManifestTest(unittest.TestCase):
    def test_alias_is_exported_and_switched_by_the_release_resource(self):
        node = alias()
        self.assertEqual("true", node.get(ANDROID + "exported"))
        self.assertEqual("@bool/share_audio_enabled", node.get(ANDROID + "enabled"))
        self.assertEqual(".ShareAudioActivity", node.get(ANDROID + "targetActivity"))

    def test_target_activity_is_not_exported(self):
        node = next(n for n in manifest().find("application") if n.tag == "activity" and n.get(ANDROID + "name") == ".ShareAudioActivity")
        self.assertEqual("false", node.get(ANDROID + "exported"))
        self.assertIsNone(node.find("intent-filter"))

    def test_alias_takes_send_and_send_multiple_for_audio_only(self):
        filters = alias().findall("intent-filter")
        actions = {f.find("action").get(ANDROID + "name") for f in filters}
        self.assertEqual({"android.intent.action.SEND", "android.intent.action.SEND_MULTIPLE"}, actions)
        types = {d.get(ANDROID + "mimeType") for f in filters for d in f.findall("data")}
        self.assertEqual({"audio/*"}, types)
        for f in filters:
            self.assertEqual(["android.intent.category.DEFAULT"], [c.get(ANDROID + "name") for c in f.findall("category")])
            # Only a mime type: no scheme, host or path narrows (or widens) what the entry takes.
            for d in f.findall("data"):
                self.assertEqual({"mimeType"}, {k.removeprefix(ANDROID) for k in d.attrib})

    def test_release_resource_is_false_and_only_debug_and_spike_override_it(self):
        # Every values folder of every source set: a release, flavor or qualified override would switch the entry on too.
        sets = {}
        for xml in (ROOT / "app/src").glob("*/res/values*/*.xml"):
            for node in ET.parse(xml).getroot().findall("bool"):
                if node.get("name") == "share_audio_enabled":
                    sets[str(xml.relative_to(ROOT / "app/src"))] = node.text
        self.assertEqual({"main/res/values/bools.xml": "false", "debug/res/values/bools.xml": "true", "spike/res/values/bools.xml": "true"}, sets)

    def test_no_manifest_asks_for_broad_storage_or_media_read(self):
        for manifest_file in (ROOT / "app/src").glob("*/AndroidManifest.xml"):
            text = manifest_file.read_text()
            for permission in ("READ_MEDIA_AUDIO", "READ_EXTERNAL_STORAGE", "MANAGE_EXTERNAL_STORAGE"):
                self.assertNotIn(permission, text, manifest_file)

    def test_allowlist_names_the_alias_and_it_has_no_permission(self):
        allowed = json.loads((ROOT / "play/manifest-allowlist.json").read_text())
        self.assertIn(ALIAS, allowed["exported_components"])
        self.assertEqual("", allowed["exported_component_permissions"][ALIAS])

    def test_source_manifest_exports_nothing_beyond_the_allowlist(self):
        # The source manifest names components with a leading dot; the merged one (which CI checks) expands them.
        allowed = json.loads((ROOT / "play/manifest-allowlist.json").read_text())
        current = check.collect(ROOT / "app/src/main/AndroidManifest.xml", ROOT / "app/src/main/res/xml")
        expanded = {re.sub(r":\.", f":{PACKAGE}.", name) for name in current["exported_components"]}
        extra = expanded - set(allowed["exported_components"])
        # Components the libraries add (work, profile installer, play services) are not in the source manifest, so only additions matter here.
        self.assertEqual(set(), extra)
        self.assertIn(ALIAS, expanded)


if __name__ == "__main__":
    unittest.main()
