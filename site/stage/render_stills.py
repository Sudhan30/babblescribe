#!/usr/bin/env python3
"""Render the landing page's still pictures from its own 3D scene.

    python3 -I scripts/build_site.py
    node site/stage/serve.mjs site/dist/worker.js 8787 &
    python3 -I site/stage/render_stills.py http://127.0.0.1:8787/ [chromium executable]

Needs Playwright for Python and Pillow. Run it after a change to stage.js or a screen picture, then build again.
"""
import base64
import io
import sys
from pathlib import Path

from PIL import Image
from playwright.sync_api import sync_playwright

OUT = Path(__file__).resolve().parent.parent / "assets" / "img"
SWIFTSHADER = ["--use-gl=angle", "--use-angle=swiftshader", "--enable-unsafe-swiftshader"]


def inset(width, height, part):
    """The picture less a margin, so the wave around the phone is not cut at the edges."""
    return {"x": width * part, "y": height * part, "w": width * (1 - 2 * part), "h": height * (1 - 2 * part)}


# name: (T, lock, width, height, margin)
SHOTS = {
    "hero": (0, 0, 900, 1000, 0.12),
    "words": (1.76, 0, 640, 900, 0.04),
    "floating": (3, 0, 640, 900, 0.07),
    "keyboard": (4, 0, 640, 900, 0.08),
    "note": (5, 0, 640, 900, 0.08),
    "meeting": (6, 0, 640, 900, 0.06),
    "where": (8, 0, 900, 820, 0.02),
    "closed": (8, 1, 900, 820, 0.02),
    "rest": (9, 0, 1400, 420, 0.01),
}


def main(url, chromium=None) -> int:
    OUT.mkdir(parents=True, exist_ok=True)
    with sync_playwright() as p:
        browser = p.chromium.launch(executable_path=chromium, args=SWIFTSHADER)
        page = browser.new_page()
        errors = []
        page.on("console", lambda m: errors.append(m.text) if m.type == "error" else None)
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.add_init_script("document.addEventListener('readystatechange',()=>{document.documentElement.dataset.still=''})")
        page.goto(url)
        page.wait_for_selector("html.still-ready", timeout=120000)
        for name, (t, lock, w, h, margin) in SHOTS.items():
            data = page.evaluate("a => window.__still(a[0], a[1], a[2], a[3], a[4])", [t, lock, w, h, inset(w, h, margin)])
            image = Image.open(io.BytesIO(base64.b64decode(data.split(",", 1)[1]))).convert("RGBA")
            image.save(OUT / f"still-{name}.webp", "WEBP", quality=80, method=6)
            print(name, (OUT / f"still-{name}.webp").stat().st_size)
        browser.close()
    if errors:
        print("\n".join(errors), file=sys.stderr)
    return 1 if errors else 0


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    sys.exit(main(*sys.argv[1:3]))
