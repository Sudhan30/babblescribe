"""Tests for scripts/check_model_defaults.py. No test touches the network: every answer is a fixture, and the redirect, size, time and JSON
guards run through a fake HTTPS handler. Run: python3 -I -m unittest discover -s scripts/tests"""
import datetime
import email.message
import http.client
import io
import itertools
import json
import socket
import sys
import threading
import time
import unittest
import urllib.request
import urllib.response
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import check_model_defaults as check  # noqa: E402

TODAY = datetime.date(2026, 12, 10)
ASSET = check.ASSET.read_text(encoding="utf-8")
TABLE = check.TABLE.read_text(encoding="utf-8")
PRICES = json.dumps({"version": "2026-12-09"})
CONNECTIONS = check.CONNECTIONS.read_text(encoding="utf-8")
SPEECH_URL, TEXT_URL = check.OPENROUTER_URLS["speech"], check.OPENROUTER_URLS["text"]

# A small stand in for Connections.kt: a literal default, a default through a constant, a note that names a model, and a preset with no default.
FIXTURE_CONNECTIONS = '''
val CONNECTION_PRESETS = listOf(
    ConnectionPreset("OpenRouter", ConnectionKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1", "openai/whisper-large-v3", "meta-llama/llama-3.3-70b-instruct", "Use a key."),
    ConnectionPreset("Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", "whisper-large-v3", "openai/gpt-oss-120b", "Fast."),
    ConnectionPreset("OpenAI", ConnectionKind.OPENAI_COMPATIBLE, "https://api.openai.com/v1", "gpt-transcribe", "gpt-4o-mini", "whisper-1 works until 2027-02-26."),
    ConnectionPreset("Deepgram", ConnectionKind.DEEPGRAM, DeepgramSpeechEngine.DEFAULT_URL, speechModel = DeepgramSpeechEngine.DEFAULT_MODEL, note = "Fast."),
    ConnectionPreset("Anthropic / Claude", ConnectionKind.ANTHROPIC, "https://api.anthropic.com/v1", note = "Pick a model."),
)
'''
KOTLIN = {"DeepgramSpeechEngine": 'object X { const val DEFAULT_MODEL = "nova-3" }'}


def kotlin(name):
    return KOTLIN.get(name)


def models(*ids, **extra):
    return {"data": [dict({"id": i}, **extra.get(i, {})) for i in ids]}


GOOD_SPEECH = models("openai/whisper-large-v3", "openai/whisper-large-v3-turbo")
GOOD_TEXT = models("meta-llama/llama-3.3-70b-instruct", "openai/gpt-oss-120b")
GOOD_DEEPGRAM = {"stt": [{"name": "general", "canonical_name": "nova-2-general"}, {"name": "general", "canonical_name": "nova-3-general"}]}


def answers(speech=GOOD_SPEECH, text=GOOD_TEXT, deepgram=GOOD_DEEPGRAM):
    table = {SPEECH_URL: speech, TEXT_URL: text, check.DEEPGRAM_URL: deepgram}

    def fetch(url):
        value = table[url]
        if isinstance(value, Exception):
            raise value
        return value
    return fetch


def run(fetch=None, asset=ASSET, table=TABLE, prices=PRICES, connections=FIXTURE_CONNECTIONS, read=kotlin, today=TODAY):
    lines = []
    status = check.run(asset, table, prices, connections, read, fetch or answers(), today, lines.append)
    return status, lines


def table_with(*rows):
    return json.dumps({"rows": [{"preset": p, "model": m, "shutdown": d, "source": "https://example.test/page"} for p, m, d in rows]})


class Fake(urllib.request.BaseHandler):
    """Stands in for HTTPS. [answers] maps an address to (status, headers, body). It runs before the real handler (a lower handler_order)."""

    handler_order = 100

    def __init__(self, answers):
        self.answers, self.seen = answers, []

    def https_open(self, req):
        self.seen.append(req.full_url)
        status, headers, body = self.answers[req.full_url]
        message = email.message.Message()
        for key, value in headers.items():
            message[key] = value
        response = urllib.response.addinfourl(body if hasattr(body, "read") else io.BytesIO(body), message, req.full_url, status)
        response.msg = "::error::boom"  # a hostile status line must never be printed
        return response


