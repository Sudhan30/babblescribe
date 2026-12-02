from __future__ import annotations

import json
import re
from collections import Counter
from pathlib import Path
from typing import Any

import pytest

from polish_eval import checks

DATA = Path(__file__).resolve().parent.parent / "data" / "passages.jsonl"
KEYS = {
    "id",
    "slice",
    "language",
    "input",
    "numbers",
    "negations",
    "names",
    "corrections",
    "keep_latin",
    "reviewer_status",
    "expect_unchanged",
}
EXPECTED = {
    "english": 15,
    "spanish": 15,
    "tamil": 15,
    "hindi": 15,
    "arabic": 15,
    "tamil_english": 15,
    "clean": 10,
}


def rows() -> list[dict[str, Any]]:
    return [json.loads(line) for line in DATA.read_text(encoding="utf-8").splitlines() if line.strip()]


def test_slice_sizes() -> None:
    assert Counter(r["slice"] for r in rows()) == EXPECTED
    assert len(rows()) == 100


def test_ids_unique_and_keys_complete() -> None:
    ids = [r["id"] for r in rows()]
    assert len(ids) == len(set(ids))
    for r in rows():
        assert set(r) == KEYS, r["id"]


def test_non_english_passages_are_marked_unreviewed() -> None:
    for r in rows():
        if r["language"] != "en":
            assert r["reviewer_status"] == "unreviewed", r["id"]


def test_clean_slice_expects_no_change_and_nothing_else_does() -> None:
    for r in rows():
        assert r["expect_unchanged"] == (r["slice"] == "clean"), r["id"]


def test_tamil_english_passages_hold_latin_words_and_tamil_letters() -> None:
    for r in (r for r in rows() if r["slice"] == "tamil_english"):
        merged, _ = checks.script_counts(r["input"])
        assert merged.get("TAMIL", 0) > 0 and merged.get("LATIN", 0) > 0, r["id"]


def test_every_fact_appears_in_its_input() -> None:
    for r in rows():
        text = r["input"]
        tokens = set(checks.number_tokens(text))
        for fact in r["numbers"]:
            alts = fact.split("|")
            assert any(a in tokens or checks.contains_word(text, a) for a in alts), (r["id"], fact)
        norm = checks.normalize_negation(text)
        for fact in r["negations"]:
            assert any(checks.contains_word(norm, checks.normalize_negation(a)) for a in fact.split("|")), (
                r["id"],
                fact,
            )
        for name in r["names"]:
            assert checks.contains_word(text, name), (r["id"], name)
        for word in r["keep_latin"]:
            assert checks.contains_word(text, word), (r["id"], word)
        for fix in r["corrections"]:
            assert checks.contains_word(text, fix["final"]) and checks.contains_word(text, fix["retracted"]), r["id"]


def test_dictation_style_passages_have_no_punctuation_but_clean_ones_do() -> None:
    for r in rows():
        has_stop = bool(re.search(r"[.。।!?]", r["input"]))
        assert has_stop == (r["slice"] == "clean") or r["slice"] == "english" and "1.5" in r["input"], r["id"]


def test_the_set_follows_the_writing_rules() -> None:
    blob = DATA.read_text(encoding="utf-8").lower()
    assert "translat" not in blob
    assert ("babble" + "flow") not in blob


@pytest.mark.parametrize("sl", sorted(EXPECTED))
def test_each_passage_scores_perfectly_against_itself(sl: str) -> None:
    """Returning the input must pass every check except the ones that expect real polishing."""
    for r in (r for r in rows() if r["slice"] == sl):
        ev = checks.evaluate(r, r["input"])
        assert ev.passed, (r["id"], ev.failed_names())
        assert ev.unchanged and ev.edit_ratio == 0.0
