"""Tests for scripts/build_site.py: the babblescribe.com Worker.

Run: python3 -I -m unittest scripts/tests/test_build_site.py   (or discover -s scripts/tests)
The Worker itself is exercised with node when it is installed.
"""
import hashlib
import importlib.util
import json
import os
import re
import shutil
import struct
import subprocess
import tempfile
import unittest
from html.parser import HTMLParser
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
spec = importlib.util.spec_from_file_location("build_site", ROOT / "scripts" / "build_site.py")
build_site = importlib.util.module_from_spec(spec)
spec.loader.exec_module(build_site)

PLAY = "https://play.google.com/store/apps/details?id=dev.sudharsana.babblescribe"
BANNED = [
    "wispr", "willow", "superwhisper", "aqua voice", "otter", "dragon", "gboard", "whisper flow",
    "translate", "translation", "learn a language", "fluent", "babble" + "flow", "babbel",
    "tamil", "openai", "groq", "openrouter", "elevenlabs", "anthropic", "google", "claude", "gemini",
    "heliboard", "futo", "parakeet", "whisper", "indicconformer", "moonshine", "not affiliated", "affiliated", "\u2014", "\u2013", " - ",
]


class TextOf(HTMLParser):
    """Visible text of a page: everything outside script, style and head."""

    def __init__(self):
        super().__init__()
        self.skip = 0
        self.parts = []

    def handle_starttag(self, tag, attrs):
        if tag in ("script", "style", "head"):
            self.skip += 1
        for name, value in attrs:
            if name in ("alt", "aria-label", "title") and value:
                self.parts.append(value)

    def handle_endtag(self, tag):
        if tag in ("script", "style", "head") and self.skip:
            self.skip -= 1

    def handle_data(self, data):
        if not self.skip:
            self.parts.append(data)


def visible(html: str) -> str:
    parser = TextOf()
    parser.feed(html)
    return " ".join(parser.parts)


class BuildSiteTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.files = build_site.build_files()

    def test_routes_map(self):
        for path in ("/", "/privacy/", "/robots.txt", "/assets/favicon.svg", "__404__"):
            self.assertIn(path, self.files)
        hashed = [p for p in self.files if re.fullmatch(r"/assets/site\.[0-9a-f]{10}\.css", p)]
        self.assertEqual(1, len(hashed))
        self.assertFalse([p for p in self.files if p.endswith((".woff", ".woff2"))], "no web fonts")

    def test_pages_reference_files_that_exist(self):
        for name in ("/", "/privacy/", "__404__"):
            html = self.files[name][1].decode()
            for ref in re.findall(r'(?:href|src)="(/assets/[^"]+)"', html):
                self.assertIn(ref, self.files, f"{name} references missing {ref}")
        css = next(v for k, v in self.files.items() if k.endswith(".css"))[1].decode()
        for ref in re.findall(r"url\((/assets/[^)]+)\)", css):
            self.assertIn(ref, self.files)

    def test_privacy_sha_matches_source(self):
        html = self.files["/privacy/"][1].decode()
        found = re.search(r'<meta name="policy-sha256" content="([0-9a-f]{64})">', html)
        self.assertIsNotNone(found)
        self.assertEqual(hashlib.sha256((ROOT / "PRIVACY.md").read_bytes()).hexdigest(), found.group(1))
        self.assertIn("support@babblescribe.com", html)
        self.assertNotIn("CONTACT_EMAIL_TBD", html)

    def test_landing_page_has_no_banned_words(self):
        for name in ("/", "__404__"):
            # The store name itself is allowed; any other Google mention is not.
            text = visible(self.files[name][1].decode()).lower().replace("google play", "")
            for word in BANNED:
                self.assertNotIn(word, text, f"{name} contains {word!r}")

    def test_banned_check_can_fail(self):
        self.assertIn("translate", visible("<p>We translate</p>").lower())
        self.assertIn("\u2014", visible("<p>a \u2014 b</p>"))

    def test_no_third_party_or_inline_code(self):
        for name in ("/", "/privacy/", "__404__"):
            html = self.files[name][1].decode()
            # Data blocks (JSON-LD) are allowed; any executable script is not.
            self.assertNotRegex(html, r'<script(?![^>]*type="application/ld\+json")')
            self.assertNotRegex(html, r'\sstyle="')
            self.assertNotRegex(html, r'src="https?://')
            self.assertNotRegex(html, r'<link rel="(?:stylesheet|preload|modulepreload)"[^>]*https?://')

    def test_landing_page_offers_the_apk_and_google_play(self):
        html = self.files["/"][1].decode()
        text = visible(html)
        releases = "https://github.com/Sudhan30/babblescribe/releases/latest"
        self.assertIn(f'<a class="btn" href="{releases}">Download the APK</a>', html)
        self.assertIn(f'<a class="btn" href="{PLAY}">Google Play</a>', html)
        self.assertIn('href="https://github.com/Sudhan30/babblescribe">View the source</a>', html)
        self.assertNotIn("Coming soon to Google Play", text)
        self.assertNotIn("coming soon to google play", text.lower())
        self.assertNotIn("not on Google Play", text)
        self.assertIn("can carry different versions", text)
        self.assertIn("Apache 2.0", text)

    def test_json_ld_and_llms_point_to_both_downloads(self):
        releases = "https://github.com/Sudhan30/babblescribe/releases/latest"
        app = next(n for n in self.ld_graph() if n["@type"] == "SoftwareApplication")
        self.assertEqual(releases, app["downloadUrl"])
        self.assertEqual(releases, app["offers"]["url"])
        self.assertEqual("https://schema.org/InStock", app["offers"]["availability"])
        llms = self.files["/llms.txt"][1].decode()
        self.assertIn(releases, llms)
        self.assertEqual(PLAY, app["installUrl"])
        self.assertIn(PLAY, llms)
        self.assertNotIn("not on google play", llms.lower())
        self.assertNotIn("coming soon", llms.lower())

    def test_every_html_page_links_to_the_repository(self):
        repo = "https://github.com/Sudhan30/babblescribe"
        pages = {path: body.decode() for path, (ctype, body, _) in self.files.items() if ctype.startswith("text/html")}
        self.assertGreaterEqual(len(pages), 4, "expected the home, connect, privacy and 404 pages")
        for path, html in pages.items():
            self.assertRegex(html, rf'<a [^>]*href="{re.escape(repo)}"', f"{path} has no link to the repository")

    def test_store_words_are_absent_from_the_home_page_and_llms_txt(self):
        for word in ("f-droid", "obtainium"):
            self.assertNotIn(word, self.files["/"][1].decode().lower())
            self.assertNotIn(word, self.files["/llms.txt"][1].decode().lower())

    def test_worker_source_has_required_headers(self):
        out = Path(tempfile.mkdtemp()) / "worker.js"
        build_site.build(out)
        source = out.read_text()
        for header in ("Strict-Transport-Security", "Content-Security-Policy", "X-Content-Type-Options",
                       "Referrer-Policy", "Permissions-Policy"):
            self.assertIn(header, source)
        self.assertIn("default-src 'none'", source)
        self.assertIn("frame-ancestors 'none'", source)
        self.assertNotIn("font-src", source)
        # A guard against accidental bloat, not a platform limit (Workers allow megabytes). It has been raised for privacy text
        # (60 KB, 64 KB, 96 KB, 128 KB for the social image and structured data, now 160 KB for privacy text); never cut the policy to fit it.
        self.assertLess(len(source.encode()), 160 * 1024, "worker must stay under 160 KB")

    # Search and social metadata

    def ld_graph(self) -> list:
        html = self.files["/"][1].decode()
        blocks = re.findall(r'<script type="application/ld\+json">(.*?)</script>', html, re.S)
        self.assertEqual(1, len(blocks))
        data = json.loads(blocks[0])
        self.assertEqual("https://schema.org", data["@context"])
        return data["@graph"]

    def test_json_ld_graph_parses_with_expected_types(self):
        by_type = {node["@type"]: node for node in self.ld_graph()}
        self.assertEqual({"WebSite", "SoftwareApplication", "Person", "FAQPage"}, set(by_type))
        app = by_type["SoftwareApplication"]
        self.assertEqual("Android", app["operatingSystem"])
        self.assertEqual("0", app["offers"]["price"])
        self.assertEqual(by_type["Person"]["@id"], app["author"]["@id"])
        person = by_type["Person"]
        self.assertEqual("Sudharsana Rajasekaran", person["name"])
        self.assertEqual("https://sudharsana.dev/", person["url"])
        self.assertEqual(
            ["https://github.com/Sudhan30", "https://www.linkedin.com/in/sudharsanarajasekaran", "https://blog.sudharsana.dev/"],
            person["sameAs"],
        )

    def test_faq_json_ld_matches_visible_faq(self):
        html = self.files["/"][1].decode()
        faq = next(n for n in self.ld_graph() if n["@type"] == "FAQPage")
        questions = [q["name"] for q in faq["mainEntity"]]
        self.assertGreaterEqual(len(questions), 3)
        # Compare without whitespace: inline links split the visible text into separate parts.
        squash = lambda value: "".join(value.split())
        text = squash(visible(html))
        for entity in faq["mainEntity"]:
            self.assertIn(squash(entity["name"]), text)
            self.assertIn(squash(entity["acceptedAnswer"]["text"]), text)

    def test_json_ld_text_has_no_banned_words(self):
        text = json.dumps(self.ld_graph()).lower().replace(PLAY.lower(), "").replace("google play", "")
        for word in BANNED:
            self.assertNotIn(word, text, f"json-ld contains {word!r}")

    def test_json_ld_cannot_close_its_script_tag(self):
        graph = build_site.json_ld("<details><summary>Q</summary><p>a </script><b>x</b></p></details>")
        self.assertNotIn("</script", graph)
        self.assertNotIn("<", graph)
        json.loads(graph)

    def test_open_graph_and_twitter_tags(self):
        html = self.files["/"][1].decode()
        def meta(attr, name):
            found = re.search(rf'<meta {attr}="{re.escape(name)}" content="([^"]+)">', html)
            self.assertIsNotNone(found, f"missing {name}")
            return found.group(1)
        for name in ("og:title", "og:description", "og:url", "og:type", "og:image"):
            meta("property", name)
        self.assertEqual("https://babblescribe.com/", meta("property", "og:url"))
        self.assertEqual("summary_large_image", meta("name", "twitter:card"))
        for name in ("twitter:title", "twitter:description", "twitter:image"):
            meta("name", name)
        image = meta("property", "og:image")
        self.assertEqual("https://babblescribe.com/assets/og-image.png", image)
        self.assertIn(image.replace("https://babblescribe.com", ""), self.files)

    def test_social_image_is_a_small_1200_by_630_png(self):
        ctype, data, _ = self.files["/assets/og-image.png"]
        self.assertEqual("image/png", ctype)
        self.assertEqual(b"\x89PNG\r\n\x1a\n", data[:8])
        self.assertEqual((1200, 630), struct.unpack(">II", data[16:24]))
        self.assertLess(len(data), 20 * 1024)

    def test_llms_txt_is_served_and_factual(self):
        ctype, data, _ = self.files["/llms.txt"]
        self.assertTrue(ctype.startswith("text/plain"))
        text = data.decode()
        self.assertTrue(text.startswith("# BabbleScribe"))
        for needle in ("Sudharsana Rajasekaran", "https://sudharsana.dev/", "https://babblescribe.com/privacy/", "Android 11"):
            self.assertIn(needle, text)
        lowered = text.lower().replace(PLAY.lower(), "").replace("google play", "")
        for word in BANNED:
            self.assertNotIn(word, lowered, f"llms.txt contains {word!r}")
        self.assertNotRegex(text, r"(?i)download (it )?(now|here)")

    def test_sitemap_has_lastmod_for_every_url(self):
        xml = self.files["/sitemap.xml"][1].decode()
        urls = re.findall(r"<url>(.*?)</url>", xml)
        self.assertEqual(2, len(urls))
        for entry in urls:
            self.assertRegex(entry, r"<lastmod>\d{4}-\d{2}-\d{2}</lastmod>")

    def test_lastmod_honours_source_date_epoch(self):
        old = os.environ.get("SOURCE_DATE_EPOCH")
        os.environ["SOURCE_DATE_EPOCH"] = "1700000000"
        try:
            self.assertEqual("2023-11-14", build_site.build_date())
        finally:
            if old is None:
                del os.environ["SOURCE_DATE_EPOCH"]
            else:
                os.environ["SOURCE_DATE_EPOCH"] = old

    def test_maker_is_in_structured_data_but_not_visible(self):
        # Owner choice: no visible maker name. Crawler-read data keeps it. Never hide it with CSS (cloaking).
        for name in ("/", "/privacy/", "__404__"):
            html = self.files[name][1].decode()
            self.assertNotIn("sudharsana", visible(html).lower(), name)
            self.assertNotIn("sudharsana.dev", re.sub(r'<script type="application/ld\+json">.*?</script>|<meta [^>]*>', "", html, flags=re.S))
            self.assertNotRegex(html, r"display\s*:\s*none|<[^>]*\shidden[\s>=]")
        person = next(n for n in self.ld_graph() if n["@type"] == "Person")
        self.assertEqual("Sudharsana Rajasekaran", person["name"])
        self.assertEqual(3, len(person["sameAs"]))
        self.assertIn("Sudharsana Rajasekaran", self.files["/llms.txt"][1].decode())

    def test_faq_is_expanded_and_covers_current_features(self):
        faq = next(n for n in self.ld_graph() if n["@type"] == "FAQPage")["mainEntity"]
        self.assertGreaterEqual(len(faq), 18)
        self.assertLessEqual(len(faq), 23)
        names = " ".join(q["name"] for q in faq).lower()
        for topic in ("two languages", "meetings", "everything on the phone", "undo", "quick settings", "polishing", "delete", "own server"):
            self.assertIn(topic, names)
        for q in faq:
            self.assertGreater(len(q["acceptedAnswer"]["text"]), 40)

    def test_updates_question_is_on_the_page_in_the_data_and_in_llms_txt(self):
        releases = "https://github.com/Sudhan30/babblescribe/releases"
        faq = next(n for n in self.ld_graph() if n["@type"] == "FAQPage")["mainEntity"]
        entry = next((q for q in faq if q["name"] == "How do I get updates?"), None)
        self.assertIsNotNone(entry)
        self.assertIn("does not check for updates by itself", entry["acceptedAnswer"]["text"])
        self.assertIn(f'href="{releases}"', self.files["/"][1].decode())
        llms = self.files["/llms.txt"][1].decode()
        self.assertIn("does not check for updates by itself", llms)
        self.assertIn(releases, llms)

    def test_feature_cards_cover_0_31(self):
        text = visible(self.files["/"][1].decode())
        for phrase in ("Two languages, one toggle", "Meetings and who spoke", "Quick Settings tile and widget",
                       "swipe to pin", "On this phone only"):
            self.assertIn(phrase, text)

    def test_keyword_section_present(self):
        text = visible(self.files["/"][1].decode())
        self.assertIn("Private voice typing on Android", text)
        for phrase in ("voice keyboard", "floating mic", "no ads, no tracking and no account"):
            self.assertIn(phrase, text)

    def test_worker_serves_llms_txt_and_image_under_csp(self):
        out = Path(tempfile.mkdtemp()) / "worker.js"
        build_site.build(out)
        source = out.read_text()
        self.assertIn('"/llms.txt"', source)
        self.assertIn('"/assets/og-image.png"', source)
        self.assertIn("img-src 'self' data:", source)
        self.assertIn("default-src 'none'", source)
        self.assertNotIn("script-src", source)

    @staticmethod
    def node_can_run() -> bool:
        """True when node exists and a trivial script exits 0. A sandbox syscall filter can kill node (SIGSYS)."""
        if not shutil.which("node"):
            return False
        try:
            probe = subprocess.run(["node", "-e", "0"], capture_output=True, timeout=20)
        except (OSError, subprocess.TimeoutExpired):
            return False
        return probe.returncode == 0

    def test_worker_runs_under_node(self):
        if not self.node_can_run():
            self.skipTest("node cannot run in this sandbox")
        out = Path(tempfile.mkdtemp()) / "worker.mjs"
        build_site.build(out)
        script = f"""
import worker from {str(out)!r};
const get = (u, init) => worker.fetch(new Request(u, init));
const r = await get("https://babblescribe.com/");
const priv = await get("https://babblescribe.com/privacy");
const nf = await get("https://babblescribe.com/nope");
const www = await get("https://www.babblescribe.com/privacy/?a=1", {{redirect: "manual"}});
const post = await get("https://babblescribe.com/", {{method: "POST"}});
const head = await get("https://babblescribe.com/", {{method: "HEAD"}});
console.log(JSON.stringify([r.status, priv.status, priv.headers.get("location"), nf.status, www.status,
  www.headers.get("location"), post.status, head.status, (await head.text()).length,
  r.headers.get("strict-transport-security") !== null, nf.headers.get("content-security-policy") !== null,
  (await r.text()).includes("Private voice typing")]));
"""
        proc = subprocess.run(["node", "--input-type=module", "-e", script], capture_output=True, text=True, cwd=out.parent)
        self.assertEqual(0, proc.returncode, proc.stderr)
        self.assertEqual(
            '[200,301,"/privacy/",404,301,"https://babblescribe.com/privacy/?a=1",405,200,0,true,true,true]',
            proc.stdout.strip(),
        )

    # Guided connect: App Link verification and the sign in return page (ADR-014)

    def test_assetlinks_names_the_app_and_release_fingerprint(self):
        ctype, data, cache = self.files["/.well-known/assetlinks.json"]
        self.assertEqual("application/json", ctype)
        statements = json.loads(data)
        self.assertEqual(1, len(statements))
        self.assertEqual(["delegate_permission/common.handle_all_urls"], statements[0]["relation"])
        target = statements[0]["target"]
        self.assertEqual("android_app", target["namespace"])
        self.assertEqual("dev.sudharsana.babblescribe", target["package_name"])
        prints = target["sha256_cert_fingerprints"]
        self.assertEqual(1, len(prints))
        self.assertTrue(prints[0].startswith("69:F9:A8:5E"))
        self.assertRegex(prints[0], r"^([0-9A-F]{2}:){31}[0-9A-F]{2}$")

    def test_return_page_is_script_free_and_never_cached(self):
        ctype, data, cache = self.files["/connect/openrouter"]
        self.assertEqual("no-store", cache)
        self.assertTrue(ctype.startswith("text/html"))
        page = data.decode()
        self.assertNotRegex(page.lower(), r"<script|javascript:|\bon\w+=|<form|<iframe|<img")
        self.assertIn("Go back to BabbleScribe and tap Sign in again, or paste a key", visible(page))
        self.assertIn("noindex", page)
        for word in BANNED:
            self.assertNotIn(word, visible(page).lower())
        self.assertNotIn("Sudharsana", page, "no maker name on the site")
        self.assertNotIn("/connect/openrouter", self.files["/sitemap.xml"][1].decode())

    def test_worker_never_logs_or_forwards_query_strings(self):
        out = Path(tempfile.mkdtemp()) / "worker.js"
        build_site.build(out)
        source = out.read_text()
        code = source.split("export default", 1)[1]
        self.assertNotRegex(code, r"console\.|waitUntil|searchParams|\bfetch\(\s*[^r)]")
        # The only reader of url.search is the redirect from www, which the app never uses for sign in.
        self.assertEqual(1, code.count("url.search"))
        self.assertIn('startsWith("/connect/")', code)
        self.assertIn("Referrer-Policy", source)

    def test_worker_serves_return_page_and_assetlinks_under_node(self):
        if not self.node_can_run():
            self.skipTest("node cannot run in this sandbox")
        out = Path(tempfile.mkdtemp()) / "worker.mjs"
        build_site.build(out)
        script = f"""
import worker from {str(out)!r};
const get = (u) => worker.fetch(new Request(u));
const link = await get("https://babblescribe.com/.well-known/assetlinks.json");
const ret = await get("https://babblescribe.com/connect/openrouter?s=abc&code=secret");
const body = await ret.text();
const wc = await worker.fetch(new Request("https://www.babblescribe.com/connect/openrouter?s=abc&code=secret", {{redirect: "manual"}}));
const wp = await worker.fetch(new Request("https://www.babblescribe.com/privacy/?a=1", {{redirect: "manual"}}));
console.log(JSON.stringify([link.status, link.headers.get("content-type"), JSON.parse(await link.text())[0].target.package_name,
  ret.status, ret.headers.get("cache-control"), ret.headers.get("referrer-policy"), body.includes("tap Sign in again"),
  body.includes("secret"), wc.status, wc.headers.get("location"), wc.headers.get("cache-control"),
  wp.headers.get("location"), wp.headers.get("cache-control")]));
"""
        proc = subprocess.run(["node", "--input-type=module", "-e", script], capture_output=True, text=True, cwd=out.parent)
        self.assertEqual(0, proc.returncode, proc.stderr)
        self.assertEqual(
            '[200,"application/json",' + '"dev.sudharsana.babblescribe",200,"no-store","no-referrer",true,false,'
            + '301,"https://babblescribe.com/connect/openrouter","no-store",'
            + '"https://babblescribe.com/privacy/?a=1","public, max-age=3600"]',
            proc.stdout.strip(),
        )


if __name__ == "__main__":
    unittest.main()
