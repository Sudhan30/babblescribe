package dev.sudharsana.babbleflow

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A note ready to send. [text] may be cut to 6,000 characters; the label's hash is always of the note's full text. */
data class LabelItem(val entry:TranscriptEntry,val text:String,val truncated:Boolean)

/** Which notes are read, and how they are grouped into requests (ADR-003 section 3). */
object LabelPacking {
    const val MIN_WORDS=15
    const val LONG_CHARS=1500
    const val CUT_CHARS=6000
    const val PACK_NOTES=8
    const val PACK_CHARS=4000
    const val RUN_NOTES=400
    const val RUN_CHARS=200_000

    /** Long enough to read, and the user's own voice: a shared note holds another person's words and is never sent for Themes or tone. */
    fun eligible(entry:TranscriptEntry)=TranscriptSource.isOwnVoice(entry.source) && TranscriptWords.count(entry.text)>=MIN_WORDS
    /** What is sent: invisible format characters are dropped, except the joiners Tamil needs (U+200C, U+200D). */
    fun sendable(text:String)=text.replace("\r\n","\n").replace('\r','\n').filter {Character.getType(it)!=Character.FORMAT.toInt() || it=='\u200C' || it=='\u200D'}
    fun item(entry:TranscriptEntry):LabelItem {
        val text=sendable(entry.text)
        if(text.length<=CUT_CHARS)return LabelItem(entry,text,false)
        var cut=text.lastIndexOf(' ',CUT_CHARS).let {if(it<CUT_CHARS/2)text.lastIndexOfAny(charArrayOf('\n','\t'),CUT_CHARS).takeIf {n->n>=CUT_CHARS/2} ?: it else it}
        if(cut<CUT_CHARS/2) {cut=CUT_CHARS;if(Character.isHighSurrogate(text[cut-1]))cut--}
        return LabelItem(entry,text.substring(0,cut).trimEnd(),true)
    }
    fun language(entry:TranscriptEntry)=when {"ta" in entry.languages->"ta";"en" in entry.languages->"en";else->"auto"}
    /** Long notes go alone; the rest are packed in creation order, up to [maxNotes] notes or [maxChars] characters per request. */
    fun pack(items:List<LabelItem>,maxNotes:Int=PACK_NOTES,maxChars:Int=PACK_CHARS):List<List<LabelItem>> {
        val out=mutableListOf<List<LabelItem>>();var current=mutableListOf<LabelItem>();var chars=0
        fun flush() {if(current.isNotEmpty())out+=current.toList();current=mutableListOf();chars=0}
        items.sortedWith(compareBy({it.entry.createdAt},{it.entry.id})).forEach {item->
            if(item.entry.text.length>=LONG_CHARS) {flush();out+=listOf(item)}
            else {
                if(current.size>=maxNotes || chars+item.text.length>maxChars)flush()
                current+=item;chars+=item.text.length
            }
        }
        flush();return out
    }
    /** The notes this run will read: not yet labelled for this text and prompt, newest first up to the run bounds. */
    fun pending(candidates:List<TranscriptEntry>,existing:Map<String,NoteLabel>):List<TranscriptEntry> {
        var chars=0
        return candidates.filter {eligible(it)}.filter {e->existing[e.id].let {it==null || it.promptVersion!=LabelSets.PROMPT_VERSION || it.textSha256!=NoteLabels.hash(e.text)}}
            .sortedByDescending {it.createdAt}.takeWhile {chars+=minOf(it.text.length,CUT_CHARS);chars<=RUN_CHARS}.take(RUN_NOTES)
    }
}

enum class RunPhase {IDLE,RUNNING,PAUSED,DONE,STOPPED}
/** [message] is the plain-words reason for a pause or stop. [more] counts eligible notes left over once the per run bound was reached. */
data class LabelRunState(val phase:RunPhase=RunPhase.IDLE,val total:Int=0,val done:Int=0,val failed:Int=0,val more:Int=0,val message:String="") {
    val left get()=(total-done-failed).coerceAtLeast(0)
    val percent get()=if(total==0)0 else (done+failed)*100/total
}

