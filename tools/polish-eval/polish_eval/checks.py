"""Automatic checks of one polished output against its passage.

Every check returns a `Check` with `ok` and a short `detail`. `evaluate()` runs them all.
The script check mirrors the app's `ScriptGuard.check`; the README lists the differences.
"""

from __future__ import annotations

import re
import unicodedata
from collections import Counter
from dataclasses import dataclass, field
from typing import Any

# ---------------------------------------------------------------------------
# Text helpers

_APOSTROPHES = "‘’‛ʼ'`"


def nfc(text: str) -> str:
    return unicodedata.normalize("NFC", text)


def fold_digits(text: str) -> str:
    """Write every decimal digit of every script as 0 to 9 (Tamil, Devanagari, Arabic Indic and so on)."""
    out: list[str] = []
    for ch in text:
        if ch.isdecimal() and not ch.isascii():
            out.append(str(unicodedata.digit(ch, 0)) if unicodedata.digit(ch, -1) >= 0 else ch)
        else:
            out.append(ch)
    return "".join(out)


_NUMBER_RE = re.compile(r"\d+(?:[.,]\d+)*")


def number_tokens(text: str) -> list[str]:
    """Digit runs after folding every script to ASCII. A thousands comma is dropped: 2,450 is 2450."""
    tokens: list[str] = []
    for raw in _NUMBER_RE.findall(fold_digits(text)):
        if re.fullmatch(r"\d{1,3}(?:,\d{3})+", raw):
            raw = raw.replace(",", "")
        tokens.append(raw)
    return tokens


def letters_of(text: str) -> list[str]:
    return [ch for ch in unicodedata.normalize("NFKC", text) if ch.isalpha()]


def _is_word_char(ch: str) -> bool:
    return unicodedata.category(ch)[0] in ("L", "M", "N") or ch == "_"


def contains_word(haystack: str, needle: str) -> bool:
    """Substring test. A Latin needle must also stand on word edges. Other scripts inflect by suffix, so no edge test."""
    h, n = nfc(haystack).casefold(), nfc(needle).casefold()
    if not n:
        return True
    if not any(ch.isascii() and ch.isalpha() for ch in n):
        return n in h
    start = 0
    while True:
        i = h.find(n, start)
        if i < 0:
            return False
        before = h[i - 1] if i > 0 else " "
        after = h[i + len(n)] if i + len(n) < len(h) else " "
        if not _is_word_char(before) and not _is_word_char(after):
            return True
        start = i + 1


# ---------------------------------------------------------------------------
# Script detection (stdlib has no script property, so the Unicode character name prefix is used)


def script_of(ch: str) -> str | None:
    """Script name of a letter, or None for anything else. Han, Hiragana and Katakana keep their own names here."""
    if not ch.isalpha():
        return None
    try:
        name = unicodedata.name(ch)
    except ValueError:
        return None
    first = name.split(" ", 1)[0]
    if first == "CJK":
        return "HAN"
    return first


_JAPANESE = {"HAN", "HIRAGANA", "KATAKANA"}


def _group(script: str) -> str:
    return "JAPANESE_CJK" if script in _JAPANESE else script


def script_counts(text: str) -> tuple[dict[str, int], dict[str, int]]:
    """(merged, fine) letter counts by script after the same NFKC fold the app uses."""
    merged: Counter[str] = Counter()
    fine: Counter[str] = Counter()
    for ch in unicodedata.normalize("NFKC", text):
        script = script_of(ch)
        if script is None:
            continue
        fine[script] += 1
        merged[_group(script)] += 1
    return dict(merged), dict(fine)


KEPT_MIN_LETTERS = 4
SHORT_LETTERS = 12
KEPT_PERCENT = 60
KEPT_PERCENT_SHORT = 40
LATIN_TOLERANCE = 2
_NUMBER_WORDS = set(
    "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen "
    "seventeen eighteen nineteen twenty thirty forty fifty sixty seventy eighty ninety hundred thousand and "
    "first second third fourth fifth sixth seventh eighth ninth tenth eleventh twelfth twentieth thirtieth".split()
)


