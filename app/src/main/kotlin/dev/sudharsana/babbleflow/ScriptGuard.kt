package dev.sudharsana.babbleflow

import java.text.Normalizer
import java.util.TreeMap

/**
 * Polished text must keep the scripts the original was written in. The server's `script_guard.py` is the reference, and
 * `cleanup-script-cases.json` is shared with it byte for byte; a differential test proves both give the same verdict and reason.
 *
 * Both texts are NFKC folded first (styled or full width letters count as the plain letters they imitate), then only letters count,
 * grouped by Unicode script ([Character.UnicodeScript], which is not a regex class, so the ICU rule in AGENTS.md invariant 2 is not
 * touched). Digits, punctuation, marks, emoji and spaces are neutral. For the rules below Han, Hiragana and Katakana are one group.
 *
 * This guard catches SCRIPT changes only. A language change inside one script (Hindi to Urdu in Devanagari, English to French) is not
 * caught here; other checks in the caller look at that.
 *
 * 0. Digits only: an output with no letters passes only when it holds a digit and the original, once its English number words are removed,
 *    has fewer than [KEPT_MIN_LETTERS] letters ("seven" polished to "7"). A longer original answered with a bare number is refused.
 * 1. Some script kept: when the original has letters, the output must keep a letter of at least one of the original's groups. This protects
 *    short originals (a one word answer polished to "OK" or ".").
 * 2. Kept: a group with at least [KEPT_MIN_LETTERS] letters in the original must keep its SHARE of the text's letters: at least 60 percent of
 *    its original share (40 percent when the group has fewer than [SHORT_LETTERS] letters). This refuses an answer in another script and
 *    English words rewritten in another script. Shares, not counts, so that removing a retraction or a filler from plain English
 *    ("do not send it, sorry, send it" becomes "Send it.") stays accepted.
 * 3. Not added: a group with no letters in the original may not appear in the output. Up to [LATIN_TOLERANCE] Latin letters pass ("OK", "AM").
 * 4. Kana: an original with at least [KEPT_MIN_LETTERS] kana letters is Japanese and the output must keep at least one kana (Japanese turned into
 *    Chinese keeps its kanji). An original with fewer kana letters is not Japanese: the output may keep the kana it has but may not gain
 *    more (Chinese turned into Japanese). Moving between kanji and kana inside a Japanese original is fine.
 */