class Raising(urllib.request.BaseHandler):
    """Stands in for HTTPS and fails the way the http library does when the other side sends a bad status line."""

    handler_order = 100

    def __init__(self, error):
        self.error = error

    def https_open(self, req):
        raise self.error


class Trickle(urllib.request.BaseHandler):
    """Stands in for HTTPS with a real socket and the real http.client reader. The other side sends one piece every [gap] seconds, each one
    inside the per read socket timeout. With [headers] False it declares [count] bytes and trickles the body. With [headers] True it trickles
    [count] header lines and only then sends a short body, so https_open (the connect and header phase) is what takes the time."""

    handler_order = 100

    def __init__(self, count, gap, headers=False):
        self.count, self.gap, self.headers = count, gap, headers
        self.stop = threading.Event()

    def https_open(self, req):
        mine, theirs = socket.socketpair()

        def serve():
            try:
                if self.headers:
                    theirs.sendall(b"HTTP/1.1 200 OK\r\n")
                    for n in range(self.count):
                        if self.stop.wait(self.gap):
                            return
                        theirs.sendall(f"X-Line-{n}: x\r\n".encode())
                    theirs.sendall(b"Content-Length: 2\r\n\r\n{}")
                else:
                    theirs.sendall(f"HTTP/1.1 200 OK\r\nContent-Length: {self.count}\r\n\r\n".encode())
                    for _ in range(self.count):
                        if self.stop.wait(self.gap):
                            return
                        theirs.sendall(b" ")
            except OSError:
                pass
            finally:
                theirs.close()
        server = threading.Thread(target=serve, daemon=True)
        server.start()
        mine.settimeout(check.SOCKET_SECONDS)
        try:
            response = http.client.HTTPResponse(mine, method="GET")
            response.begin()
        except BaseException:
            mine.close()
            raise
        mine.close()  # the response keeps its own reference through makefile
        response.url, response.msg = req.full_url, response.reason
        return response


class Unread(io.BytesIO):
    """A body that counts every read of it."""

    reads = 0

    def read(self, *args):
        type(self).reads += 1
        return super().read(*args)

    def read1(self, *args):
        type(self).reads += 1
        return super().read1(*args)


def fetch_with(url, answers_by_url):
    fake = Fake(answers_by_url)
    return fake, check.fetch_json(url, (fake,))


