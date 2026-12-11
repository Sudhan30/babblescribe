#!/usr/bin/env python3
"""Weekly check of the bundled model defaults (ADR 0017 section 6). Run by .github/workflows/model-freshness.yml and by hand:

    python3 -I scripts/check_model_defaults.py

It reads app/src/main/assets/model-defaults.json and:
  * fetches OpenRouter's public speech and text model lists (no key) and fails when an entry of an OpenRouter list is missing, or when the
    first entry has an expiration date within 30 days;
  * fetches Deepgram's public list (no key) and fails when no Nova 3 name is listed for the Deepgram default;
  * reads scripts/model-retirements.json, a table of upstream shutdown dates kept by hand, and fails when a preset default shuts down
    within 30 days (a second choice that does so is a warning);
  * warns when app/src/main/assets/usage-prices.json is more than 120 days old.

WHAT THIS COVERS: live checks for 2 of 8 cloud services, OpenRouter and Deepgram. Groq, OpenAI, Gemini and Together need a key to list, and
ElevenLabs and Sarvam have no list, so those six are covered only by the table. OpenRouter shows no shutdown date for some models whose
upstream date is known, so the table covers those too. scripts/check_key_pages.py is not part of this check.

THE DOWNLOADED LISTS ARE INPUT THE PROJECT DOES NOT CONTROL. This script runs as python3 -I, uses the standard library only, asks over HTTPS
only, refuses every redirect without reading its body, ends every fetch within one wall clock limit of 60 seconds (connect, handshake,
headers and body together), refuses an answer over 5 MiB, and reads an answer as JSON and as nothing else. It prints only text that comes
from this repository (model ids of the bundled asset, preset names, the table, numbers it counted itself), never a string from a downloaded
list: GitHub reads a log line that starts with two colons as a workflow command. That holds for an error too: every failure of a download
becomes one of this script's own phrases, and main() prints no traceback. It writes nothing and runs nothing it downloaded.

WHAT THIS DOES NOT DEFEND AGAINST, BY CHOICE. A server that is slow but stays inside the limits can use the whole 60 seconds of each of the
three fetches, and a list that is well formed but wrong can make a check pass or fail wrongly. The weekly job's own timeout of five minutes
is the last backstop for anything else a hostile list server could do to make a run slow. Exit status is 1 on any failure.
"""
import datetime
import json
import re
import sys
import threading
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
KOTLIN = ROOT / "app/src/main/kotlin/dev/sudharsana/babbleflow"
ASSET = ROOT / "app/src/main/assets/model-defaults.json"
PRICES = ROOT / "app/src/main/assets/usage-prices.json"
TABLE = ROOT / "scripts/model-retirements.json"
CONNECTIONS = KOTLIN / "Connections.kt"

OPENROUTER_URLS = {
    "speech": "https://openrouter.ai/api/v1/models?output_modalities=transcription",
    "text": "https://openrouter.ai/api/v1/models?output_modalities=text",
}
LIST_KEYS = {(preset, task) for preset in ("OpenRouter", "Groq") for task in ("speech", "text")}
DEEPGRAM_URL = "https://api.deepgram.com/v1/models"

MAX_BYTES = 5 * 1024 * 1024  # the OpenRouter text list is about 0.9 MB today
SOCKET_SECONDS = 20  # per read
TOTAL_SECONDS = 60  # wall clock for one whole fetch: connect, handshake, headers and body together
WARN_DAYS = 30
PRICE_DAYS = 120
HEADERS = {"User-Agent": "model-defaults-check", "Accept": "application/json"}

COVERAGE = ("live checks cover 2 of 8 cloud services (OpenRouter and Deepgram). Groq, OpenAI, Gemini and Together need a key to list, "
            "and ElevenLabs and Sarvam have no list, so those six are covered only by scripts/model-retirements.json")
ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:/-]*")
LITERAL = re.compile(r'"([A-Za-z0-9][A-Za-z0-9._:/-]*)"')
SAFE_TEXT = re.compile(r"[A-Za-z0-9 .,;:/_()+'=-]*")
LEVELS = ("ok", "warn", "FAIL", "info")