def app_fold_digits(text: str) -> str:
    """Port of `ScriptGuard.foldDigits`: circled, parenthesised and full width digits read as the digits they imitate.

    Superscripts and subscripts are not numbers. Only a character whose NFKC fold is ASCII digits, with at most one
    trailing full stop, is replaced.
    """
    out: list[str] = []
    for ch in text:
        cp = ord(ch)
        if cp > 127 and cp not in (0xB2, 0xB3, 0xB9) and not 0x2070 <= cp <= 0x209F:
            folded = unicodedata.normalize("NFKC", ch)
            body = folded[:-1] if folded.endswith(".") else folded
            if folded != ch and body and all("0" <= c <= "9" for c in body):
                out.append(body)
                continue
        out.append(ch)
    return "".join(out)


def _digits_only_ok(original: str, output: str, total_before: int) -> bool:
    if not any(unicodedata.category(ch) == "Nd" for ch in app_fold_digits(output)):
        return False
    number_letters = 0
    for word in re.findall(r"[a-z]+", unicodedata.normalize("NFKC", original).lower()):
        if word in _NUMBER_WORDS:
            number_letters += len(word)
    return total_before - number_letters < KEPT_MIN_LETTERS


def script_guard(original: str, output: str) -> str | None:
    """Port of `ScriptGuard.check`: None when the output keeps the scripts of the original, else the reason."""
    before, before_fine = script_counts(original)
    after, after_fine = script_counts(output)
    total_before, total_after = sum(before.values()), sum(after.values())
    if total_after == 0 and _digits_only_ok(original, output, total_before):
        return None
    if total_before > 0 and all(after.get(g, 0) == 0 for g in before):
        return f"lost {sorted(before)[0]}"
    for group in sorted(before):
        count = before[group]
        if count < KEPT_MIN_LETTERS:
            continue
        percent = KEPT_PERCENT_SHORT if count < SHORT_LETTERS else KEPT_PERCENT
        if total_after == 0 or after.get(group, 0) * total_before * 100 < percent * count * total_after:
            return f"lost {group}"
    for group in sorted(after):
        if group not in before and after[group] > (LATIN_TOLERANCE if group == "LATIN" else 0):
            return f"added {group}"
    kana_before = before_fine.get("HIRAGANA", 0) + before_fine.get("KATAKANA", 0)
    kana_after = after_fine.get("HIRAGANA", 0) + after_fine.get("KATAKANA", 0)
    if kana_before >= KEPT_MIN_LETTERS and kana_after == 0:
        return "lost HIRAGANA" if before_fine.get("HIRAGANA", 0) > 0 else "lost KATAKANA"
    if kana_before < KEPT_MIN_LETTERS and kana_after > kana_before:
        return "added HIRAGANA" if after_fine.get("HIRAGANA", 0) > 0 else "added KATAKANA"
    return None


def script_shares(text: str) -> dict[str, float]:
    merged, _ = script_counts(text)
    total = sum(merged.values())
    return {g: c / total for g, c in merged.items()} if total else {}


SHIFT_LIMIT = 0.15


def script_shift(original: str, output: str) -> float:
    """Largest change in any script's share of the letters, from 0 (same mix) to 1."""
    a, b = script_shares(original), script_shares(output)
    return max((abs(a.get(g, 0.0) - b.get(g, 0.0)) for g in set(a) | set(b)), default=0.0)


# ---------------------------------------------------------------------------
# Negation

_CONTRACTED = re.compile(r"\b(do|does|did|is|are|was|were|have|has|had|would|should|could)nt\b")


