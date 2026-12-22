"""The provider path condition of scripts/audit_apk.py. Run: python3 -m unittest discover -s scripts/tests"""
import sys
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import audit_apk as audit  # noqa: E402

RECAP = '<cache-path name="recap_pictures" path="recap-pictures/"/>'
EXPORTS = '<cache-path name="voice_exports" path="voice-exports/"/>'


def narrow(*nodes):
    return audit.file_provider_paths_narrow(ET.fromstring('<paths>' + ''.join(nodes) + '</paths>'))


class ProviderPathsTest(unittest.TestCase):
    def test_the_two_folders_in_either_order_pass(self):
        self.assertTrue(narrow(RECAP, EXPORTS))
        self.assertTrue(narrow(EXPORTS, RECAP))

    def test_an_extra_root_fails(self):
        for tag in ('root-path', 'files-path', 'external-path', 'cache-path'):
            self.assertFalse(narrow(RECAP, EXPORTS, '<%s name="more" path="more/"/>' % tag), tag)
        self.assertFalse(narrow(RECAP, EXPORTS.replace('cache-path', 'files-path')))

    def test_a_wide_path_fails(self):
        for wide in ('.', '/', '', './'):
            self.assertFalse(narrow(RECAP, '<cache-path name="a" path="%s"/>' % wide), wide)
        self.assertFalse(narrow(RECAP, '<cache-path name="a"/>'))

    def test_a_duplicate_fails(self):
        self.assertFalse(narrow(RECAP, EXPORTS, EXPORTS))
        self.assertFalse(narrow(RECAP, RECAP))

    def test_a_missing_folder_or_file_fails(self):
        self.assertFalse(narrow(RECAP))
        self.assertFalse(narrow(EXPORTS))
        self.assertFalse(narrow())
        self.assertFalse(audit.file_provider_paths_narrow(None))


if __name__ == '__main__':
    unittest.main()
