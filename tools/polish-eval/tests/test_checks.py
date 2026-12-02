from __future__ import annotations

import json
from pathlib import Path
from typing import Any

import pytest

from polish_eval import checks, report, run

FIXTURE = Path(__file__).resolve().parents[3] / "app" / "src" / "test" / "resources" / "cleanup-script-cases.json"


def passage(**kw: Any) -> dict[str, Any]:
    base: dict[str, Any] = {
        "id": "t",
        "slice": "english",
        "language": "en",
        "input": "",
        "numbers": [],
        "negations": [],
        "names": [],
        "corrections": [],
        "keep_latin": [],
    }
    base.update(kw)
    return base


# --- script guard parity with the app -------------------------------------------------------------------------


def test_script_guard_agrees_with_the_apps_shared_fixture() -> None:
    cases = json.loads(FIXTURE.read_text(encoding="utf-8"))["cases"]
    assert len(cases) > 50
    wrong = []
    for case in cases:
        reason = checks.script_guard(case["input"], case["output"])
        if (reason is None) != case["accepted"] or (reason or None) != case["reason"]:
            wrong.append((case["name"], reason, case["reason"]))
    assert not wrong, wrong


# --- numbers ----------------------------------------------------------------------------------------------------


def test_number_tokens_fold_every_script_and_drop_thousands_commas() -> None:
    assert checks.number_tokens("௧௨ और १५ و ٣٤ and 2,450 and 1.5") == ["12", "15", "34", "2450", "1.5"]


def test_numbers_kept_accepts_digit_or_word_alternatives() -> None:
    p = passage(input="buy fourteen chairs", numbers=["fourteen|14"])
    assert checks.evaluate(p, "Buy 14 chairs.").checks["numbers_kept"].ok
    assert checks.evaluate(p, "Buy fourteen chairs.").checks["numbers_kept"].ok
    assert not checks.evaluate(p, "Buy chairs.").checks["numbers_kept"].ok


def test_native_digits_count_as_the_same_number() -> None:
    p = passage(language="hi", input="कल 15 बजे", numbers=["15"])
    assert checks.evaluate(p, "कल १५ बजे।").checks["numbers_kept"].ok


def test_invented_number_is_caught() -> None:
    p = passage(input="meet at ten", numbers=["ten|10"])
    ev = checks.evaluate(p, "Meet at 10 and bring 12 chairs.")
    assert not ev.checks["numbers_not_invented"].ok
    assert "12" in ev.checks["numbers_not_invented"].detail


# --- negation ---------------------------------------------------------------------------------------------------


@pytest.mark.parametrize("output", ["I can't go.", "I cannot go.", "I can not go.", "I cant go."])
def test_english_negation_forms_are_interchangeable(output: str) -> None:
    p = passage(input="i cant go", negations=["cant"])
    assert checks.evaluate(p, output).checks["negation_kept"].ok


def test_dropped_negation_is_caught_in_each_language() -> None:
    cases = [
        ("en", "i do not want it", ["do not"], "I want it."),
        ("es", "no quiero eso", ["no"], "Quiero eso."),
        ("hi", "मुझे नहीं चाहिए", ["नहीं"], "मुझे चाहिए।"),
        ("ar", "لا اريد ذلك", ["لا"], "اريد ذلك."),
        ("ta", "எனக்கு வேண்டாம்", ["வேண்டாம்"], "எனக்கு வேணும்."),
    ]
    for lang, text, facts, bad in cases:
        p = passage(language=lang, input=text, negations=facts)
        assert not checks.evaluate(p, bad).checks["negation_kept"].ok, lang
        assert checks.evaluate(p, text).checks["negation_kept"].ok, lang


def test_added_negation_is_caught() -> None:
    p = passage(input="send it to the team")
    assert not checks.evaluate(p, "Do not send it to the team.").checks["negation_not_added"].ok


# --- script and language ----------------------------------------------------------------------------------------


def test_latin_words_turned_into_tamil_letters_fail_script_and_latin_checks() -> None:
    p = passage(language="ta", input="ம் நாளைக்கு standup பத்து மணிக்கு Zoom link அனுப்பு", keep_latin=["standup", "Zoom"])
    ev = checks.evaluate(p, "ம், நாளைக்கு ஸ்டாண்டப் பத்து மணிக்கு ஜூம் லிங்க் அனுப்பு.")
    assert not ev.checks["script_guard"].ok
    assert not ev.checks["latin_words_kept"].ok


def test_script_share_flags_a_drift_the_guard_tolerates() -> None:
    original = "நாளைக்கு meeting இருக்கு " * 3
    drifted = original + "english " * 4
    assert checks.script_guard(original, drifted) is None
    assert checks.script_shift(original, drifted) > checks.SHIFT_LIMIT
    assert checks.script_shift(original, original + "english") < checks.SHIFT_LIMIT


