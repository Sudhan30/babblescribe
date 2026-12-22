package dev.sudharsana.babbleflow

/**
 * Did a polished text act on the spoken corrections that [NegationRules] excuses? "Thursday, no, Friday" excuses the "no", but an answer of
 * "Thursday or Friday" is not what the speaker meant. A phone side check only (ADR-009): the server has no such rule, so it lives apart from the
 * mirrored [NegationRules] and their shared fixtures. Days, months and numbers, with or without a cue ("no sorry").
 *
 * A correction is refused only when the retracted value still stands and either the new value is gone or the two are now offered together
 * ("X or Y", "X, Y", "X and Y", "X & Y", "X/Y", "X to Y", "X-Y" with any dash, and each of these in reverse order). An answer that keeps the "no" between them passes. When in doubt, it passes.
 *
 * No regex: each text is read into words once and every look ahead or back is a few words, so the cost grows with the length of the text.
 */
internal object SpokenCorrections {
    private const val WORD = 0
    private const val DAY = 1
    private const val MONTH = 2
    private const val NUMBER = 3

    /** [gap] is what stands before the token, blanks left out (a line break stays). [one] marks the written word "one": "no one" is a negation. */
    private class Token(val key: String, val kind: Int, val gap: String, val one: Boolean = false)
    private data class Fix(val x: String, val y: String)

    private val DAYS = "monday tuesday wednesday thursday friday saturday sunday".split(" ")
    private val MONTHS = "january february march april may june july august september october november december".split(" ")
    // Only short forms that are not everyday words ("wed", "sat", "sun" and "mar" are left out).
    private val SHORT = mapOf("mon" to "monday", "tue" to "tuesday", "tues" to "tuesday", "thu" to "thursday", "thur" to "thursday", "thurs" to "thursday", "fri" to "friday",
        "jan" to "january", "feb" to "february", "apr" to "april", "aug" to "august", "sep" to "september", "sept" to "september", "oct" to "october", "nov" to "november", "dec" to "december")
    private val SMALL = "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen".split(" ")
    private val TENS = "twenty thirty forty fifty sixty seventy eighty ninety".split(" ")
    private val CUES = setOf("wait", "sorry", "actually")
    private val JOINERS = setOf("or", "and", "to")
    private const val JOINING = ",/&-–—"
    /** Words that may sit between two offered values without changing what is offered. */
    private val FILLERS = setOf("on", "at", "in", "the", "maybe", "perhaps", "else")
    /** What may follow a number as part of it ("6 pm", "11th", "5 a.m"). The units the speaker said are added per text. */
    private val SUFFIXES = setOf("am", "pm", "a", "p", "m", "o'clock", "percent", "st", "nd", "rd", "th")

    fun resolved(original: String, output: String): Boolean {
        if (!original.contains("no", ignoreCase = true)) return true
        val before = tokens(original)
        val units = HashSet(SUFFIXES)
        val fixes = corrections(before, units)
        if (fixes.isEmpty()) return true
        val after = tokens(output)
        val had = count(before)
        val has = count(after)
        val offeredBefore = offered(before, units)
        val offeredAfter = offered(after, units)
        // Each correction the answer keeps as spoken answers for one of the same pair, never for all of them.
        val kept = keptWithNo(after)
        val open = fixes.filter { fix -> kept[fix].let { left -> if (left == null || left == 0) true else { kept[fix] = left - 1; false } } }
        val retracted = open.groupingBy { it.x }.eachCount()
        return open.none { fix ->
            (has[fix.x] ?: 0) > (had[fix.x] ?: 0) - retracted.getValue(fix.x) &&
                ((offeredAfter[fix] ?: 0) > (offeredBefore[fix] ?: 0) || (has[fix.y] ?: 0) < (had[fix.y] ?: 0))
        }
    }

