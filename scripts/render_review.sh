#!/usr/bin/env bash
# Renders the app's screens twice, once from a base commit and once from the current checkout, and writes a side by side page for the owner to review.
#
#   scripts/render_review.sh [--base REF] [--family NAME] [--configs LIST] [--no-before]
#
# Output, under artifacts/review/ (never committed):
#   before/<config>/<screen>.png   the base commit (default origin/main)
#   after/<config>/<screen>.png    the current checkout
#   index.md                       one table per config, Before beside After, for every screen both runs drew
#
# The screens come from WholeAppLayoutAuditTest with BABBLE_UI_CAPTURE set: it opens every screen and pop-up on a synthetic populated phone and draws
# the activity with every open window over it (ScreenCapture), at a fixed clock. A config is one test of that class:
#   normalLight, normalDark          412 by 892, font scale 1.0, light and dark
#   ownerFontScale                   412 by 892, font scale 1.15, the owner's setting
#   landscapeLargeText               640 by 320 landscape, font scale 2.0
#   narrowLightLargeText             320 wide, font scale 2.0
# The default is the first four. --family keeps only the screens of one family, the set the owner signs off.
#
# Only the owner review set is committed: copy the pictures you want from artifacts/review/after into docs/screenshots/finished-look/<family>/.
# These are Robolectric renders, not phone evidence (docs/UI-THEME.md). Needs the toolchain from AGENTS.md (JAVA_HOME, ANDROID_HOME).
set -euo pipefail

BASE="origin/main"
FAMILY=""
CONFIGS="normalLight normalDark ownerFontScale landscapeLargeText"
BEFORE=1

while [ $# -gt 0 ]; do
  case "$1" in
    --base) BASE="$2"; shift 2 ;;
    --family) FAMILY="$2"; shift 2 ;;
    --configs) CONFIGS="$2"; shift 2 ;;
    --no-before) BEFORE=0; shift ;;
    -h|--help) sed -n '2,24p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

ROOT="$(git rev-parse --show-toplevel)"
OUT="$ROOT/artifacts/review"
HARNESS="app/src/test/kotlin/dev/sudharsana/babbleflow/ScreenCapture.kt"

# The screens that belong to each family: a shell pattern per screen file name, without the extension.
case "$FAMILY" in
  "") PATTERNS="*" ;;
  settings) PATTERNS="settings speech polishing writing typing more models flow welcome speaker-flow polish-style polish-flow snippets typing-* more-* flow-*" ;;
  pickers) PATTERNS="*-dialog *-picker *-sheet transcribe-again-dialog" ;;
  note) PATTERNS="transcript-detail transcript-detail-bottom transcribe-again-dialog history history-bottom" ;;
  home) PATTERNS="home home-bottom" ;;
  flows-firstrun-insights) PATTERNS="flow polish-flow speaker-flow welcome insights insights-bottom setup" ;;
  *) echo "unknown family: $FAMILY (settings, pickers, note, home, flows-firstrun-insights)" >&2; exit 2 ;;
esac

run_audit() { # $1 = checkout directory
  local dir="$1" filters=()
  for config in $CONFIGS; do filters+=(--tests "dev.sudharsana.babbleflow.WholeAppLayoutAuditTest.$config"); done
  rm -rf "$dir/artifacts/ui-audit"
  # The audit fails on layout problems it does not know. A review render wants the pictures either way, so record mode keeps it from failing.
  (cd "$dir" && BABBLE_UI_CAPTURE=1 BABBLE_AUDIT_RECORD=1 ./gradlew :app:testOssDebugUnitTest "${filters[@]}" --console=plain)
}

collect() { # $1 = checkout directory, $2 = destination (before or after)
  local src="$1/artifacts/ui-audit" dest="$OUT/$2"
  rm -rf "$dest"; mkdir -p "$dest"
  local cfg cfg_dir file name keep pattern
  for cfg_dir in "$src"/*/; do
    [ -d "$cfg_dir" ] || continue
    cfg="$(basename "$cfg_dir")"
    case "$cfg" in capture-test) continue ;; esac
    mkdir -p "$dest/$cfg"
    for file in "$cfg_dir"*.png; do
      [ -f "$file" ] || continue
      name="$(basename "$file" .png)"; keep=0
      for pattern in $PATTERNS; do
        # shellcheck disable=SC2254
        case "$name" in $pattern) keep=1 ;; esac
      done
      if [ "$keep" = 1 ]; then cp "$file" "$dest/$cfg/$name.png"; fi
    done
  done
}

mkdir -p "$OUT"

if [ "$BEFORE" = 1 ]; then
  if ! git -C "$ROOT" cat-file -e "$BASE:$HARNESS" 2>/dev/null; then
    echo "The base $BASE has no $HARNESS, so it cannot draw screens. Use a base that includes the measurement harness (finished look PR 2), or pass --no-before." >&2
    exit 1
  fi
  TMP="$(mktemp -d "${TMPDIR:-/tmp}/render-review-XXXXXX")"
  cleanup() { git -C "$ROOT" worktree remove --force "$TMP/base" >/dev/null 2>&1 || true; rm -rf "$TMP"; }
  trap cleanup EXIT
  git -C "$ROOT" worktree add --detach "$TMP/base" "$BASE" >/dev/null
  echo "Rendering the base ($BASE, $(git -C "$TMP/base" rev-parse --short HEAD))"
  run_audit "$TMP/base"
  collect "$TMP/base" before
fi

echo "Rendering the current checkout ($(git -C "$ROOT" rev-parse --short HEAD))"
run_audit "$ROOT"
collect "$ROOT" after

python3 -I - "$OUT" "$BASE" "$FAMILY" "$BEFORE" <<'PY'
import sys
from pathlib import Path

out, base, family, before = Path(sys.argv[1]), sys.argv[2], sys.argv[3], sys.argv[4] == "1"
lines = ["# Review render", "", f"Before: `{base}`. After: the current checkout." if before else "After: the current checkout.", ""]
if family:
    lines += [f"Family: `{family}`", ""]
lines += ["Robolectric renders, not phone evidence. A pop-up is drawn over its screen.", ""]
after = out / "after"
for cfg in sorted(p.name for p in after.iterdir() if p.is_dir()) if after.exists() else []:
    shots = sorted(p.stem for p in (after / cfg).glob("*.png"))
    if not shots:
        continue
    lines += [f"## {cfg}", ""]
    lines += ["| Screen | Before | After |", "|---|---|---|"] if before else ["| Screen | After |", "|---|---|"]
    for name in shots:
        a = f"![after](after/{cfg}/{name}.png)"
        if before:
            b = f"![before](before/{cfg}/{name}.png)" if (out / "before" / cfg / f"{name}.png").exists() else "not drawn"
            lines.append(f"| {name} | {b} | {a} |")
        else:
            lines.append(f"| {name} | {a} |")
    lines.append("")
(out / "index.md").write_text("\n".join(lines))
print(f"Wrote {out / 'index.md'}")
PY
