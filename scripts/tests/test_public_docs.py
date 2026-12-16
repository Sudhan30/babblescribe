"""Keep details of a maintainer's own machine out of the public repository.

Run: python3 -I -m unittest discover -s scripts/tests

The scan reads every tracked Markdown, shell, Python and HTML file under docs/, scripts/, site/,
tools/ (when it exists) and the repository root. It flags home directory paths and paths under
the system state directory. It matches Windows paths (single or doubled backslashes), a home folder
directly under one of the listed common parent folders (HOME_PARENTS below) plus the macOS data
volume forms (a volume name of up to four words, with a plain or backslash escaped space), a lower
case users folder, and a path that climbs out of an allowed tool folder with "..". A home folder
one level deeper or under another parent is not covered. It matches text only: it does not catch a
machine or a network named in plain words. It also flags the name of the maintainer's password manager, and one test
reads every tracked text file for that name.
"""
import re
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent

# Each pattern keeps one character in brackets so that this file does not match itself.
# A path starts at a boundary, so a URL or a repo folder named "home" is not a hit. A path right
# after a slash is still a hit when the slash starts a URL scheme such as a file URL.
# A tilde or HOME path is a hit under any folder except the standard tool folders in TOOL_DIRS,
# and a path that starts in a tool folder is a hit again once it climbs out with "..".
# A Windows path is a hit with single or doubled backslashes (as written inside Python or JSON).
# A home folder directly under one of the listed parents in HOME_PARENTS (/var/home/,
# /export/home/) is a hit, and so is a lower case users folder (macOS paths ignore case). Both
# start at a boundary, so a URL path is not a hit.
# The macOS forms /private/var/home/ and /System/Volumes/Data/Users/ (or /Volumes/NAME/Users/) are
# spelled out, because a general nested match would also flag a URL. A volume name may hold up to
# four words joined by a space or a backslash and a space (the default boot volume has two words);
# it stops at a slash, a quote or the end of the line, so prose is not a hit.
BOUNDARY = r"(?<![\w.\-])(?<![\w.\-]/)"
TOOL_DIRS = r"(?!\.(?:android|gradle|m2)[\\/])"
VOLUME_WORD = r"[^/\s\\\"'`]+"
VOLUME_NAME = VOLUME_WORD + r"(?:(?: |\\ )" + VOLUME_WORD + r"){0,3}"
HOME_PARENTS = r"(?:var|export|net|srv|data|mnt|opt|usr|nfs|storage)"
# The maintainer's password manager is named in no public file (the maintainer's decision of 2026-12-09): say "the
# password manager" or "private secret storage". Any spacing or dash between the two halves is a hit.
PASSWORD_MANAGER_NAME = re.compile(r"bit[\s_-]?warde[n]|vaultwarde[n]", re.IGNORECASE)
PATTERNS = (
    re.compile(r"(?<![\w~])~/" + TOOL_DIRS + r"[A-Za-z0-9_.]"),
    # A backslash form needs a folder name of 3 or more characters, so a regex such as ~\d is not a hit.
    re.compile(r"(?<![\w~])~\\+" + TOOL_DIRS + r"[A-Za-z0-9_.][\w.-]{2,}"),
    re.compile(r"(?<![\w~])~[A-Za-z][\w.-]*/"),
    re.compile(r"\$\{?HOM[E]\}?\"?/" + TOOL_DIRS + r"[A-Za-z0-9_.]"),
    re.compile(r"\$\{?HOM[E]\}?\"?\\+" + TOOL_DIRS + r"[A-Za-z0-9_.][\w.-]{2,}"),
    re.compile(
        r"(?<![\w~])(?:~|\$\{?HOM[E]\}?\"?)[\\/]+\.(?:android|gradle|m2)[\\/]+(?:[^\s\"'`]*[\\/])?\.\.(?![\w.-])"
    ),
    re.compile(BOUNDARY + r"/hom[e]/[A-Za-z0-9_.-]+"),
    re.compile(BOUNDARY + r"/" + HOME_PARENTS + r"/hom[e]/[A-Za-z0-9_.-]+"),
    re.compile(BOUNDARY + r"/private/var/hom[e]/[A-Za-z0-9_.-]+"),
    re.compile(BOUNDARY + r"/Use[r]s/[A-Za-z0-9_.-]+", re.IGNORECASE),
    re.compile(
        BOUNDARY + r"/(?:System/Volumes/Data|Volumes/" + VOLUME_NAME + r")/Use[r]s/[A-Za-z0-9_.-]+",
        re.IGNORECASE,
    ),
    re.compile(r"/mnt/[a-z]/Use[r]s/", re.IGNORECASE),
    re.compile(r"[A-Za-z]:[\\/]+Use[r]s[\\/]", re.IGNORECASE),
    re.compile(r"%USERPROFIL[E]%|\$\{?env:USERPROFIL[E]\}?", re.IGNORECASE),
    re.compile(r"%HOMEPAT[H]%|\$\{?env:HOMEPAT[H]\}?", re.IGNORECASE),
    re.compile(BOUNDARY + r"/roo[t]/"),
    re.compile(r"/var/li[b]/"),
    PASSWORD_MANAGER_NAME,
)

