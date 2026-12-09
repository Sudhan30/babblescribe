"""Keep details of a maintainer's own machine out of the public repository.

Run: python3 -I -m unittest discover -s scripts/tests

The scan reads every tracked Markdown, shell, Python and HTML file under docs/, scripts/, site/,
tools/ (when it exists) and the repository root. It flags home directory paths and paths under
the system state directory. It matches text only: it does not catch a machine or a network named
in plain words.
"""
import re
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent

# Each pattern keeps one character in brackets so that this file does not match itself.
PATTERNS = (
    re.compile(r"~/Desk[t]op"),
    re.compile(r"\$HOME/Desk[t]op"),
    re.compile(r"/hom[e]/[A-Za-z0-9_.-]+"),
    re.compile(r"/Use[r]s/[A-Za-z0-9_.-]+"),
    re.compile(r"/var/li[b]/"),
)

SUFFIXES = {".md", ".sh", ".py", ".html"}
SCANNED_DIRS = ("docs", "scripts", "site", "tools")

# These two files still hold such details. A later task, which waits for the maintainer, removes
# them from the files and then deletes these two entries. Exact file names only.
ALLOWED_FILES = frozenset({
    "docs/HANDOFF.md",
    "docs/phone-lab.md",
})


def find_private_details(line):
    """Return the matched texts in one line. A path under ~/.android/ is not a hit."""
    return [m.group(0) for pattern in PATTERNS for m in pattern.finditer(line)]


def tracked_files():
    out = subprocess.run(
        ["git", "ls-files", "-z"], cwd=ROOT, check=True, capture_output=True
    ).stdout.decode("utf-8")
    for name in out.split("\0"):
        if not name or Path(name).suffix not in SUFFIXES:
            continue
        parts = Path(name).parts
        if len(parts) == 1 or parts[0] in SCANNED_DIRS:
            yield name


def scan(names, read):
    hits = []
    for name in names:
        if name in ALLOWED_FILES:
            continue
        for number, line in enumerate(read(name).splitlines(), start=1):
            for found in find_private_details(line):
                hits.append(f"{name}:{number}: {found}")
    return hits


def read_tracked(name):
    return (ROOT / name).read_text(encoding="utf-8", errors="replace")


class MatcherTest(unittest.TestCase):
    """Made up lines only."""

    def test_home_directory_paths_are_flagged(self):
        desktop = "~/" + "Desktop/notes.md"
        env_desktop = "$HOME/" + "Desktop/notes.md"
        linux_home = "/" + "home/someone/project"
        mac_home = "/" + "Users/someone/project"
        for line in (
            "Brief: `" + desktop + "`",
            "cp x " + env_desktop,
            "cd " + linux_home,
            "open " + mac_home,
        ):
            with self.subTest(line=line):
                self.assertTrue(find_private_details(line), line)

    def test_state_directory_path_is_flagged(self):
        line = "data lives in /" + "var/lib/example/data"
        self.assertTrue(find_private_details(line), line)

    def test_android_debug_keystore_is_not_flagged(self):
        self.assertEqual([], find_private_details("keytool -keystore ~/.android/debug.keystore"))

    def test_generic_words_are_not_flagged(self):
        for line in (
            "Models hosted on the user's own home network or tailnet are blocked in v1.",
            "Put the file in your home folder.",
            "See /usr/lib/ and /var/log/ for system files.",
        ):
            with self.subTest(line=line):
                self.assertEqual([], find_private_details(line), line)

    def test_scan_reports_file_and_line(self):
        planted = "line one\nBrief: " + "~/" + "Desktop/x.md\n"
        hits = scan(["docs/example.md"], lambda name: planted)
        self.assertEqual(1, len(hits), hits)
        self.assertTrue(hits[0].startswith("docs/example.md:2: "), hits)

    def test_allowed_files_are_skipped_by_exact_name_only(self):
        planted = "~/" + "Desktop/x.md"
        self.assertEqual([], scan(["docs/HANDOFF.md"], lambda name: planted))
        self.assertEqual(1, len(scan(["docs/HANDOFF.md.bak"], lambda name: planted)))
        self.assertEqual(1, len(scan(["docs/other/HANDOFF.md"], lambda name: planted)))


class TrackedFilesTest(unittest.TestCase):
    def test_the_scan_sees_files(self):
        names = list(tracked_files())
        self.assertIn("README.md", names)
        self.assertTrue(any(n.startswith("docs/designs/") for n in names), "design docs not scanned")
        self.assertTrue(any(n.startswith("scripts/") for n in names), "scripts not scanned")

    def test_allowed_files_exist(self):
        # An entry for a file that is gone is stale: delete it.
        for name in ALLOWED_FILES:
            with self.subTest(name=name):
                self.assertTrue((ROOT / name).is_file(), name)

    def test_no_home_directory_paths_in_tracked_files(self):
        hits = scan(tracked_files(), read_tracked)
        self.assertEqual([], hits, "private machine details found:\n" + "\n".join(hits))


if __name__ == "__main__":
    unittest.main()
