from __future__ import annotations

from polish_eval import prompts

# The Light and Polished hashes are the ones pinned by the app's PolishPromptsTest.
LIGHT = "ff90c3d54e06739130ab8e235c6a1bd6f917ab3cbdfa18a1cec7ab1e18b528c9"
POLISHED = "24936186be5fc4d726c76e5fb4592df3a50ee945709abee0d2497a53b4a7f551"
PHONE = "3a53ff0bd9f793243ce196d75e5527e8b7d37c3e46f5fd873b94d0e561b58f13"


def test_prompt_hashes_match_the_app() -> None:
    assert prompts.light().sha256 == LIGHT
    assert prompts.polished().sha256 == POLISHED
    assert prompts.phone().sha256 == PHONE


def test_phone_prompt_is_light_then_suffix_then_corrections() -> None:
    text = prompts.phone().text
    assert text.startswith(prompts.light().text + "\n" + "Script rule:")
    assert "\nSpoken corrections:" in text
    assert text.count("\n") == prompts.light().text.count("\n") + 2


def test_unknown_prompt_name_is_refused() -> None:
    import pytest

    with pytest.raises(ValueError):
        prompts.by_name("nope")


def test_polished_phone_is_polished_then_suffix_then_corrections() -> None:
    text = prompts.polished_phone().text
    assert text.startswith(prompts.polished().text + "\nScript rule:")
    assert text.endswith("Keep every other number, day and name exactly.")


def test_custom_phone_wraps_the_instruction_and_adds_the_script_rule() -> None:
    text = prompts.custom_phone("shorter", "Make it shorter").text
    assert "STYLE INSTRUCTIONS START\nMake it shorter\nSTYLE INSTRUCTIONS END" in text
    assert text.rstrip().rsplit("\n", 1)[-1].startswith("Script rule:")
    assert "{prompt}" not in text
    assert "Spoken corrections:" not in text
