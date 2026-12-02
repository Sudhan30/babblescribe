#!/usr/bin/env python3
"""Check every provider key page named in Connections.kt. Run by hand before a release (it needs the network), never in CI:

    python3 -I scripts/check_key_pages.py

It reads each ConnectionPreset(...) block, takes its `keyPage = "https://..."`, and asks for the page without following redirects.
A page that answers 200 is ok. A permanent redirect (301, 308), a 404 or a 410 means the page moved and fails. A temporary redirect
(often a sign in page) and a bot block (401, 403, 429) are reported as warnings, because a person may still see the page. A preset with
no keyPage is listed as skipped. Exit status is 1 on any failure or when no preset was found. No key or account detail is ever sent.
Standard library only.
"""
import re
import sys
import urllib.error
import urllib.request
from pathlib import Path

SOURCE = Path(__file__).resolve().parent.parent / "app/src/main/kotlin/dev/sudharsana/babbleflow/Connections.kt"
HEADERS = {"User-Agent": "key-page-check"}
PRESET = re.compile(r'ConnectionPreset\("([^"]+)"')
PAGE = re.compile(r'keyPage\s*=\s*"([^"]*)"')


def presets(text):
    """Return [(title, keyPage or '')] for each ConnectionPreset( call in the source, in order."""
    starts = [(m.start(), m.group(1)) for m in PRESET.finditer(text)]
    rows = []
    for i, (start, title) in enumerate(starts):
        end = starts[i + 1][0] if i + 1 < len(starts) else len(text)
        found = PAGE.search(text[start:end])
        rows.append((title, found.group(1) if found else ""))
    return rows


def classify(status, location=""):
    """Turn an HTTP answer into ('ok' | 'warn' | 'FAIL', reason)."""
    if status == 200:
        return "ok", "200"
    if status in (301, 308):
        return "FAIL", f"moved permanently to {location or 'an unknown address'}"
    if status in (302, 303, 307):
        return "warn", f"temporary redirect to {location or 'an unknown address'} (often a sign in page)"
    if status in (404, 410):
        return "FAIL", f"{status} page not found"
    if status in (401, 403, 429):
        return "warn", f"{status} the site may block scripts; open it by hand"
    return "FAIL", f"unexpected status {status}"


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def fetch(url):
    """Return (status, Location header) without following redirects. Raises URLError or OSError when unreachable."""
    opener = urllib.request.build_opener(_NoRedirect)
    try:
        with opener.open(urllib.request.Request(url, headers=HEADERS), timeout=30) as r:
            return r.status, r.headers.get("Location", "")
    except urllib.error.HTTPError as e:
        return e.code, e.headers.get("Location", "")


def run(text, fetch_page=fetch, out=print):
    """Check every preset in [text]. Returns the exit status."""
    rows = presets(text)
    if not rows:
        out("FAIL found no ConnectionPreset entries; the source layout changed and this script needs updating")
        return 1
    bad = checked = 0
    for title, url in rows:
        if not url:
            out(f"skip {title:36} no keyPage")
            continue
        if not url.startswith("https://"):
            out(f"FAIL {title:36} {url} is not https")
            bad += 1
            continue
        checked += 1
        try:
            level, reason = classify(*fetch_page(url))
        except (urllib.error.URLError, OSError) as e:
            level, reason = "FAIL", f"could not check: {e}"
        bad += level == "FAIL"
        out(f"{level:4} {title:36} {url}  {reason}")
    out(f"{checked} key pages checked, {bad} failed")
    return 1 if bad else 0


def main():
    return run(SOURCE.read_text(encoding="utf-8"))


if __name__ == "__main__":
    sys.exit(main())
