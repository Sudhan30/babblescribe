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
# A path starts at a boundary, so a URL or a repo folder named "home" is not a hit. A path right
# after a slash is still a hit when the slash starts a URL scheme such as a file URL.
# A tilde or HOME path is a hit under any folder except the standard tool folders in TOOL_DIRS.
BOUNDARY = r"(?<![\w.\-])(?<![\w.\-]/)"
TOOL_DIRS = r"(?!\.(?:android|gradle|m2)/)"
PATTERNS = (
    re.compile(r"(?<![\w~])~/" + TOOL_DIRS + r"[A-Za-z0-9_.]"),
    re.compile(r"(?<![\w~])~[A-Za-z][\w.-]*/"),
    re.compile(r"\$\{?HOM[E]\}?\"?/" + TOOL_DIRS + r"[A-Za-z0-9_.]"),
    re.compile(BOUNDARY + r"/hom[e]/[A-Za-z0-9_.-]+"),
    re.compile(BOUNDARY + r"/Use[r]s/[A-Za-z0-9_.-]+"),
    re.compile(r"/mnt/[a-z]/Use[r]s/", re.IGNORECASE),
    re.compile(r"[A-Za-z]:[\\/]Use[r]s[\\/]", re.IGNORECASE),
    re.compile(r"%USERPROFIL[E]%|\$env:USERPROFIL[E]", re.IGNORECASE),
    re.compile(BOUNDARY + r"/roo[t]/"),
    re.compile(r"/var/li[b]/"),
)

SUFFIXES = {".md", ".sh", ".py", ".html"}
SCANNED_DIRS = ("docs", "scripts", "site", "tools")


def find_private_details(line):
    """Return the matched texts in one line. A path under ~/.android/, ~/.gradle/ or ~/.m2/ is not a hit."""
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
            "Brief: ~/" + "Documents/brief.md",
            "Brief: ~/" + "desktop/x",
            "cp x ${HOM" + "E}/Desktop/x",
            "cp x $HOM" + "E/notes/x",
            "C:" + "\\Use" + "rs\\someone\\x",
            "c:" + "\\use" + "rs\\someone\\x",
            "C:" + "/Use" + "rs/someone/x",
            "cd %USERPROFIL" + "E%\\Desktop",
            "cd $env:USERPROFIL" + "E\\Desktop",
            "cat /roo" + "t/x",
            "[brief](file://" + linux_home + "/brief.md)",
            "[brief](file://" + mac_home + "/brief.md)",
            "cd /mnt/c/" + "Users/someone/x",
            'cp x "$HOM' + 'E"/Desktop/x',
            "cat ~/" + ".config/someone/key.p12",
            "cat $HOM" + "E/.ssh/id",
            "cat ~/" + ".claude/projects/x",
            "cd ~some" + "one/Desktop/x",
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
            "https://example.com/home/page",
            "docs/screenshots/example/home/a.png",
            "Run ~/.gradle/init.sh and ~/.m2/settings.xml.",
            "Use ~/.android/debug.keystore or $HOME/.android/debug.keystore.",
            "Rough size is ~5/10 and ~~struck~~ text.",
            "[page](https://example.com/Users/page)",
            "Open the root of the repo.",
        ):
            with self.subTest(line=line):
                self.assertEqual([], find_private_details(line), line)

    def test_scan_reports_file_and_line(self):
        planted = "line one\nBrief: " + "~/" + "Desktop/x.md\n"
        hits = scan(["docs/example.md"], lambda name: planted)
        self.assertEqual(1, len(hits), hits)
        self.assertTrue(hits[0].startswith("docs/example.md:2: "), hits)


class TrackedFilesTest(unittest.TestCase):
    def test_the_scan_sees_files(self):
        names = list(tracked_files())
        self.assertIn("README.md", names)
        self.assertTrue(any(n.startswith("docs/designs/") for n in names), "design docs not scanned")
        self.assertTrue(any(n.startswith("scripts/") for n in names), "scripts not scanned")

    def test_no_home_directory_paths_in_tracked_files(self):
        hits = scan(tracked_files(), read_tracked)
        self.assertEqual([], hits, "private machine details found:\n" + "\n".join(hits))


if __name__ == "__main__":
    unittest.main()