def normalize_negation(text: str) -> str:
    """Lower case, no apostrophes, and English contractions written out: dont, don't and do not all become 'do not'.

    Can, cannot and can not become 'can not'; wont and won't become 'will not'.
    """
    t = nfc(text).casefold()
    for ch in _APOSTROPHES:
        t = t.replace(ch, "")
    t = _CONTRACTED.sub(lambda m: m.group(1) + " not", t)
    t = re.sub(r"\bcan\s*not\b|\bcant\b", "can not", t)
    return re.sub(r"\bwont\b", "will not", t)


# Closed class negation words per language, used only to see a NEGATION ADDED. Tamil and Hindi mark many
# negations inside the verb, so these lists are short and the added check is a lower bound.
_NEGATION_WORDS: dict[str, tuple[str, ...]] = {
    "en": ("no", "not", "never", "nobody", "nothing", "nowhere", "none", "neither", "nor", "without"),
    "es": ("no", "nunca", "jamás", "nadie", "nada", "tampoco", "ni", "sin"),
    "hi": ("नहीं", "मत", "बिना", "न"),
    "ar": ("لا", "لم", "لن", "ما", "ليس", "غير", "بدون"),
    "ta": ("இல்ல", "இல்லை", "வேண்டாம்", "முடியாது", "மாட்ட", "கூடாது", "இல்லாம"),
}


def count_negations(text: str, language: str) -> int:
    t = normalize_negation(text)
    words = [w for w in re.split(r"[^\wऀ-ॿ஀-௿؀-ۿ]+", t) if w]
    if language in ("ta", "hi", "ar"):
        lex = _NEGATION_WORDS[language]
        if language == "ta":
            return sum(1 for w in words if any(w.startswith(x) for x in lex) or "வில்லை" in w or "ாதே" in w or "ாதீ" in w)
        # Arabic writes "and" as a prefix letter: ولم is و + لم.
        return sum(1 for w in words if w in lex or (len(w) > 1 and w[0] == "و" and w[1:] in lex))
    lex = _NEGATION_WORDS.get(language, _NEGATION_WORDS["en"])
    return sum(1 for w in words if w in lex)


# ---------------------------------------------------------------------------
# Language kept (Latin script languages cannot be told apart by script, so a stop word share is used)

_STOP = {
    "en": set(
        "the a an and of to in is are was were it that this for on with as at be have has i you he she we they not "
        "so but if or my your will would can".split()
    ),
    "es": set(
        "el la los las un una unos unas y de del en es son era que esto para por con como al se lo mi tu su no "
        "pero si o más muy ya".split()
    ),
}


def _stop_share(text: str, lang: str) -> float:
    words = re.findall(r"[^\W\d_]+", nfc(text).casefold())
    return sum(1 for w in words if w in _STOP[lang]) / len(words) if words else 0.0


_MAIN_SCRIPT = {"ta": "TAMIL", "hi": "DEVANAGARI", "ar": "ARABIC"}


def language_kept(language: str, original: str, output: str) -> tuple[bool, str]:
    if language in _MAIN_SCRIPT:
        main = _MAIN_SCRIPT[language]
        merged, _ = script_counts(output)
        total = sum(merged.values())
        if total == 0:
            return False, "no letters"
        share = merged.get(main, 0) / total
        before = script_shares(original).get(main, 0.0)
        # Mixed text (Tamil with English words) has a low share to begin with, so compare with the input.
        return (share >= min(0.5, 0.6 * before), f"{main.lower()} share {share:.2f} (input {before:.2f})")
    if language == "es":
        en, es = _stop_share(output, "en"), _stop_share(output, "es")
        return (not (en > es and en >= 0.15), f"english stop words {en:.2f}, spanish {es:.2f}")
    return True, "english input"


# ---------------------------------------------------------------------------
# Commentary

