"""The prompts the app sends on the phone, read from the Kotlin source so they can never drift.

The app builds the on phone system prompt in `PolishPrompts.phone()`:
`LIGHT + "\\n" + PHONE_SUFFIX + "\\n" + PHONE_CORRECTIONS`, where `LIGHT` is `FaithfulCleanup.PROMPT`.
This module extracts those raw string constants and joins them the same way. The SHA-256 of each prompt
is recorded with every run, and `tests/test_prompts.py` pins the hashes, so a prompt change in the app
shows up here as a failing test.
"""

from __future__ import annotations

import hashlib
import re
from dataclasses import dataclass
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[3]
KOTLIN_DIR = REPO_ROOT / "app/src/main/kotlin/dev/sudharsana/babbleflow"  # brand-legacy: frozen package directory

# Kotlin raw string: const val NAME="""...""" (no escapes, no templates in these constants).
_RAW = r'const val {name}\s*=\s*"""(.*?)"""'


def sha256(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _constant(source: Path, name: str) -> str:
    text = source.read_text(encoding="utf-8")
    match = re.search(_RAW.format(name=re.escape(name)), text, re.DOTALL)
    if match is None:
        raise ValueError(f"constant {name} not found in {source}")
    return match.group(1)


@dataclass(frozen=True)
class Prompt:
    name: str
    text: str

    @property
    def sha256(self) -> str:
        return sha256(self.text)


def light() -> Prompt:
    return Prompt("light", _constant(KOTLIN_DIR / "AutomaticCleanup.kt", "PROMPT"))


def polished() -> Prompt:
    return Prompt("polished", _constant(KOTLIN_DIR / "PolishPrompts.kt", "POLISHED"))


def phone() -> Prompt:
    """The on phone Light prompt: Light, the script rule, then the correction rule, joined by newlines."""
    source = KOTLIN_DIR / "PolishPrompts.kt"
    parts = [light().text, _constant(source, "PHONE_SUFFIX"), _constant(source, "PHONE_CORRECTIONS")]
    return Prompt("phone", "\n".join(parts))


def polished_phone() -> Prompt:
    """Polished with the phone additions, built the way `phone()` builds Light.

    The app has no on phone Polished step yet (the phone runs Light only), so this composition is the harness's
    reading of design section 5 rule 4: the shared Polished prompt, then the script rule, then the correction rule.
    """
    source = KOTLIN_DIR / "PolishPrompts.kt"
    parts = [polished().text, _constant(source, "PHONE_SUFFIX"), _constant(source, "PHONE_CORRECTIONS")]
    return Prompt("polished_phone", "\n".join(parts))


def custom_template() -> str:
    return _constant(KOTLIN_DIR / "PolishPrompts.kt", "CUSTOM_TEMPLATE")


def custom_phone(instruction_id: str, instruction: str) -> Prompt:
    """`PolishPrompts.custom(instruction)` (the app's Custom framing) plus the phone script rule.

    The correction rule is not added: it tells the model to drop retracted values and fillers, which is the Light
    job, and a Custom instruction such as a bullet list should decide the form of the result.
    """
    text = custom_template().replace("{prompt}", instruction)
    text += "\n" + _constant(KOTLIN_DIR / "PolishPrompts.kt", "PHONE_SUFFIX")
    return Prompt(f"custom_phone:{instruction_id}", text)


def by_name(name: str) -> Prompt:
    table = {"phone": phone, "light": light, "polished": polished, "polished_phone": polished_phone}
    if name not in table:
        raise ValueError(f"unknown prompt {name!r}; choose one of {sorted(table)}")
    return table[name]()