SUFFIXES = {".md", ".sh", ".py", ".html"}
SCANNED_DIRS = ("docs", "scripts", "site", "tools")


def find_private_details(line):
    """Return the matched texts in one line.

    A path under ~/.android/, ~/.gradle/ or ~/.m2/ is not a hit, unless it climbs out with "..".
    """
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
            "cd ${env:USERPROFIL" + "E}\\Desktop",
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

    def test_windows_paths_with_doubled_backslashes_are_flagged(self):
        # Doubled backslashes are how a Windows path looks inside Python or JSON source.
        for line in (
            'path = "C:' + "\\\\Use" + 'rs\\\\someone\\\\x"',
            '{"dir": "d:' + "\\\\use" + 'rs\\\\someone"}',
            "cd ~" + "\\Desktop\\x",
            'p = "~' + "\\\\Desktop\\\\x" + '"',
            "cd %HOMEPAT" + "H%\\Desktop",
            "cd %homepat" + "h%\\Desktop",
            "cd $env:HOMEPAT" + "H\\Desktop",
            "cd ${env:HOMEPAT" + "H}\\Desktop",
            "cd $HOM" + "E\\Desktop\\x",
            'p = "$HOM' + 'E\\\\Desktop\\\\x"',
            'cd "$HOM' + 'E"\\Desktop',
        ):
            with self.subTest(line=line):
                self.assertTrue(find_private_details(line), line)

    def test_windows_near_misses_are_not_flagged(self):
        for line in (
            "C:" + "\\Program Files\\Example\\app.exe",
            'path = "C:' + "\\\\Windows\\\\Temp" + '"',
            "Keystore: ~\\.android\\debug.keystore",
            "Keystore: $HOME\\.android\\debug.keystore",
            'k = "$HOME\\\\.android\\\\debug.keystore"',
            "Set $env:HOMEDRIVE and ${env:HOMEDRIVE} before the build.",
            "A regex such as $HOME\\d is not a path.",
            "Set the variable HOMEPAGE to the start page.",
            "Show %HOMEPAGE% in the title and $env:HOMEDRIVE alone.",
            "A regex such as ~\\d is not a path.",
        ):
            with self.subTest(line=line):
                self.assertEqual([], find_private_details(line), line)

    def test_home_under_another_folder_and_lower_case_users_are_flagged(self):
        for line in (
            "cd /var/" + "home/someone/x",
            "cd /export/" + "home/someone/x",
            "cd /srv/" + "home/someone/x",
            "[brief](file:///export/" + "home/someone/brief.md)",
            "open /" + "users/someone/x",
            "open /" + "USERS/someone/x",
            "[brief](file:///" + "users/someone/brief.md)",
            "cd /storage/" + "home/someone/x",
            "cd /private/var/" + "home/someone/x",
            "cd /System/Volumes/Data/" + "Users/someone/x",
            "cd /Volumes/Backup/" + "Users/someone/x",
            "cd /volumes/Backup/" + "users/someone/x",
            "cd /Volumes/Example Disk/" + "Users/someone/x",
            'cd "/Volumes/Example Disk/' + 'Users/someone/x"',
            "cd /Volumes/Example\\ Disk/" + "Users/someone/x",
            "[brief](file:///private/var/" + "home/someone/brief.md)",
        ):
            with self.subTest(line=line):
                self.assertTrue(find_private_details(line), line)

    def test_urls_and_file_names_with_home_or_users_are_not_flagged(self):
        for line in (
            "https://example.com/users/page",
            "GET https://api.example.com/v1/users/42",
            "https://example.com/var/home/page",
            "https://example.com/export/home/page",
            "Read docs/users/guide.md and site/home/index.html.",
            "Open home.md, home-screen.png or the homepage.",
            "See api/var/home/notes for the layout.",
            "https://example.com/private/var/home/page",
            "https://example.com/storage/home/page",
            "https://example.com/System/Volumes/Data/Users/page",
            "https://example.com/Volumes/Backup/Users/page",
            "Read docs/private/var/home/notes.md and the Volumes/Backup/Users page.",
            "Open /Volumes/Backup/documents and /private/var/log.",
            "The Volumes folder and the Users folder are not a path.",
            "Open /Volumes/Example Disk and read about the Users folder.",
            "See /Volumes/Example Disk or /Volumes/Backup in the notes about Users/ rules.",
        ):
            with self.subTest(line=line):
                self.assertEqual([], find_private_details(line), line)

    def test_paths_that_climb_out_of_a_tool_folder_are_flagged(self):
        for line in (
            "cat ~/" + ".android/../Desktop/x",
            "cat ~/" + ".gradle/caches/../../Documents/x",
            "cat ~/" + ".m2/../x/key",
            "cat $HOM" + "E/.android/../x/key",
            'cat "$HOM' + 'E"/.android/../x/key',
            "cat ~" + "\\.android\\..\\x\\key",
            'p = "~' + "\\\\.android\\\\..\\\\Desktop" + '"',
            'p = "$HOM' + 'E\\\\.gradle\\\\..\\\\x"',
            "cat ~/" + ".android/..",
        ):
            with self.subTest(line=line):
                self.assertTrue(find_private_details(line), line)

    def test_ordinary_relative_paths_with_dots_are_not_flagged(self):
        for line in (
            "Run ../scripts/build.sh from docs/ or ../../tools/x.py.",
            "cd ../build && ls ..",
            "Copy path/to/../file.txt into place.",
            "Use ~/.android/debug.keystore and ~/.gradle/caches/modules-2.",
            "Use $HOME/.android/avd.ini inside the tool folder.",
            "Keep ~/.m2/settings.xml and ~/.android/debug.keystore.bak.",
            "Ellipsis ... and ~/.gradle/init.d/a..b are not a climb.",
        ):
            with self.subTest(line=line):
                self.assertEqual([], find_private_details(line), line)

    def test_the_password_manager_name_is_flagged_in_any_case_and_spelling(self):
        for line in (
            "Keep the key in " + "Bit" + "warden.",
            "keep it in " + "bit" + "warden and nowhere else",
            "the " + "BIT" + "WARDEN item",
            "the " + "Bit" + " " + "warden vault",
            "a " + "bit" + "-" + "warden item",
            "a self hosted " + "Vault" + "warden",
        ):
            with self.subTest(line=line):
                self.assertTrue(find_private_details(line), line)

    def test_plain_words_for_the_password_manager_are_not_flagged(self):
        for line in (
            "Keep the keystore password in the password manager.",
            "Back the key up in private secret storage.",
            "A bit of a warden, as in a prison guard, is not a product.",
            "Password managers and passkeys mostly fail inside a WebView.",
        ):
            with self.subTest(line=line):
                self.assertEqual([], find_private_details(line), line)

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

    def test_the_password_manager_name_is_in_no_tracked_text_file(self):
        """The name guard reads every tracked text file, not only the folders the path scan reads: the name must be out of the whole tree."""
        listing = subprocess.run(["git", "ls-files", "-z"], cwd=ROOT, check=True, capture_output=True).stdout.decode("utf-8")
        hits = []
        for tracked in filter(None, listing.split("\0")):
            data = (ROOT / tracked).read_bytes()
            if b"\0" in data:
                continue
            for number, line in enumerate(data.decode("utf-8", errors="replace").splitlines(), start=1):
                if PASSWORD_MANAGER_NAME.search(line):
                    hits.append(f"{tracked}:{number}")
        self.assertEqual([], hits, "the password manager is named in a public file; say 'the password manager':\n" + "\n".join(hits))

    def test_no_home_directory_paths_in_tracked_files(self):
        hits = scan(tracked_files(), read_tracked)
        self.assertEqual([], hits, "private machine details found:\n" + "\n".join(hits))


if __name__ == "__main__":
    unittest.main()