class FetchError(Exception):
    """A failed download. The reason is always one of this script's own fixed phrases, never text from the other side."""

    def __init__(self, reason):
        super().__init__(reason)
        self.reason = reason


class _RefuseRedirect(urllib.request.HTTPRedirectHandler):
    """Refuse every redirect, and close the answer without reading a byte of its body. Neither public list redirects today."""

    def _refuse(self, req, fp, code, msg, headers):
        fp.close()
        raise FetchError("redirect refused")

    http_error_301 = http_error_302 = http_error_303 = http_error_307 = http_error_308 = _refuse


def _download(url, handlers, abandoned):
    """Return the bytes of the answer at [url]. Runs in a worker thread that fetch_json abandons when the wall clock limit passes."""
    opener = urllib.request.build_opener(_RefuseRedirect(), *handlers)
    try:
        with opener.open(urllib.request.Request(url, headers=HEADERS), timeout=SOCKET_SECONDS) as r:
            declared = r.headers.get("Content-Length", "")
            if declared.isdigit() and int(declared) > MAX_BYTES:
                raise FetchError("answer over the size limit")
            chunks, total = [], 0
            while not abandoned.is_set():
                # read1 returns after one raw read of the socket, so an answer that is over the size limit stops at once and an abandoned
                # fetch stops at its next chunk.
                chunk = r.read1(65536)
                if not chunk:
                    break
                total += len(chunk)
                if total > MAX_BYTES:
                    raise FetchError("answer over the size limit")
                chunks.append(chunk)
    except urllib.error.HTTPError as e:
        e.close()
        raise FetchError(f"HTTP status {int(e.code)}") from None
    except FetchError:
        raise
    except Exception:  # an error raised by the http library can carry the other side's text: never let it reach a traceback
        raise FetchError("network error") from None
    return b"".join(chunks)


def fetch_json(url, handlers=()):
    """Return the JSON object at [url]. HTTPS only, no redirect, at most MAX_BYTES, and the whole fetch (connect, handshake, status line,
    headers and body) ends within TOTAL_SECONDS of wall clock time. Raises FetchError."""
    if urllib.parse.urlsplit(url).scheme != "https":
        raise FetchError("address is not https")
    abandoned, done = threading.Event(), {}

    def work():
        try:
            done["body"] = _download(url, handlers, abandoned)
        except FetchError as e:
            done["error"] = e
        except BaseException:  # a thread's own traceback would print the text of an error
            done["error"] = FetchError("network error")

    # A worker thread, not a signal: signal.setitimer exists only on some systems and only on the main thread, and this also runs by hand.
    # A fetch that overruns is left to finish on its own (the thread is a daemon, and every read has its own 20 second limit).
    worker = threading.Thread(target=work, daemon=True)
    worker.start()
    worker.join(TOTAL_SECONDS)
    if worker.is_alive():
        abandoned.set()
        raise FetchError("answer over the time limit")
    if "error" in done:
        raise done["error"]
    try:
        value = json.loads(done["body"].decode("utf-8"))
    except (UnicodeDecodeError, ValueError, RecursionError):
        raise FetchError("answer is not JSON") from None
    if not isinstance(value, dict):
        raise FetchError("answer is not a JSON object")
    return value


class Report:
    """Every printed line goes through here. A line carries one of four levels, only plain characters and never two colons in a row."""

    def __init__(self, out):
        self.out, self.failed, self.warned = out, 0, 0

    def emit(self, level, text):
        if level not in LEVELS or not SAFE_TEXT.fullmatch(text) or "::" in text:
            raise RuntimeError("refused to print a line with an unexpected character")
        self.failed += level == "FAIL"
        self.warned += level == "warn"
        self.out(f"{level:4} {text}")


def parse_date(value):
    try:
        return datetime.date.fromisoformat(value)
    except (TypeError, ValueError):
        return None