/**
 * While a label call is in flight the server holds its one GPU gate for the whole call, so a dictation that starts meanwhile would get
 * a busy answer. The speech flow reads this to wait for the paired server instead of moving on to the next step.
 */
object LabelGate {
    @Volatile private var until=0L
    /** Asks the server whether its gate is free. Set with the hold; the speech flow polls it instead of re-uploading audio. */
    @Volatile var probe:(suspend ()->Boolean?)?=null
        private set
    /** Monotonic milliseconds. Test hook. */
    @Volatile var clock:()->Long = {System.nanoTime()/1_000_000}
    /** A call started: the server may hold its gate for as long as the call's budget. A shorter hold never cuts a longer one that is still running. */
    fun hold(ms:Long,probe:(suspend ()->Boolean?)?=null) {until=maxOf(until,clock()+ms);this.probe=probe}
    /** The server answered, so it has let go of its gate. */
    fun release() {until=0L;probe=null}
    /** The call ended without an answer: the server may need [ms] more to notice (or to finish loading a model), no longer. */
    fun shrink(ms:Long) {until=minOf(until,clock()+ms)}
    fun remainingMs()=(until-clock()).coerceAtLeast(0)
    fun holding()=remainingMs()>0
    /** How long a cancelled call can still keep the server busy while it notices the disconnect. */
    const val GRACE_MS=5_000L
}

/**
 * One tapped run on the paired server. Foreground only, one request at a time, dictation first, never another route.
 * A request in flight is cancelled the moment a dictation starts or the app leaves the screen, so the server frees its GPU.
 * Everything that waits or reads the world is injected, so tests drive it with a fake clock.
 */
