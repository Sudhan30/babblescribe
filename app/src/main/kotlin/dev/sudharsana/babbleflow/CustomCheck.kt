package dev.sudharsana.babbleflow

import java.text.Normalizer

/**
 * The loose check for a Custom style. It rejects only a refusal or chat reply, an empty answer, an answer far longer than the input, or an echo of the request.
 * One leading preamble line ("Here are the bullet points:") and one trailing assistant closer ("I hope this helps") are stripped instead of rejected.
 * The same rules run on the paired server as `validate_custom`.
 */
object CustomCheck {
    enum class Rejection {EMPTY,TOO_LONG,ASSISTANT}
    /** [text] is the sanitized, stripped answer when accepted; it is empty when the model rightly said EMPTY. */
    class Verdict(val text:String?,val rejection:Rejection?) {val accepted get()=rejection==null}
    /** A refusal always rejects, unless the speaker's own words (after leading filler words) start with the same phrase. */
    internal val REFUSAL_OPENERS=listOf("i'm sorry","i am sorry","sorry, but","sorry, i","i apologise","i apologize","my apologies","i can't","i cannot","i can not","i won't","i will not",
        "i'm unable","i am unable","i'm not able","i am not able","i'm afraid","unfortunately, i","as an ai","as a language model","as an assistant")
    /** A first line that starts like this is stripped when it only introduces the answer, and rejected otherwise. */
    private val PREAMBLE_OPENERS=listOf("sure,","sure!","sure.","sure thing","certainly","of course","absolutely","okay, here","ok, here","here is","here's","here are","here you go",
        "below is","the following is","happy to help","got it")+listOf("rewritten","reformatted","formatted","cleaned","polished","converted","summarized","summarised","edited").flatMap {listOf("i've $it","i have $it")}
    /** A preamble is stripped only when it is the opener alone ("Sure!", "Of course.", "Here you go.") or a colon line that only announces the answer. Anything else is real content. */
    internal val OPENER_ALONE=Regex("^(?:sure|sure thing|certainly|of course|absolutely|here you go|got it|happy to help)[,.!]*$")
    private val ANNOUNCEMENT=Regex("^(?:(?:sure|certainly|of course|absolutely|okay|ok|got it|happy to help)[,.!]?\\s+)?" +
        "(?:(?:here is|here are|here's|here you go|below is|the following is)(?:\\s+(?:the|your|a|an))?(?:\\s+(?:rewritten|revised|polished|formatted|cleaned|edited|updated|final))*" +
        "(?:\\s+(?:text|version|note|email|message|list|points|bullet points|bullets|result|transcript|summary|draft))?" +
        "|i(?:'ve| have) (?:rewritten|reformatted|formatted|cleaned|polished|converted|summarized|summarised|edited)(?: the| your)?(?: text| note| email| message| transcript)?(?: for you)?)\\s*:$")
    private const val ANNOUNCEMENT_MAX_WORDS=8
    /** Only a bare closer is stripped: the phrase with optional punctuation and one of the fixed tails about the rewrite. A longer line ("Is there anything else you need from me before Friday?") could be the user's own text. */
    private val BARE_CLOSERS=listOf(
        "hope this helps" to Regex("^(?:i )?hope this helps(?: you| out)?[.!]*$"),
        "is there anything else" to Regex("^is there anything else(?: i can (?:do|help with)(?: for you)?| you(?:'d| would) like| you need| you want me to (?:change|adjust|do))?[?.!]*$"),
        "would you like me" to Regex("^would you like me to (?:change|adjust|format|shorten|rewrite) (?:it|this|that)[?.!]*$"),
        "let me know" to Regex("^let me know (?:if|whether) (?:you(?:'d| would)? (?:like|want|need)|there (?:are|is)) (?:any(?:thing)? (?:further |other )?(?:changes|adjustments|edits|tweaks|else)|further (?:changes|adjustments)|me to (?:change|adjust|shorten|rewrite|format|tweak)(?: anything| it| this)?)[.!]*$"))
    private val LET_ME_KNOW_LOOSE=Regex("^let me know\\b.*\\b(?:any (?:further |other )?(?:changes|adjustments|edits|tweaks)|further (?:changes|adjustments)|anything else|want me to (?:change|adjust|shorten|rewrite|format|tweak)\\b)")
    /** Closer-like lines that are not bare are rejected, not deleted. */
    private val LOOSE_CLOSERS=listOf("hope this helps","i hope this helps","is there anything else","feel free to","would you like me","do you want me","if you need any")
    private val SIGN_OFFS=setOf("best","best regards","kind regards","regards","warm regards","thanks","thank you","cheers","sincerely","yours sincerely","yours","many thanks","best wishes")
    private val LEADING_WORDS=Regex("^(?:so|well|okay|ok|like|um|uh|er)\\b[,.!?\u2026]*\\s*")
    private val ECHO=Regex("\"before_context\"|\"after_context\"|\"dictionary\"\\s*:|${CustomPrompt.START_MARKER}|${CustomPrompt.END_MARKER}",RegexOption.IGNORE_CASE)
    private const val LEADING_NOISE="*#>-\u2022\"'\u201C\u201D\u2018\u2019([{\u00AB "
    private fun codePoints(text:String)=text.codePointCount(0,text.length)
    private fun ignorable(cp:Int)=CustomPrompt.DEFAULT_IGNORABLE.any {cp in it} || cp==0x200C || cp==0x200D
    /** Without invisible characters, NFKC, lowercase, straight apostrophes, collapsed whitespace and no leading quote, bracket, bullet or heading mark. */
    internal fun compare(text:String):String {
        val visible=StringBuilder();var i=0
        while(i<text.length) {val cp=text.codePointAt(i);if(!ignorable(cp))visible.appendCodePoint(cp);i+=Character.charCount(cp)}
        return Normalizer.normalize(visible,Normalizer.Form.NFKC).lowercase().replace(Regex("[\u2018\u2019\u02BC]"),"'").replace(Regex("\\s+")," ").trimStart {it in LEADING_NOISE}
    }
    /** The speaker's words as compared, without leading filler words (uh, um, er, so, well, okay), so "uh sure ..." still counts as starting with "sure". */
    private fun leadForm(raw:String):String {
        var s=compare(FillerPass.clean(raw,"en") ?: raw)
        while(true) {val m=LEADING_WORDS.find(s) ?: break;s=s.substring(m.range.last+1)}
        return s
    }
    /** The phrase, ignoring its closing punctuation, starts the speaker's words as a whole word. */
    private fun excused(lead:String,phrase:String):Boolean {
        val stem=phrase.trimEnd(',','!','.')
        return lead.startsWith(stem) && (lead.length==stem.length || !lead[stem.length].isLetterOrDigit())
    }
    private fun refusal(text:String,lead:String)=compare(text).take(160).let {head->REFUSAL_OPENERS.any {head.startsWith(it) && !excused(lead,it)}}
    /** An envelope whose answer is an array, object, number, boolean or null would otherwise be accepted as its JSON text. */
    private fun structuredEnvelope(output:String):Boolean {
        var s=output.trim().replace(Regex("(?s)<think>.*?</think>"),"").trim()
        if(s.startsWith("```")) {
            val end=s.lastIndexOf("```");val lineBreak=s.indexOf('\n')
            if(end>3 && lineBreak in 0 until end)s=s.substring(lineBreak+1,end).trim()
        }
        if(!(s.startsWith("{") && s.endsWith("}")))return false
        val json=runCatching {JsonGuard.lenientObjectValue(s)}.getOrNull() ?: return false
        return listOf("target","cleaned","text","result").any {json.has(it) && json.get(it) !is String}
    }
    private fun strippablePreamble(line:String):Boolean {
        val c=compare(line).trimEnd('*','_','"','\'',' ')
        return OPENER_ALONE.matches(c) || (ANNOUNCEMENT.matches(c) && c.split(' ').size<=ANNOUNCEMENT_MAX_WORDS)
    }
    private fun signOff(line:String)=compare(line).trimEnd(',','!','.',' ') in SIGN_OFFS
    /** The index of the closer candidate: the last line, or the line above a sign off such as "Best," followed by a name line (up to 60 characters) or two short lines. */
    private fun closerIndex(lines:List<String>):Int {
        var i=lines.size-1
        if(signOff(lines[i]))i--
        else if(i>=1 && signOff(lines[i-1]) && lines[i].length<=60)i-=2
        else if(i>=2 && signOff(lines[i-2]) && lines[i-1].length<=40 && lines[i].length<=40)i-=3
        while(i>=0 && lines[i].isBlank())i--
        return i
    }
    /** Only a sign off is left: "Best,", or "Best," and a name. */
    private fun onlySignOff(lines:List<String>):Boolean {
        val rest=lines.filter {it.isNotBlank()}
        return rest.isNotEmpty() && (rest.all {signOff(it)} || (rest.size==2 && signOff(rest[0]) && rest[1].length<=60))
    }
    private fun reject(rejection:Rejection)=Verdict(null,rejection)
    private fun emptyAnswer(raw:String,text:String):Verdict? = when {
        text=="EMPTY"->if(FaithfulCleanup.fillerOnly(raw))Verdict("",null) else reject(Rejection.EMPTY)
        text.isBlank()->reject(Rejection.EMPTY)
        else->null
    }
    fun validate(raw:String,output:String):Verdict {
        if(ECHO.containsMatchIn(output) || structuredEnvelope(output))return reject(Rejection.ASSISTANT)
        val sanitized=PostProcessor.sanitizeResponse(output).trim()
        emptyAnswer(raw,sanitized)?.let {return it}
        if(sanitized.contains("<think>",ignoreCase=true) || ECHO.containsMatchIn(sanitized))return reject(Rejection.ASSISTANT)
        val lead=leadForm(raw)
        if(refusal(sanitized,lead))return reject(Rejection.ASSISTANT)
        var stripped=false
        val lines=sanitized.replace("\r\n","\n").replace('\r','\n').split('\n').toMutableList()
        if(PREAMBLE_OPENERS.any {compare(lines.first()).startsWith(it) && !excused(lead,it)}) {
            if(!strippablePreamble(lines.first()))return reject(Rejection.ASSISTANT)
            lines.removeAt(0);while(lines.isNotEmpty() && lines.first().isBlank())lines.removeAt(0)
            stripped=true
            if(lines.isEmpty() || refusal(lines.joinToString("\n"),lead))return reject(Rejection.ASSISTANT)
            if(PREAMBLE_OPENERS.any {compare(lines.first()).startsWith(it) && !excused(lead,it)})return reject(Rejection.ASSISTANT)
        }
        val index=closerIndex(lines);val rawAll=compare(raw)
        if(index>=0) {
            val line=compare(lines[index]).trimEnd('*','_',' ')
            val bare=BARE_CLOSERS.firstOrNull {it.second.matches(line)}?.first
            val loose=if(bare!=null)null else LOOSE_CLOSERS.firstOrNull {line.startsWith(it)} ?: if(LET_ME_KNOW_LOOSE.containsMatchIn(line))"let me know" else null
            if(bare!=null && bare !in rawAll) {
                lines.removeAt(index);stripped=true
                if(index in 1 until lines.size && lines[index-1].isBlank() && lines[index].isBlank())lines.removeAt(index)
                if(lines.all {it.isBlank()})return reject(Rejection.ASSISTANT)
            } else if(loose!=null && (if(loose=="i hope this helps")"hope this helps" else loose) !in rawAll)return reject(Rejection.ASSISTANT)
        }
        if(stripped && onlySignOff(lines))return reject(Rejection.ASSISTANT)
        val text=lines.joinToString("\n").trim()
        if(text=="EMPTY")return emptyAnswer(raw,text)!!
        if(codePoints(text)>2*codePoints(raw)+200)return reject(Rejection.TOO_LONG)
        return Verdict(text,null)
    }
}
