package dev.sudharsana.babbleflow

import java.util.Locale
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * Did a text hold a real negation? One port of the paired server's `negation.py`, shared by FaithfulCleanup and TranscriptRewrite. It must behave
 * identically: the shared fixtures `cleanup-negation-cases.json` and `rewrite-concise-cases.json` pin it.
 *
 * Presence is compared, so "did not" and "didn't" are interchangeable. A negation word is real whatever follows it. A short closed list of
 * spoken-correction shapes (described next to each pattern) excuses a "no" or a negated clause. Everything else counts, because a refusal only
 * keeps the user's own words while a dropped negation changes their meaning.
 *
 * A word character is one letter, mark or decimal digit or underscore, spelled out with explicit lookarounds (never `\b` or `\w`), so Tamil vowel
 * signs stay inside their word. Every pattern is a fixed constant compiled once; nothing is built from the input.
 */
object NegationRules {
    private const val WORD="[\\p{L}\\p{M}\\p{Nd}_]"
    private const val LETTER="[\\p{L}\\p{M}]"
    private const val BOUNDARY="(?:(?<=$WORD)(?!$WORD)|(?<!$WORD)(?=$WORD))"

    // Python's `\s` over str: ASCII whitespace plus the Unicode White_Space characters and the four information separators. Spelled out because
    // the Unicode-class inline flag is rejected by Android's ICU engine and the two engines disagree on what `\s` and `\d` cover without it.
    private const val SPACE_CHARS="\\t\\n\\x0B\\f\\r \\x1C-\\x1F\\x85\\xA0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000"

    /** Expands the Python-style shorthands of the server's patterns: `\b`, `\w`, `\s`, `\d`, `[^\W\d_]` and `\Z`. Never asks for Unicode character classes (a test enforces it):
     *  a leading `(?i)` becomes the flags CASE_INSENSITIVE and UNICODE_CASE, which both the JVM and ICU accept. */
    private fun rx(pattern:String):Pattern {
        val ignoreCase=pattern.startsWith("(?i)")
        val body=(if(ignoreCase)pattern.substring(4) else pattern)
            .replace("[^\\W\\d_]",LETTER).replace("\\w",WORD)
            .replace("[,\\s]","[,$SPACE_CHARS]").replace("\\s","[$SPACE_CHARS]")
            .replace("\\d","\\p{Nd}").replace("\\b",BOUNDARY).replace("\\Z","\\z")
        return Pattern.compile(body,if(ignoreCase)Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE else 0)
    }

    private const val NUMBER_WORDS="zero|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|hundred|thousand"
    private const val NUMBER="(?:\\d+|$NUMBER_WORDS)"
    private val NEGATION=rx("(?i)\\b(?:\\w+n't|(?:can|don|won|didn|isn|doesn|wasn|weren|aren|hasn|haven|hadn|wouldn|shouldn|couldn|ain)t|nothing|nowhere|nope|none|nobody|neither|nor|without|not|no|never|cannot)\\b")
    private const val DAYS="monday|tuesday|wednesday|thursday|friday|saturday|sunday"
    private const val MONTHS="january|february|march|april|may|june|july|august|september|october|november|december"