    private fun tokens(text: String): List<Token> {
        val out = ArrayList<Token>()
        val gap = StringBuilder()
        var i = 0
        fun digit(at: Int) = at < text.length && Character.isDigit(text[at])
        fun letter(at: Int) = at in text.indices && (Character.isLetter(text[at]) || Character.getType(text[at]).let {
            it == Character.NON_SPACING_MARK.toInt() || it == Character.COMBINING_SPACING_MARK.toInt()
        })
        while (i < text.length) {
            val start = i
            if (digit(i)) {
                // "2,000" and "2.5" are one number.
                while (digit(i) || (i < text.length && (text[i] == '.' || text[i] == ',' && digit(i + 1) && digit(i + 2) && digit(i + 3)) && digit(i + 1))) i++
                out += Token("#" + FaithfulCleanup.asciiDigits(text.substring(start, i).replace(",", "")), NUMBER, gap.toString())
                gap.setLength(0)
            } else if ((text[i] == 'a' || text[i] == 'p' || text[i] == 'A' || text[i] == 'P') && text.getOrNull(i + 1) == '.' && text.getOrNull(i + 2)?.lowercaseChar() == 'm' && !letter(i + 3) && !letter(i - 1)) {
                // "p.m." is one word. Its last dot ends the sentence only when a new one seems to start.
                word(out, "${text[i].lowercaseChar()}m", gap.toString())
                gap.setLength(0)
                i += 3
                var next = i + 1
                while (next < text.length && (text[next] == ' ' || text[next] == '\t')) next++
                if (text.getOrNull(i) == '.' && text.getOrNull(next)?.isUpperCase() != true) i++
            } else if (letter(i)) {
                while (letter(i) || (i < text.length && (text[i] == '\'' || text[i] == '’') && letter(i + 1))) i++
                word(out, text.substring(start, i).lowercase().replace('’', '\''), gap.toString())
                gap.setLength(0)
            } else {
                if (text[i] == '\n' || !text[i].isWhitespace()) gap.append(text[i])
                i++
            }
        }
        return out
    }

    /** Adds one word, folding number words into one number: "twenty five", "three hundred", "two thousand". "ten thirty" stays two. */
    private fun word(out: MutableList<Token>, word: String, gap: String) {
        val named = SHORT[word] ?: word
        if (named in DAYS) { out += Token(named, DAY, gap); return }
        if (named in MONTHS) { out += Token(named, MONTH, gap); return }
        val tens = TENS.indexOf(word).let { if (it < 0) null else 20L + 10 * it }
        val value = SMALL.indexOf(word).let { if (it < 0) tens else it.toLong() }
        val scale = when (word) { "hundred" -> 100L; "thousand" -> 1000L; else -> null }
        val last = out.lastOrNull()?.takeIf { it.kind == NUMBER && (gap.isEmpty() || gap == "-") }?.key?.drop(1)?.toLongOrNull()
        when {
            scale != null && last != null && last in 1 until scale -> out[out.lastIndex] = Token("#${last * scale}", NUMBER, out.last().gap)
            value != null && last != null && value in 1..9 && last % 100 in 20L..90L && last % 10 == 0L -> out[out.lastIndex] = Token("#${last + value}", NUMBER, out.last().gap)
            value != null -> out += Token("#$value", NUMBER, gap, one = word == "one")
            scale != null -> out += Token("#$scale", NUMBER, gap)
            else -> out += Token(word, WORD, gap)
        }
    }

