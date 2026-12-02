#!/usr/bin/env bash
# Regenerate every raster export from the single master, branding/babblescribe-mark.svg.
#
# Outputs (git-ignored, under artifacts/branding/):
#   play-store-icon-512.png  512x512, accent background, paper mark, full-bleed square
#                            (Google Play applies its own mask).
# The Android vector drawables, docs/logo.svg, docs/favicon.svg and the server asset are
# hand-synced copies of the same geometry; branding/README.md lists them.
# No docs page needs a PNG fallback, so none is produced.
#
# Requires: rsvg-convert (librsvg), sha256sum.
set -euo pipefail
cd "$(dirname "$0")/.."

MASTER=branding/babblescribe-mark.svg
OUT=artifacts/branding
ACCENT='#156B60'
PAPER='#FAF8F3'
INK='#1B1A17'

command -v rsvg-convert >/dev/null || { echo "rsvg-convert not found (install librsvg2-bin)" >&2; exit 1; }
grep -q "stroke=\"$INK\"" "$MASTER" || { echo "master no longer uses ink $INK" >&2; exit 1; }
mkdir -p "$OUT"

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

# Paper-coloured copy of the master on an accent square. The master keeps its 108 unit
# canvas, so the mark stays inside the central 66 unit safe zone.
sed "s/$INK/$PAPER/g" "$MASTER" | sed -e 's#^<svg [^>]*>##' -e 's#</svg>##' > "$tmp/body.svg"
{
  printf '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108">'
  printf '<rect width="108" height="108" fill="%s"/>' "$ACCENT"
  cat "$tmp/body.svg"
  printf '</svg>'
} > "$tmp/play.svg"
rsvg-convert -w 512 -h 512 "$tmp/play.svg" -o "$OUT/play-store-icon-512.png"

(cd "$OUT" && sha256sum play-store-icon-512.png)
echo "master: $(sha256sum "$MASTER" | cut -d' ' -f1)  $MASTER"
