#!/usr/bin/env python3
"""Render PRIVACY.md to the standalone page docs/privacy.html.

PRIVACY.md is the single source. The page embeds the sha256 of PRIVACY.md so a drift check can
tell which text a deployed copy was made from.

    python3 -I scripts/render_privacy.py          write docs/privacy.html
    python3 -I scripts/render_privacy.py --check  fail when docs/privacy.html is stale

Supported Markdown: headings, paragraphs, bullet lists, bold, links, inline code and HTML comments
(dropped). Anything else is left as plain text, which the golden test would show.
"""
import argparse
import hashlib
import html
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT / "PRIVACY.md"
TARGET = ROOT / "docs" / "privacy.html"

COMMENT = re.compile(r"<!--.*?-->", re.S)
CODE = re.compile(r"`([^`]+)`")
BOLD = re.compile(r"\*\*(.+?)\*\*")
LINK = re.compile(r"\[([^\]]+)\]\(([^)\s]+)\)")
SAFE_URL = re.compile(r"^(https://|mailto:)")

STYLE = """\
:root{color-scheme:light dark;--bg:#fbfaf8;--fg:#1f1d1a;--muted:#5d5951;--link:#2b5fb3;--rule:#dcd8d0;--code:#efece6}
@media(prefers-color-scheme:dark){:root{--bg:#161513;--fg:#ece8e1;--muted:#a8a298;--link:#8db4f0;--rule:#34312c;--code:#25231f}}
*{box-sizing:border-box}
body{margin:0;background:var(--bg);color:var(--fg);font:17px/1.6 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}
main{max-width:42rem;margin:0 auto;padding:24px 16px 64px}
h1{font-size:1.8rem;line-height:1.2;margin:0 0 .5em}
h2{font-size:1.25rem;line-height:1.3;margin:2em 0 .5em;padding-top:1em;border-top:1px solid var(--rule)}
p,ul{margin:0 0 1em}
ul{padding-left:1.25em}
li{margin-bottom:.5em}
a{color:var(--link);overflow-wrap:anywhere}
code{background:var(--code);padding:.1em .3em;border-radius:4px;font-size:.9em;overflow-wrap:anywhere}
"""


def inline(text: str) -> str:
    """Escape text, then apply code, bold and links. Code spans are set aside so their content stays literal."""
    spans = []

    def keep(match):
        spans.append(f"<code>{html.escape(match.group(1), quote=False)}</code>")
        return f"\0{len(spans) - 1}\0"

    text = CODE.sub(keep, text)
    text = html.escape(text, quote=False)
    text = BOLD.sub(r"<strong>\1</strong>", text)

    def link(match):
        label, url = match.group(1), html.unescape(match.group(2))
        if not SAFE_URL.match(url):
            return match.group(0)
        return f'<a href="{html.escape(url, quote=True)}">{label}</a>'

    text = LINK.sub(link, text)
    return re.sub(r"\0(\d+)\0", lambda m: spans[int(m.group(1))], text)


def body(markdown: str) -> str:
    out = []
    paragraph = []
    items = []

    def flush():
        if paragraph:
            out.append(f"<p>{inline(' '.join(paragraph))}</p>")
            paragraph.clear()
        if items:
            out.append("<ul>\n" + "\n".join(f"<li>{inline(i)}</li>" for i in items) + "\n</ul>")
            items.clear()

    for line in COMMENT.sub("", markdown).splitlines():
        line = line.rstrip()
        heading = re.match(r"(#{1,3}) (.+)", line)
        bullet = re.match(r"[*-] (.+)", line)
        if heading:
            flush()
            level = len(heading.group(1))
            out.append(f"<h{level}>{inline(heading.group(2))}</h{level}>")
        elif bullet:
            if paragraph:
                flush()
            items.append(bullet.group(1))
        elif not line.strip():
            flush()
        elif items and line.startswith("  "):
            items[-1] += " " + line.strip()
        else:
            if items:
                flush()
            paragraph.append(line.strip())
    flush()
    return "\n".join(out)


def render(markdown_bytes: bytes) -> str:
    digest = hashlib.sha256(markdown_bytes).hexdigest()
    text = markdown_bytes.decode("utf-8")
    title = re.match(r"# (.+)", text)
    name = html.escape(title.group(1) if title else "Privacy policy", quote=False)
    return (
        "<!DOCTYPE html>\n"
        '<html lang="en">\n<head>\n'
        '<meta charset="utf-8">\n'
        '<meta name="viewport" content="width=device-width, initial-scale=1">\n'
        f'<meta name="policy-sha256" content="{digest}">\n'
        f"<title>{name}</title>\n"
        f"<style>\n{STYLE}</style>\n"
        "</head>\n<body>\n<main>\n"
        f"{body(text)}\n"
        "</main>\n</body>\n</html>\n"
    )


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="fail when the page is stale")
    parser.add_argument("--source", type=Path, default=SOURCE)
    parser.add_argument("--target", type=Path, default=TARGET)
    args = parser.parse_args(argv)
    page = render(args.source.read_bytes())
    if args.check:
        current = args.target.read_text(encoding="utf-8") if args.target.exists() else None
        if current != page:
            print(f"{args.target} is stale. Run: python3 -I scripts/render_privacy.py", file=sys.stderr)
            return 1
        return 0
    args.target.write_text(page, encoding="utf-8")
    print(f"wrote {args.target}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
