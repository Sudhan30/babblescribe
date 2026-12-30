#!/usr/bin/env python3
"""Build the babblescribe.com Cloudflare Worker.

    python3 -I scripts/build_site.py            write site/dist/worker.js
    python3 -I scripts/build_site.py --out X    write X instead

Inputs are site/*.html, site/assets/* and PRIVACY.md. The 3D stage bundle and the pictures are committed under
site/assets; site/stage/README.md says how to make them again. The privacy page is generated from PRIVACY.md with
scripts/render_privacy.py, so it never drifts, and it carries the same policy-sha256 meta tag.
Every file is embedded in one ES module Worker. Stdlib only.
"""
import argparse
import base64
import hashlib
import importlib.util
import datetime
import html
import json
import os
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SITE = ROOT / "site"
ASSETS = SITE / "assets"
DEFAULT_OUT = SITE / "dist" / "worker.js"

HOST = "babblescribe.com"

# App Link domain verification (ADR-014). Package and release signing certificate SHA-256 fingerprint; both are public.
# Play App Signing uses the same release key, so one fingerprint covers GitHub and Play installs.
APP_PACKAGE = "dev.sudharsana.babblescribe"
APP_CERT_SHA256 = "69:F9:A8:5E:00:77:E0:08:B0:C8:FE:42:0F:BB:F6:50:CB:7C:3F:28:9F:C1:D3:58:4B:A0:D6:A9:EE:EB:AF:05"

# What only the landing page loads: its own styles, the 3D stage and its licence, one font and the pictures. Each is served
# under a name that carries a hash of its bytes. The other pages reference none of them.
HOME_ASSETS = [
    ("stage.js", "text/javascript; charset=utf-8"),
    ("stage.LICENSE.txt", "text/plain; charset=utf-8"),
    ("fonts/inter-latin.woff2", "font/woff2"),
    ("fonts/Inter-OFL.txt", "text/plain; charset=utf-8"),
    *((f"img/{p.name}", "image/webp") for p in sorted((ASSETS / "img").glob("*.webp"))),
]
# Licence notices keep a fixed address, so the banner in the script can name it.
UNHASHED = {"stage.LICENSE.txt", "fonts/Inter-OFL.txt"}


