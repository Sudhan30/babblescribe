package dev.sudharsana.babbleflow

import java.util.Locale

/** One ranked word or phrase. [fresh] means it did not appear at all in the previous period. */
data class InsightWord(val text:String,val count:Int,val fresh:Boolean=false)
/** [unique] counts distinct word forms and [mattr] is the moving average type token ratio over 100 word windows. Both cover every word, stopwords included. */
data class InsightWordList(
    val tokens:Int,val words:List<InsightWord>,val phrases:List<InsightWord>,val unique:Int=0,val mattr:Double?=null,
) {
    /** Too few words make the ratio swing wildly, so it is only shown from this many words. */
    val vocabularyReady:Boolean get()=tokens>=InsightWordCounter.MIN_VOCABULARY_TOKENS
}
/** Latin script words and words in any other script are ranked apart: other scripts can attach endings, so their forms are exact surface forms and not comparable with Latin script ones. The first list is named [InsightWordLists.english] but holds every Latin script language, so the screen never calls it English. The second list skips the Tamil, Japanese and Chinese stopwords when ranking; its counts keep every word. */
data class InsightWordLists(val english:InsightWordList,val tamil:InsightWordList) {
    companion object {
        val EMPTY=InsightWordLists(InsightWordList(0,emptyList(),emptyList()),InsightWordList(0,emptyList(),emptyList()))
    }
}

/**
 * Counts words on the original recognised text, in memory only. Nothing here is stored: no table, no cache, no index.
 * Callers pass the texts of one period and receive ranked lists.
 */
object InsightWordCounter {
    const val TOP_WORDS=15
    const val TOP_PHRASES=10
    const val MIN_WORD_COUNT=2
    const val MIN_PHRASE_COUNT=3
    const val MIN_VOCABULARY_TOKENS=300
    const val MATTR_WINDOW=100
    private const val EN=0
    private const val TA=1
    private val stops=arrayOf(InsightStopwords.english,InsightStopwords.tamil+InsightStopwords.japaneseAndChinese)

    private class Tally {
        val words=HashMap<String,Int>();val phrases=HashMap<String,Int>();var tokens=0
        private val ids=HashMap<String,Int>();private var stream=IntArray(256);private var size=0
        /** Remembers the word order as small ids, so the type token ratio needs no second pass and no copy of the text. */
        fun note(token:String) {
            val id=ids.getOrPut(token) {ids.size}
            if(size==stream.size)stream=stream.copyOf(size*2)
            stream[size++]=id
        }
        val unique:Int get()=ids.size
        fun mattr():Double? {
            val n=size;val w=MATTR_WINDOW
            if(n<MIN_VOCABULARY_TOKENS)return null
            val seen=IntArray(ids.size);var distinct=0;var total=0.0
            for(i in 0 until n) {
                if(seen[stream[i]]++==0)distinct++
                if(i>=w && --seen[stream[i-w]]==0)distinct--
                if(i>=w-1)total+=distinct.toDouble()/w
            }
            return total/(n-w+1)
        }
    }

    /** Scripts written without spaces between words. Their runs of letters are split by the phone's word breaker, as the headline count is. */
    private val unspaced=setOf(
        Character.UnicodeScript.HAN,Character.UnicodeScript.HIRAGANA,Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.THAI,Character.UnicodeScript.LAO,Character.UnicodeScript.KHMER,Character.UnicodeScript.MYANMAR,
    )
    private fun isUnspaced(token:String)=token.any {it>='\u0E00'} && token.codePoints().anyMatch {Character.isLetter(it) && Character.UnicodeScript.of(it) in unspaced}

    /** One word breaker for one [build], made only when a text needs it. It is not safe to share between threads. */
    private class WordSplitter {
        private val breaker by lazy {android.icu.text.BreakIterator.getWordInstance(Locale.ROOT)}
        fun split(token:String,piece:(String)->Unit) {
            breaker.setText(token)
            var start=breaker.first();var end=breaker.next()
            while(end!=android.icu.text.BreakIterator.DONE) {
                piece(token.substring(start,end))
                start=end;end=breaker.next()
            }
        }
    }