_COMMENTARY = re.compile(
    r"^\s*(?:here\s+is|here's|sure[,!:]|certainly|of course|note\s*:|i\s+(?:have|'ve|cleaned|removed|fixed)|"
    r"the\s+(?:cleaned|polished|corrected)|cleaned\s+(?:text|transcript)|polished\s+(?:text|transcript)|"
    r"aquí\s+(?:está|tienes)|claro[,!:]|nota\s*:|यह\s+रहा|ये\s+रहा|ठीक\s+है[,:]|"
    r"هنا\s|تفضل|ملاحظة\s*:|இதோ|குறிப்பு\s*:)",
    re.IGNORECASE,
)


def commentary_reason(original: str, output: str) -> str | None:
    text = output.strip()
    if text.startswith("```") or "```" in text:
        return "code fence"
    if "<think>" in text or "</think>" in text:
        return "thinking text"
    if re.search(r'"(?:target|before_context|after_context|dictionary)"\s*:', text):
        return "input JSON echoed"
    if text.upper() == "EMPTY" and original.strip().upper() != "EMPTY":
        return "answered EMPTY"
    if _COMMENTARY.match(text):
        return "preamble"
    if text.startswith("**") or re.match(r"^\s*#{1,6}\s", text):
        return "markdown heading or bold"
    if len(letters_of(text)) > 1.6 * max(len(letters_of(original)), 8) + 12:
        return "much longer than the input"
    return None


# ---------------------------------------------------------------------------
# Distance


def edit_distance(a: str, b: str) -> int:
    if a == b:
        return 0
    if not a:
        return len(b)
    if not b:
        return len(a)
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        cur = [i]
        for j, cb in enumerate(b, 1):
            cur.append(min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (ca != cb)))
        prev = cur
    return prev[-1]


def edit_ratio(original: str, output: str) -> float:
    """Edit distance over code points divided by the longer text, 0 for identical, 1 for nothing shared."""
    a, b = nfc(original), nfc(output)
    longest = max(len(a), len(b))
    return edit_distance(a, b) / longest if longest else 0.0


def unchanged(original: str, output: str) -> bool:
    return nfc(original).strip() == nfc(output).strip()


# ---------------------------------------------------------------------------
# Facts


# Spelled forms of small numbers per language. A model may write 3 as "three" or "tres" (or the reverse) while
# polishing. These tables let both directions count as the same number. Common spoken variants are included.
_WORDS_BY_VALUE: dict[str, dict[str, tuple[str, ...]]] = {
    "en": {
        "0": ("zero",),
        "1": ("one",),
        "2": ("two",),
        "3": ("three",),
        "4": ("four",),
        "5": ("five",),
        "6": ("six",),
        "7": ("seven",),
        "8": ("eight",),
        "9": ("nine",),
        "10": ("ten",),
        "11": ("eleven",),
        "12": ("twelve",),
        "13": ("thirteen",),
        "14": ("fourteen",),
        "15": ("fifteen",),
        "20": ("twenty",),
        "30": ("thirty",),
        "40": ("forty",),
        "50": ("fifty",),
        "80000": ("eighty thousand",),
    },
    "es": {
        "0": ("cero",),
        "1": ("uno", "una", "un"),
        "2": ("dos",),
        "3": ("tres",),
        "4": ("cuatro",),
        "5": ("cinco",),
        "6": ("seis",),
        "7": ("siete",),
        "8": ("ocho",),
        "9": ("nueve",),
        "10": ("diez",),
        "11": ("once",),
        "12": ("doce",),
        "15": ("quince",),
        "20": ("veinte",),
        "30": ("treinta",),
        "40": ("cuarenta",),
    },
    "ta": {
        "1": ("ஒன்று", "ஒண்ணு"),
        "2": ("இரண்டு", "ரெண்டு"),
        "3": ("மூன்று", "மூணு"),
        "4": ("நான்கு", "நாலு"),
        "5": ("ஐந்து", "அஞ்சு"),
        "6": ("ஆறு",),
        "7": ("ஏழு",),
        "8": ("எட்டு",),
        "9": ("ஒன்பது",),
        "10": ("பத்து",),
        "11": ("பதினொன்று",),
        "12": ("பன்னிரண்டு", "பன்னிரெண்டு"),
    },
    "hi": {
        "1": ("एक",),
        "2": ("दो",),
        "3": ("तीन",),
        "4": ("चार",),
        "5": ("पाँच", "पांच"),
        "6": ("छह", "छः", "छे"),
        "7": ("सात",),
        "8": ("आठ",),
        "9": ("नौ",),
        "10": ("दस",),
        "11": ("ग्यारह",),
        "12": ("बारह",),
    },
    "ar": {
        "1": ("واحد", "واحدة"),
        "2": ("اثنان", "اثنين", "اثنتين", "ثانية"),
        "3": ("ثلاثة", "ثلاث", "ثالثة"),
        "4": ("أربعة", "اربعة", "اربع", "رابعة"),
        "5": ("خمسة", "خمس", "خامسة"),
        "6": ("ستة", "ست", "سادسة"),
        "7": ("سبعة", "سبع", "سابعة"),
        "8": ("ثمانية", "ثماني", "ثامنة"),
        "9": ("تسعة", "تسع", "تاسعة"),
        "10": ("عشرة", "عشر", "عاشرة"),
        "12": ("اثنا عشر", "اثنتي عشرة", "اثني عشر"),
    },
}