    /** The "X, no, Y" corrections of [t], of the shapes [NegationRules] excuses. The units said with a number are added to [units]. */
    private fun corrections(t: List<Token>, units: MutableSet<String>): List<Fix> {
        val out = ArrayList<Fix>()
        var i = 0
        while (i < t.size) {
            if (t[i].key != "no") { i++; continue }
            var j = i + 1
            while (j < t.size && t[j].key == "no" && (t[j].gap == "" || t[j].gap == ",")) j++
            val twice = j - i > 1
            var cued = false
            if (j < t.size && t[j].key in CUES && (t[j].gap == "" || t[j].gap == ",")) { j++; cued = true }
            else if (j + 1 < t.size && t[j].key == "i" && (t[j + 1].key == "mean" || t[j + 1].key == "meant")) { j += 2; cued = true }
            val first = i
            i = j
            val y = t.getOrNull(j) ?: break
            val sep = t[first].gap
            if (y.kind == DAY || y.kind == MONTH) {
                val x = t.getOrNull(first - 1) ?: continue
                if (x.kind != y.kind || x.key == y.key || sep != ",") continue
                if (y.gap == "," || cued && y.gap == "") out += Fix(x.key, y.key)
            } else if (y.kind == NUMBER && !y.one) {
                // Back over at most three words of units ("twenty minutes, no").
                var k = first - 1
                val said = ArrayList<String>()
                while (k >= 0 && said.size < 3 && t[k].kind == WORD && t[k].key != "no" && t[k].gap == "") { said.add(0, t[k].key); k-- }
                val x = t.getOrNull(k)?.takeIf { it.kind == NUMBER } ?: continue
                if (said.isNotEmpty() && t[k + 1].gap != "") continue
                if (x.key == y.key || !(sep == "" || sep == "," || twice && sep == "?")) continue
                val next = t.getOrNull(j + 1)
                val sameUnit = said.size == 1 && next?.key == said[0]
                val pause = y.gap == "," || twice && (y.gap == "." || y.gap == "")
                if (!(pause || sameUnit && y.gap == "")) continue
                // Words between the first number and "no" ("two votes no, three votes yes") must be repeated or the clause must end.
                if (said.isNotEmpty() && !(next == null || next.gap.any { it in ",;.!?\n" } || next.key == said[0])) continue
                out += Fix(x.key, y.key)
                // "10:30, no, 11:30" and "ten thirty, no, eleven thirty": the old hour is retracted as well as the minutes.
                val hour = t.getOrNull(k - 1)
                if (hour?.kind == NUMBER && (x.gap == ":" || x.gap == "") && hour.key != y.key) out += Fix(hour.key, y.key)
                units.addAll(said)
            }
        }
        return out
    }

    private fun count(t: List<Token>): Map<String, Int> = t.groupingBy { it.key }.eachCount()

    private fun breaks(gap: String) = gap.any { it == '.' || it == '?' || it == '!' || it == ';' || it == '\n' }

    /** How often each pair of values is offered together within a sentence, in either order: joined by "or", "and", "to", a comma, "/", "&" or a dash. */
    private fun offered(t: List<Token>, units: Set<String>): Map<Fix, Int> {
        val out = HashMap<Fix, Int>()
        for (i in t.indices) {
            val x = t[i]
            // "Not Thursday, Friday" rejects the first value, it does not offer it.
            if (x.kind == WORD || t.getOrNull(i - 1)?.key == "not") continue
            var joined = false
            for (j in i + 1..minOf(t.lastIndex, i + 5)) {
                val y = t[j]
                if (breaks(y.gap)) break
                if (y.gap.any { it in JOINING }) joined = true
                if (y.kind == x.kind) {
                    // "10:00 or 11:00": the minutes belong to the first hour, they are not the second value.
                    if (y.kind == NUMBER && y.gap.startsWith(":")) continue
                    if (joined) for (pair in listOf(Fix(x.key, y.key), Fix(y.key, x.key))) out[pair] = (out[pair] ?: 0) + 1
                    break
                }
                if (y.key in JOINERS) joined = true
                else if (y.key !in FILLERS && y.key !in units) break
            }
        }
        return out
    }

    /** How often the text still holds each pair with a "no" between them: the correction is kept as spoken. */
    private fun keptWithNo(t: List<Token>): MutableMap<Fix, Int> {
        val out = HashMap<Fix, Int>()
        for (i in t.indices) {
            if (t[i].key != "no" || t.getOrNull(i - 1)?.key == "no") continue
            val x = (i - 1 downTo maxOf(0, i - 4)).firstOrNull { t[it].kind != WORD } ?: continue
            val y = (i + 1..minOf(t.lastIndex, i + 4)).firstOrNull { t[it].kind != WORD } ?: continue
            Fix(t[x].key, t[y].key).let { out[it] = (out[it] ?: 0) + 1 }
            // A clock time kept as spoken also keeps its hour.
            val hour = t.getOrNull(x - 1)
            if (hour?.kind == NUMBER && t[x].kind == NUMBER && (t[x].gap == ":" || t[x].gap == "")) Fix(hour.key, t[y].key).let { out[it] = (out[it] ?: 0) + 1 }
        }
        return out
    }
}
