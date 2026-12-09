#!/usr/bin/env python3
"""Checks to run before a release is built.

Usage: check_release_version.py [--gradle PATH] [--doc PATH] [--release [--tag TAG] [--clean-tree] [--git-root PATH]
       [--changelog PATH]] [--no-play-table]

Play table check (always, unless --no-play-table): the doc holds a table under the heading "Last Play upload". Each
data row starts with a versionCode. An empty table passes. Play rejects a versionCode it has already seen, and the code
is one sequence for GitHub and Play, so a build at or below the last upload is a mistake.

Release check (--release): CHANGELOG.md has exactly one heading "## <versionName>" (or "## <versionName>: title") with
text under it, and no Unreleased heading sits below a released heading (a second Unreleased heading is an error too).
An Unreleased heading is any "##" line whose first word is "unreleased", whatever its case, spacing, square brackets,
asterisks, underscores, backticks or words after it. With --tag, the tag must equal v<versionName> exactly, and the
Unreleased headings must have no lines: a line left there would ship in the signed APK under no heading and stay out of
the release notes. Without --tag, such lines are only a note, because the tree after a release keeps them for the next one.

Git checks (--tag, read from --git-root, the repository root by default): the previous release tag is the highest
vX.Y.Z tag below the new version. The released part of CHANGELOG.md is frozen: everything from the first heading at
that tag that is not Unreleased to the end of the file must be, byte for byte, the end of the file now, and the lines
above the first heading must read the same. So a line merged under a version that is already out, a new heading placed
between released sections and a removed or retitled section are all errors. What sits in front of that released part
may hold only Unreleased headings (with no lines under them) and the one "## <versionName>" heading: a heading such as
"## Fixes", "## Upcoming", "## **Unreleased**" or "## 1.0.1" there is an error, because its lines would be left out of
the release notes. If the tag v<versionName> already exists it must point at HEAD. If git, the clone's tags, the previous
tag or its CHANGELOG.md are missing, the check fails and says so: a release is always built from a clone with its tags
(git fetch --tags).
--clean-tree (also needs --release): fail when git status shows an uncommitted or untracked change, or an ignored file
under app/src (for example app/src/main/jniLibs/, which the build packs into the APK): the build would compile it into
the signed APK while the tag shows a clean commit.
scripts/build-release.sh requires RELEASE_TAG for the GitHub APK and passes it here. Nothing here publishes or tags.
"""
import argparse
import importlib.util
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_GRADLE = ROOT / "app/build.gradle.kts"
DEFAULT_DOC = ROOT / "docs/RELEASING.md"
DEFAULT_CHANGELOG = ROOT / "CHANGELOG.md"
HEADING = "last play upload"
LEVEL2 = re.compile(r"^ {0,3}##(?!#)")
UNRELEASED = re.compile(r"^ {0,3}##(?!#)[\s\[(*_`~<>]*unreleased(?![^\W_])", re.IGNORECASE)  # a letter or digit after the word is another word; an underscore is markup
RELEASE_TAG = re.compile(r"^v(\d+)\.(\d+)\.(\d+)$")
VERSION = re.compile(r"^(\d+)\.(\d+)\.(\d+)$")


def gradle_version_code(text):
    found = re.findall(r"^\s*versionCode\s*=\s*(\d+)\s*$", text, re.MULTILINE)
    if len(found) != 1:
        raise SystemExit(f"expected exactly one versionCode in build.gradle.kts, found {len(found)}")
    return int(found[0])


def gradle_version_name(text):
    found = re.findall(r'^\s*versionName\s*=\s*"([^"]+)"\s*$', text, re.MULTILINE)
    if len(found) != 1:
        raise SystemExit(f"expected exactly one versionName in build.gradle.kts, found {len(found)}")
    return found[0]