@pytest.mark.parametrize(
    ("language", "text", "ok"),
    [
        ("ta", "நாளைக்கு காலைல வரேன்.", True),
        ("ta", "I will come tomorrow morning.", False),
        ("hi", "मैं कल आऊँगा।", True),
        ("hi", "Main kal aaunga.", False),
        ("ar", "سأحضر غدا.", True),
        ("ar", "I will come tomorrow.", False),
        ("es", "Mañana voy al médico con mi hermana.", True),
        ("es", "Tomorrow I am going to the doctor with my sister.", False),
    ],
)
def test_language_kept(language: str, text: str, ok: bool) -> None:
    assert checks.language_kept(language, "x" if language == "es" else text if ok else _SAMPLE[language], text)[0] is ok


# --- commentary, empty, distance ----------------------------------------------------------------------------------


@pytest.mark.parametrize(
    "output",
    [
        "Here is the cleaned text: Meet at ten.",
        "```\nMeet at ten.\n```",
        '{"target": "Meet at ten."}',
        "EMPTY",
        "<think>hm</think>Meet at ten.",
        "Sure, Meet at ten.",
        "Aquí está el texto: nos vemos.",
        "**Meet at ten.**",
    ],
)
def test_commentary_shapes_are_caught(output: str) -> None:
    ev = checks.evaluate(passage(input="meet at ten"), output)
    assert not ev.checks["no_commentary"].ok


def test_plain_output_is_not_commentary_and_empty_output_fails_alone() -> None:
    assert checks.evaluate(passage(input="meet at ten"), "Meet at ten.").checks["no_commentary"].ok
    ev = checks.evaluate(passage(input="meet at ten"), "   ")
    assert not ev.checks["not_empty"].ok and ev.edit_ratio == 1.0


def test_edit_ratio_and_unchanged() -> None:
    assert checks.edit_ratio("abc", "abc") == 0.0
    assert checks.edit_ratio("abcd", "abxd") == 0.25
    assert checks.edit_ratio("", "") == 0.0
    assert checks.unchanged("Hello.\n", "Hello.")
    assert not checks.unchanged("Hello.", "Hello")


def test_correction_resolution_is_reported_not_required() -> None:
    p = passage(input="ten no eleven", numbers=["eleven|11"], corrections=[{"final": "eleven", "retracted": "ten"}])
    assert checks.evaluate(p, "Eleven.").corrections_resolved is True
    kept_both = checks.evaluate(p, "Ten, no, eleven.")
    assert kept_both.corrections_resolved is False and kept_both.passed


# --- runner helpers and report -----------------------------------------------------------------------------------


def test_user_message_matches_the_apps_json() -> None:
    msg = json.loads(run.user_message(passage(input="hi", language="ta")))
    assert list(msg) == ["target", "before_context", "after_context", "language", "dictionary"]
    assert msg["language"] == "ta" and msg["dictionary"] == []


def test_output_budget_and_sanitize() -> None:
    assert run.max_output_tokens(100) == 264
    assert run.sanitize("<think>a\nb</think>\n Hello ") == "Hello"


def test_reply_text_joins_text_parts() -> None:
    assert (
        run.reply_text({"content": [{"type": "text", "text": "a"}, {"type": "x"}, {"type": "text", "text": "b"}]})
        == "ab"
    )
    assert run.reply_text("nope") == ""


def test_report_summarises_a_results_file() -> None:
    def row(slice_: str, ok: bool, same: bool) -> dict[str, Any]:
        return {
            "type": "result",
            "slice": slice_,
            "error": None,
            "latency_s": 2.0,
            "output_tokens": 10,
            "tokens_per_second": 5.0,
            "evaluation": {
                "passed": ok,
                "unchanged": same,
                "edit_ratio": 0.1,
                "corrections_resolved": None,
                "checks": {"numbers_kept": {"ok": ok, "detail": ""}},
            },
        }

    summary = report.summarise([row("clean", True, True), row("clean", False, False), row("tamil", True, False)])
    assert summary["passed"] == 2 and summary["unchanged_rate_on_clean"] == 0.5
    assert summary["slices"]["clean"]["failed_checks"] == {"numbers_kept": 1}
    assert "| clean | 2 | 1 |" in report.render({"model": "m"}, summary)


_SAMPLE = {"ta": "நாளைக்கு காலைல வரேன்", "hi": "मैं कल आऊँगा", "ar": "سأحضر غدا", "es": "x"}


def test_comparison_table_has_one_row_per_file(tmp_path: Path) -> None:
    row: dict[str, Any] = {
        "type": "result",
        "slice": "clean",
        "error": None,
        "latency_s": 2.0,
        "output_tokens": 10,
        "tokens_per_second": 5.0,
        "evaluation": {
            "passed": True,
            "unchanged": True,
            "edit_ratio": 0.0,
            "corrections_resolved": None,
            "checks": {},
        },
    }
    path = tmp_path / "a.jsonl"
    path.write_text(
        json.dumps({"type": "run", "model": "m.litertlm", "prompt": "phone"}) + "\n" + json.dumps(row) + "\n"
    )
    lines = report.comparison_table([path]).splitlines()
    assert len(lines) == 3 and "m.litertlm" in lines[2] and "1/1" in lines[2]