    // The closed list of excuses. Everything else is a negation, so a wrong guess can only refuse (which keeps the user's own words) and never lets a
    // dropped "not" through. Every pattern is bounded to one clause, so the check is linear.
    // 1. A number correction: "<number> [units], no [cue], <number>" ("no no" allowed). The replacement is never "one": "no one answered" is a negation.
    //    Punctuation must follow the "no" (or its cue), unless the same unit follows both numbers: "twenty minutes no ten minutes".
    private const val FIX_CUE="(?:wait|sorry|i mean|i meant|actually)"
    private val NUMBER_FIX=rx("(?i)\\b$NUMBER\\b(?<gap>(?:[ \\t]+(?!no\\b)\\w+){0,3})[ \\t]*(?<sep>[,?]?)[ \\t]*\\bno\\b(?<twice>[,\\s]+no\\b)?(?<cue>[,\\s]+$FIX_CUE\\b)?(?<after>[,.]?)[ \\t]*(?!one\\b)$NUMBER\\b")
    private val UNIT_FIX=rx("(?i)\\b$NUMBER[ \\t]+(?!no\\b)(?<u1>[^\\W\\d_]+)[ \\t]*,?[ \\t]*\\bno\\b(?:[,\\s]+no\\b)?(?:[,\\s]+$FIX_CUE\\b)?[,.]?[ \\t]*(?!one\\b)$NUMBER[ \\t]+(?<u2>[^\\W\\d_]+)")
    // 2. A same-kind word correction with commas on both sides: "Wednesday, no, Thursday" (days with days, months with months; "no no" allowed).
    private val DAY_FIX=rx("(?i)\\b(?:$DAYS)\\b[ \\t]*,[ \\t]*\\bno\\b(?:[,\\s]+no\\b)?[ \\t]*,[ \\t]*(?:$DAYS)\\b")
    private val MONTH_FIX=rx("(?i)\\b(?:$MONTHS)\\b[ \\t]*,[ \\t]*\\bno\\b(?:[,\\s]+no\\b)?[ \\t]*,[ \\t]*(?:$MONTHS)\\b")
    // 2b. The same corrections WITH a spoken cue ("Thursday, no sorry, Friday morning"; "send it to Priya, no sorry, Ravi"), for days, months and
    //     names. They excuse the "no" only when the OUTPUT resolves the correction (see fixHolds), so they need the output and are skipped when none
    //     is given. Narrowing, each one closing a hole found in review:
    //     * X must stand exactly once in the whole input and not at all in the output, Y must be in the output, and X and Y must differ. A note that
    //       repeats X elsewhere ("Can Priya join? Priya, no sorry, Ravi can.") is never excused, because the "no" may answer that other mention.
    //     * Months leave out "may" (a verb) and take "march" and "august" (a verb and a name) only beside an unambiguous month.
    //     * A name must be a capitalised ASCII word that is not the first word of its sentence (X), must stand alone as a value, followed by a clause
    //       end (Y: "Ravi." or "Ravi,", never "Ravi gets nothing" or "Keep them"), and is not on a short list of capitalised words that are not names
    //       (negation words, affirmations, "Today", "Delete", ...). It needs the comma before the "no": "Priya, no, Ravi will come" is an answer.
    private const val VALUE_CUE="(?<no>\\bno\\b(?:[,\\s]+no\\b)?)[,\\s]+$FIX_CUE\\b[ \\t]*,?[ \\t]*"
    private const val CUE_MONTHS="january|february|march|april|june|july|august|september|october|november|december"
    private val AMBIGUOUS_MONTHS=setOf("march","august")
    private val NOT_NAMES=("no not never nobody nothing none neither nor nowhere nope without cannot yes yeah yep okay ok sure today tomorrow tonight "+
        "yesterday delete keep cancel send stop start please everyone everybody someone anyone").split(" ").toSet()
    private val DAY_CUE_FIX=rx("(?i)\\b(?<x>$DAYS)\\b[ \\t]*,[ \\t]*$VALUE_CUE(?<y>$DAYS)\\b")
    private val MONTH_CUE_FIX=rx("(?i)\\b(?<x>$CUE_MONTHS)\\b[ \\t]*,[ \\t]*$VALUE_CUE(?<y>$CUE_MONTHS)\\b")
    private val NAME_CUE_FIX=rx("\\b(?<x>[A-Z][a-z]{1,30})\\b[ \\t]*,[ \\t]*$VALUE_CUE(?<y>[A-Z][a-z]{1,30})\\b(?=[ \\t]*(?:[,;.!?\\n]|\\Z))")
    // 3. A doubled "no no" mid-sentence, commas on both sides, whose replacement starts with the word that opened the corrected phrase:
    //    "the meeting is with Sarah, no no, with Priya". "Friday, no no, I'm busy" is a negation.
    private val DOUBLE_NO=rx("(?i),[ \\t]*(?<no>\\bno[ \\t,]+no\\b)[ \\t]*,[ \\t]*(?<w>[^\\W\\d_]+)")
    // A text that opens with a doubled no and something after it, or with "no wait" / "no, I mean" and a new phrase (not "it", "I", "the", ...), is
    // itself a self-correction: "no no send it", "No, I mean Tuesday". "No no no.", "No, I mean it" and "No, actually, it is pending" are answers.
    private const val NOT_A_NEW_IDEA="(?:i|i'm|i'll|we|you|he|she|they|it|this|that|there|the|a|an|my|your|is|are|was|not)"
    private val OPENING_NO=rx("(?i)\\A\\s*(?<no>no(?:[, \\t]+no(?!\\w))++(?![, \\t]*no\\b)(?=[, \\t]*\\w)|no\\b(?=[, \\t]*(?:wait|i mean|i meant)\\b[, \\t]*(?!$NOT_A_NEW_IDEA\\b)\\w))")
    // 4. A cue retraction: "<clause with a negation>, sorry, <replacement>" when the replacement repeats the negated clause's main verb.
    private val CUE=rx("(?i),[ \\t]*(?:sorry|wait|i mean|i meant|actually)\\b[ \\t]*,?[ \\t]*(?<rep>[^.;!?\\n]{1,300})")
    private val NO_WORDS=rx("(?i)\\bno\\b(?:[,\\s]+no\\b)?")
    // A cue can retract only a negated verb: an n't word, an auxiliary plus "not", "cannot" or "never". A bare "no" or "not" before a noun or adverb
    // ("Not today, sorry, today is booked"; "no meeting") is never excused by a cue.
    private val VERBAL=rx("(?i)\\b(?:\\w+n't|cannot|never|(?:do|does|did|is|are|was|were|am|have|has|had|will|would|can|could|should|must|shall|might|may|need)[ \\t]+not)\\b")
    private val PRONOUNS=setOf("i","we","you","he","she","they","it","will","would","can","could","should")
    private val WORD_TOKEN=rx("[^\\W\\d_]+(?:'\\w+)?")
    private const val CLAUSE_ENDERS=",;.!?\n"
    // Applied to one clause only (see tailOk), so the end of the clause is the end of the input.
    private val TAIL_WORDS=rx("(?<words>(?:[ \\t]+\\w+){1,3})[ \\t]*\\Z")
    private val WHITESPACE=rx("\\s+")
    // "sure" counts only when it stands alone as an answer, so "make sure" in the input does not switch the guard off.
    private val AFFIRMATION=rx("(?i)\\b(?:yes|yeah|yep|yup|of course|absolutely|okay|ok)\\b|(?:\\A|[.!?\\n])[ \\t]*sure[ \\t]*(?:[,.!?]|\\Z)")

