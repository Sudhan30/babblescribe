#!/usr/bin/env python3
"""Checks to run before a release is built.

Usage: check_release_version.py [--gradle PATH] [--doc PATH] [--release [--tag TAG] [--changelog PATH]] [--no-play-table]

Play table check (always, unless --no-play-table): the doc holds a table under the heading "Last Play upload". Each
data row starts with a versionCode. An empty table passes. Play rejects a versionCode it has already seen, and the code
is one sequence for GitHub and Play, so a build at or below the last upload is a mistake.

Release check (--release): CHANGELOG.md has exactly one heading "## <versionName>" (or "## <versionName>: title") with
text under it, and no "## Unreleased" heading sits below a released heading (a second "## Unreleased" heading is an
error too). With --tag, the tag must equal v<versionName>, and "## Unreleased" must have no lines: a line left there
would ship in the signed APK under no heading and stay out of the release notes. Without --tag, such lines are only a
note, because the tree after a release keeps them for the next one.
scripts/build-release.sh requires RELEASE_TAG for the GitHub APK and passes it here. Nothing here publishes or tags.
"""
import argparse
import importlib.util
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_GRADLE = ROOT / "app/build.gradle.kts"
DEFAULT_DOC = ROOT / "docs/RELEASING.md"
DEFAULT_CHANGELOG = ROOT / "CHANGELOG.md"
HEADING = "last play upload"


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
    names = [name for name, _ in cs.headings(changelog_text)]
    unreleased_at = [i for i, name in enumerate(names) if name == "Unreleased"]
    if len(unreleased_at) > 1:
        errors.append("CHANGELOG.md has more than one '## Unreleased' heading")
    if version_name in names and any(i > names.index(version_name) for i in unreleased_at):
        errors.append("CHANGELOG.md has '## Unreleased' below a released heading: lines added there would read as part of that release")
    if len(unreleased_at) == 1:
        unreleased = cs.find_section(changelog_text, "Unreleased")
        count = sum(1 for line in unreleased if line.strip())
        if count and tag is not None:
            errors.append(f"CHANGELOG.md still has {count} line(s) under '## Unreleased'. Move them under '## {version_name}' in the version bump PR: "
                          "they would ship in this build and be missing from the release notes.")
        elif count:
            notes.append(f"note: {count} line(s) are still under '## Unreleased'. If this is a release build, move them under '## {version_name}' first.")
    return errors, notes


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
    parser.add_argument("--changelog", type=Path, default=DEFAULT_CHANGELOG)
    parser.add_argument("--no-play-table", action="store_true", help="skip the Last Play upload table check")
    args = parser.parse_args(argv)
    if args.tag is not None and not args.release:
        parser.error("--tag needs --release")
    failed = False
    if args.release:
        gradle_text = args.gradle.read_text()
        name = gradle_version_name(gradle_text)
        errors, notes = release_problems(name, args.changelog.read_text(), args.tag)
        for message in errors:
            print(message, file=sys.stderr)
        for message in notes:
            print(message, file=sys.stderr)
        if errors:
            failed = True
        else:
            print(f"release {name}: CHANGELOG.md heading found" + (f", tag {args.tag} matches" if args.tag else ", no tag given"))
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