class LabelRun(
    private val repo:TranscriptRepository,private val route:LabelRoute,private val client:LabelsClient,
    private val currentRoute:()->LabelRoute?,private val foreground:()->Boolean,private val busy:()->Boolean,
    private val sleep:suspend (Long)->Unit = {delay(it)},private val clock:()->Long = System::currentTimeMillis,
    private val onState:(LabelRunState)->Unit = {},private val poll:suspend (Long)->Unit = {delay(it)},
) {
    private class Req(val items:List<LabelItem>,val stage:Int)
    private class Stop(val state:LabelRunState):Exception()
    private sealed class Reply {
        class Sent(val result:LabelBatchResult):Reply()
        /** The whole answer was unusable. */
        object Malformed:Reply()
        /** The server refused the request itself (422). */
        object Rejected:Reply()
        /** A dictation started or the app left the screen: the call was cancelled. */
        object Interrupted:Reply()
        /** Waited after a busy or failed answer: go round again, so the notes are re-read before the next send. */
        object Retry:Reply()
    }
    private var busyTries=0
    private var state=LabelRunState()
    private var epoch=0L
    private fun publish(next:LabelRunState) {state=next;onState(next)}

    suspend fun run(candidates:List<TranscriptEntry>):LabelRunState {
        epoch=repo.policy().epoch
        val existing=repo.sweepLabels().associateBy {it.noteId}
        val eligible=candidates.filter {LabelPacking.eligible(it)}.count {e->existing[e.id].let {it==null || it.promptVersion!=LabelSets.PROMPT_VERSION || it.textSha256!=NoteLabels.hash(e.text)}}
        val todo=LabelPacking.pending(candidates,existing)
        publish(LabelRunState(RunPhase.RUNNING,todo.size,more=eligible-todo.size))
        if(todo.isEmpty()) {publish(state.copy(phase=RunPhase.DONE));return state}
        val net=intArrayOf(0)    // failures in a row, shared across requests
        try {
            val capability=guard(net) {client.capability()} ?: throw Stop(state.copy(phase=RunPhase.STOPPED,message=UPDATE))
            val queue=ArrayDeque<Req>()
            LabelPacking.pack(todo.map {LabelPacking.item(it)},capability.maxNotes,minOf(capability.maxChars,LabelPacking.PACK_CHARS)).forEach {queue+=Req(it,0)}
            var cold=true
            while(queue.isNotEmpty()) {
                gate()
                val unit=live(queue.first())
                if(unit==null) {queue.removeFirst();continue}
                queue[0]=unit
                val reply=send(unit,capability,cold,net)
                if(reply is Reply.Interrupted || reply is Reply.Retry) continue      // back to the gate and a fresh look at the notes; nothing was lost
                cold=false
                queue.removeFirst()
                when(reply) {
                    is Reply.Sent->reply.result.notes.forEach {(n,parsed)->
                        val item=unit.items[n-1]
                        if(parsed!=null)store(item,parsed,reply.result.model)
                        else if(unit.items.size>1)queue.addFirst(Req(listOf(item),1))     // retried once on its own
                        else if(unit.stage==0)queue.addFirst(Req(unit.items,1))
                        else fail(item)
                    }
                    Reply.Malformed->malformed(unit,queue)
                    Reply.Rejected->rejected(unit,queue)
                    Reply.Interrupted,Reply.Retry->{}
                }
            }
            publish(state.copy(phase=RunPhase.DONE,message=NO_MESSAGE))
        } catch(stop:Stop) {publish(stop.state)}
        return state
    }

    /** Before every request: the history is the one this run started on, the connection is the same, and no dictation is running. */
    private suspend fun gate() {
        while(true) {
            if(repo.policy().epoch!=epoch)throw Stop(state.copy(phase=RunPhase.STOPPED,message=HISTORY_CLEARED))
            if(!foreground())throw Stop(state.copy(phase=RunPhase.PAUSED,message=NO_MESSAGE))
            if(currentRoute()!=route)throw Stop(state.copy(phase=RunPhase.STOPPED,message=CONNECTION_CHANGED))
            if(!busy())break
            publish(state.copy(message=WAITING));sleep(500)
        }
        if(state.message.isNotEmpty())publish(state.copy(message=NO_MESSAGE))
    }

    /** The notes of [req] as they are right now. A note deleted or edited since the run began is dropped, never sent. */
    private suspend fun live(req:Req):Req? {
        val kept=req.items.filter {item->repo.entry(item.entry.id)?.text==item.entry.text}
        if(kept.size!=req.items.size)publish(state.copy(total=(state.total-(req.items.size-kept.size)).coerceAtLeast(0)))
        return if(kept.isEmpty())null else if(kept.size==req.items.size)req else Req(kept,req.stage)
    }

    /** Sends one request. Throws [Stop] when the run must pause or stop. A wait before a retry ends in [Reply.Retry], never a second send from here. */
    private suspend fun send(unit:Req,capability:LabelsCapability,cold:Boolean,net:IntArray):Reply {
        val notes=unit.items.mapIndexed {i,item->LabelRequestNote(i+1,LabelPacking.language(item.entry),item.text)}
        val seconds=capability.budget.callSeconds(notes.sumOf {it.text.length},cold)
        var answered=false
        try {
            LabelGate.hold(seconds*1000) {client.available()}
            val reply=watched(notes,seconds)
            if(reply is Reply.Sent) {answered=true;LabelGate.release();net[0]=0;busyTries=0}
            return reply
        } catch(e:LabelMalformed) {answered=true;LabelGate.release();return Reply.Malformed}
        catch(e:LabelUnsupported) {answered=true;LabelGate.release();throw Stop(state.copy(phase=RunPhase.STOPPED,message=UPDATE))}
        catch(e:LabelHttpException) {
            answered=true;LabelGate.release()      // an answer came back, so the server is not holding its gate for us
            when {
                e.code==422 -> return Reply.Rejected
                e.code==429 -> {
                    if(busyTries>=BACKOFF.size) {busyTries=0;throw Stop(state.copy(phase=RunPhase.PAUSED,message=BUSY))}
                    publish(state.copy(message=BUSY_RETRY));sleep(BACKOFF[busyTries++]);return Reply.Retry
                }
                e.code==401 || e.code==403 -> throw Stop(state.copy(phase=RunPhase.PAUSED,message=KEY_REJECTED))
                e.code==503 -> throw Stop(state.copy(phase=RunPhase.STOPPED,message=if(e.outcome=="unconfigured")UPDATE else UNAVAILABLE))
                else -> {unreachable(net);sleep(1000);return Reply.Retry}
            }
        } catch(e:CancellationException) {throw e}
        catch(e:java.io.IOException) {unreachable(net);sleep(1000);return Reply.Retry}
        finally {
            // No answer (cancelled, dropped, timed out): the server only needs to notice, or to finish a cold start our call began.
            if(!answered)LabelGate.shrink(if(cold)(capability.budget.startupS*1000).toLong() else LabelGate.GRACE_MS)
        }
    }

    /** The call, watched: it is cancelled as soon as a dictation starts anywhere or the app is no longer the one on screen. */
    private suspend fun watched(notes:List<LabelRequestNote>,seconds:Long):Reply = coroutineScope {
        val call=async {client.label(notes,seconds)}
        val watcher=launch {
            var ticks=0
            // A switch flipped meanwhile (Private session) ends the call; the gate then stops the run. The route is read about once a second.
            while(true) {poll(POLL_MS);if(busy() || !foreground() || (++ticks%5==0 && currentRoute()!=route)) {call.cancel();break}}
        }
        try {Reply.Sent(call.await())}
        catch(e:CancellationException) {currentCoroutineContext().ensureActive();Reply.Interrupted}
        finally {watcher.cancel()}
    }
    private fun unreachable(net:IntArray) {
        if(++net[0]>=3)throw Stop(state.copy(phase=RunPhase.PAUSED,message=cantReach(route.host)))
    }
    private suspend fun <T> guard(net:IntArray,block:suspend ()->T):T {
        while(true) {
            try {return block()}
            catch(e:CancellationException) {throw e}
            catch(e:LabelHttpException) {
                if(e.code==401 || e.code==403)throw Stop(state.copy(phase=RunPhase.PAUSED,message=KEY_REJECTED))
                if(e.code==404)throw Stop(state.copy(phase=RunPhase.STOPPED,message=UPDATE))
                if(e.code==503)throw Stop(state.copy(phase=RunPhase.STOPPED,message=if(e.outcome=="unconfigured")UPDATE else UNAVAILABLE))
                unreachable(net);sleep(1000)
            } catch(e:java.io.IOException) {unreachable(net);sleep(1000)}
            gate()
        }
    }

    /** Whole response unusable: resend once, then split a batch into single note requests, then give up on that note. */
    private suspend fun malformed(unit:Req,queue:ArrayDeque<Req>) {
        when {
            unit.stage==0 -> queue.addFirst(Req(unit.items,1))
            unit.items.size>1 -> unit.items.reversed().forEach {queue.addFirst(Req(listOf(it),1))}
            else -> fail(unit.items.single())
        }
    }
    /** The server refused the request (422), perhaps over one odd note: split at once, and a single note that is refused is given up. */
    private suspend fun rejected(unit:Req,queue:ArrayDeque<Req>) {
        if(unit.items.size>1)unit.items.reversed().forEach {queue.addFirst(Req(listOf(it),1))} else fail(unit.items.single())
    }

    private suspend fun store(item:LabelItem,parsed:ParsedLabels,model:String) {
        val label=NoteLabel(item.entry.id,NoteLabels.hash(item.entry.text),model=model,route="server",host=route.host,ok=true,truncated=item.truncated,
            themes=parsed.themes,tone=parsed.tone,register=parsed.register,labelledAt=clock(),attempts=1)
        // A note deleted, edited or cleared during the run is skipped without a trace; the write guard decides.
        repo.saveLabel(label,epoch)
        publish(state.copy(done=state.done+1))
    }
    private suspend fun fail(item:LabelItem) {
        val label=NoteLabel(item.entry.id,NoteLabels.hash(item.entry.text),route="server",host=route.host,ok=false,truncated=item.truncated,labelledAt=clock(),attempts=2)
        repo.saveLabel(label,epoch)
        publish(state.copy(failed=state.failed+1))
    }
    companion object {
        const val UPDATE="Your server needs an update to find themes"
        const val UNAVAILABLE="Your server is unavailable right now"
        const val HISTORY_CLEARED="Your history was cleared · run again"
        const val CONNECTION_CHANGED="Connection changed · run again to confirm"
        const val WAITING="Waiting for your dictation to finish"
        const val BUSY="Your server is busy"
        const val BUSY_RETRY="Your server is busy · trying again"
        const val KEY_REJECTED="Key rejected · fix in Connections"
        const val CANCELLED="Cancelled"
        const val WENT_WRONG="Something went wrong · try again"
        const val THEMES_PAUSED="Themes are paused while On this phone only is on"
        const val PAIR_FIRST="Pair your GPU server first"
        const val CLOUD_OFF="Themes need a server on your own network while a Private session is on"
        fun cantReach(host:String)="Can't reach $host"
        const val POLL_MS=200L
        val BACKOFF=listOf(2000L,4000L,8000L)
    }
}