    private data class Span(val start:Int,val end:Int)

    internal fun normalise(text:String):String {
        var out=text
        for(quote in "‘’‛ʼ")out=out.replace(quote,'\'')
        return out
    }

    /** True when only blanks stand between [at] and the end of the clause (a clause ender or the end of the text). No regex, and no work on the
     *  rest of the text: Android's ICU matcher pays for the whole text on every region() call, which made many corrections quadratic. */
    private fun atClauseEnd(text:String,at:Int):Boolean {
        var i=at
        while(i<text.length && (text[i]==' ' || text[i]=='\t'))i++
        return i>=text.length || text[i] in CLAUSE_ENDERS
    }

    /** The index of the next clause ender at or after a position, found by one backward pass over the text. A correction match used to scan to its
     *  clause end itself, which is quadratic on long text without punctuation. */
    private class ClauseEnders(text:String) {
        private val next=IntArray(text.length+1)
        init {
            next[text.length]=text.length
            for(i in text.length-1 downTo 0)next[i]=if(text[i] in CLAUSE_ENDERS)i else next[i+1]
        }
        fun nextAtOrAfter(at:Int):Int=next[at]
    }

    private fun words(text:String):List<String> = text.split(WHITESPACE).filter {it.isNotEmpty()}

    private fun tokens(text:String):List<String> {
        val m=WORD_TOKEN.matcher(text);val out=ArrayList<String>()
        while(m.find())out.add(m.group())
        return out
    }