class AssetAndTableTest(unittest.TestCase):
    def test_the_real_files_pass_with_good_answers(self):
        status, lines = run(connections=CONNECTIONS, read=check.read_kotlin)
        self.assertEqual(0, status, "\n".join(lines))
        self.assertIn("2 of 8 cloud services", lines[0])
        self.assertIn("2 of 8 cloud services", lines[-1])

    def test_each_first_entry_is_a_default_named_in_connections_kt(self):
        lists = check.read_asset(ASSET)
        self.assertEqual(4, len(lists))
        for (preset, task), ids in lists.items():
            self.assertIn(ids[0], check.default_ids(CONNECTIONS, preset, check.read_kotlin), f"{preset} {task}")

    def test_the_retirement_table_is_well_formed_and_sourced(self):
        rows = json.loads(TABLE)["rows"]
        self.assertEqual(len(rows), len(check.read_table(TABLE)))
        for row in rows:
            self.assertTrue(row["source"].startswith("https://"), row)
            self.assertIsNotNone(check.parse_date(row["checked"]), row)
            self.assertIsNotNone(check.preset_block(CONNECTIONS, row["preset"]), row)

    def test_the_openai_rows_match_the_note_in_connections_kt(self):
        note = check.preset_block(CONNECTIONS, "OpenAI")
        self.assertIn("2027-02-26", note)
        for model in ("whisper-1", "gpt-4o-transcribe"):
            self.assertIn((("OpenAI", model, datetime.date(2027, 2, 26))), check.read_table(TABLE))

    def test_a_malformed_asset_fails(self):
        good = json.loads(ASSET)

        def edit(change):
            data = json.loads(json.dumps(good))
            change(data["lists"])
            return json.dumps(data)
        cases = {
            "an id repeated": lambda lists: lists[0]["models"].append(lists[0]["models"][0]),
            "a free tier id": lambda lists: lists[0]["models"].append("x/y:free"),
            "an id that starts a command": lambda lists: lists[0]["models"].append("::error::x"),
            "an empty list": lambda lists: lists[0]["models"].clear(),
            "a fifth list": lambda lists: lists.append({"preset": "Other", "task": "text", "models": ["a"]}),
            "a missing list": lambda lists: lists.pop(),
            "a list twice": lambda lists: lists.append(dict(lists[0])),
            "a space in an id": lambda lists: lists[0]["models"].append("a b"),
        }
        for name, change in cases.items():
            status, lines = run(asset=edit(change))
            self.assertEqual(1, status, name)
            self.assertTrue(any(l.startswith("FAIL") and "malformed" in l for l in lines), name)
        self.assertEqual(1, run(asset="nope")[0])

    def test_a_malformed_table_fails_and_the_rest_still_runs(self):
        status, lines = run(table='{"rows":[{"preset":"Groq","model":"m","shutdown":"soon","source":"https://x"}]}')
        self.assertEqual(1, status)
        self.assertTrue(any("model-retirements.json is malformed" in l for l in lines))
        self.assertTrue(any("OpenRouter speech" in l and l.startswith("ok") for l in lines))
        self.assertEqual(1, run(table=table_with(("Groq", "m", "2027-01-01")).replace("https://example.test/page", "http://x"))[0])


class OpenRouterListTest(unittest.TestCase):
    def test_every_entry_present_is_ok(self):
        status, lines = run()
        self.assertEqual(0, status)
        self.assertEqual(4, sum(l.startswith("ok") and "OpenRouter" in l for l in lines))

    def test_each_missing_entry_fails_and_names_that_entry_from_the_asset(self):
        lists = check.read_asset(ASSET)
        for task, good in (("speech", GOOD_SPEECH), ("text", GOOD_TEXT)):
            for gone in lists[("OpenRouter", task)]:
                kept = models(*[m["id"] for m in good["data"] if m["id"] != gone])
                status, lines = run(answers(**{task: kept}))
                self.assertEqual(1, status, gone)
                self.assertTrue(any(l.startswith("FAIL") and gone in l and "not in the public list" in l for l in lines), gone)

    def test_a_first_entry_that_expires_within_30_days_fails(self):
        for date, ok in (("2026-12-20", False), ("2027-01-09", False), ("2027-01-10", True), ("2026-12-09", False), ("2027-03-01", True)):
            speech = models("openai/whisper-large-v3", "openai/whisper-large-v3-turbo", **{"openai/whisper-large-v3": {"expiration_date": date}})
            status, lines = run(answers(speech=speech))
            self.assertEqual(0 if ok else 1, status, date)

    def test_an_expiry_in_10_days_names_the_days_and_an_expired_one_says_so(self):
        speech = models("openai/whisper-large-v3", "openai/whisper-large-v3-turbo", **{"openai/whisper-large-v3": {"expiration_date": "2026-12-20"}})
        self.assertTrue(any("expires in 10 days" in l and l.startswith("FAIL") for l in run(answers(speech=speech))[1]))
        speech = models("openai/whisper-large-v3", "openai/whisper-large-v3-turbo", **{"openai/whisper-large-v3": {"expiration_date": "2026-11-01"}})
        self.assertTrue(any("has expired" in l and l.startswith("FAIL") for l in run(answers(speech=speech))[1]))

    def test_a_second_entry_that_expires_soon_is_only_a_warning(self):
        speech = models("openai/whisper-large-v3", "openai/whisper-large-v3-turbo", **{"openai/whisper-large-v3-turbo": {"expiration_date": "2026-12-20"}})
        status, lines = run(answers(speech=speech))
        self.assertEqual(0, status)
        self.assertTrue(any(l.startswith("warn") and "expires in 10 days" in l for l in lines))

    def test_a_date_this_check_cannot_read_is_a_warning_and_a_null_date_is_fine(self):
        speech = models("openai/whisper-large-v3", "openai/whisper-large-v3-turbo", **{"openai/whisper-large-v3": {"expiration_date": "next week"}})
        status, lines = run(answers(speech=speech))
        self.assertEqual(0, status)
        self.assertTrue(any(l.startswith("warn") and "cannot read" in l for l in lines))
        null = models("openai/whisper-large-v3", "openai/whisper-large-v3-turbo", **{"openai/whisper-large-v3": {"expiration_date": None}})
        self.assertEqual(0, run(answers(speech=null))[0])

    def test_a_bad_shape_or_a_failed_download_fails(self):
        self.assertEqual(1, run(answers(speech={"data": "none"}))[0])
        self.assertEqual(1, run(answers(speech={}))[0])
        self.assertEqual(1, run(answers(text=models(7, None, "x")))[0])
        status, lines = run(answers(speech=check.FetchError("answer over the size limit")))
        self.assertEqual(1, status)
        self.assertTrue(any("OpenRouter speech list could not be read: answer over the size limit" in l for l in lines))


