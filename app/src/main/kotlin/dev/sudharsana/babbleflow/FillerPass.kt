package dev.sudharsana.babbleflow

import java.util.Locale

/** Remove fillers only: a fixed rule pass on the phone that deletes hesitation sounds and nothing else. */
object FillerPass {
    const val VERSION="filler-rules-v1"
    private val EVERY_LANGUAGE=Regex("u+h+|u+h+m+|e+r+m+|h+m+")
    /** "um" is a word in German, Portuguese and Icelandic, and "er" in German, Danish and Norwegian, so these are English only. */
    private val ENGLISH_ONLY=Regex("u+m+|er|ah|ahh")
    /** A hyphen, dash, apostrophe or similar straight against a word makes one word of it ("uh-huh", "um.edu"). */
    private const val JOINERS="-‐‑–—'’_@/.:"
    /** A filler that is quoted or bracketed is being mentioned, not hesitated: (um), "um". */
    private const val OPENING="\"“„«‹([{<'‘"
    private const val CLOSING_QUOTE="\"”“»›)]}>'’"
    private val CASED_SCRIPTS=setOf(Character.UnicodeScript.LATIN,Character.UnicodeScript.GREEK,Character.UnicodeScript.CYRILLIC)
    private fun wordChar(cp:Int)=Character.isLetterOrDigit(cp) || Character.getType(cp).let {it==Character.NON_SPACING_MARK.toInt() || it==Character.COMBINING_SPACING_MARK.toInt() || it==Character.ENCLOSING_MARK.toInt()}
    private fun space(c:Char)=c.isWhitespace() || c==' ' || c==' '
    private fun horizontal(c:Char)=space(c) && c!='\n' && c!='\r'
    /** A maximal run of word characters, with whether this pass removes it. */
    class Token(val start:Int,val end:Int,val filler:Boolean)
    private fun english(language:String?)=language?.startsWith("en",ignoreCase=true)==true
    private fun turkic(language:String?)=language?.let {it.startsWith("tr",ignoreCase=true) || it.startsWith("az",ignoreCase=true)}==true
    private fun joinedBefore(text:String,start:Int)=start>=2 && text[start-1] in JOINERS && wordChar(text.codePointBefore(start-1))
    private fun joinedAfter(text:String,end:Int)=end+1<text.length && text[end] in JOINERS && wordChar(text.codePointAt(end+1))
    private fun quoted(text:String,start:Int,end:Int)=(start>0 && text[start-1] in OPENING) || (end<text.length && text[end] in CLOSING_QUOTE)
    /** True at the text start, after a sentence end or a line break. Each call scans back over one space run, and a space run precedes only one token, so the scans over a text add up to its length. */
    private fun sentenceStart(text:CharSequence,at:Int):Boolean {
        var i=at
        while(i>0 && horizontal(text[i-1]))i--
        return i==0 || text[i-1] in ".!?…\n\r"
    }
    private fun continuesSentenceStart(text:String,from:Int,to:Int):Boolean {
        for(i in from until to)if(!horizontal(text[i]) && text[i] !in ",…")return false
        return true
    }
    /** All lowercase passes anywhere; a capitalised word ("Um,") passes only at a sentence start; ALL CAPS and mixed case never pass ("ER", "Umm Kulthum"). */
    fun tokens(text:String,language:String?):List<Token> {
        val out=ArrayList<Token>();val en=english(language);var i=0;var chain=-1
        while(i<text.length) {
            val cp=text.codePointAt(i)
            if(!wordChar(cp)) {i+=Character.charCount(cp);continue }
            val start=i
            while(i<text.length && wordChar(text.codePointAt(i)))i+=Character.charCount(text.codePointAt(i))
            val word=text.substring(start,i);val lower=word.lowercase(Locale.ROOT)
            var filler=false
            if((EVERY_LANGUAGE.matches(lower) || (en && ENGLISH_ONLY.matches(lower))) && !joinedBefore(text,start) && !joinedAfter(text,i) && !quoted(text,start,i)) {
                val first=word.codePointAt(0)
                val capitalised=(Character.isUpperCase(first) || Character.isTitleCase(first)) && word.substring(Character.charCount(first))==word.substring(Character.charCount(first)).lowercase(Locale.ROOT)
                val atStart=sentenceStart(text,start) || (chain>=0 && continuesSentenceStart(text,chain,start))
                filler=if(word==lower)true else capitalised && atStart
                if(filler && atStart)chain=i
            }
            out.add(Token(start,i,filler))
        }
        return out
    }
    private fun fold(text:String,language:String?)=text.lowercase(if(turkic(language))Locale.forLanguageTag("tr") else Locale.ROOT)
    /** The invariant: the output's words are the input's words minus the filler tokens, compared without case. */
    fun invariantHolds(input:String,output:String,language:String?):Boolean {
        val expected=tokens(input,language).filter {!it.filler}.map {fold(input.substring(it.start,it.end),language)}
        val actual=tokens(output,language).map {fold(output.substring(it.start,it.end),language)}
        return expected==actual
    }
    private const val PUNCTUATION=".,;:!?…"
    private const val CLOSING=PUNCTUATION+")"
    /** Capitals exist only in Latin, Greek and Cyrillic here; Turkish and Azeri "i" becomes "İ". */
    private fun capital(cp:Int,language:String?):Int? {
        if(!Character.isLowerCase(cp) || Character.UnicodeScript.of(cp) !in CASED_SCRIPTS)return null
        if(cp=='i'.code && turkic(language))return 0x130
        val upper=Character.toUpperCase(cp)
        return if(upper!=cp && Character.isUpperCase(upper))upper else null
    }
    /**
     * The text without its fillers, the text itself when it has none, "" when nothing else is left, or null when the invariant fails
     * (a bug: the caller keeps the original words).
     */
    fun clean(text:String,language:String?):String? = clean(text,language) {a,b,l->invariantHolds(a,b,l)}
    /** The same with [invariant] as a seam, so a test can force the failure. */
    internal fun clean(text:String,language:String?,invariant:(String,String,String?)->Boolean):String? {
        val fillers=tokens(text,language).filter {it.filler}
        if(fillers.isEmpty())return text
        val out=StringBuilder();var pos=0;var capitalize=false
        // End of the last non space character in out. out[0, knownLength) is already scanned, so each character is scanned at most twice and the whole pass is linear.
        var knownLength=0;var knownSolid=0
        fun solidEnd():Int {
            val length=out.length;var i=length
            val solid=if(length>=knownLength) {while(i>knownLength && horizontal(out[i-1]))i--;if(i>knownLength)i else knownSolid}
                else if(length>=knownSolid)knownSolid else {while(i>0 && horizontal(out[i-1]))i--;i}
            knownLength=length;knownSolid=solid;return solid
        }
        fun shrink(length:Int) {
            out.setLength(length)
            if(length<knownLength) {if(length>=knownSolid)knownLength=length else {knownLength=0;knownSolid=0}}
        }
        fun append(segment:String) {
            if(capitalize) {
                var at=0
                while(at<segment.length && !Character.isLetterOrDigit(segment.codePointAt(at)))at+=Character.charCount(segment.codePointAt(at))
                if(at<segment.length) {
                    val cp=segment.codePointAt(at);val upper=capital(cp,language)
                    if(upper!=null)out.append(segment,0,at).appendCodePoint(upper).append(segment,at+Character.charCount(cp),segment.length)
                    else out.append(segment)
                    capitalize=false;return
                }
            }
            out.append(segment)
        }
        for(f in fillers) {
            append(text.substring(pos,f.start))
            val atStart=solidEnd().let {it==0 || out[it-1] in ".!?\u2026\n\r"};val capitalised=text.codePointAt(f.start).let {Character.isUpperCase(it) || Character.isTitleCase(it)}
            var j=f.end
            if(atStart) {while(j<text.length && text[j] in PUNCTUATION)j++}
            else if(text.startsWith("...",j))j+=3
            else if(j<text.length && text[j] in ",…")j++
            else {
                var k=j;while(k<text.length && horizontal(text[k]))k++
                val closes=k>=text.length || text[k] in ".!?;:…\n\r"
                val b=solidEnd()
                if(closes && b>0 && out[b-1]==',') {shrink(b-1)}
            }
            if(j<text.length && text[j] in CLOSING || j>=text.length) {while(out.isNotEmpty() && horizontal(out.last()))shrink(out.length-1)}
            else if(out.isEmpty() || space(out.last())) {while(j<text.length && horizontal(text[j]))j++}
            if(capitalised && atStart)capitalize=true
            pos=j
        }
        append(text.substring(pos))
        val result=out.toString()
        if(!invariant(text,result,language))return null
        return if(result.isBlank())"" else result
    }
}