    /** After the second number: the clause ends, or the words between the first number and "no" repeat (all of them, or the leading ones) and then
     *  the clause ends ("5 minutes, no, 15 minutes"; "five kilos of rice, no, six kilos of rice"). Compared in code, so no pattern is built from the input. */
    private fun tailOk(text:String,tailWords:Matcher,end:Int,gap:List<String>,enders:ClauseEnders):Boolean {
        if(atClauseEnd(text,end))return true
        val stop=enders.nextAtOrAfter(end)
        // The clause alone, so its end anchors the pattern. Not a window of the text: the cut is at a clause ender, never in the middle of a clause.
        val tail=tailWords.reset(text.substring(end,stop))
        if(!tail.lookingAt())return false
        val found=words(tail.group("words")).map {casefold(it)}
        return found==gap.take(found.size).map {casefold(it)}
    }

    /** Python's `str.casefold()`, one code point at a time (so Java's context rules, such as the final sigma, never apply). Upper then lower case with
     *  the root locale covers nearly everything ("straße" and "STRASSE", the Cherokee pairs). The exceptions: dotless ı stays as it is (the round trip
     *  would turn it into "i"), capital ẞ and ß fold to "ss", and letters newer than the runtime's Unicode tables (case pairs added after the oldest runtime this app supports) are mapped by hand, as Python 3.12 folds them. */
    internal fun casefold(word:String):String {
        val out=StringBuilder(word.length)
        var i=0
        while(i<word.length) {
            val cp=word.codePointAt(i);i+=Character.charCount(cp)
            when {
                cp==0x131 -> out.append('\u0131')
                cp==0xDF || cp==0x1E9E -> out.append("ss")
                cp==0x1C89 -> out.appendCodePoint(0x1C8A)
                cp==0xA7CB -> out.appendCodePoint(0x0264)
                cp==0xA7CC -> out.appendCodePoint(0xA7CD)
                cp==0xA7DA -> out.appendCodePoint(0xA7DB)
                cp==0xA7DC -> out.appendCodePoint(0x019B)
                cp in 0x10D50..0x10D65 -> out.appendCodePoint(cp+0x20)
                else -> out.append(String(Character.toChars(cp)).uppercase(Locale.ROOT).lowercase(Locale.ROOT))
            }
        }
        return out.toString()
    }

    private fun numberFixes(text:String):List<Span> {
        val spans=ArrayList<Span>()
        val m=NUMBER_FIX.matcher(text)
        val tailWords=TAIL_WORDS.matcher("")
        val enders by lazy(LazyThreadSafetyMode.NONE) {ClauseEnders(text)}
        while(m.find()) {
            val sep=m.group("sep").orEmpty();val twice=m.group("twice");val after=m.group("after").orEmpty();val gap=words(m.group("gap").orEmpty())
            // A single "no" needs a comma after it; only "no no" may follow a question mark or end a sentence.
            if(!((twice!=null && sep in listOf("",",","?")) || (twice==null && sep in listOf("",",") && after==",")))continue
            // Words between the first number and "no" ("Two votes no, three votes yes") need a repeated unit that ends the clause.
            if(gap.isNotEmpty() && !tailOk(text,tailWords,m.end(),gap,enders))continue
            spans.add(Span(m.start(),m.end()))
        }
        val u=UNIT_FIX.matcher(text)
        while(u.find()) {
            if(u.group("u1").lowercase()==u.group("u2").lowercase() && atClauseEnd(text,u.end()))spans.add(Span(u.start(),u.end()))
        }
        return spans
    }

