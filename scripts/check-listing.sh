#!/usr/bin/env bash
# Check the Google Play listing text against the rules in docs/adr/0007-play-closed-test.md section 8.
#
#   scripts/check-listing.sh                 check every language folder under play/listing
#   scripts/check-listing.sh ROOT            the same for another listing root (a folder holding en-US)
#   scripts/check-listing.sh DIR [LOCALE]    check one folder; LOCALE defaults to the folder name, else en-US
#
# Rules, for every language:
#   * title.txt <= 30, short_description.txt <= 80, full_description.txt <= 4000 characters
#   * the title starts with BabbleScribe, one word with exactly that case
#   * no language learning or translation wording, no retired product names, no "tidy" or "Clean up" for polishing
#   * no language named and no "multilingual" in the short description or the first paragraph
#   * the last line of the full description is that language's disclaimer
#   * no dashes as separators, no superlatives or claims Play forbids, no emoji, no ALL CAPS words
# English only: the short and full descriptions lead with "Private voice typing", the provider is named only as
# "ElevenLabs speech to text", and "free" appears only as "free and open source" in the full description.
# In every language the word for "free of charge" stays out of the title and the short description.
set -euo pipefail
export LC_ALL=C.UTF-8
cd "$(dirname "$0")/.."

# The folder names Google Play uses, one for each language the app ships in.
LOCALES=(en-US es-ES fr-FR it-IT ja-JP pt-BR ru-RU tr-TR zh-CN)

# Forbidden wording, matched anywhere in any file, ignoring case. LanguageNeutralWordingTest reads this line too.
forbidden='\bbabbel|language learning|learn(ing)? (a |new )?languages?|translat|\btutor|fluency|\blessons?\b|practi[sc]e speaking|babbleflow|murmur|kural|openwhispr|phone whisper'
claims='\bbest\b|#1|number one|number 1|\bfastest\b|most accurate|\bperfect(ly)?\b|flawless|guaranteed|100 ?%|top[ -]rated|award|download now|install now|\bfree\b|\bnew\b|\bsale\b|\bhot\b'
tidying='\btid(y|ies|ied|ying)\b|clean(s|ed|ing)?[ -]?up'
langs='english|tamil|hindi|spanish|french|german|italian|portuguese|russian|japanese|chinese|mandarin|korean|arabic|turkish|bengali|telugu|malayalam|kannada|urdu'