def read_asset(text):
    """Return {(preset, task): [ids]} from the bundled file, or None when it is malformed."""
    try:
        lists = json.loads(text)["lists"]
        found = {}
        for entry in lists:
            key, ids = (entry["preset"], entry["task"]), entry["models"]
            if key in found or key not in LIST_KEYS or not isinstance(ids, list) or not ids or len(set(ids)) != len(ids):
                return None
            if not all(isinstance(i, str) and ID.fullmatch(i) and "::" not in i and not i.endswith(":free") for i in ids):
                return None
            found[key] = ids
        return found if set(found) == LIST_KEYS else None
    except (ValueError, KeyError, TypeError, RecursionError):
        return None


def read_table(text):
    """Return [(preset, model, shutdown date)] from the retirement table, or None when it is malformed."""
    try:
        rows = []
        for row in json.loads(text)["rows"]:
            shutdown = parse_date(row["shutdown"])
            if (shutdown is None or not row["source"].startswith("https://") or not ID.fullmatch(row["model"])
                    or not SAFE_TEXT.fullmatch(row["preset"]) or not row["preset"]):
                return None
            rows.append((row["preset"], row["model"], shutdown))
        return rows
    except (ValueError, KeyError, TypeError, AttributeError, RecursionError):
        return None


def preset_block(connections, preset):
    """The source text of one ConnectionPreset(...) call, from its title to the next preset."""
    starts = [(m.start(), m.group(1)) for m in re.finditer(r'ConnectionPreset\("([^"]+)"', connections)]
    for i, (start, title) in enumerate(starts):
        if title == preset:
            return connections[start:starts[i + 1][0] if i + 1 < len(starts) else len(connections)]
    return None


def default_ids(connections, preset, read_kotlin):
    """The model ids a preset names as plain text, or through a `Engine.DEFAULT_MODEL` constant. A note has spaces, so it never matches."""
    block = preset_block(connections, preset)
    if block is None:
        return set()
    ids = set(LITERAL.findall(block))
    for owner in re.findall(r"(\w+)\.DEFAULT_MODEL", block):
        source = read_kotlin(owner)
        found = re.search(r'DEFAULT_MODEL\s*=\s*"([^"]+)"', source or "")
        if found and ID.fullmatch(found.group(1)):
            ids.add(found.group(1))
    return ids


def speech_default(connections, preset, read_kotlin):
    """The preset's `speechModel = ...` as plain text or `Engine.DEFAULT_MODEL`, or an empty string when it names none."""
    found = re.search(r'speechModel\s*=\s*(?:"([^"]+)"|(\w+)\.DEFAULT_MODEL)', preset_block(connections, preset) or "")
    if not found:
        return ""
    if found.group(1):
        return found.group(1)
    constant = re.search(r'DEFAULT_MODEL\s*=\s*"([^"]+)"', read_kotlin(found.group(2)) or "")
    return constant.group(1) if constant and ID.fullmatch(constant.group(1)) else ""


def days_until(value, today):
    """Days until an ISO date at the start of [value]; None when there is no date; False when there is one this check cannot read."""
    if value is None or value == "":
        return None
    date = parse_date(value[:10]) if isinstance(value, str) else None
    return False if date is None else (date - today).days


def check_openrouter(report, lists, fetch, today):
    for task, url in OPENROUTER_URLS.items():
        ids = lists[("OpenRouter", task)]
        try:
            data = fetch(url).get("data")
        except FetchError as e:
            report.emit("FAIL", f"OpenRouter {task} list could not be read: {e.reason}")
            continue
        if not isinstance(data, list):
            report.emit("FAIL", f"OpenRouter {task} list has no data array")
            continue
        listed = {item["id"]: item.get("expiration_date") for item in data if isinstance(item, dict) and isinstance(item.get("id"), str)}
        for position, model in enumerate(ids):
            if model not in listed:
                report.emit("FAIL", f"OpenRouter {task}: {model} is not in the public list")
                continue
            days = days_until(listed[model], today)
            if days is False:
                report.emit("warn", f"OpenRouter {task}: {model} has an expiration date this check cannot read")
            elif days is not None and days <= WARN_DAYS:
                state = "has expired" if days < 0 else f"expires in {days} days"
                report.emit("FAIL" if position == 0 else "warn", f"OpenRouter {task}: {'the default ' if position == 0 else ''}{model} {state}")
            else:
                report.emit("ok", f"OpenRouter {task}: {model} is listed")