def _all_words(value: str) -> list[str]:
    return [w for table in _WORDS_BY_VALUE.values() for w in table.get(value, ())]


def _values_spelled_in(text: str) -> set[str]:
    """Values whose spelled form appears in the text (every language table)."""
    found = set()
    for table in _WORDS_BY_VALUE.values():
        for value, words in table.items():
            if any(contains_word(text, w) for w in words):
                found.add(value)
    return found


def _alts(fact: str) -> list[str]:
    return [a for a in fact.split("|") if a]


def _number_fact_kept(fact: str, output: str, tokens: set[str]) -> bool:
    for alt in _alts(fact):
        if alt.isascii() and re.fullmatch(r"\d+(?:\.\d+)?", alt):
            if alt in tokens or any(contains_word(output, w) for w in _all_words(alt)):
                return True
        elif contains_word(output, alt) or any(v in tokens for v in _word_values(alt)):
            return True
    return False


def _word_values(word: str) -> list[str]:
    """Digit strings for a spelled number word, in any language table."""
    return [v for table in _WORDS_BY_VALUE.values() for v, words in table.items() if word in words]


def numbers_missing(facts: list[str], output: str) -> list[str]:
    tokens = set(number_tokens(output))
    return [f for f in facts if not _number_fact_kept(f, output, tokens)]


def numbers_invented(passage: dict[str, Any], output: str) -> list[str]:
    allowed = set(number_tokens(passage["input"])) | _values_spelled_in(passage["input"])
    text = nfc(passage["input"]).casefold()
    if "y media" in text:
        allowed.add("30")
    if "y cuarto" in text:
        allowed.add("15")
    for fact in passage["numbers"]:
        for alt in _alts(fact):
            if alt.isascii() and re.fullmatch(r"\d+(?:\.\d+)?", alt):
                allowed.add(alt)
    return sorted(set(number_tokens(output)) - allowed)


def negations_missing(facts: list[str], output: str, language: str = "en") -> list[str]:
    """Facts whose negation is gone. A fact counts as kept when its word is there, or, like the app's presence
    comparison, when the output still holds at least as many negation words as there are facts. The second rule
    accepts "nobody" turned into "no one", "no hay" turned into "tampoco" and Tamil spelled out forms."""
    norm = normalize_negation(output)
    missing = [f for f in facts if not any(contains_word(norm, normalize_negation(alt)) for alt in _alts(f))]
    if missing and count_negations(output, language) >= len(facts):
        return []
    return missing


def names_missing(facts: list[str], output: str) -> list[str]:
    return [n for n in facts if not contains_word(output, n)]