# The same rules in each language: disclaimer, turning text between languages or learning one, claims, the words for
# "free of charge", the retired polishing words, and the language names that must not lead.
rules_for() {
  DISCLAIMER='' banned='' boast='' gratis='' erase='' names=''
  case "$1" in
    en-US)
      DISCLAIMER='Not affiliated with ElevenLabs, OpenAI, OpenRouter, Groq, Anthropic or Google.' ;;
    es-ES)
      DISCLAIMER='Sin relación de afiliación con ElevenLabs, OpenAI, OpenRouter, Groq, Anthropic ni Google.'
      banned='traduc|aprend\w* (un |nuevos )?idiomas?'
      boast='\b(el|la) mejor\b|número 1|n\.º ?1|descarga ya|descárgala'
      gratis='\bgratis\b|gratuit'
      erase='limpi(a|ar|eza)'
      names='inglés|español|tamil|hindi|multilingüe|plurilingüe' ;;
    fr-FR)
      DISCLAIMER='Sans affiliation avec ElevenLabs, OpenAI, OpenRouter, Groq, Anthropic ni Google.'
      banned='tradu|apprendre (une |des |les )?(nouvelles )?langues?'
      boast='meilleure?s?\b|numéro 1|n° ?1|téléchargez maintenant'
      gratis='gratuit'
      erase='nettoy'
      names='anglais|français|tamoul|hindi|multilingue|plurilingue' ;;
    it-IT)
      DISCLAIMER='Non affiliata a ElevenLabs, OpenAI, OpenRouter, Groq, Anthropic o Google.'
      banned='tradu|tradurre|impar\w* (una |le )?(nuove )?lingu'
      boast='migliore|numero 1|scarica (ora|subito)'
      gratis='\bgratis\b|gratuit'
      erase='pulizia|ripulis'
      names='inglese|italiano|tamil|hindi|multilingue|plurilingue' ;;
    ja-JP)
      DISCLAIMER='ElevenLabs、OpenAI、OpenRouter、Groq、Anthropic、Google との提携関係はありません。'
      banned='翻訳|語学|言語学習'
      boast='最高|最強|No\.? ?1|ナンバーワン|今すぐダウンロード'
      gratis='無料'
      erase='クリーンアップ'
      names='英語|日本語|タミル語|ヒンディー語|多言語' ;;
    pt-BR)
      DISCLAIMER='Sem afiliação com ElevenLabs, OpenAI, OpenRouter, Groq, Anthropic ou Google.'
      banned='tradu|aprend\w* (um |novos )?idiomas?'
      boast='\b(o|a) melhor\b|número 1|baixe (já|agora)'
      gratis='\bgr[aá]tis\b|gratuit'
      erase='limpeza|limpar'
      names='inglês|português|tâmil|híndi|multilíngue|plurilíngue' ;;
    ru-RU)
      DISCLAIMER='Приложение не связано с ElevenLabs, OpenAI, OpenRouter, Groq, Anthropic или Google.'
      banned='перев[ео]|изуч\w* (\w+ )?язык'
      boast='(?<![а-яё])лучш|номер 1|№ ?1|скачайте сейчас|скачайте бесплатно'
      gratis='бесплатн'
      erase='очист|очищ'
      names='английск|русск|тамильск|хинди|многоязыч' ;;
    tr-TR)
      DISCLAIMER='ElevenLabs, OpenAI, OpenRouter, Groq, Anthropic veya Google ile bağlantılı değildir.'
      banned='çev[iİ]r|tercüme|d[iİ]l öğren'
      boast='(?<!\p{L})en [iİ]y[iİ](?!\p{L})|b[iİ]r numara|hemen [iİ]nd[iİ]r'
      gratis='ücretsiz|bedava'
      erase='temizl'
      names='[iİ]ngilizce|türkçe|tamilce|h[iİ]ntçe|çok d[iİ]ll[iİ]' ;;
    zh-CN)
      DISCLAIMER='本应用与 ElevenLabs、OpenAI、OpenRouter、Groq、Anthropic 和 Google 无任何关联。'
      banned='翻译|语言学习|学习语言|外语学习|学外语'
      boast='最好|最佳|最强|第一名|排名第一|立即下载'
      gratis='免费'
      erase='清理'
      names='英语|英文|中文|汉语|泰米尔|印地语|多语言' ;;
    *) return 1 ;;
  esac
}

errors=0
where=check-listing
fail() { echo "$where: $*" >&2; errors=$((errors + 1)); }

# Report every match of pattern $2 in text $3 under the message $1.
forbid() {
  local hit line
  [[ -n "$2" ]] || return 0
  if hit=$(printf '%s\n' "$3" | grep -o -i -P -e "$2"); then
    while IFS= read -r line; do fail "$1: $line"; done <<<"$hit"
  fi
}