class DeepgramListTest(unittest.TestCase):
    def test_a_nova_3_name_is_required(self):
        self.assertEqual(0, run()[0])
        without = {"stt": [{"canonical_name": "nova-2-general"}, {"canonical_name": "nova-30-general"}, {"canonical_name": "enhanced"}]}
        status, lines = run(answers(deepgram=without))
        self.assertEqual(1, status)
        self.assertTrue(any(l.startswith("FAIL") and "no nova-3 name is listed" in l for l in lines))
        self.assertEqual(0, run(answers(deepgram={"stt": [{"canonical_name": "nova-3"}]}))[0])

    def test_a_bad_shape_fails(self):
        for bad in ({}, {"stt": "x"}, {"stt": [1, None, {"canonical_name": 3}]}):
            self.assertEqual(1, run(answers(deepgram=bad))[0], bad)

    def test_a_missing_default_in_connections_fails(self):
        self.assertEqual(1, run(connections=FIXTURE_CONNECTIONS.replace("DeepgramSpeechEngine.DEFAULT_MODEL", '""'))[0])
        self.assertEqual(1, run(read=lambda name: None)[0])


class RetirementTableTest(unittest.TestCase):
    def hit(self, preset, model, date):
        return run(table=table_with((preset, model, date)))

    def test_a_default_that_shuts_down_within_30_days_fails(self):
        for preset, model in (("Groq", "openai/gpt-oss-120b"), ("Groq", "whisper-large-v3"), ("OpenRouter", "meta-llama/llama-3.3-70b-instruct"),
                              ("OpenAI", "gpt-4o-mini"), ("Deepgram", "nova-3")):
            status, lines = self.hit(preset, model, "2026-12-20")
            self.assertEqual(1, status, model)
            self.assertTrue(any(l.startswith("FAIL") and f"the default {model} shuts down on 2026-12-20" in l for l in lines), model)

    def test_a_default_whose_shutdown_date_has_passed_fails(self):
        for preset, model, date in (("Groq", "openai/gpt-oss-120b", "2026-08-16"), ("Groq", "whisper-large-v3", "2026-12-09"),
                                    ("Deepgram", "nova-3", "2025-01-01")):
            status, lines = self.hit(preset, model, date)
            self.assertEqual(1, status, model)
            self.assertTrue(any(l.startswith("FAIL") and f"the default {model} shuts down on {date}" in l for l in lines), model)

    def test_a_date_beyond_30_days_or_a_model_that_is_no_default_is_quiet(self):
        self.assertEqual(0, self.hit("Groq", "openai/gpt-oss-120b", "2027-01-10")[0])
        self.assertEqual(0, self.hit("Groq", "llama-3.3-70b-versatile", "2026-08-16")[0])
        self.assertEqual(0, self.hit("OpenAI", "whisper-1", "2026-12-20")[0])      # a note names it, it is not a default
        self.assertEqual(0, self.hit("Groq", "nova-3", "2026-12-20")[0])           # a default of another preset
        self.assertEqual(0, run(table=table_with())[0])

    def test_a_second_choice_that_shuts_down_soon_is_a_warning(self):
        status, lines = self.hit("Groq", "openai/gpt-oss-20b", "2026-12-20")
        self.assertEqual(0, status)
        self.assertTrue(any(l.startswith("warn") and "second choice openai/gpt-oss-20b" in l for l in lines))

    def test_the_real_table_names_no_current_default(self):
        status, lines = run(connections=CONNECTIONS, read=check.read_kotlin, today=datetime.date(2026, 12, 10))
        self.assertEqual(0, status, "\n".join(lines))
        # On a date inside the OpenAI window the row would catch a default if one were set to it; today none is.
        status, _ = run(connections=CONNECTIONS, read=check.read_kotlin, today=datetime.date(2027, 2, 1))
        self.assertEqual(0, status)