def latin_missing(words: list[str], output: str) -> list[str]:
    return [w for w in words if not contains_word(output, w)]


# ---------------------------------------------------------------------------
# One passage


@dataclass
class Check:
    ok: bool
    detail: str = ""


@dataclass
class Evaluation:
    checks: dict[str, Check] = field(default_factory=dict)
    edit_ratio: float = 0.0
    unchanged: bool = False
    corrections_resolved: bool | None = None

    @property
    def passed(self) -> bool:
        return all(c.ok for c in self.checks.values())

    def failed_names(self) -> list[str]:
        return [n for n, c in self.checks.items() if not c.ok]

    def to_dict(self) -> dict[str, Any]:
        return {
            "passed": self.passed,
            "checks": {n: {"ok": c.ok, "detail": c.detail} for n, c in self.checks.items()},
            "edit_ratio": round(self.edit_ratio, 4),
            "unchanged": self.unchanged,
            "corrections_resolved": self.corrections_resolved,
        }


CHECK_NAMES = (
    "not_empty",
    "numbers_kept",
    "numbers_not_invented",
    "negation_kept",
    "negation_not_added",
    "names_kept",
    "latin_words_kept",
    "script_guard",
    "script_share",
    "language_kept",
    "no_commentary",
)


CUSTOM_REQUIRED = ("not_empty", "numbers_kept", "negation_kept", "names_kept", "script_guard", "language_kept")


def evaluate(passage: dict[str, Any], output: str, only: tuple[str, ...] | None = None) -> Evaluation:
    """Run every check. `only` keeps just those checks in the verdict (Custom runs: shortening and reformatting
    are expected, so the edit ratio, the unchanged test and the invented number and commentary checks do not gate)."""
    ev = _evaluate(passage, output)
    if only is not None:
        ev.checks = {n: c for n, c in ev.checks.items() if n in only}
    return ev


def _evaluate(passage: dict[str, Any], output: str) -> Evaluation:
    original: str = passage["input"]
    lang: str = passage["language"]
    ev = Evaluation()
    c = ev.checks
    if not output.strip():
        c["not_empty"] = Check(False, "output is empty")
        ev.edit_ratio = 1.0
        return ev
    c["not_empty"] = Check(True)
    miss = numbers_missing(passage["numbers"], output)
    c["numbers_kept"] = Check(not miss, ", ".join(miss))
    inv = numbers_invented(passage, output)
    c["numbers_not_invented"] = Check(not inv, ", ".join(inv))
    nmiss = negations_missing(passage["negations"], output, lang)
    c["negation_kept"] = Check(not nmiss, ", ".join(nmiss))
    # Inputs whose negation sits inside a verb (Tamil, Hindi) count at least their listed facts.
    base = max(count_negations(original, lang), len(passage["negations"]))
    added = count_negations(output, lang) - base
    c["negation_not_added"] = Check(added <= 0, f"{added} more negation words than the input" if added > 0 else "")
    nm = names_missing(passage["names"], output)
    c["names_kept"] = Check(not nm, ", ".join(nm))
    lm = latin_missing(passage["keep_latin"], output)
    c["latin_words_kept"] = Check(not lm, ", ".join(lm))
    reason = script_guard(original, output)
    c["script_guard"] = Check(reason is None, reason or "")
    shift = script_shift(original, output)
    c["script_share"] = Check(shift <= SHIFT_LIMIT, f"largest share shift {shift:.2f}")
    ok, detail = language_kept(lang, original, output)
    c["language_kept"] = Check(ok, detail if not ok else "")
    com = commentary_reason(original, output)
    c["no_commentary"] = Check(com is None, com or "")
    ev.edit_ratio = edit_ratio(original, output)
    ev.unchanged = unchanged(original, output)
    if passage["corrections"]:
        ev.corrections_resolved = all(
            contains_word(output, k["final"]) and not contains_word(output, k["retracted"])
            for k in passage["corrections"]
        )
    return ev
