#!/usr/bin/env python3
"""Make the screen pictures and the font subset the landing page uses.

    python3 -I site/stage/make_assets.py FRAMED_PICTURES_DIR

FRAMED_PICTURES_DIR holds the 1080x1920 store pictures (phone-01-floating-mic.png and so on). Only the phone
screen is cut out of each, without caption or frame. The other screens come from docs/screenshots/readme.
Needs Pillow, fontTools and brotli. Never use phone-05-polishing.png: it shows an internal address.
"""
import io
import sys
from pathlib import Path

from fontTools import subset
from fontTools.ttLib import TTFont
from fontTools.varLib import instancer
from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parent.parent.parent
IMG = ROOT / "site" / "assets" / "img"
README = ROOT / "docs" / "screenshots" / "readme"
FONTS = ROOT / "site" / "assets" / "fonts"
SIZE = (540, 1170)


def save(image: Image.Image, name: str, size=SIZE, quality=82) -> None:
    image.convert("RGB").resize(size, Image.LANCZOS).save(IMG / f"{name}.webp", "WEBP", quality=quality, method=6)


def framed_screen(path: Path) -> Image.Image:
    """The screen inside the drawn frame, squared at the corners and lengthened to the 9:19.5 phone."""
    shot = Image.open(path).convert("RGB").crop((150, 318, 930, 1878))
    w, h = shot.size
    px = shot.load()
    radius = 60
    for y in list(range(radius)) + list(range(h - radius, h)):
        dy = radius - y if y < radius else y - (h - 1 - radius)
        inset = int(radius - max(radius * radius - dy * dy, 0) ** 0.5) + 3
        for x in range(inset):
            px[x, y] = px[inset, y]
            px[w - 1 - x, y] = px[w - 1 - inset, y]
    for y in range(5):
        for x in range(w):
            px[x, y] = px[x, 6]
            px[x, h - 1 - y] = px[x, h - 7]
    full = round(w * SIZE[1] / SIZE[0])
    top = 40
    out = Image.new("RGB", (w, full))
    out.paste(shot, (0, top))
    out.paste(shot.crop((0, 0, w, 1)).resize((w, top)), (0, 0))
    out.paste(shot.crop((0, h - 1, w, h)).resize((w, full - h - top)), (0, top + h))
    return out


def screens(framed: Path) -> None:
    save(Image.open(README / "home.png"), "screen-home")
    words = Image.open(README / "voice-keyboard.png").convert("RGB")
    save(words, "screen-words")
    empty = words.copy()
    # The same screen before the words arrive: the message box without its text.
    ImageDraw.Draw(empty).rectangle((56, 136, 486, 250), fill=empty.getpixel((52, 130)))
    save(empty, "screen-empty")
    save(Image.open(README / "note.png"), "screen-note")
    save(framed_screen(framed / "phone-01-floating-mic.png"), "screen-floating")
    save(framed_screen(framed / "phone-02-voice-keyboard.png"), "screen-keyboard")
    save(framed_screen(framed / "phone-06-meeting-speakers.png"), "screen-meeting")
    save(Image.open(README / "notes.png"), "shot-notes", (360, 780), 78)
    save(Image.open(README / "speech-flow.png"), "shot-flow", (360, 780), 78)


def font() -> None:
    """A Latin subset of the app's own Inter, with the weights the page uses."""
    source = TTFont(ROOT / "app" / "src" / "main" / "res" / "font" / "inter.ttf")
    part = instancer.instantiateVariableFont(source, {"opsz": (14, 32), "wght": (400, 700)})
    buffer = io.BytesIO()
    part.save(buffer)
    part = TTFont(buffer, recalcTimestamp=False)
    options = subset.Options()
    options.flavor = "woff2"
    options.layout_features = ["kern", "liga", "calt", "ccmp", "locl", "mark", "mkmk", "tnum"]
    options.name_IDs = ["*"]
    options.recalc_timestamp = False
    tool = subset.Subsetter(options)
    tool.populate(unicodes=[*range(0x20, 0x7F), 0xA0, 0xA9, 0xB7, 0x2018, 0x2019, 0x201C, 0x201D, 0x2026, 0x2212])
    tool.subset(part)
    part.flavor = "woff2"
    part.recalcTimestamp = False
    part.save(FONTS / "inter-latin.woff2")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    IMG.mkdir(parents=True, exist_ok=True)
    FONTS.mkdir(parents=True, exist_ok=True)
    screens(Path(sys.argv[1]))
    font()