object ScriptGuard {
    const val KEPT_MIN_LETTERS=4
    const val SHORT_LETTERS=12
    const val KEPT_PERCENT=60
    const val KEPT_PERCENT_SHORT=40
    const val LATIN_TOLERANCE=2
    const val REFUSAL="Polishing changed the script of your words, so your original words were kept"
    private const val JAPANESE="JAPANESE_CJK"
    private val NUMBER_WORDS=(
        "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen "+
        "twenty thirty forty fifty sixty seventy eighty ninety hundred thousand and "+
        "first second third fourth fifth sixth seventh eighth ninth tenth eleventh twelfth twentieth thirtieth").split(" ").toSet()
    /** The Unicode script name of a letter code point, or null for anything else (and for letters of a neutral script). */
    internal fun scriptName(cp:Int):String? {
        if(!Character.isLetter(cp))return null
        return when(val script=Character.UnicodeScript.of(cp)) {
            Character.UnicodeScript.COMMON,Character.UnicodeScript.INHERITED,Character.UnicodeScript.UNKNOWN->null
            else->script.name
        }
    }
    private fun merged(name:String)=if(name=="HAN" || name=="HIRAGANA" || name=="KATAKANA")JAPANESE else name
    private class Counts(val merged:Map<String,Int>,val fine:Map<String,Int>) {val total=merged.values.sum()}
    private fun counts(text:String):Counts {
        val folded=Normalizer.normalize(text,Normalizer.Form.NFKC)
        val merged=TreeMap<String,Int>();val fine=TreeMap<String,Int>()
        var offset=0
        while(offset<folded.length) {
            val cp=folded.codePointAt(offset);offset+=Character.charCount(cp)
            val name=scriptName(cp) ?: continue
            fine[name]=(fine[name] ?: 0)+1
            val group=merged(name);merged[group]=(merged[group] ?: 0)+1
        }
        return Counts(merged,fine)
    }
    /** Letter counts of [text] by Unicode script name (Han, Hiragana and Katakana apart), after the same NFKC fold as [check]. */
    internal fun fineCounts(text:String):Map<String,Int> = counts(text).fine
    /** ASCII digits with at most one trailing full stop (no regex: a scan test keeps this file free of them). */
    private fun digitsOnly(text:String):Boolean {val body=text.removeSuffix(".");return body.isNotEmpty() && body.all {it in '0'..'9'}}
    /**
     * Circled, parenthesised, full width and similar digit characters read as the digits they imitate (NFKC), so "8" and a circled 8 are the same
     * number. Only a character whose fold is digits (and at most one trailing full stop) is replaced: a fraction sign is not, and superscripts and
     * subscripts are not either ("m²", "cm³" and a footnote mark are not numbers). One function for the number checks and for the digit only
     * rule, so the two can never disagree. Same as the server's fold_digits.
     */
    fun foldDigits(text:String):String {
        val out=StringBuilder(text.length);var offset=0
        while(offset<text.length) {
            val cp=text.codePointAt(offset);offset+=Character.charCount(cp)
            if(cp>127 && cp!=0xB2 && cp!=0xB3 && cp!=0xB9 && cp !in 0x2070..0x209F) {
                val folded=Normalizer.normalize(String(Character.toChars(cp)),Normalizer.Form.NFKC)
                if(folded!=String(Character.toChars(cp)) && digitsOnly(folded)){out.append(folded.trimEnd('.'));continue}
            }
            out.appendCodePoint(cp)
        }
        return out.toString()
    }
    private fun digitOnlyOk(original:String,output:String,totalBefore:Int):Boolean {
        if(!foldDigits(output).codePoints().anyMatch {Character.getType(it)==Character.DECIMAL_DIGIT_NUMBER.toInt()})return false
        var numberLetters=0;val word=StringBuilder()
        fun flush() {if(word.toString() in NUMBER_WORDS)numberLetters+=word.length;word.setLength(0)}
        for(ch in Normalizer.normalize(original,Normalizer.Form.NFKC).lowercase(java.util.Locale.ROOT)) {if(ch in 'a'..'z')word.append(ch) else flush()}
        flush()
        return totalBefore-numberLetters<KEPT_MIN_LETTERS
    }
    /** Null when the output keeps the original's scripts, else a fixed reason: "lost" or "added" plus the group name. Same strings as the server. */
    fun check(original:String,output:String):String? {
        val before=counts(original);val after=counts(output)
        val totalBefore=before.total.toLong();val totalAfter=after.total.toLong()
        if(totalAfter==0L && digitOnlyOk(original,output,before.total))return null
        // Groups are visited in name order (TreeMap), as on the server. Whole number cross multiplication: no float rounding.
        if(totalBefore>0 && before.merged.keys.all {(after.merged[it] ?: 0)==0})return "lost ${before.merged.keys.first()}"
        for((group,count) in before.merged) {
            if(count<KEPT_MIN_LETTERS)continue
            val percent=if(count<SHORT_LETTERS)KEPT_PERCENT_SHORT else KEPT_PERCENT
            if(totalAfter==0L || (after.merged[group] ?: 0).toLong()*totalBefore*100<percent.toLong()*count*totalAfter)return "lost $group"
        }
        for((group,count) in after.merged) {
            if(group !in before.merged && count>(if(group=="LATIN")LATIN_TOLERANCE else 0))return "added $group"
        }
        val kanaBefore=(before.fine["HIRAGANA"] ?: 0)+(before.fine["KATAKANA"] ?: 0)
        val kanaAfter=(after.fine["HIRAGANA"] ?: 0)+(after.fine["KATAKANA"] ?: 0)
        // Japanese turned into Chinese keeps its kanji, so only a missing kana shows it.
        if(kanaBefore>=KEPT_MIN_LETTERS && kanaAfter==0)return "lost "+(if((before.fine["HIRAGANA"] ?: 0)>0)"HIRAGANA" else "KATAKANA")
        // An original with 0 to 3 kana is not Japanese: it may keep the kana it has but not gain more (one stray kana in a Chinese original does not make it Japanese).
        if(kanaBefore<KEPT_MIN_LETTERS && kanaAfter>kanaBefore)return "added "+(if((after.fine["HIRAGANA"] ?: 0)>0)"HIRAGANA" else "KATAKANA")
        return null
    }
}