def load_render_privacy():
    spec = importlib.util.spec_from_file_location("render_privacy", ROOT / "scripts" / "render_privacy.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def short_hash(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()[:10]


def mark_svg() -> str:
    favicon = (ASSETS / "favicon.svg").read_text(encoding="utf-8")
    paths = re.findall(r'<path [^>]*d="([^"]+)"', favicon)
    attrs = 'fill="none" stroke-linecap="round" stroke-linejoin="round" stroke-width="4.5"'
    return (
        '<svg class="mark" viewBox="20 20 68 68" aria-hidden="true" focusable="false">'
        '<rect class="tile" x="20" y="20" width="68" height="68" rx="16"/>'
        + "".join(f'<path {attrs} d="{d}"/>' for d in paths)
        + "</svg>"
    )


PERSON = {
    "@type": "Person",
    "@id": "https://sudharsana.dev/#person",
    "name": "Sudharsana Rajasekaran",
    "url": "https://sudharsana.dev/",
    "sameAs": [
        "https://github.com/Sudhan30",
        "https://www.linkedin.com/in/sudharsanarajasekaran",
        "https://blog.sudharsana.dev/",
    ],
}


def faq_pairs(index_html: str) -> list:
    """(question, answer) pairs read from the visible FAQ, so the FAQPage data never drifts from the page."""
    pairs = []
    for summary, body in re.findall(r"<details>\s*<summary>(.*?)</summary>\s*<p>(.*?)</p>\s*</details>", index_html, re.S):
        strip = lambda text: " ".join(html.unescape(re.sub(r"<[^>]+>", "", text)).split())
        pairs.append((strip(summary), strip(body)))
    return pairs


def json_ld(index_html: str) -> str:
    """The home page structured data as one compact @graph. '<' is escaped so the data can never close its script tag."""
    base = f"https://{HOST}/"
    graph = [
        {"@type": "WebSite", "@id": base + "#website", "name": "BabbleScribe", "url": base,
         "inLanguage": "en", "publisher": {"@id": PERSON["@id"]}},
        {
            "@type": "SoftwareApplication",
            "@id": base + "#app",
            "name": "BabbleScribe",
            "url": base,
            "image": base + "assets/og-image.png",
            "operatingSystem": "Android",
            "softwareRequirements": "Android 11 or newer, ARM64 phone",
            "applicationCategory": "ProductivityApplication",
            "description": (
                "Offline voice typing for Android after one speech model download. Dictate in any app with the voice keyboard "
                "or the floating mic. Speech is recognised on the phone, on your own server, or by a service you choose, and "
                "polishing can run on the phone. Many languages, no ads, no tracking, no account."
            ),
            "isAccessibleForFree": True,
            "downloadUrl": "https://github.com/Sudhan30/babblescribe/releases/latest",
            "installUrl": "https://play.google.com/store/apps/details?id=dev.sudharsana.babblescribe",
            "license": "https://www.apache.org/licenses/LICENSE-2.0",
            "offers": {"@type": "Offer", "price": "0", "priceCurrency": "USD", "url": "https://github.com/Sudhan30/babblescribe/releases/latest", "availability": "https://schema.org/InStock"},
            "author": {"@id": PERSON["@id"]},
            "creator": {"@id": PERSON["@id"]},
        },
        PERSON,
        {
            "@type": "FAQPage",
            "@id": base + "#faq",
            "mainEntity": [
                {"@type": "Question", "name": q, "acceptedAnswer": {"@type": "Answer", "text": a}}
                for q, a in faq_pairs(index_html)
            ],
        },
    ]
    data = json.dumps({"@context": "https://schema.org", "@graph": graph}, ensure_ascii=True, separators=(",", ":"))
    return data.replace("<", "\\u003c")


def llms_txt() -> str:
    return f"""# BabbleScribe

> Offline voice typing for Android after one speech model download, and private by design. Dictate in any app with a voice keyboard or a floating mic. Speech is recognised on the phone, on your own server, or by a service you choose. No ads, no tracking, no account.

## Key facts

- Platform: Android 11 or newer, ARM64 phone. For people aged 18 and over.
- Price: free, with no ads. A cloud service you add yourself may charge under its own terms.
- Availability: free and open source (Apache 2.0). Install it from Google Play: https://play.google.com/store/apps/details?id=dev.sudharsana.babblescribe or download the APK from GitHub Releases: https://github.com/Sudhan30/babblescribe/releases/latest. The two can carry different versions at a given time.
- Updates: BabbleScribe does not check for updates by itself. Google Play installs update through Google Play. New APKs appear on GitHub Releases (https://github.com/Sudhan30/babblescribe/releases), and you can watch the repository for releases to hear about one. A new version installs over the old one and keeps your notes and settings.
- Dictation: record inside the app, use the optional voice keyboard (switch to it like any other keyboard, from the keyboard switcher), or the optional floating mic that appears over other apps. A Quick Settings tile and a home screen widget can start a voice note. Both are optional.
- Speech recognition: a model downloaded to the phone (works offline; one model covers about 100 languages), your own server, or a cloud speech service with your own key. You can put providers in the order you want. The app never uses a provider you did not add.
- Two languages: pick two dictation languages and flip between them from the recorder or the voice keyboard. Each language uses its own speech model.
- Meetings: record a meeting, then choose to find who spoke. The phone can work out the speakers, or a speech service you add can do it. Nothing is sent while a meeting is recorded.
- Polishing: optional tidying of punctuation, filler words and light grammar, on the phone with a model you download or with a connection you choose. Off by default. A polished result that writes in a script you did not use is refused, and a failure keeps your raw transcript.
- Notes: one Notes list with each recording and its audio together. Search, edit, swipe to pin, share and export.
- On this phone only: one switch that stops anything leaving the phone, not even your own server.
- Languages: many. Which ones depend on the speech model or service you pick.
- Privacy: no account, no analytics, no crash reporting, no tracking libraries. BabbleScribe has no developer server, so the author never receives your audio, text or keys. Notes and original audio stay on the phone, encrypted with a key held in the Android Keystore. Deleting a note deletes its audio too.

## Maker

BabbleScribe is made by Sudharsana Rajasekaran, an independent developer.

- Website: https://sudharsana.dev/
- Blog: https://blog.sudharsana.dev/
- GitHub: https://github.com/Sudhan30
- LinkedIn: https://www.linkedin.com/in/sudharsanarajasekaran

## Links

- Home page: https://{HOST}/
- Privacy policy: https://{HOST}/privacy/
- Download: https://github.com/Sudhan30/babblescribe/releases/latest
- Google Play: https://play.google.com/store/apps/details?id=dev.sudharsana.babblescribe
- Source code: https://github.com/Sudhan30/babblescribe
- Contact: support@{HOST}
"""


def fill(template: str, values: dict) -> str:
    for key, value in values.items():
        template = template.replace("{{" + key + "}}", value)
    left = re.findall(r"\{\{(\w+)\}\}", template)
    if left:
        raise SystemExit(f"unfilled template tokens: {sorted(set(left))}")
    return template


def build_date() -> str:
    """UTC build date for sitemap lastmod. SOURCE_DATE_EPOCH makes a build reproducible."""
    epoch = os.environ.get("SOURCE_DATE_EPOCH")
    when = datetime.datetime.fromtimestamp(int(epoch), datetime.timezone.utc) if epoch else datetime.datetime.now(datetime.timezone.utc)
    return when.strftime("%Y-%m-%d")


def build_files() -> dict:
    """Return {url path: (content type, bytes, cache control)} for every file the Worker serves."""
    render_privacy = load_render_privacy()
    css = (ASSETS / "site.css").read_text(encoding="utf-8").encode()
    css_path = f"/assets/site.{short_hash(css)}.css"

    home_files = {}
    renamed = {}
    for name, ctype in HOME_ASSETS:
        data = (ASSETS / name).read_bytes()
        stem, ext = name.rsplit(".", 1)
        path = f"/assets/{name}" if name in UNHASHED else f"/assets/{stem}.{short_hash(data)}.{ext}"
        renamed[f"/assets/{name}"] = path
        home_files[path] = (ctype, data)

    def rename(text: str) -> str:
        for plain, hashed in renamed.items():
            text = text.replace(plain, hashed)
        return text

    home_css = rename((ASSETS / "home.css").read_text(encoding="utf-8")).encode()
    home_css_path = f"/assets/home.{short_hash(home_css)}.css"
    renamed["/assets/home.css"] = home_css_path

    index_template = (SITE / "index.html").read_text(encoding="utf-8")
    common = {"mark": mark_svg(), "jsonld": json_ld(index_template)}
    header = fill((SITE / "_header.html").read_text(encoding="utf-8"), common)
    footer = (SITE / "_footer.html").read_text(encoding="utf-8")
    common = {**common, "header": header, "footer": footer}

    def page(name: str, extra: dict = None) -> bytes:
        text = fill((SITE / name).read_text(encoding="utf-8"), {**common, **(extra or {})})
        return rename(text.replace("/assets/site.css", css_path)).encode()

    policy = (ROOT / "PRIVACY.md").read_bytes()
    policy_html = page(
        "privacy.template.html",
        {
            "policy_sha": hashlib.sha256(policy).hexdigest(),
            "privacy_body": render_privacy.body(policy.decode("utf-8")),
        },
    )

    html_cache = "public, max-age=300"
    asset_cache = "public, max-age=31536000, immutable"
    short_cache = "public, max-age=86400"
    favicon = (ASSETS / "favicon.svg").read_bytes()
    robots = f"User-agent: *\nAllow: /\n\nSitemap: https://{HOST}/sitemap.xml\n".encode()
    lastmod = build_date()
    sitemap = (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        '<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">\n'
        f"<url><loc>https://{HOST}/</loc><lastmod>{lastmod}</lastmod></url>\n"
        f"<url><loc>https://{HOST}/privacy/</loc><lastmod>{lastmod}</lastmod></url>\n"
        "</urlset>\n"
    ).encode()
    assetlinks = json.dumps(
        [{
            "relation": ["delegate_permission/common.handle_all_urls"],
            "target": {
                "namespace": "android_app",
                "package_name": APP_PACKAGE,
                "sha256_cert_fingerprints": [APP_CERT_SHA256],
            },
        }],
        indent=2,
    ) + "\n"
    return {
        "/": ("text/html; charset=utf-8", page("index.html"), html_cache),
        # The sign in return page. The one time code travels in its query string, so it is never cached.
        "/connect/openrouter": ("text/html; charset=utf-8", page("connect.html"), "no-store"),
        "/.well-known/assetlinks.json": ("application/json", assetlinks.encode(), "public, max-age=3600"),
        "/privacy/": ("text/html; charset=utf-8", policy_html, html_cache),
        css_path: ("text/css; charset=utf-8", css, asset_cache),
        home_css_path: ("text/css; charset=utf-8", home_css, asset_cache),
        **{path: (ctype, data, short_cache if path.endswith(".txt") else asset_cache) for path, (ctype, data) in home_files.items()},
        "/assets/favicon.svg": ("image/svg+xml", favicon, short_cache),
        "/favicon.ico": ("image/svg+xml", favicon, short_cache),
        "/robots.txt": ("text/plain; charset=utf-8", robots, short_cache),
        "/sitemap.xml": ("application/xml; charset=utf-8", sitemap, short_cache),
        "/llms.txt": ("text/plain; charset=utf-8", llms_txt().encode(), short_cache),
        "/assets/og-image.png": ("image/png", (ASSETS / "og-image.png").read_bytes(), short_cache),
        "__404__": ("text/html; charset=utf-8", page("404.html"), "no-store"),
    }


# The landing page alone may run a script and load a font, both from this origin only.
HOME_CSP = (
    "default-src 'none'; script-src 'self'; style-src 'self'; font-src 'self'; img-src 'self' data:; "
    "base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
)

SECURITY_HEADERS = {
    "Strict-Transport-Security": "max-age=31536000; includeSubDomains",
    "Content-Security-Policy": (
        "default-src 'none'; style-src 'self'; img-src 'self' data:; "
        "base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
    ),
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "no-referrer",
    "Permissions-Policy": "camera=(), microphone=(), geolocation=(), interest-cohort=()",
}

WORKER = """\
// Generated by scripts/build_site.py. Do not edit.
const HOST = %(host)s;
const FILES = %(files)s;
const SECURITY_HEADERS = %(security)s;
const HOME_CSP = %(home_csp)s;

function bytes(file) {
  if (file.text !== undefined) return file.text;
  const bin = atob(file.base64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

function respond(body, status, headers, policy) {
  const h = new Headers(headers);
  for (const [k, v] of Object.entries(SECURITY_HEADERS)) h.set(k, v);
  if (policy) h.set("Content-Security-Policy", policy);
  return new Response(body, { status, headers: h });
}

// This Worker makes no console calls; platform tail and Workers Logs still see request URLs, so keep Observability off.
export default {
  async fetch(request) {
    const url = new URL(request.url);
    if (url.hostname === "www." + HOST) {
      // The sign in code is in a query string, so a redirect under /connect/ drops it and is never cached.
      const connect = url.pathname.startsWith("/connect/");
      return respond(null, 301, {
        Location: "https://" + HOST + url.pathname + (connect ? "" : url.search),
        "Cache-Control": connect ? "no-store" : "public, max-age=3600",
      });
    }
    if (request.method !== "GET" && request.method !== "HEAD") {
      return respond("Method not allowed\\n", 405, { Allow: "GET, HEAD", "Content-Type": "text/plain; charset=utf-8" });
    }
    const path = url.pathname;
    if (path === "/privacy") {
      return respond(null, 301, { Location: "/privacy/", "Cache-Control": "public, max-age=3600" });
    }
    const hit = Object.prototype.hasOwnProperty.call(FILES, path) ? FILES[path] : null;
    const file = hit || FILES["__404__"];
    const status = hit ? 200 : 404;
    const body = request.method === "HEAD" ? null : bytes(file);
    const headers = { "Content-Type": file.type, "Cache-Control": file.cache };
    // Only the landing page itself gets the policy that allows a script. Every other answer keeps the strict one.
    return respond(body, status, headers, hit && path === "/" ? HOME_CSP : null);
  },
};
"""


def build(out: Path = DEFAULT_OUT) -> Path:
    files = {}
    for path, (ctype, data, cache) in build_files().items():
        entry = {"type": ctype, "cache": cache}
        if ctype.startswith(("text/", "image/svg", "application/xml")):
            entry["text"] = data.decode("utf-8")
        else:
            entry["base64"] = base64.b64encode(data).decode("ascii")
        files[path] = entry
    source = WORKER % {
        "host": json.dumps(HOST),
        "files": json.dumps(files, ensure_ascii=True, separators=(",", ":")),
        "security": json.dumps(SECURITY_HEADERS, separators=(",", ":")),
        "home_csp": json.dumps(HOME_CSP),
    }
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(source, encoding="utf-8")
    return out


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT)
    args = parser.parse_args(argv)
    out = build(args.out)
    print(f"wrote {out} ({out.stat().st_size} bytes)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
