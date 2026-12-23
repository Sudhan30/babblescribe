package dev.sudharsana.babbleflow

import android.content.Context
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/** What one tidy run on a saved note produced. [after] is null when nothing can be kept; [line] says what happened. */
data class TidyResult(
    val before:String,val after:String?,
    /** The rewrite style a kept result is filed under: `light` or `polished` (a paired server that ran Light records `light`). */
    val style:String,val model:String,val destination:String,val line:String,
    /** The share of a long note that was tidied, when only some parts were: "3 of 5 parts tidied · the rest kept as it was". */
    val partial:String?=null,val keepable:Boolean=false,
)

/**
 * ADR-010 H4: Fix punctuation (Light) and Polish (Polished) on a saved note. It is [PolishSample]'s plan and run with the style forced and
 * the note's saved text as the input: polishing step 1, the cloud gate and the Private session applied when the chip is shown and again at send
 * time, the strict check of a real take, the paired server's verdict, and polishing's own usage rows (feature `polish`, totals only when private).
 * Nothing is stored here. The caller keeps the result through [TranscriptRepository.keepRewrite] only after the user reviews it.
 */
object TidyRun {
    const val MAX_CHARS=30_000
    const val TOO_BIG="This note is too long to tidy at once"
    const val NOTHING_TO_TIDY="Nothing to tidy"
    const val NOTHING_CHANGED="Nothing changed"
    const val UNCHANGED="Already tidy · nothing to change"
    const val TOO_SLOW="This took too long · your note is unchanged"
    const val PLAN_FAILED="Could not check where this goes. Open the note again."
    /** The time one section may take when the server does not say: its own request limit (20 s) plus a margin. */
    private const val SECTION_MS=25_000L
    /**
     * The most any run gets. A run on this phone gets all of it: each of its pieces has its own deadline and watchdog ([LocalPolishPlan.deadlineMs]),
     * with the engine start on the first, and the speed they follow is only known inside the step.
     */
    internal const val MAX_RUN_MS=600_000L
    /** The whole run's limit for [sections] parts: each part's time, plus the server's startup time once for a paired server. */
    internal fun timeoutMs(sections:Int,capability:CleanupCapability?=null):Long {
        val each=capability?.budget?.callSeconds(FaithfulCleanup.SECTION_CHARS,false)?.times(1000) ?: SECTION_MS
        val startup=capability?.budget?.startupS?.times(1000)?.toLong() ?: 0L
        return minOf(MAX_RUN_MS,each*sections.coerceAtLeast(1)+startup)
    }
    val STYLES=setOf(PolishStyles.LIGHT,PolishStyles.POLISHED)

    /** The Private session switch (and an ephemeral take) is read at call time, like a rewrite does, so no screen can forget it. */
    fun privateNow(privateSession:Boolean):Boolean {
        val live=RecordingRuntime.peek()?.state?.value
        return privateSession || live?.gatesPrivate==true
    }
    /** Whether a chip may run now and where it goes, or why it may not. Reads the flow and keys, so call it off the main thread. */
    fun plan(c:Context,styleId:String,privateSession:Boolean):SamplePlan {
        require(styleId in STYLES) {"Tidy runs Light or Polished"}
        return PolishSample.plan(c,PolishStyle(styleId),privateNow(privateSession))
    }
    /** Says where the note goes before the user taps. */
    fun destination(route:DictationCleanupRoute):String {
        if(route.onPhone || route.phoneModel)return PolishSample.ON_PHONE
        val profile=route.profile ?: return "Goes to your server (${connectionHost(route.paired?.baseUrl.orEmpty())})."
        val to="${profile.name.trim()} (${connectionHost(profile.baseUrl)})"
        return if(profile.isPrivateStep())"Sends this note to $to. It stays on your own network."
        else "Sends this note to $to. Their terms apply. May be charged."
    }
    /** The rewrite style to file a result under: what really ran, and only ever light or polished. */
    internal fun recordedStyle(requested:String,ran:String?)=(ran ?: requested).takeIf {it in STYLES} ?: PolishStyles.LIGHT

    /**
     * Puts tidied parts back together with the note's own whitespace between them: the cleaner trims each part, so a part keeps the
     * leading and trailing whitespace its original words had. A part that was not tidied is its original words.
     */
    internal fun rejoin(originals:List<String>,tidied:Map<Int,String>,spans:Map<Int,Int> = emptyMap()):String {
        val out=StringBuilder();var i=0
        while(i<originals.size) {
            val text=tidied[i]
            // A part may cover several sections: its text stands for all of them.
            val span=if(text==null)1 else (spans[i] ?: 1).coerceIn(1,originals.size-i)
            val original=originals.subList(i,i+span).joinToString("")
            out.append(if(text==null)original else original.takeWhile {ch->ch.isWhitespace()}+text.trim()+original.takeLastWhile {ch->ch.isWhitespace()}.takeIf {original.isNotBlank()}.orEmpty())
            i+=span
        }
        return out.toString()
    }