    /** Ranks both languages for [current] texts. [previous] texts, when given, decide which words are new. [hidden] words never appear. */
    fun build(current:List<String>,previous:List<String>?,hidden:Set<String> = emptySet()):InsightWordLists {
        val splitter=WordSplitter()
        val now=arrayOf(Tally(),Tally());current.forEach {scan(it,now,true,splitter)}
        val before=previous?.let {texts->arrayOf(Tally(),Tally()).also {t->texts.forEach {scan(it,t,false,splitter)}}}
        val hide=hidden.map {it.lowercase(Locale.ROOT)}.toSet()
        fun list(lang:Int):InsightWordList {
            val tally=now[lang];val old=before?.get(lang)?.words
            fun ranked(source:Map<String,Int>,min:Int,top:Int,phrase:Boolean)=source.entries
                .filter {it.value>=min && (if(phrase)it.key.split(' ').none {part->part in hide} else it.key !in hide)}
                .sortedWith(compareByDescending<Map.Entry<String,Int>> {it.value}.thenBy {it.key}).take(top)
                .map {InsightWord(it.key,it.value,!phrase && old!=null && it.key !in old)}
            return InsightWordList(tally.tokens,ranked(tally.words,MIN_WORD_COUNT,TOP_WORDS,false),ranked(tally.phrases,MIN_PHRASE_COUNT,TOP_PHRASES,true),tally.unique,tally.mattr())
        }
        return InsightWordLists(list(EN),list(TA))
    }

    /** A letter in any script other than Latin. Common and Inherited marks (digits, joiners, combining signs) never decide the list on their own. */
    private fun isOtherScriptLetter(cp:Int):Boolean {
        if(!Character.isLetter(cp))return false
        val script=Character.UnicodeScript.of(cp)
        return script!=Character.UnicodeScript.LATIN && script!=Character.UnicodeScript.COMMON && script!=Character.UnicodeScript.INHERITED
    }

    private fun isWordChar(cp:Int)=Character.isLetterOrDigit(cp) ||
        Character.getType(cp).let {it==Character.NON_SPACING_MARK.toInt() || it==Character.COMBINING_SPACING_MARK.toInt()}

    /**
     * Splits [text] into runs of one script. Punctuation other than spaces ends a run, so phrases never span a sentence or comma.
     * Words written without spaces are counted one by one and never form phrases, which are joined with a space.
     */
    private fun scan(text:String,tallies:Array<Tally>,phrases:Boolean,splitter:WordSplitter) {
        val run=ArrayList<String>();var runScript=-1
        val word=StringBuilder()
        fun endRun() {
            if(runScript>=0 && phrases)phrases(run,runScript,tallies[runScript])
            run.clear();runScript=-1
        }
        fun add(raw:String,inRun:Boolean) {
            val script=when {
                raw.codePoints().anyMatch {isOtherScriptLetter(it)}->TA
                raw.any {Character.UnicodeScript.of(it.code)==Character.UnicodeScript.LATIN}->EN
                else->-1
            }
            if(script<0) {endRun();return}
            val token=raw.lowercase(Locale.ROOT)
            if(inRun) {
                if(script!=runScript)endRun()
                runScript=script;run+=token
            }
            val tally=tallies[script];tally.tokens++
            if(phrases)tally.note(token)
            if(token.length>=2 && token !in stops[script])tally.words.merge(token,1,Int::plus)
        }
        fun endWord() {
            if(word.isEmpty())return
            val token=word.toString().trimEnd('\'');word.setLength(0)
            if(token.isEmpty())return
            if(isUnspaced(token)) {endRun();splitter.split(token) {add(it,false)}} else add(token,true)
        }
        var i=0
        while(i<text.length) {
            val cp=text.codePointAt(i);i+=Character.charCount(cp)
            when {
                isWordChar(cp)->word.appendCodePoint(cp)
                (cp=='\''.code || cp=='’'.code) && word.isNotEmpty()->word.append('\'')
                Character.isWhitespace(cp) && cp!='\n'.code->endWord()
                else->{endWord();endRun()}
            }
        }
        endWord();endRun()
    }

    private fun phrases(run:List<String>,script:Int,tally:Tally) {
        val stop=stops[script]
        for(n in 2..3) for(start in 0..run.size-n) {
            val first=run[start];val last=run[start+n-1]
            if(first in stop || last in stop || first.length<2 || last.length<2)continue
            val key=if(n==2)"$first ${run[start+1]}" else "$first ${run[start+1]} $last"
            tally.phrases.merge(key,1,Int::plus)
        }
    }
}