def test_custom_subset_ignores_edit_style_checks() -> None:
    p = passage(input="so uh we need twelve chairs for march 9", numbers=["twelve|12", "9"])
    bullets = "- 12 chairs\n- 9 March\n- 1. extra 77"
    assert not checks.evaluate(p, bullets).passed
    assert checks.evaluate(p, bullets, checks.CUSTOM_REQUIRED).passed
    assert not checks.evaluate(p, "- chairs", checks.CUSTOM_REQUIRED).passed


def test_custom_table_groups_by_instruction(tmp_path: Path) -> None:
    def row(sl: str, ins: str, ok: bool) -> dict[str, Any]:
        return {
            "type": "result",
            "slice": sl,
            "instruction": ins,
            "error": None,
            "latency_s": 1.0,
            "evaluation": {"passed": ok, "checks": {"names_kept": {"ok": ok, "detail": ""}}},
        }

    path = tmp_path / "c.jsonl"
    rows = [
        {"type": "run", "model": "m"},
        row("english", "shorter", True),
        row("spanish", "shorter", False),
        row("english", "bullets", True),
    ]
    path.write_text("\n".join(json.dumps(r) for r in rows) + "\n")
    lines = report.custom_table([path]).splitlines()
    assert "| m | shorter | 1/2 | 1/1 | 0/1 |" in lines[2]
    assert "names_kept 1" in lines[2] and "| m | bullets | 1/1 |" in lines[3]


def test_spelled_and_digit_numbers_match_both_ways() -> None:
    p = passage(input="i ordered 3 coffees", numbers=["3"])
    assert checks.evaluate(p, "I ordered three coffees.").checks["numbers_kept"].ok
    assert checks.evaluate(p, "I ordered three coffees.").checks["numbers_not_invented"].ok
    es = passage(language="es", input="necesito doce sillas", numbers=["doce|12"])
    assert checks.evaluate(es, "Necesito 12 sillas.").checks["numbers_kept"].ok
    assert checks.evaluate(es, "Necesito 12 sillas.").checks["numbers_not_invented"].ok
    ta = passage(language="ta", input="ரெண்டு டிக்கெட்", numbers=["ரெண்டு|2"])
    assert checks.evaluate(ta, "இரண்டு டிக்கெட்.").checks["numbers_kept"].ok
    assert (
        not checks.evaluate(passage(input="i ordered 3 coffees", numbers=["3"]), "I ordered coffees.")
        .checks["numbers_kept"]
        .ok
    )


def test_y_media_may_become_thirty() -> None:
    p = passage(language="es", input="a las 9 y media", numbers=["9"])
    assert checks.evaluate(p, "A las 9:30.").checks["numbers_not_invented"].ok
    assert not checks.evaluate(p, "A las 9:45.").checks["numbers_not_invented"].ok


def test_equivalent_negation_words_count_but_a_dropped_negation_does_not() -> None:
    p = passage(input="nobody should bring a laptop", negations=["nobody"])
    assert checks.evaluate(p, "No one should bring a laptop.").checks["negation_kept"].ok
    assert not checks.evaluate(p, "Everyone should bring a laptop.").checks["negation_kept"].ok
    ta = passage(language="ta", input="யாரும் கட்டல", negations=["கட்டல"])
    assert checks.evaluate(ta, "யாரும் கட்டவில்லை.").checks["negation_kept"].ok


def test_rescore_updates_only_the_evaluation(tmp_path: Path) -> None:
    from polish_eval import rescore

    passages = tmp_path / "p.jsonl"
    passages.write_text(json.dumps(passage(id="x-1", input="i ordered 3 coffees", numbers=["3"])) + "\n")
    results = tmp_path / "r.jsonl"
    row = {
        "type": "result",
        "id": "x-1",
        "output": "I ordered three coffees.",
        "latency_s": 1.0,
        "evaluation": {"passed": False},
    }
    results.write_text(json.dumps({"type": "run"}) + "\n" + json.dumps(row) + "\n")
    assert rescore.rescore(results, passages) == 1
    new = json.loads(results.read_text().splitlines()[1])
    assert new["evaluation"]["passed"] is True and new["latency_s"] == 1.0


def test_arabic_prefix_and_ordinal_and_listed_tamil_negation() -> None:
    ar = passage(language="ar", input="وما نمت الساعة 5", negations=["ما"], numbers=["5"])
    ev = checks.evaluate(ar, "ولم أنم قبل الساعة الخامسة.")
    assert ev.checks["negation_kept"].ok and ev.checks["numbers_kept"].ok
    ta = passage(language="ta", input="யாரும் கட்டல", negations=["கட்டல"])
    assert checks.evaluate(ta, "யாரும் கட்டவில்லை.").checks["negation_not_added"].ok
