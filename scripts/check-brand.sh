#!/usr/bin/env bash
# Fail when a retired product name appears in tracked files. The product is BabbleScribe.
#
# Retired names: murmur, kural, openwhispr, "phone whisper", and the word "babbleflow" (the name
# before 0.17).
# Allowed on purpose:
#   * LICENSE, NOTICE (Apache-2.0 attribution), CHANGELOG.md (history)
#   * licenses/litertlm-THIRD_PARTY_NOTICE.txt: a third party notice shipped byte for byte (it names the
#     hash library murmur3), pinned by ThirdPartyNoticeTest
#   * licenses/onnxruntime-THIRD_PARTY_NOTICE.txt: the same, pinned by OnnxRuntimeNoticeTest
#   * The frozen-format and legacy-fallback files listed in ALLOWED_FILES
#   * docs/BACKUP.md, only inside its "Moving from" migration sections
#   * docs/adr/*.md for "babbleflow" only: ADRs keep the name they were written under
#   * "babbleflow" inside the frozen identifiers in BABBLEFLOW_FROZEN below: the Kotlin package and
#     directory, database file names, Keystore aliases, the secure prefs name, the prefs file
#     name and the .babbleflow backup extension. Backups and encrypted data depend on these.
#   * Any single line carrying the marker "brand-legacy" (a "# brand-legacy" or "// brand-legacy"
#     comment on a legacy-name fallback such as an old environment variable)
# The Turkish word "kural" (rule) is not a brand hit: "kural" followed by a lowercase letter is ignored.
set -euo pipefail
cd "$(dirname "$0")/.."

ALLOWED_FILES=(
  LICENSE
  NOTICE
  CHANGELOG.md
  licenses/litertlm-THIRD_PARTY_NOTICE.txt
  licenses/onnxruntime-THIRD_PARTY_NOTICE.txt
  scripts/check-brand.sh
  scripts/check-listing.sh
  scripts/tests/test_check_listing.py
  app/src/main/kotlin/dev/sudharsana/babbleflow/LegacyFormat.kt
  app/src/test/kotlin/dev/sudharsana/babbleflow/LegacyFormatTest.kt
)
excludes=()
for f in "${ALLOWED_FILES[@]}"; do excludes+=(":(exclude)$f"); done

pattern='(?i)murmur|openwhispr|phone whisper|(?-i:[Kk]ural(?![a-zçğıöşüâîû])|KURAL)'

# Frozen identifiers that keep the old name. Each is removed from a line before it is judged, so a
# user facing "BabbleFlow" on the same line still fails.
BABBLEFLOW_FROZEN='dev\.sudharsana\.babbleflow|dev/sudharsana/babbleflow|babbleflow-(history|note-labels|note-versions|usage)(\.db)?|babbleflow_(transcript_history_v1|api_key_encryption|secure)|FILE = "babbleflow"|\.babbleflow(voice)?\b'

# docs/BACKUP.md may name the old apps inside its "Moving from" sections only. Collect them as
# "start:end" line ranges separated by spaces.
ranges=""
if [[ -f docs/BACKUP.md ]]; then
  ranges=$(awk '
    function close_range(last) { if (start) { printf "%d:%d ", start, last; start = 0 } }
    /^## / { close_range(NR - 1) }
    /^## Moving from/ { start = NR }
    END { close_range(NR) }' docs/BACKUP.md)
fi

# Drop hits inside a "Moving from" section of docs/BACKUP.md. Reads "path:line:text" on stdin.
outside_migration_sections() {
  awk -F: -v ranges="$ranges" '
    BEGIN { n = split(ranges, r, " ") }
    {
      if ($1 == "docs/BACKUP.md") {
        for (i = 1; i <= n; i++) { split(r[i], b, ":"); if ($2 + 0 >= b[1] && $2 + 0 <= b[2]) next }
      }
      print
    }'
}

retired=$(git grep -n -I -P "$pattern" -- . "${excludes[@]}" | grep -v 'brand-legacy' | outside_migration_sections || true)

# "babbleflow" as a whole word. ADRs keep it as history. Frozen identifiers are removed before judging.
renamed=$(git grep -n -I -i -P '\bbabbleflow\b' -- . "${excludes[@]}" ':(exclude)docs/adr' | grep -v 'brand-legacy' |
  outside_migration_sections |
  python3 -c '
import re, sys
frozen = re.compile(sys.argv[1])
word = re.compile(r"\bbabbleflow\b", re.I)
for line in sys.stdin:
    text = line.split(":", 2)[2] if line.count(":") >= 2 else line
    if word.search(frozen.sub("", text)):
        sys.stdout.write(line)
' "$BABBLEFLOW_FROZEN" || true)

offenders=$(printf '%s\n%s\n' "$retired" "$renamed" | sed '/^$/d')

if [[ -n "$offenders" ]]; then
  echo "Retired product names found (use BabbleScribe, or mark a legacy fallback line with brand-legacy):" >&2
  echo "$offenders" >&2
  echo "$(printf '%s\n' "$offenders" | wc -l) offenders" >&2
  exit 1
fi
echo "check-brand: 0 offenders"