    private fun doubleNoFixes(text:String):List<Span> {
        val spans=ArrayList<Span>()
        val m=DOUBLE_NO.matcher(text)
        while(m.find()) {
            var start=m.start()
            while(start>0 && m.start()-start<200 && text[start-1] !in ",;.!?\n")start--
            val before=tokens(text.substring(start,m.start())).map {it.lowercase()}
            if(m.group("w").lowercase() in before.dropLast(1))spans.add(Span(m.start("no"),m.end("no"))) // it opens a phrase: something follows it
        }
        val opening=OPENING_NO.matcher(text).let {if(it.lookingAt())it else null}
        if(opening!=null)spans.add(Span(opening.start("no"),opening.end("no")))
        return spans
    }

    private fun cueFixes(text:String):List<Span> {
        val spans=ArrayList<Span>()
        val m=CUE.matcher(text)
        while(m.find()) {
            var start=m.start()
            while(start>0 && m.start()-start<300 && text[start-1] !in ",;.!?\n")start--
            val clause=text.substring(start,m.start())
            val negation=NEGATION.matcher(clause)
            if(!negation.find())continue
            val verbal=VERBAL.matcher(clause)
            if(!verbal.find() || !(verbal.start()<=negation.start() && negation.start()<verbal.end()))continue
            // The replacement must OPEN with the word right after the negation (stop words count), after at most one plain pronoun or modal.
            val afterNegation=tokens(clause.substring(negation.end()))
            val replacement=tokens(m.group("rep")).take(2).map {it.lowercase()}
            if(afterNegation.isEmpty() || replacement.isEmpty())continue
            val verb=afterNegation[0].lowercase()
            val opener=if(replacement[0] in PRONOUNS && replacement.size>1)replacement[1] else replacement[0]
            if(opener==verb && verb!="but")spans.add(Span(start,m.start()))
        }
        return spans
    }

    private fun cut(text:String,spans:List<Span>):String {
        val out=ArrayList<String>();var last=0
        for(s in spans.sortedWith(compareBy({it.start},{it.end}))) {
            if(s.start>=last) {out.add(text.substring(last,s.start));last=s.end}
        }
        out.add(text.substring(last))
        return out.joinToString(" ")
    }

    private fun countWord(text:String,word:String):Int {
        val folded=casefold(word)
        return tokens(text).count {casefold(it)==folded}
    }

    private val FILLERS=setOf("um","uh","well","so","hmm","ok","okay")
    /** Short forms of the days and months that "X" may also be written as: "Thurs" and "Sept" mention "Thursday" and "September". A list of pairs, not a map: the pattern test forbids map fields. */
    private val SHORT=listOf("monday" to listOf("mon"),"tuesday" to listOf("tue","tues"),"wednesday" to listOf("wed","weds"),"thursday" to listOf("thu","thur","thurs"),
        "friday" to listOf("fri"),"saturday" to listOf("sat"),"sunday" to listOf("sun"),"january" to listOf("jan"),"february" to listOf("feb"),"march" to listOf("mar"),"april" to listOf("apr"),
        "june" to listOf("jun"),"july" to listOf("jul"),"august" to listOf("aug"),"september" to listOf("sep","sept"),"october" to listOf("oct"),"november" to listOf("nov"),"december" to listOf("dec"))

    /** Only filler words (um, uh, well, so, hmm, ok, okay) stand between the previous sentence end (or the start of the text) and the position. */
    private fun opensSentence(text:String,start:Int):Boolean {
        var i=start
        while(i>0 && text[i-1] !in ".!?\n")i--
        return tokens(text.substring(i,start)).all {casefold(it) in FILLERS}
    }