class PriceAgeTest(unittest.TestCase):
    def test_a_table_older_than_120_days_warns(self):
        for version, warns in (("2026-12-09", False), ("2026-08-12", False), ("2026-08-11", True), ("2025-01-01", True)):
            status, lines = run(prices=json.dumps({"version": version}))
            self.assertEqual(0, status, version)
            self.assertEqual(warns, any(l.startswith("warn") and "usage-prices.json" in l for l in lines), version)

    def test_an_unreadable_version_warns(self):
        for text in ("{}", "nope", json.dumps({"version": "last week"})):
            self.assertTrue(any(l.startswith("warn") and "usage-prices.json" in l for l in run(prices=text)[1]), text)


class FetchGuardsTest(unittest.TestCase):
    URL = "https://api.example.test/models"
    OTHER = "https://evil.example.test/models"
    BODY = json.dumps({"data": []}).encode()

    def test_a_plain_answer_is_read_as_json(self):
        fake, value = fetch_with(self.URL, {self.URL: (200, {"Content-Type": "application/json"}, self.BODY)})
        self.assertEqual({"data": []}, value)
        self.assertEqual([self.URL], fake.seen)

    def test_only_https_is_asked(self):
        for url in ("http://api.example.test/models", "file:///etc/passwd", "ftp://x/y"):
            with self.assertRaises(check.FetchError) as caught:
                check.fetch_json(url, (Fake({}),))
            self.assertIn("not https", caught.exception.reason)

    def test_every_redirect_is_refused_never_followed_and_its_body_never_read(self):
        targets = (self.URL + "/v2", "/v2/models", self.OTHER, "http://api.example.test/models", "https://api.example.test:8443/models",
                   "https://api.example.test.evil.test/models")
        for code in (301, 302, 303, 307, 308):
            for target in targets:
                Unread.reads = 0
                with mock.patch.object(check, "MAX_BYTES", 100):
                    fake = Fake({self.URL: (code, {"Location": target}, Unread(b"x" * 5000)), target: (200, {}, self.BODY)})
                    with self.assertRaises(check.FetchError, msg=f"{code} {target}") as caught:
                        check.fetch_json(self.URL, (fake,))
                self.assertEqual("redirect refused", caught.exception.reason, f"{code} {target}")
                self.assertEqual([self.URL], fake.seen, f"{code} {target}: the target must never be asked")
                self.assertEqual(0, Unread.reads, f"{code} {target}: the body of a redirect must not be read")

    def test_an_answer_over_the_size_limit_is_refused(self):
        with mock.patch.object(check, "MAX_BYTES", 100):
            exactly = b'{"k":"' + b"x" * (100 - 8) + b'"}'
            self.assertEqual(100, len(exactly))
            self.assertEqual({"k": "x" * 92}, fetch_with(self.URL, {self.URL: (200, {}, exactly)})[1])
            for body, headers in ((exactly + b" ", {}), (b'{"k":"' + b"x" * 5000 + b'"}', {}), (self.BODY, {"Content-Length": "101"})):
                with self.assertRaises(check.FetchError) as caught:
                    fetch_with(self.URL, {self.URL: (200, headers, body)})
                self.assertIn("size limit", caught.exception.reason)

    def trickled(self, handler, seconds):
        """Fetch through [handler] with the whole fetch limit at [seconds]. Returns the error and the time it took."""
        self.addCleanup(handler.stop.set)
        started = time.monotonic()
        with mock.patch.object(check, "TOTAL_SECONDS", seconds):
            with self.assertRaises(check.FetchError) as caught:
                check.fetch_json(self.URL, (handler,))
        return caught.exception, time.monotonic() - started

    def test_a_trickled_body_reaches_the_time_limit_while_it_is_still_arriving(self):
        # 40 bytes, one every 0.25 s, would take 10 s. With the limit at 1 s the error must come at about 1 s, not after the last byte.
        error, took = self.trickled(Trickle(40, 0.25), 1)
        self.assertEqual("answer over the time limit", error.reason)
        self.assertLess(took, 4)

    def test_trickled_headers_reach_the_time_limit_before_the_body_starts(self):
        # 40 header lines, one every 0.25 s, would take 10 s before the first body byte. The limit must hold while open() is still waiting.
        error, took = self.trickled(Trickle(40, 0.25, headers=True), 1)
        self.assertEqual("answer over the time limit", error.reason)
        self.assertLess(took, 4)

    def test_headers_inside_the_limit_are_read(self):
        with mock.patch.object(check, "TOTAL_SECONDS", 20):
            self.assertEqual({}, check.fetch_json(self.URL, (Trickle(3, 0.05, headers=True),)))

    def test_the_next_fetch_goes_on_after_a_fetch_over_the_time_limit(self):
        stalled = Trickle(40, 0.25, headers=True)
        self.addCleanup(stalled.stop.set)
        with mock.patch.object(check, "TOTAL_SECONDS", 1):
            with self.assertRaises(check.FetchError):
                check.fetch_json(self.URL, (stalled,))
            # The abandoned fetch is still running. A daemon thread does not hold the process open at exit, so a run by hand ends at once.
            self.assertTrue(all(t.daemon for t in threading.enumerate() if t is not threading.main_thread()))
            self.assertEqual({"data": []}, fetch_with(self.URL, {self.URL: (200, {}, self.BODY)})[1])

    def test_an_error_of_the_http_library_gives_only_a_fixed_phrase(self):
        hostile = "X\r::error::pwned\r\n"
        for error in (http.client.BadStatusLine(hostile), http.client.LineTooLong(hostile), http.client.IncompleteRead(hostile.encode()),
                      http.client.HTTPException(hostile), KeyError(hostile)):
            with self.assertRaises(check.FetchError, msg=type(error).__name__) as caught:
                check.fetch_json(self.URL, (Raising(error),))
            self.assertEqual("network error", caught.exception.reason, type(error).__name__)

    def test_an_answer_that_is_not_a_json_object_is_refused(self):
        for body in (b"<html>Not found</html>", b"", b"[1, 2]", b'"text"', b"\xff\xfe", b"{'a': 1}", b"[" * 200_000, b'{"a": NaN, "a": '):
            with self.assertRaises(check.FetchError, msg=body[:20]) as caught:
                fetch_with(self.URL, {self.URL: (200, {"Content-Type": "application/json"}, body)})
            self.assertTrue(caught.exception.reason.startswith("answer is not"), body[:20])

    def test_a_failed_status_gives_only_its_number(self):
        with self.assertRaises(check.FetchError) as caught:
            fetch_with(self.URL, {self.URL: (503, {}, b"::error::down")})
        self.assertEqual("HTTP status 503", caught.exception.reason)


