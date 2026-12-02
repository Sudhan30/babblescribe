#!/usr/bin/env python3
"""Fail when app code outside the tests calls a test only constructor.

`DriveAppData` has a public constructor that takes one argument (the token provider) and an `@VisibleForTesting internal`
constructor with the origin, a TLS trust pair, a pause function and a cancel hook. Production code must use the first. Android
lint already makes `VisibleForTests` an error for annotated members; this check also stops a call that lint cannot tell from the
public one, and runs without a Gradle build.

Every Kotlin file under app/src outside the test source sets (test*, androidTest*) is scanned. A call to `DriveAppData(` with
more than one top level argument is an error, except inside DriveAppData.kt itself.

Usage: check_test_seams.py [--root app/src]
"""
import argparse
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
GUARDED = {"DriveAppData": "DriveAppData.kt"}
OPEN, CLOSE = "([{", ")]}"


def top_level_arguments(text, start):
    """Return the number of top level arguments of the call whose '(' is at text[start]."""
    depth, count, quote, any_text, i = 0, 1, None, False, start
    while i < len(text):
        char = text[i]
        if quote:
            if char == "\\":
                i += 1
            elif char == quote:
                quote = None
        elif char in "\"'":
            quote = char
            any_text = True
        elif char in OPEN:
            depth += 1
            if depth > 1:
                any_text = True
        elif char in CLOSE:
            depth -= 1
            if depth == 0:
                return count if any_text else 0
        elif char == "," and depth == 1:
            count += 1
        elif not char.isspace() and depth >= 1:
            any_text = True
        i += 1
    return count


def violations(root):
    found = []
    for path in sorted(Path(root).rglob("*.kt")):
        source_set = path.relative_to(root).parts[0]
        if source_set.startswith("test") or source_set.startswith("androidTest"):
            continue
        text = path.read_text()
        for name, home in GUARDED.items():
            if path.name == home:
                continue
            for match in re.finditer(rf"\b{name}\s*\(", text):
                if top_level_arguments(text, match.end() - 1) > 1:
                    line = text.count("\n", 0, match.start()) + 1
                    found.append(f"{path}:{line}: {name} is built with its test only constructor")
    return found


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--root", type=Path, default=ROOT / "app/src")
    args = parser.parse_args(argv)
    found = violations(args.root)
    if found:
        print("test only constructor used outside the tests:", file=sys.stderr)
        for message in found:
            print(f"  {message}", file=sys.stderr)
        return 1
    print("no test only constructor is called from app code.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