    /** How many words of the text are X in any form: the word itself, a word that starts with it (plurals, possessives: "Thursdays", "Priya's", "Patels"),
     *  or a short form of a day or month ("Thurs", "Sept", also with 's). Counted in code, never as a pattern built from the input. */
    private fun mentions(text:String,word:String):Int {
        val forms=SHORT.firstOrNull {it.first==word}?.second.orEmpty()
        return tokens(text).count {w->val f=casefold(w);f.startsWith(word) || f in forms || forms.any {f.startsWith("$it'")}}
    }

    /** A spoken correction "<X>, no sorry, <Y>" is resolved: X stands once in the input (in any form) and not in the output, no question comes before it,
     *  Y is in the output, X and Y differ. Names also need X inside a sentence and neither word on the short list of capitalised non-names; months keep
     *  "march" and "august" beside an unambiguous month only. */
    private fun fixHolds(m:Matcher,original:String,output:String,kind:String):Boolean {
        val x=casefold(m.group("x"));val y=casefold(m.group("y"))
        if(x==y || '?' in original.substring(0,m.start("x")) || mentions(original,x)!=1 || mentions(output,x)!=0 || countWord(output,y)<1)return false
        if(kind=="month" && x in AMBIGUOUS_MONTHS && y in AMBIGUOUS_MONTHS)return false
        if(kind=="name" && (x in NOT_NAMES || y in NOT_NAMES || opensSentence(original,m.start("x"))))return false
        return true
    }

    /** The "no" spans of the cued corrections whose output resolves them. Without an output nothing is excused. */
    private fun valueFixes(text:String,output:String?):List<Span> {
        if(output==null)return emptyList()
        val out=normalise(output)
        val spans=ArrayList<Span>()
        for((kind,pattern) in listOf("day" to DAY_CUE_FIX,"month" to MONTH_CUE_FIX,"name" to NAME_CUE_FIX)) {
            val m=pattern.matcher(text)
            while(m.find())if(fixHolds(m,text,out,kind))spans.add(Span(m.start("no"),m.end("no")))
        }
        return spans
    }

    /** (a negation stands, a "no" was excused) */
    private fun analyse(raw:String,output:String?=null):Pair<Boolean,Boolean> {
        val text=normalise(raw)
        val fixes=numberFixes(text)+listOf(DAY_FIX,MONTH_FIX).flatMap {p->val m=p.matcher(text);val out=ArrayList<Span>();while(m.find())out.add(Span(m.start(),m.end()));out}
        // A fix covers "<X>, no, <Y>": drop only its "no" words, never X or Y.
        // Search the span's own text, as Python's `search(text, start, end)` does: nothing past the span is visible. A region over the whole text
        // would be cheaper on the JVM, but Android's ICU matcher pays for the full text on every region() call, which is quadratic in the spans.
        val noWords=NO_WORDS.matcher("")
        val nos=fixes.mapNotNull {span->
            val m=noWords.reset(text.substring(span.start,span.end))
            if(m.find())Span(span.start+m.start(),span.start+m.end()) else null
        }+doubleNoFixes(text)+valueFixes(text,output)
        val remaining=cut(text,nos)
        return Pair(NEGATION.matcher(cut(remaining,cueFixes(remaining))).find(),nos.isNotEmpty())
    }

    /** True when [text] holds a negation that stands. Only the excuses listed above remove one. Pass the polished [output] when checking the original:
     *  a cued correction ("Thursday, no sorry, Friday") is excused only when the output resolves it. */
    fun hasNegation(text:String,output:String?=null):Boolean=analyse(text,output).first

    /** Presence only: [output] may word the negation differently ("did not" for "didn't"). */
    fun mentionsNegation(output:String):Boolean=NEGATION.matcher(normalise(output)).find()

    /** True when an excused "no" was replaced by an answer of "yes": the output adds an affirmation the input did not have. */
    fun swappedForYes(original:String,output:String):Boolean=analyse(original,output).second && AFFIRMATION.matcher(output).find() && !AFFIRMATION.matcher(original).find()
}