/** App scoped: one run at a time, owned by the app and not by a screen, so rotating or leaving Insights does not cancel it. */
object LabelRunController {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
    private val mutable=MutableStateFlow(LabelRunState())
    val state:StateFlow<LabelRunState> get()=mutable
    private var job:Job?=null
    /** The run's id in [LiveWork]: one run at a time, and it names no recording. */
    internal const val RUN_ID="label-run"
    /** Test hooks: the repository, and whether a dictation is running. */
    internal var repoProvider:(Context)->TranscriptRepository = {TranscriptRepository.get(it)}
    internal var busyProvider:(Context)->Boolean = {c->RecordingRuntime.get(c).state.value.let {it.phase==StudioPhase.RECORDING || it.phase==StudioPhase.PROCESSING}}
    private val onCleared:()->Unit = {cancel()}
    @Synchronized fun running()=job?.isActive==true
    /**
     * Starts, or continues after a pause: finished notes already have rows, so only the rest is read. The caller passes the notes as
     * they are now; nothing is remembered between runs, so no note text outlives its run.
     */
    @Synchronized fun start(c:Context,candidates:List<TranscriptEntry>) {
        if(running())return
        val app=c.applicationContext
        val route=LabelRoute.capture(app)
        if(route==null) {mutable.value=LabelRunState(RunPhase.STOPPED,message=if(PhoneOnly.isOn(app))LabelRun.THEMES_PAUSED else if(TidyRun.privateNow(false) && runCatching {PairedServer.capture(app)}.isSuccess)LabelRun.CLOUD_OFF else LabelRun.PAIR_FIRST);return}
        val repo=repoProvider(app);repo.addClearListener(onCleared)
        val run=LabelRun(repo,route,LabelsClient(route,usage=runCatching {TextUsage.paired(app,"labels")}.getOrNull()),{LabelRoute.capture(app)},{AppVisibility.isVisible},{busyProvider(app)},onState={mutable.value=it})
        mutable.value=LabelRunState(RunPhase.RUNNING)
        job=scope.launch {
            try {LiveWork.run(RUN_ID,LiveKind.LABEL_RUN) {run.run(candidates)}}
            catch(e:CancellationException) {mutable.value=mutable.value.copy(phase=RunPhase.STOPPED,message=LabelRun.CANCELLED);throw e}
            catch(e:Exception) {mutable.value=mutable.value.copy(phase=RunPhase.PAUSED,message=LabelRun.WENT_WRONG)}
        }
    }
    @Synchronized fun cancel() {if(running())job?.cancel() else mutable.value=LabelRunState()}
    /** Cancels the run and waits until it can no longer write, then removes every label. Nothing lands after the wipe. */
    suspend fun forget(repo:TranscriptRepository) {
        val current=synchronized(this) {job}
        current?.cancelAndJoin()
        repo.forgetLabels();mutable.value=LabelRunState()
    }
    fun reset() {mutable.value=LabelRunState()}
}