class PrintRuleTest(unittest.TestCase):
    """Nothing from a downloaded list may reach the log: a line that starts with two colons is a workflow command."""

    HOSTILE = "::error::pwned"

    def hostile(self):
        speech = {"data": [
            {"id": self.HOSTILE, "name": "::error::HOSTILE_a", "expiration_date": "::error::HOSTILE_b"},
            {"id": "openai/whisper-large-v3", "name": "::error::first", "expiration_date": "::error::when"},
            {"id": "attacker-model", "name": "::error::x", "expiration_date": "2026-12-12"},
            {"id": "openai/whisper-large-v3-turbo", "name": "\n::error::HOSTILE_d", "expiration_date": "2026-12-12"},
        ]}
        text = {"data": [{"id": self.HOSTILE, "name": "::error::t"}, {"id": "attacker-model-2", "name": "::set-output name=HOSTILE_c::y"}]}
        deepgram = {"stt": [{"name": "::error::dg", "canonical_name": "::error::nova-3-evil"}, {"canonical_name": "attacker-nova"}]}
        return answers(speech=speech, text=text, deepgram=deepgram)

    def test_hostile_names_never_reach_the_output(self):
        status, lines = run(self.hostile())
        self.assertEqual(1, status)
        text = "\n".join(lines)
        for forbidden in ("::", "pwned", "attacker", "HOSTILE", "set-output"):
            self.assertNotIn(forbidden, text)
        for line in lines:
            self.assertRegex(line, r"^(ok|warn|FAIL|info)\s")
            self.assertEqual(1, len(line.splitlines()))
        self.assertTrue(any("meta-llama/llama-3.3-70b-instruct is not in the public list" in l for l in lines), "the asset id is named instead")

    def test_a_hostile_status_line_and_body_never_reach_the_output(self):
        speech_error = check.FetchError("HTTP status 500")
        status, lines = run(answers(speech=speech_error))
        self.assertEqual(1, status)
        self.assertNotIn("::", "\n".join(lines))

    def test_an_unexpected_error_in_main_prints_one_fixed_line_and_no_traceback(self):
        hostile = RuntimeError("X\r::error::pwned\r\n")
        printed = io.StringIO()
        with mock.patch.object(check, "run", side_effect=hostile), mock.patch("sys.stdout", printed):
            self.assertEqual(1, check.main())
        self.assertNotIn("::", printed.getvalue())
        self.assertNotIn("pwned", printed.getvalue())
        self.assertRegex(printed.getvalue(), r"^FAIL the check stopped on an unexpected error \(RuntimeError\)\n$")

    def test_a_bad_status_line_from_the_other_side_never_reaches_the_output(self):
        error = http.client.BadStatusLine("X\r::error::pwned\r\n")
        out = io.StringIO()
        real = urllib.request.build_opener
        with mock.patch.object(check.urllib.request, "build_opener", lambda *h: real(Raising(error))):
            with mock.patch("sys.stdout", out):
                self.assertEqual(1, check.run(ASSET, TABLE, PRICES, FIXTURE_CONNECTIONS, kotlin, today=TODAY))
        self.assertNotIn("::", out.getvalue())
        self.assertNotIn("pwned", out.getvalue())
        self.assertIn("network error", out.getvalue())

    def test_the_sink_refuses_an_unsafe_line(self):
        lines = []
        report = check.Report(lines.append)
        report.emit("ok", "fine: openai/gpt-oss-120b")
        for level, text in (("ok", "::error::x"), ("ok", "a ::b"), ("FAIL", "two\nlines"), ("FAIL", "tab\there"), ("bad", "x"), ("ok", "back\\slash"), ("ok", "%0A")):
            with self.assertRaises(RuntimeError, msg=text):
                report.emit(level, text)
        self.assertEqual(["ok   fine: openai/gpt-oss-120b"], lines)

    def test_an_id_that_comes_from_the_asset_is_all_that_is_named(self):
        gone = models("meta-llama/llama-3.3-70b-instruct", "ordinary-extra")
        status, lines = run(answers(text=gone))
        self.assertEqual(1, status)
        self.assertNotIn("ordinary-extra", "\n".join(lines))


if __name__ == "__main__":
    unittest.main()