    /**
     * [epoch] is the history epoch read when the run started; it labels the usage rows. The route is planned again here, whatever the screen
     * showed. [expectedDestination] is the line the user saw: if the route now goes somewhere else, nothing is sent and the new line is shown.
     */
    suspend fun run(c:Context,styleId:String,note:String,privateSession:Boolean,language:String="auto",epoch:Long?=null,
                    cleaner:DictationCleaner=PolishSample.cleanerFor(c),timeoutMs:Long?=null,expectedDestination:String?=null):TidyResult {
        require(styleId in STYLES) {"Tidy runs Light or Polished"}
        val text=note.trim()
        fun refused(line:String)=TidyResult(note,null,styleId,"","",line)
        if(text.isEmpty())return refused(NOTHING_TO_TIDY)
        if(text.length>MAX_CHARS)return refused(TOO_BIG)
        val private=privateNow(privateSession)
        // The rules are applied again here, so a screen that is out of date can never send what a real take would refuse.
        val plan=plan(c,styleId,privateSession)
        if(plan !is SamplePlan.Ready)return refused((plan as SamplePlan.Refused).reason)
        // A name on the user's own network is only ever dialled from the own network, whatever the gate says.
        val planned=if(plan.route.profile?.isPrivateStep()==true)plan.route.copy(ownNetworkOnly=true) else plan.route
        val destination=destination(planned)
        if(expectedDestination!=null && destination!=expectedDestination)return refused("Where this goes changed. $destination Tap again to continue.")
        val route=planned.copy(report=CleanupReport(java.util.UUID.randomUUID().toString(),private,epoch))
        val originals=FaithfulCleanup.sections(sequenceOf(text)).map {it.target}.toList()
        val tidied=java.util.concurrent.ConcurrentHashMap<Int,String>()
        val spans=java.util.concurrent.ConcurrentHashMap<Int,Int>()
        val document=CleanupDocument({sequenceOf(text)},onSection={index,tidiedText,ok,span->if(ok) {spans[index]=span;tidied[index]=tidiedText}})
        // A connection takes the note in large parts, each with a longer limit, and may then be asked again section by section.
        val whole=largePartMs(route,text)
        val limit=timeoutMs ?: if(route.phoneModel)MAX_RUN_MS else minOf(MAX_RUN_MS,timeoutMs(originals.size,if(route.paired!=null && cleaner is AndroidDictationCleaner)cleaner.knownCapability(route) else null)+whole)
        var stoppedEarly=false
        val result=try {
            withTimeout(limit) {cleaner.clean(document,route,language,emptyList()) {}}
        } catch(_:TimeoutCancellationException) {
            // The parts that finished are kept; the rest stay as they were.
            val done=spans.values.sum();stoppedEarly=true
            if(done==0)return TidyResult(text,null,styleId,route.model,destination,TOO_SLOW)
            DictationCleanupResult(rejoin(originals,tidied,spans),"partial",null,route.model,cleanedSections=done,totalSections=originals.size,style=styleId)
        }
        val style=recordedStyle(styleId,result.style)
        val ranOther=result.style!=null && result.style!=styleId
        val verdict=if(ranOther)"Accepted · ${PolishSample.ranBy(route)} ran ${PolishStyles.displayName(result.style!!)} instead" else "Accepted"
        return when(result.outcome) {
            "cleaned","partial"-> {
                // With every part reported, the note is rebuilt from them with its own line breaks; otherwise the cleaner's text is used.
                val after=if(result.outcome=="cleaned" && spans.values.sum()==originals.size)rejoin(originals,tidied,spans) else if(result.outcome=="partial" && tidied.isNotEmpty())rejoin(originals,tidied,spans) else result.text
                val partial=if(result.outcome=="partial" && result.totalSections>0)"${result.cleanedSections} of ${result.totalSections} parts tidied · the rest kept as it was" else null
                when {
                    after.isBlank()->TidyResult(text,null,style,route.model,destination,PolishSample.NOTHING_LEFT)
                    after==text->TidyResult(text,null,style,route.model,destination,UNCHANGED)
                    else->TidyResult(text,after,style,route.model,destination,if(stoppedEarly)"Stopped early · $verdict" else verdict,partial,keepable=true)
                }
            }
            "empty"->TidyResult(text,null,style,route.model,destination,PolishSample.NOTHING_LEFT)
            // raw_fallback: every check or request failed, so the words are as they were and there is nothing to keep.
            else->TidyResult(text,null,style,route.model,destination,result.warning?.let {"$NOTHING_CHANGED · $it"} ?: NOTHING_CHANGED)
        }
    }
}

/** The extra time a run gets when any of its steps is a cloud connection, which may be sent the whole text in one request. */
internal fun largePartMs(route:DictationCleanupRoute,text:String):Long = if(route.steps().any {it.profile?.isPrivateStep()==false})CloudPolishPlan.seconds(text)*1000 else 0L