/** "Read 142 of 160 notes · 120 on your server, 22 on this phone · Oct 27", in the phone's language. The day and month take the order and marks of the phone's language ("10月27日"). */
fun labelProvenance(c:Context,labelled:List<NoteLabel>,eligible:Int,zone:ZoneId=ZoneId.systemDefault()):String {
    val ok=labelled.filter {it.ok}
    if(ok.isEmpty())return ""
    // A route is a closed word ("server", "phone"); any other route is a cloud connection, named by its host.
    val parts=ok.groupingBy {when(it.route) {"server"->Pair("server","");"phone"->Pair("phone","");else->Pair("cloud",it.host)}}.eachCount().entries.sortedByDescending {it.value}
    val where=parts.joinToString(c.getString(R.string.themes_provenance_join)) {(route,count)->when(route.first) {
        "server"->c.getString(R.string.themes_provenance_server,count)
        "phone"->c.getString(R.string.themes_provenance_phone,count)
        else->c.getString(R.string.themes_provenance_host,count,route.second)
    }}
    val date=Instant.ofEpochMilli(ok.maxOf {it.labelledAt}).atZone(zone).format(DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(Locale.getDefault(),"dMMM"),Locale.getDefault()))
    return c.resources.getQuantityString(R.plurals.themes_provenance_read,eligible,ok.size,eligible,where,date)
}

