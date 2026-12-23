#!/usr/bin/env python3
"""Check translated Android string resources against values/strings.xml.

Reports missing or extra keys, placeholder mismatches (%1$s, %2$d, %%),
unescaped apostrophes, and in Simplified Chinese (strings and plurals) a half width
, ; : ? ! or bracket in Chinese text, or the formal you. A key marked translatable="false" in values/strings.xml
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
# A Chinese character, CJK or full width punctuation, or a curly quote.
CHINESE = "[\u201c\u201d\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]"
STRING_PLACEHOLDER = r"%(?:\d+\$)?[sd]"
# Half width marks that are wrong in Chinese text. Marks between Latin letters or digits (URLs, 1,200,
# 02:00) and a literal "?" set off by spaces match none of these.
HALF_WIDTH = re.compile(
    "|".join(
        (
            rf"{CHINESE}\\?[,;:?!]",  # right after Chinese
            rf"[,;:?!]{CHINESE}",  # right before Chinese
            rf"(?<=\S)[,;:?!] +{CHINESE}",  # before a space and then Chinese
            rf"{STRING_PLACEHOLDER}[,;:?!] *{STRING_PLACEHOLDER}",  # joining two values
            rf"{CHINESE} ?\(|\) ?{CHINESE}",  # brackets touching Chinese
            r"\([^()]*[\u4e00-\u9fff][^()]*\)",  # brackets holding Chinese
        )
    )
)


def load_strings(path, translatable_only=False):
    root = ET.parse(path).getroot()
    return {
        node.get("name"): node.text or ""
        for node in root.findall("string")
        if not (translatable_only and node.get("translatable") == "false")
    }


def load_texts(res_dir):
    """Every string and plural item of one locale folder, as (key, text)."""
    for name in ("strings.xml", "plurals.xml"):
        path = res_dir / name
        if not path.exists():
            continue
        for node in ET.parse(path).getroot():
            if node.tag == "string":
                yield node.get("name"), "".join(node.itertext())
            elif node.tag == "plurals":
                for item in node.findall("item"):
                    yield f"{node.get('name')}:{item.get('quantity')}", "".join(item.itertext())


def check_chinese(res_dir):
    for key, text in load_texts(res_dir):
        if HALF_WIDTH.search(text):
            yield f"{res_dir.name}: half width punctuation next to Chinese in {key}"
        if "\u60a8" in text:
            yield f"{res_dir.name}: formal you (U+60A8) in {key}, use U+4F60"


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
    chinese = res / "values-zh-rCN"
    if chinese.is_dir():
        problems += check_chinese(chinese)
    for problem in problems:
        print(problem)
    print(f"{len(problems)} problem(s)")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