def _changelog_module():
    """Load scripts/changelog_section.py by path: `python3 -I` puts no script folder on sys.path."""
    spec = importlib.util.spec_from_file_location("changelog_section", ROOT / "scripts" / "changelog_section.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def unreleased_sections(text):
    """Return (line index, count of non blank lines under it) for every Unreleased heading, in any spelling.

    The count runs to the next level 2 heading. cs.HEADING only knows exact version shaped names, so a spelling such as
    '## [Unreleased]', '##  Unreleased' or '## Unreleased changes' is matched here instead of being skipped."""
    lines = text.splitlines()
    found = []
    for index, line in enumerate(lines):
        if not UNRELEASED.match(line):
            continue
        count = 0
        for after in lines[index + 1:]:
            if LEVEL2.match(after):
                break
            if after.strip():
                count += 1
        found.append((index, count))
    return found


def release_problems(version_name, changelog_text, tag=None):
    """Return (errors, notes) for a release of version_name. Both are lists of plain messages."""
    cs = _changelog_module()
    errors, notes = [], []
    if tag is not None and tag != f"v{version_name}":
        errors.append(f"tag {tag} must be v{version_name} (versionName in app/build.gradle.kts is {version_name})")
    try:
        body = cs.find_section(changelog_text, version_name)
    except ValueError as error:
        body = None
        errors.append(str(error))
    else:
        if body is None:
            errors.append(f"CHANGELOG.md has no '## {version_name}' heading. Rename '## Unreleased' to it in the version bump PR.")
        elif not body:
            errors.append(f"CHANGELOG.md has nothing under '## {version_name}'")
    unreleased = unreleased_sections(changelog_text)
    version_at = [index for name, index in cs.headings(changelog_text) if name == version_name]
    if len(unreleased) > 1:
        errors.append("CHANGELOG.md has more than one '## Unreleased' heading")
    if version_at and any(index > version_at[0] for index, _ in unreleased):
        errors.append("CHANGELOG.md has '## Unreleased' below a released heading: lines added there would read as part of that release")
    count = sum(lines for _, lines in unreleased)
    if count and tag is not None:
        errors.append(f"CHANGELOG.md still has {count} line(s) under '## Unreleased'. Move them under '## {version_name}' in the version bump PR: "
                      "they would ship in this build and be missing from the release notes.")
    elif count:
        notes.append(f"note: {count} line(s) are still under '## Unreleased'. If this is a release build, move them under '## {version_name}' first.")
    return errors, notes


def _git(root, *args):
    """Run git in root. Return (exit code, stdout), or (None, message) when git cannot be run."""
    try:
        done = subprocess.run(["git", "-C", str(root), *args], capture_output=True, text=True)
    except OSError as error:
        return None, str(error)
    return done.returncode, done.stdout if done.returncode == 0 else done.stderr.strip()


def _version_tuple(text):
    match = VERSION.match(text)
    return tuple(int(part) for part in match.groups()) if match else None


def _short(text, limit=70):
    return text if len(text) <= limit else text[:limit - 3] + "..."


def _first_difference(tail, new, previous):
    """Say where `new` stops matching the released part `tail` (a list of lines) that starts at the same heading."""
    try:
        at = new.index(tail[0])
    except ValueError:
        return f"the heading {_short(tail[0])!r} is gone or changed"
    section = tail[0]
    for i, line in enumerate(tail):
        if LEVEL2.match(line):
            section = line
        j = at + i
        if j >= len(new) or new[j] != line:
            found = new[j] if j < len(new) else "the end of the file"
            return f"under {_short(section.strip())!r}, line {j + 1} reads {_short(found)!r} where {previous} has {_short(line)!r}"
    return f"{len(new) - at - len(tail)} extra line(s) follow the last released section"


def released_part_problems(version_name, new_text, old_text, previous):
    """Compare the released part of CHANGELOG.md with the file at the previous release tag: see the module docstring.

    The released part is every line from the first heading that is not Unreleased to the end. It is compared as raw
    lines, so it also covers headings the version heading pattern does not know (the old ones with an em dash after the version),
    blank lines and the final newline."""
    cs = _changelog_module()
    old, new = old_text.split("\n"), new_text.split("\n")
    old_heads = [i for i, line in enumerate(old) if LEVEL2.match(line)]
    start = next((i for i in old_heads if not UNRELEASED.match(old[i])), None)
    if start is None:
        return [f"CHANGELOG.md at {previous} has no released section, so there is nothing to compare with"]
    tail = old[start:]
    errors = []
    new_heads = [i for i, line in enumerate(new) if LEVEL2.match(line)]
    if new[:new_heads[0] if new_heads else len(new)] != old[:old_heads[0]]:
        errors.append(f"CHANGELOG.md changed the lines above its first '##' heading (compared with {previous}). "
                      "Put a new line under the new version instead.")
    if len(new) < len(tail) or new[len(new) - len(tail):] != tail:
        errors.append("CHANGELOG.md changed the part that is already released (compared with "
                      f"{previous}): {_first_difference(tail, new, previous)}. Released sections are frozen: "
                      f"put a correction as a line under '## {version_name}' and move this change out of the released part.")
        return errors
    stray = []
    for line in new[new_heads[0]:len(new) - len(tail)]:
        if not LEVEL2.match(line) or UNRELEASED.match(line):
            continue
        found = cs.HEADING.match(line)
        if not (found and found.group(1) == version_name):
            stray.append(_short(line.strip()))
    if stray:
        errors.append("CHANGELOG.md has a '##' heading that is neither '## Unreleased' nor '## " + version_name + "': "
                      + ", ".join(repr(name) for name in stray[:5]) + (" and more" if len(stray) > 5 else "")
                      + ". Its lines would be missing from the release notes. Put them under the new version.")
    return errors


def git_problems(version_name, tag, changelog_text, root=ROOT):
    """Return error messages from the git checks for a release tagged `tag`: see the module docstring."""
    cs = _changelog_module()
    head_code, head = _git(root, "rev-parse", "HEAD")
    if head_code != 0:
        return [f"cannot read git ({head}). A release is built from a clone of the repository with its tags (git fetch --tags)."]
    head = head.strip()
    errors = []
    expected = f"v{version_name}"
    if tag == expected:
        code, pointed = _git(root, "rev-parse", "-q", "--verify", f"refs/tags/{tag}^{{commit}}")
        if code == 0 and pointed.strip() != head:
            errors.append(f"tag {tag} already exists and points at {pointed.strip()[:12]}, not at HEAD ({head[:12]}). "
                          "Build from the commit the tag names, or delete the tag if it was a mistake.")
    this = _version_tuple(version_name)
    if this is None:
        return errors + [f"versionName {version_name} is not X.Y.Z, so the previous release tag cannot be found"]
    code, listing = _git(root, "tag", "--list")
    if code != 0:
        return errors + [f"cannot list the git tags ({listing}). Run git fetch --tags."]
    earlier = [(_version_tuple(name[1:]), name) for name in listing.split() if RELEASE_TAG.match(name)]
    earlier = [item for item in earlier if item[0] < this]
    if not earlier:
        return errors + [f"no release tag vX.Y.Z below {version_name} exists in this clone, so the released CHANGELOG.md sections "
                         "cannot be compared. Run git fetch --tags."]
    previous = max(earlier)[1]
    code, old_text = _git(root, "show", f"{previous}:CHANGELOG.md")
    if code != 0:
        return errors + [f"cannot read CHANGELOG.md at {previous} ({old_text})"]
    return errors + released_part_problems(version_name, changelog_text, old_text, previous)


def tree_problems(root=ROOT):
    """Return an error message when git status shows any change, or an ignored file under app/src, or cannot be read.

    Ignored files elsewhere (artifacts/, build/) never reach the APK, but app/src is packed into it, and .gitignore
    skips app/src/main/jniLibs/, which the Android Gradle plugin packages by default."""
    code, out = _git(root, "status", "--porcelain")
    if code != 0:
        return [f"cannot read git status ({out}). A release is built from a clone of the repository."]
    changes = [line for line in out.splitlines() if line.strip()]
    if changes:
        return [f"the tree has {len(changes)} uncommitted or untracked change(s), for example: {changes[0].strip()}. "
                "They would be compiled into the signed APK while the tag shows a clean commit. Commit, stash or remove them."]
    code, out = _git(root, "status", "--porcelain", "--ignored", "--", "app/src")
    if code != 0:
        return [f"cannot read git status ({out}). A release is built from a clone of the repository."]
    ignored = [line for line in out.splitlines() if line.startswith("!!")]
    if ignored:
        return [f"the tree has {len(ignored)} ignored file(s) under app/src, for example: {ignored[0][2:].strip()}. "
                "The build packs them into the signed APK while the tag shows a commit without them. Remove them."]
    return []


def last_upload(text):
    """Return the highest versionCode in the table under the 'Last Play upload' heading, or None when empty."""
    lines = text.splitlines()
    start = next((i for i, line in enumerate(lines) if line.startswith("#") and HEADING in line.lower()), None)
    if start is None:
        raise SystemExit("docs/RELEASING.md has no 'Last Play upload' heading")
    codes = []
    for line in lines[start + 1:]:
        if line.startswith("#"):
            break
        cells = [c.strip() for c in line.strip().strip("|").split("|")]
        if not line.strip().startswith("|") or not cells:
            continue
        if cells[0].isdigit():
            codes.append(int(cells[0]))
        elif not (cells[0].lower() == "versioncode" or set(cells[0]) <= set("-: ")):
            raise SystemExit(f"cannot read this row of the Last Play upload table: {line.strip()}")
    return max(codes) if codes else None


def check(version_code, last):
    """Return an error message, or None when version_code may be built."""
    if last is not None and version_code <= last:
        return (f"versionCode {version_code} is not above the last Play upload ({last}). "
                f"Raise versionCode in app/build.gradle.kts.")
    return None


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--gradle", type=Path, default=DEFAULT_GRADLE)
    parser.add_argument("--doc", type=Path, default=DEFAULT_DOC)
    parser.add_argument("--release", action="store_true", help="also check the CHANGELOG heading (and the tag, with --tag)")
    parser.add_argument("--tag", help="the tag the release will use; must equal v<versionName> (needs --release)")
    parser.add_argument("--clean-tree", action="store_true", help="fail when git status shows a change (needs --release)")
    parser.add_argument("--git-root", type=Path, default=ROOT, help="the repository the git checks read (default: this one)")
    parser.add_argument("--changelog", type=Path, default=DEFAULT_CHANGELOG)
    parser.add_argument("--no-play-table", action="store_true", help="skip the Last Play upload table check")
    args = parser.parse_args(argv)
    if (args.tag is not None or args.clean_tree) and not args.release:
        parser.error("--tag and --clean-tree need --release")
    failed = False
    if args.release:
        gradle_text = args.gradle.read_text()
        name = gradle_version_name(gradle_text)
        changelog_text = args.changelog.read_text()
        errors, notes = release_problems(name, changelog_text, args.tag)
        if args.tag is not None:
            errors += git_problems(name, args.tag, changelog_text, args.git_root)
        if args.clean_tree:
            errors += tree_problems(args.git_root)
        for message in errors:
            print(message, file=sys.stderr)
        for message in notes:
            print(message, file=sys.stderr)
        if errors:
            failed = True
        else:
            shown = args.changelog.resolve()
            shown = shown.relative_to(ROOT) if shown.is_relative_to(ROOT) else shown
            print(f"release {name}: checked {shown}, heading found" + (f", tag {args.tag} matches" if args.tag is not None else ", no tag given")
                  + (", released sections unchanged since the previous tag" if args.tag is not None else "")
                  + (", tree clean" if args.clean_tree else ""))
    if not args.no_play_table:
        code = gradle_version_code(args.gradle.read_text())
        last = last_upload(args.doc.read_text())
        error = check(code, last)
        if error:
            print(error, file=sys.stderr)
            return 1
        print(f"read {args.doc}")
        print(f"versionCode {code} is above the last Play upload ({last if last is not None else 'none recorded'})")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