/**
 * The words the user reads for the fixed English messages a themes run publishes. The constants stay English because the run compares and
 * stores them; a screen shows [LabelRunState.message] through [show], which gives the phone's language for a message it knows and the text
 * itself for any other.
 */
internal object LabelRunText {
    private val exact:Map<String,Int> = mapOf(
        LabelRun.UPDATE to R.string.l10n_st_lr_update,
        LabelRun.UNAVAILABLE to R.string.l10n_st_lr_unavailable,
        LabelRun.HISTORY_CLEARED to R.string.l10n_st_lr_history_cleared,
        LabelRun.CONNECTION_CHANGED to R.string.l10n_st_lr_connection_changed,
        LabelRun.WAITING to R.string.l10n_st_lr_waiting,
        LabelRun.BUSY to R.string.l10n_st_lr_busy,
        LabelRun.BUSY_RETRY to R.string.l10n_st_lr_busy_retry,
        LabelRun.KEY_REJECTED to R.string.l10n_st_lr_key_rejected,
        LabelRun.CANCELLED to R.string.l10n_st_lr_cancelled,
        LabelRun.WENT_WRONG to R.string.l10n_st_lr_went_wrong,
        LabelRun.THEMES_PAUSED to R.string.l10n_st_lr_themes_paused,
        LabelRun.PAIR_FIRST to R.string.l10n_st_lr_pair_first,
        LabelRun.CLOUD_OFF to R.string.l10n_st_lr_cloud_off,
    )
    private val cantReach=Regex("""^Can't reach (.*)$""")

    fun show(c:Context,text:String):String {
        exact[text]?.let {return c.getString(it)}
        cantReach.matchEntire(text)?.let {return c.getString(R.string.l10n_st_lr_cant_reach,it.groupValues[1])}
        return text
    }
}