def check_deepgram(report, default, fetch):
    if not default:
        report.emit("FAIL", "Deepgram default model not found in Connections.kt")
        return
    try:
        stt = fetch(DEEPGRAM_URL).get("stt")
    except FetchError as e:
        report.emit("FAIL", f"Deepgram list could not be read: {e.reason}")
        return
    names = [m.get("canonical_name") for m in stt if isinstance(m, dict)] if isinstance(stt, list) else []
    if any(isinstance(n, str) and (n == default or n.startswith(default + "-")) for n in names):
        report.emit("ok", f"Deepgram: a {default} name is listed")
    else:
        report.emit("FAIL", f"Deepgram: no {default} name is listed")


def check_retirements(report, rows, lists, connections, read_kotlin, today):
    soon = 0
    for preset, model, shutdown in rows:
        days = (shutdown - today).days
        if days > WARN_DAYS:
            continue
        soon += 1
        task_hits = [(task, ids.index(model)) for (name, task), ids in lists.items() if name == preset and model in ids]
        is_default = any(position == 0 for _, position in task_hits) or model in default_ids(connections, preset, read_kotlin)
        if is_default:
            report.emit("FAIL", f"{preset}: the default {model} shuts down on {shutdown.isoformat()}")
        elif task_hits:
            report.emit("warn", f"{preset}: the second choice {model} shuts down on {shutdown.isoformat()}")
    report.emit("info", f"retirement table: {len(rows)} rows, {soon} past or within {WARN_DAYS} days")


def run(asset, table, prices, connections, read_kotlin, fetch=fetch_json, today=None, out=print):
    """Check the repository's defaults. Every argument is text or a function, so a test can pass fixtures. Returns the exit status."""
    today = today or datetime.date.today()
    report = Report(out)
    report.emit("info", COVERAGE)
    lists = read_asset(asset)
    if lists is None:
        report.emit("FAIL", "model-defaults.json is malformed")
        return 1
    rows = read_table(table)
    if rows is None:
        report.emit("FAIL", "model-retirements.json is malformed")
    check_openrouter(report, lists, fetch, today)
    check_deepgram(report, speech_default(connections, "Deepgram", read_kotlin), fetch)
    if rows is not None:
        check_retirements(report, rows, lists, connections, read_kotlin, today)
    try:
        version = parse_date(json.loads(prices)["version"])
    except (ValueError, KeyError, TypeError, RecursionError):
        version = None
    if version is None:
        report.emit("warn", "usage-prices.json has no readable version date")
    elif (today - version).days > PRICE_DAYS:
        report.emit("warn", f"usage-prices.json is {(today - version).days} days old; check the prices again")
    report.emit("info", f"{report.failed} failed, {report.warned} warnings. {COVERAGE}")
    return 1 if report.failed else 0


def read_kotlin(name):
    path = KOTLIN / f"{name}.kt"
    return path.read_text(encoding="utf-8") if re.fullmatch(r"\w+", name) and path.is_file() else None


def main():
    read = lambda p: p.read_text(encoding="utf-8")  # noqa: E731
    try:
        return run(read(ASSET), read(TABLE), read(PRICES), read(CONNECTIONS), read_kotlin)
    except Exception as e:  # no traceback: a traceback prints the text of an error, and that text may come from a download
        print(f"FAIL the check stopped on an unexpected error ({type(e).__name__ if ID.fullmatch(type(e).__name__) else 'unknown'})")
        return 1


if __name__ == "__main__":
    sys.exit(main())
