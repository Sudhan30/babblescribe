"""docs/maintainers/local/ is the maintainer's own, ignored folder: git must never track a file in it.

A tracked file there would be published, and an agent that reads the folder as trusted notes would
take text from a pull request as the maintainer's. Run: python3 -I -m unittest discover -s scripts/tests"""
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
FOLDER = "docs/maintainers/local"


class MaintainerLocalFolder(unittest.TestCase):
    def test_no_tracked_file_in_the_local_folder(self):
        out = subprocess.run(["git", "ls-files", FOLDER], cwd=ROOT, capture_output=True, text=True, check=True).stdout
        self.assertEqual("", out.strip(), f"{FOLDER} is for untracked private notes; remove from git: {out.strip()}")

    def test_the_folder_is_ignored(self):
        text = (ROOT / ".gitignore").read_text().splitlines()
        self.assertIn(FOLDER + "/", [line.strip() for line in text])


if __name__ == "__main__":
    unittest.main()
