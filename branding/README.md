# BabbleScribe identity

## The mark

A speech bubble with a sound wave inside it: words (the bubble) made from voice (the wave). It is stroke only, with round caps and joins, so it works in one colour everywhere.

Master: `babblescribe-mark.svg`. Ink on transparent, 108 by 108 canvas, stroke width 4.5. Do not edit the geometry in any copy; change the master and sync the copies.

## Palette

| Role | Light | Dark |
| --- | --- | --- |
| App paper and launcher mark | `#FAF8F3` | text `#F3F1E9` |
| App ink | `#243832` | |
| App background | `#FAF8F3` | `#121C19` |
| App teal (launcher, splash, primary controls) | `#156B60` | `#92D5C4` |
| Existing docs site ink blue | `#2E4A7D` | `#7E9BD0` |

The app's full palette and placement rules are in `docs/UI-THEME.md`. The existing docs site keeps its own colours until its next visual update. The master SVG stays ink on transparent; exported launcher artwork uses the app palette.

## Safe zone

The artwork, including strokes and the tail, fits inside a circle of radius 28.8 units around the canvas centre (54, 54). That leaves 1.2 units inside the 30 unit circle, which is the 60 unit diameter that every consumer needs:

* Adaptive launcher icon: the 66 unit safe zone has room to spare under circle, squircle and other masks.
* Android 12 splash: the icon canvas is 240dp with a 160dp visible circle. The mark spans about 128dp, inside it.
* Measured by rasterising the master at 1080 px and checking every non-transparent pixel: maximum radius 28.80 units.

## Where the mark lives

| File | Form |
| --- | --- |
| `branding/babblescribe-mark.svg` | Master, ink |
| `app/src/main/res/drawable/ic_launcher_foreground.xml` | Launcher foreground, paper strokes |
| `app/src/main/res/drawable/ic_launcher_monochrome.xml` | Themed icon layer, single colour |
| `app/src/main/res/values/colors.xml`, `ic_launcher_background` | Accent launcher background |
| `app/src/main/res/drawable/splash_mark.xml`, `splash_mark_animated.xml`, `animator/splash_wave_draw.xml` | Splash, wave draws on in 600 ms |
| `app/src/main/res/drawable/ic_brand_mark.xml` | Home header, cropped to the artwork and tinted in code |
| `docs/logo.svg`, `docs/favicon.svg` | Docs site (favicon follows dark mode) |

The vector drawables use the same path data as the master. Android `pathData` accepts SVG arcs.

## Exports

`scripts/export-logo.sh` regenerates the raster exports from the master into `artifacts/branding/` (git-ignored): the 512 px Play Store icon (accent background, paper mark, full-bleed square) and prints SHA-256 sums. Run it before a Play Store upload.

The notification small icon stays `ic_mic`. At 24 px the wave inside the bubble blurs into a blob, so the mark does not read as a status icon.