check_dir() {
  local dir=$1 locale=$2 f title short full all lead first_paragraph last body hit line claimed
  where="check-listing: $locale"
  rules_for "$locale" || { fail "unknown listing language; expected one of: ${LOCALES[*]}"; return; }

  local missing=0
  for f in title.txt short_description.txt full_description.txt; do
    [[ -f "$dir/$f" ]] || { fail "$dir/$f is missing"; missing=1; }
  done
  ((missing == 0)) || return 0

  # $(...) drops the trailing newline, so ${#var} counts the characters Play counts.
  title=$(<"$dir/title.txt")
  short=$(<"$dir/short_description.txt")
  full=$(<"$dir/full_description.txt")

  ((${#title} <= 30)) || fail "title is ${#title} characters, the limit is 30"
  ((${#short} <= 80)) || fail "short description is ${#short} characters, the limit is 80"
  ((${#full} <= 4000)) || fail "full description is ${#full} characters, the limit is 4000"
  [[ -n "$title" && -n "$short" && -n "$full" ]] || fail "a listing file is empty"
  [[ "$title" != *$'\n'* && "$short" != *$'\n'* ]] || fail "title and short description must be one line"
  [[ "$title" == BabbleScribe* ]] || fail "the title must name BabbleScribe first"

  all=$(printf '%s\n%s\n%s\n' "$title" "$short" "$full")
  first_paragraph=$(awk 'NF == 0 { exit } { print }' <<<"$full")
  lead=$(printf '%s\n%s\n' "$short" "$first_paragraph")

  forbid "forbidden term" "$forbidden${banned:+|$banned}" "$all"
  forbid "do not call polishing that" "$tidying${erase:+|$erase}" "$all"

  # The product name is one word with exactly this case.
  if hit=$(printf '%s\n' "$all" | grep -o -i -P 'babble[ \-]?scribe' | grep -v -x 'BabbleScribe'); then
    while IFS= read -r line; do fail "write BabbleScribe as one word, found \"$line\""; done <<<"$hit"
  fi

  # The app is language neutral up front.
  grep -q -i 'multilingual' <<<"$lead" && fail "\"multilingual\" must not appear in the short description or the first paragraph"
  forbid "no language is named in the short description or first paragraph" "\\b($langs)\\b${names:+|$names}" "$lead"

  last=$(awk 'NF { line = $0 } END { print line }' <<<"$full")
  [[ "$last" == "$DISCLAIMER" ]] || fail "the last line of the full description must be exactly: $DISCLAIMER"
  body=$(printf '%s\n' "$all" | grep -v -x -F "$DISCLAIMER" || true)

  if [[ "$locale" == en-US ]]; then
    [[ "$short" == "Private voice typing"* ]] || fail "the short description must start with \"Private voice typing\""
    [[ "$full" == "Private voice typing"* ]] || fail "the full description must start with \"Private voice typing\""
    # The provider is named only as compatibility. The list of cloud key services names it beside the others.
    grep -q 'ElevenLabs speech to text' <<<"$body" || fail "name the provider as \"ElevenLabs speech to text\""
    if grep -q -P 'ElevenLabs(?! speech to text)' <<<"$body"; then
      fail "ElevenLabs may only appear as \"ElevenLabs speech to text\" or in the disclaimer"
    fi
  fi

  # Plain language. No dashes as separators.
  if grep -q -P ' [-\x{2013}\x{2014}] |[\x{2012}-\x{2015}]|--' <<<"$all"; then
    fail "no dashes as separators"
  fi
  # Claims and calls to action that Play's metadata policy rejects. "free and open source" states the licence, not a price.
  claimed=$(printf '%s\n%s\n%s\n' "$title" "$short" "$(sed -E 's/\b[Ff]ree and open source\b//g' <<<"$full")")
  # The English list holds everyday words of other languages (Spanish "sale"), so those get only its marks.
  local marks=$claims
  [[ "$locale" == en-US ]] || marks='#1|100 ?%|\bbest\b'
  forbid "claim Play does not allow" "$marks${boast:+|$boast}" "$claimed"
  forbid "claim Play does not allow" "$gratis" "$(printf '%s\n%s\n' "$title" "$short")"
  if grep -q -P '[\x{1F000}-\x{1FAFF}\x{2600}-\x{27BF}\x{FE0F}]' <<<"$all"; then
    fail "no emoji"
  fi
  if hit=$(printf '%s\n' "$all" | grep -o -P '(?<![A-Za-z])[A-Z]{4,}(?![A-Za-z])' | grep -v -x -e FUTO -e HTTPS); then
    while IFS= read -r line; do fail "no ALL CAPS words: $line"; done <<<"$hit"
  fi
  sizes+=("$locale: title ${#title}, short ${#short}, full ${#full}")
}

sizes=()
target=${1:-play/listing}
if [[ -d "$target/en-US" ]]; then
  for locale in "${LOCALES[@]}"; do
    if [[ -d "$target/$locale" ]]; then check_dir "$target/$locale" "$locale"
    else where=check-listing; fail "$target/$locale is missing"; fi
  done
  # A folder with another name would be uploaded unchecked.
  for entry in "$target"/*; do
    name=${entry##*/}
    [[ " ${LOCALES[*]} " == *" $name "* ]] || { where=check-listing; fail "unexpected entry $entry; expected one of: ${LOCALES[*]}"; }
  done
else
  locale=${2:-$(basename "$target")}
  [[ -n "${2:-}" || " ${LOCALES[*]} " == *" $locale "* ]] || locale=en-US
  check_dir "$target" "$locale"
fi

if ((errors > 0)); then
  echo "check-listing: $errors problem(s)" >&2
  exit 1
fi
printf 'check-listing: ok (%s)\n' "${sizes[@]}"
