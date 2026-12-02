#!/usr/bin/env bash
# Check the Google Play listing text against the rules in docs/adr/0007-play-closed-test.md section 8.
#
#   scripts/check-listing.sh [DIR]    DIR defaults to play/listing/en-US
#
# Rules:
#   * title.txt <= 30, short_description.txt <= 80, full_description.txt <= 4000 characters
#   * the title names BabbleScribe; the short and full descriptions lead with "Private voice typing"
#   * "BabbleScribe" is one word with exactly that case
#   * no language learning or translation wording, no retired product names
#   * no language named and no "multilingual" in the short description or the first paragraph
#   * the provider is named only as "ElevenLabs speech to text", plus the closing disclaimer line
#   * no dashes as separators, no superlatives or claims Play forbids, no emoji, no ALL CAPS words
set -euo pipefail
export LC_ALL=C.UTF-8
cd "$(dirname "$0")/.."

dir="${1:-play/listing/en-US}"
errors=0
fail() { echo "check-listing: $*" >&2; errors=$((errors + 1)); }

DISCLAIMER='Not affiliated with ElevenLabs, OpenAI, OpenRouter, Groq, Anthropic or Google.'

files=(title.txt short_description.txt full_description.txt)
for f in "${files[@]}"; do
  [[ -f "$dir/$f" ]] || { fail "$dir/$f is missing"; }
done
((errors == 0)) || exit 1

# $(...) drops the trailing newline, so ${#var} counts the characters Play counts.
title=$(<"$dir/title.txt")
short=$(<"$dir/short_description.txt")
full=$(<"$dir/full_description.txt")

((${#title} <= 30)) || fail "title is ${#title} characters, the limit is 30"
((${#short} <= 80)) || fail "short description is ${#short} characters, the limit is 80"
((${#full} <= 4000)) || fail "full description is ${#full} characters, the limit is 4000"
[[ -n "$title" && -n "$short" && -n "$full" ]] || fail "a listing file is empty"
[[ "$title" != *$'\n'* && "$short" != *$'\n'* ]] || fail "title and short description must be one line"

[[ "$title" == *BabbleScribe* ]] || fail "the title must name BabbleScribe"
[[ "$short" == "Private voice typing"* ]] || fail "the short description must start with \"Private voice typing\""
[[ "$full" == "Private voice typing"* ]] || fail "the full description must start with \"Private voice typing\""

all=$(printf '%s\n%s\n%s\n' "$title" "$short" "$full")
first_paragraph=$(awk 'NF == 0 { exit } { print }' <<<"$full")
lead=$(printf '%s\n%s\n' "$short" "$first_paragraph")

# Forbidden wording, matched anywhere in any file, ignoring case.
forbidden='\bbabbel|language learning|learn(ing)? (a |new )?languages?|translat|\btutor|fluency|\blessons?\b|practi[sc]e speaking|babbleflow|murmur|kural|openwhispr|phone whisper'
if hit=$(printf '%s\n' "$all" | grep -n -i -o -P "$forbidden"); then
  while IFS= read -r line; do fail "forbidden term: $line"; done <<<"$hit"
fi

# The product name is one word with exactly this case.
if hit=$(printf '%s\n' "$all" | grep -o -i -P 'babble[ \-]?scribe' | grep -v -x 'BabbleScribe'); then
  while IFS= read -r line; do fail "write BabbleScribe as one word, found \"$line\""; done <<<"$hit"
fi

# The app is language neutral up front.
grep -q -i 'multilingual' <<<"$lead" && fail "\"multilingual\" must not appear in the short description or the first paragraph"
langs='english|tamil|hindi|spanish|french|german|italian|portuguese|russian|japanese|chinese|mandarin|korean|arabic|turkish|bengali|telugu|malayalam|kannada|urdu'
if hit=$(printf '%s\n' "$lead" | grep -o -i -w -P "$langs"); then
  while IFS= read -r line; do fail "no language is named in the short description or first paragraph: $line"; done <<<"$hit"
fi

# The provider is named only as compatibility, and the disclaimer closes the description.
last=$(awk 'NF { line = $0 } END { print line }' <<<"$full")
[[ "$last" == "$DISCLAIMER" ]] || fail "the last line of the full description must be exactly: $DISCLAIMER"
body=$(printf '%s\n' "$all" | grep -v -x -F "$DISCLAIMER" || true)
grep -q 'ElevenLabs speech to text' <<<"$body" || fail "name the provider as \"ElevenLabs speech to text\""
if hit=$(printf '%s\n' "$body" | grep -o -P 'ElevenLabs(?! speech to text)'); then
  fail "ElevenLabs may only appear as \"ElevenLabs speech to text\" or in the disclaimer"
fi

# Plain language. No dashes as separators.
if grep -q -P ' [-\x{2013}\x{2014}] |[\x{2013}\x{2014}]|--' <<<"$all"; then
  fail "no dashes as separators"
fi
# Claims and calls to action that Play's metadata policy rejects.
claims='\bbest\b|#1|number one|\bfastest\b|most accurate|\bperfect(ly)?\b|flawless|guaranteed|100 ?%|top[ -]rated|award|download now|install now|\bfree\b|\bnew\b|\bsale\b|\bhot\b'
if hit=$(printf '%s\n' "$all" | grep -o -i -P "$claims"); then
  while IFS= read -r line; do fail "claim Play does not allow: $line"; done <<<"$hit"
fi
if grep -q -P '[\x{1F000}-\x{1FAFF}\x{2600}-\x{27BF}\x{FE0F}]' <<<"$all"; then
  fail "no emoji"
fi
if hit=$(printf '%s\n' "$all" | grep -o -P '\b[A-Z]{4,}\b' | grep -v -x -e FUTO); then
  while IFS= read -r line; do fail "no ALL CAPS words: $line"; done <<<"$hit"
fi

if ((errors > 0)); then
  echo "check-listing: $errors problem(s)" >&2
  exit 1
fi
echo "check-listing: ok (title ${#title}, short ${#short}, full ${#full})"
