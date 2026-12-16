#!/usr/bin/env python3
"""Print the CHANGELOG.md section of one released version, for the GitHub release notes.

Usage: changelog_section.py VERSION [--changelog PATH]

A section starts at a heading "## VERSION" or "## VERSION: title" and ends at the next "## " heading. The text
printed is the section body, with blank lines trimmed at both ends and the heading itself left out. Exit 1 with a
plain message when the version has no heading, has more than one, or its section is empty.
scripts/check_release_version.py loads find_section from this file, so both agree on what a heading is.
"""
import argparse
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_CHANGELOG = ROOT / "CHANGELOG.md"
HEADING = re.compile(r"^## ([^\s:]+)(?::.*)?\s*$")


def headings(text):
    """Return (name, line index) for every '## ' heading, in file order."""
    found = []
    for index, line in enumerate(text.splitlines()):
        match = HEADING.match(line)
        if match:
            found.append((match.group(1), index))
    return found


def sections(text):
    """Return (name, heading line, body lines) for every '## ' heading, in file order. Blank lines are trimmed at both ends."""
    lines = text.splitlines()
    marks = headings(text)
    found = []
    for k, (name, start) in enumerate(marks):
        stop = marks[k + 1][1] if k + 1 < len(marks) else len(lines)
        # A "## " line that is not a version heading shape (for example "## Notes for later") still ends the section.
        for i in range(start + 1, stop):
            if lines[i].startswith("## "):
                stop = i
                break
        body = lines[start + 1:stop]
        while body and not body[0].strip():
            body.pop(0)
        while body and not body[-1].strip():
            body.pop()
        found.append((name, lines[start], body))
    return found


def section_lines(text, name):
    """Return the body lines under the heading `name`, or None when it is absent. Raise ValueError when it repeats."""
    hits = [body for found, _, body in sections(text) if found == name]
    if not hits:
        return None
    if len(hits) > 1:
        raise ValueError(f"CHANGELOG.md has more than one '## {name}' heading")
    return hits[0]


def find_section(text, version):
    return section_lines(text, version)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("version")
    parser.add_argument("--changelog", type=Path, default=DEFAULT_CHANGELOG)
    args = parser.parse_args(argv)
    try:
        body = find_section(args.changelog.read_text(), args.version)
    except ValueError as error:
        print(str(error), file=sys.stderr)
        return 1
    if body is None:
        print(f"CHANGELOG.md has no '## {args.version}' heading", file=sys.stderr)
        return 1
    if not body:
        print(f"CHANGELOG.md has nothing under '## {args.version}'", file=sys.stderr)
        return 1
    print("\n".join(body))
    return 0


if __name__ == "__main__":
    sys.exit(main())
