#!/usr/bin/env python3
"""Refuse a release whose versionCode is not above the last Play upload recorded in docs/RELEASING.md.

Usage: check_release_version.py [--gradle PATH] [--doc PATH]

The doc holds a table under the heading "Last Play upload". Each data row starts with a
versionCode. An empty table passes. Play rejects a versionCode it has already seen, and
the code is one sequence for GitHub and Play, so a build at or below the last upload is a mistake.
"""
import argparse
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_GRADLE = ROOT / "app/build.gradle.kts"
DEFAULT_DOC = ROOT / "docs/RELEASING.md"
HEADING = "last play upload"


def gradle_version_code(text):
    found = re.findall(r"^\s*versionCode\s*=\s*(\d+)\s*$", text, re.MULTILINE)
    if len(found) != 1:
        raise SystemExit(f"expected exactly one versionCode in build.gradle.kts, found {len(found)}")
    return int(found[0])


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
    args = parser.parse_args(argv)
    code = gradle_version_code(args.gradle.read_text())
    last = last_upload(args.doc.read_text())
    error = check(code, last)
    if error:
        print(error, file=sys.stderr)
        return 1
    print(f"read {args.doc}")
    print(f"versionCode {code} is above the last Play upload ({last if last is not None else 'none recorded'})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
