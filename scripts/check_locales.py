#!/usr/bin/env python3
"""Check translated Android string resources against values/strings.xml.

Reports missing or extra keys, placeholder mismatches (%1$s, %2$d, %%), and
unescaped apostrophes. A key marked translatable="false" in values/strings.xml
is not required in a locale, and a locale that carries it is reported as extra.
Exits non-zero when any problem is found.
"""
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

SRC = Path(__file__).resolve().parent.parent / "app" / "src"
RES = SRC / "main" / "res"
# The Play flavor has strings of its own, translated like the rest.
PLAY_RES = SRC / "play" / "res"
PLACEHOLDER = re.compile(r"%(?:\d+\$)?[sd]|%%")
UNESCAPED_APOSTROPHE = re.compile(r"(?<!\\)'")


def load_strings(path, translatable_only=False):
    root = ET.parse(path).getroot()
    return {
        node.get("name"): node.text or ""
        for node in root.findall("string")
        if not (translatable_only and node.get("translatable") == "false")
    }


def main():
    return max(check(RES), check(PLAY_RES))


def check(res):
    """Print the problems found under a res directory and return the exit code."""
    base = load_strings(res / "values" / "strings.xml", translatable_only=True)
    problems = []
    for path in sorted(res.glob("values-*/strings.xml")):
        locale = path.parent.name
        translated = load_strings(path)
        for key in sorted(base.keys() - translated.keys()):
            problems.append(f"{locale}: missing key {key}")
        for key in sorted(translated.keys() - base.keys()):
            problems.append(f"{locale}: extra key {key}")
        for key in sorted(base.keys() & translated.keys()):
            want = sorted(PLACEHOLDER.findall(base[key]))
            got = sorted(PLACEHOLDER.findall(translated[key]))
            if want != got:
                problems.append(f"{locale}: placeholders differ in {key}: {want} vs {got}")
            if UNESCAPED_APOSTROPHE.search(translated[key]):
                problems.append(f"{locale}: unescaped apostrophe in {key}")
    for problem in problems:
        print(problem)
    print(f"{len(problems)} problem(s)")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
