package dev.sudharsana.babbleflow

import android.os.SystemClock
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

enum class StudioStage { TRANSCRIBING, CLEANING }
enum class StudioPhase { IDLE, RECORDING, PROCESSING, READY, ERROR }
data class StudioState(val phase:StudioPhase=StudioPhase.IDLE,val level:Float=0f,val durationMs:Long=0,
    val text:StudioText?=null,val entryId:String?=null,val message:String="",val retry:Boolean=false,
    /** The Private session switch on the Recorder. It covers exactly one take: it is consumed when the take's audio is captured (the take keeps its own [takePrivate]), and a cancel or a take that ends in an error with no Retry clears it. A take that never began (a setup failure, no microphone, a refused start) and an ephemeral take leave it on. */
    val privateSession:Boolean=false,
    /** The current take, and the result it leaves, is private. Set when the take starts from a switch that was on, and kept through its retries and cleanup. Cleared when the state is replaced (cancel, a new take, a recovery) or the take ends in an error with no Retry. */
    val takePrivate:Boolean=false,val ephemeral:Boolean=false,val saving:Boolean=false,val quickCapture:Boolean=false,val copyPending:Boolean=false,
    val locked:Boolean=false,
    /** A quick tap on the bar's record button locked this take, so 15 seconds of silence may end it. A swipe up or a screen reader lock never sets it. */
    val lockedByTap:Boolean=false,val paused:Boolean=false,val sessionId:String="",val source:String="studio",
    val stage:StudioStage=StudioStage.TRANSCRIBING,val cleanupRetry:Boolean=false,
    /** The polishing that waits on a retry used the Custom style, which a note's own page does not offer. */
    val retryIsCustom:Boolean=false,
    val chunk:Int=0,val chunks:Int=0,val section:Int=0,val sections:Int=0,
    /** One line when this take ran on a different step than the last one. Names and a reason only. */
    val flowNotice:FlowNotice?=null,
    /** The voice command trigger phrase as it was when this take started, or null while voice commands were off. Expansion and delivery both read this one value. */
    val commandPhrase:String?=null,
    /** Set with phase ERROR: what the engines reported, so a surface can offer the right recovery. Null for any other phase. */
    val failure:StudioFailure?=null,
    /** How the last meeting ended, shown on the Meeting screen. Set with phase IDLE (a meeting never leaves the controller busy once it ends); null for anything else. */
    val meeting:MeetingResult?=null,
    /** The language chosen for the next recording, or null (language toggle). Set by a flip while idle, ready or in error, and by a flip during a hold to talk recording. Consumed when a recording starts. */
    val nextLanguage:String?=null,
    /** The language of the recording in progress; after it ends, the frozen language the result shows. Null when the language pair is not active. */
    val takeLanguage:String?=null,
    /** The language this recording started in. */
    val startLanguage:String?=null,
    /** The first flip notice has been shown for this recording. */
    val flipNoticeShown:Boolean=false,
    /** The language whose speech model is loading after the recording ended, or null. */
    val loadingLanguage:String?=null,
    /** The language pair as the controller last saw it, or null while it is not active. */
    val pair:PairState?=null,
    /** The Recorder's editor holds changes that are not saved, so a surface outside it (the bar, the tile) can refuse to replace them. */
    val draftDirty:Boolean=false,
    /**
     * Those changes: the words as typed, or null when the editor shows [text]. Kept here so they outlast the screen. In memory only, like [text]: every new take,
     * cancel and reset builds a fresh state without them.
     */
    val draft:String?=null,
    /** [NoteLabels.hash] of the text [draft] was typed over, which Save hands to the history. */
    val draftBase:String?=null,
    /** The editor's words were replaced by something other than typing (a draft applied, Show as spoken), so the next save offers no corrections. */
    val draftRewritten:Boolean=false,
    /** The words a save of this take is writing right now, or null. Until it ends, words typed back to [text] are still an unsaved draft. */
    val pendingSave:String?=null,
    /**
     * The words that a surface confirmed it delivered: set by [StudioController.clipboardFinished] with true and [StudioController.keyboardDelivered] with true, never by a
     * failed copy, a field that changed, or the start of a copy. It holds the text itself, so any later change of the shown text (an edit, Retry polishing, a new result)
     * ends the delivery without anyone having to clear it. Read through [delivered].
     */
    val deliveredText:String?=null)

/**
 * True when starting a new take would lose something the user can still use: a result that is not saved (and not already delivered) or is being saved, an edited draft,
 * a polishing retry only the Recorder can give (see [unsavedWords]), or a failed take that can be retried. Any other saved, unedited result is safe.
 */
val StudioState.holdsUnsavedText:Boolean get()=(text!=null && draftDirty) || unsavedWords || (phase==StudioPhase.ERROR && retry)

/**
 * Words only the shared state holds: not saved and not yet delivered, being saved, waiting to be copied, or waiting on a Retry polishing that only the
 * Recorder can give. A saved note keeps its words and is polished from its own page, unless it is too long for that or the style was Custom. An edited draft is
 * [StudioState.draftDirty], kept apart.
 */
private val StudioState.unsavedWords:Boolean get() {
    val words=text?.text ?: return false
    val retryOnlyHere=cleanupRetry && (entryId==null || retryIsCustom || words.trim().length>TidyRun.MAX_CHARS)
    return (entryId==null && !delivered) || saving || copyPending || retryOnlyHere
}

/** Why the floating mic or the voice keyboard must not start a new take. Each case names what the new take would replace. */
enum class TakeHold {
    NONE,
    /** An edited draft on the Recorder that is not saved. It is the user's own work, whoever's take it began as. */
    DRAFT,
    /** A failed take whose recording is temporary (a private session, history off or a keyboard take) and still offers Retry: starting would delete the only copy of the audio. */
    TEMPORARY_AUDIO,
    /** A result that is not saved, or still waits to be copied or polished again, and is not the asking surface's own delivered result. */
    UNSAVED_TEXT,
}

/**
 * Whether a take started from the surface [asker] (the take source: [SURFACE_OVERLAY] or [SURFACE_KEYBOARD]) would replace something only this state can give
 * back. A running take is not asked about here: each surface already refuses to start over one. Saved takes never block, because their audio and text are in Notes,
 * and neither does the asking surface's own delivered result (its words are already in the field or on the clipboard). [audioTemporary] is whether the held
 * recording is deleted when a new take starts; it is not part of the state, so [StudioController.takeHeldFor] supplies it.
 *
 * The quick settings tile ([tileAction]) opens the app for a superset of these: it also opens for any result not saved, delivered or not, for a failed take
 * with no Retry or with Retry on audio kept in Notes, and for a take another surface is running. It cannot tell whose result it holds, and it opens the app
 * where a surface can only show a line. Whatever this refuses, the tile opens the app for.
 */
internal fun StudioState.heldFor(asker:String,audioTemporary:Boolean):TakeHold = when {
    phase!=StudioPhase.READY && phase!=StudioPhase.ERROR -> TakeHold.NONE
    text!=null && draftDirty -> TakeHold.DRAFT
    phase==StudioPhase.ERROR && retry && audioTemporary -> TakeHold.TEMPORARY_AUDIO
    // A take saved in Notes whose only open item is a polishing Retry keeps its words and audio there: starting over loses nothing, so it never blocks.
    entryId!=null && !saving && !copyPending -> TakeHold.NONE
    unsavedWords && !(source==asker && delivered) -> TakeHold.UNSAVED_TEXT
    else -> TakeHold.NONE
}

/**
 * Whether [fresh] goes to the same connection, address and key as [captured] and differs only in the model of the step the service refused ([refusedStepId]).
 * Anything else (another connection, address, key, language, step list, order or flag) is false, because it could send the audio somewhere the person did not choose for this take.
 * A phone step never qualifies: only a service refuses a model.
 */
internal fun sameConnectionNewModel(captured:StudioRoute,fresh:StudioRoute,refusedStepId:String?):Boolean {
    if(refusedStepId.isNullOrBlank() || captured.steps.isEmpty() || captured.steps.size!=fresh.steps.size)return false
    if(captured.local!=fresh.local || captured.key!=fresh.key || captured.cloudAllowed!=fresh.cloudAllowed || captured.onEmpty!=fresh.onEmpty || captured.pairLanguage!=fresh.pairLanguage)return false
    if(captured.server?.copy(model="")!=fresh.server?.copy(model=""))return false
    fun blind(json:String):String=runCatching {JsonGuard.objectValue(json).apply {remove("model")}.toString()}.getOrDefault(json)
    var changed=false
    captured.steps.zip(fresh.steps).forEachIndexed {i,(a,b)->
        if(a.step.copy(model="")!=b.step.copy(model="") || a.name!=b.name || a.key!=b.key || a.server?.copy(model="")!=b.server?.copy(model=""))return false
        val sameProfile=a.profileJson==b.profileJson
        if(!sameProfile && (a.local || blind(a.profileJson)!=blind(b.profileJson)))return false
        val modelMoved=a.model!=b.model || a.step.model!=b.step.model || a.server?.model!=b.server?.model || !sameProfile
        if(modelMoved) {
            if(a.local || a.step.id!=refusedStepId)return false
            changed=true
        }
        // The route level model is the first step's own.
        if(i==0 && (captured.model!=fresh.model) && !modelMoved)return false
    }
    return changed
}

/**
 * Whether [fresh] goes to the same services, addresses and models as [captured] and differs only in an API key, so a failed take can be sent
 * again with the key the person has now. Anything else is false: the flow itself (the fingerprint without its key hashes, which also covers steps that are off,
 * held or could not be built), the resolved steps, their order and the route's flags. A key that was removed never qualifies.
 */
internal fun sameRouteNewKey(captured:StudioRoute,fresh:StudioRoute):Boolean {
    if(captured.steps.isEmpty() || captured.steps.size!=fresh.steps.size)return false
    if(captured.local!=fresh.local || captured.model!=fresh.model || captured.server!=fresh.server || captured.cloudAllowed!=fresh.cloudAllowed ||
        captured.onEmpty!=fresh.onEmpty || captured.pairLanguage!=fresh.pairLanguage)return false
    if(FlowFingerprint.withoutKeys(captured.fingerprint)!=FlowFingerprint.withoutKeys(fresh.fingerprint))return false
    val pairs=captured.steps.zip(fresh.steps)
    return pairs.all {(a,b)->a.step==b.step && a.name==b.name && a.model==b.model && a.server==b.server && a.profileJson==b.profileJson &&
        (a.key==b.key || (!a.local && b.key.isNotBlank()))} && pairs.any {(a,b)->a.key!=b.key}
}

const val SURFACE_OVERLAY="overlay"
const val SURFACE_KEYBOARD="keyboard"

/** The Studio's own take view (chip, Save, Tools on the result, correction offers): the switch, a private take or a keyboard take. */
val StudioState.privateResult:Boolean get()=privateSession || takePrivate || ephemeral
/** Whether a cloud tool anywhere in the app is refused right now: the switch is on, a keyboard take runs, or a private take has not finished. A finished private result (READY) does not block other notes' tools. */
val StudioState.gatesPrivate:Boolean get()=privateSession || ephemeral || (takePrivate && phase!=StudioPhase.READY)
/** Whether Transcribe again of a saved recording is refused: the switch is on, or a private take's result is still being held. */
val StudioState.blocksRecover:Boolean get()=privateSession || takePrivate

/** The shown words are exactly the words a surface confirmed it delivered, so they exist in a field or on the clipboard as well. */
internal val StudioState.delivered:Boolean get()=deliveredText!=null && text?.text==deliveredText

/** What became of text a surface tried to place: nothing, the clipboard only, or the field as well. */
enum class Placement {
    NONE,CLIPBOARD,INSERTED;
    /** The words exist outside the Recorder: inserted, or at least copied. */
    val reached:Boolean get()=this!=NONE
}

/** How a meeting ended: [noteId] and [status] are null when nothing was kept. */
/** [detailsSaved] is true only when the meeting details were written next to the note. A note can exist without them (the audio is kept), and then "Open meeting" has nothing to open. */
data class MeetingResult(val noteId:String?,val durationMs:Long,val status:String?,val message:String,val detailsSaved:Boolean)

/** Errors that are not a provider answer: setup, permission and capture problems. A provider answer is a [FailureKind]. */
enum class StudioFault { MIC_PERMISSION, NOT_CONFIGURED, NO_SPEECH, MIC_UNAVAILABLE, START_REFUSED, DISCARDED, INTERRUPTED, MODEL_MISSING, LOW_STORAGE }

/** Faults of a take that never captured audio. Such a take does not spend the Private session switch. */
internal val NEVER_BEGAN=setOf(StudioFault.MIC_PERMISSION,StudioFault.NOT_CONFIGURED,StudioFault.MODEL_MISSING,StudioFault.MIC_UNAVAILABLE,StudioFault.START_REFUSED,StudioFault.LOW_STORAGE)

/** The facts behind an ERROR. Null parts mean unknown, and unknown never unlocks a retry. */
data class StudioFailure(
    val kind:FailureKind?=null,val delivery:Delivery?=null,val fault:StudioFault?=null,
    /** Why This phone's model did not load, when that ended the take. A reason value: a surface that shows its own sentence for it must not add the speech service one. */
    val loadFailure:ModelLoadFailure?=null,
    /** The service refused the step's model, and which step it was. Memory only: no surface stores either, and no trace code carries them. */
    val modelHint:Boolean=false,val stepId:String?=null,
    /** The take did not begin because the speech model is still downloading. */
    val downloading:Boolean=false,
)

/**
 * The marks of one measured take (onphone-speed S1a), on the controller's own clock. [speechDoneAt] is the end of the piece loop and [readyAt] the
 * moment the polished text is shown; they are equal when polishing did not run. [engine] is the first piece's recognizer start. Durations and the
 * processor only: no text, transcript or audio can be held here.
 */
data class TakeTimings(val stopAt:Long,val speechDoneAt:Long?=null,val readyAt:Long?=null,val engine:EngineFacts?=null) {
    val stopToSpeechMs:Long? get()=speechDoneAt?.let {(it-stopAt).coerceAtLeast(0)}
    val stopToReadyMs:Long? get()=readyAt?.let {(it-stopAt).coerceAtLeast(0)}
}

/** Test seam: JVM tests that drive a controller on a paused main looper read a note's source inline. The app never changes it. */
internal object StudioSeams {
    @Volatile var sourceReadOffMain=true
}

class StudioController(
    private val context:Context,private val history:TranscriptRepository,
    private val audioFactory:()->StudioAudioSource = {AndroidStudioAudio(context)},
    private val speech:StudioSpeechProcessor = RoutedSpeech(context),
    private val routeProvider:()->StudioRoute = {StudioRoute.capture(context)},
    private val permission:()->Boolean = {micGranted(context)},
    private val cleaner:DictationCleaner = AndroidDictationCleaner(context),
    private val processingStarted:()->Unit = {},
    /** The route for a Transcribe again run (ADR-006 section 2). The session keeps the override, so Retry compares against the same choice. */
    private val overrideRoute:(RouteOverride)->StudioRoute = {StudioRoute.capture(context,it)},
    /** Suggests a title for a long note after it is saved (ADR-006 section 3). Tests pass a fake. */
    private val titles:TitleService = TitleSuggester(context),
    /**
     * The prepared snippets for a take (ADR-010 BW-006); the argument is the voice command trigger phrase while voice commands are on. Null or empty means
     * none. A read that fails is none: dictation never waits on, or fails because of, a snippet. Tests pass a fake.
     */
    private val snippets:(String?)->SnippetIndex? = {command->runCatching {SnippetStore.get(context).index(command)}.getOrNull()},
    /** The meeting database and the recording library, for [startMeeting]. Tests pass fakes; production reads the shared ones. */
    private val meetingStore:()->MeetingStore? = {runCatching {MeetingRuntime.get(context)}.getOrNull()},
    private val recordings:()->VoiceRecordingStore = {VoiceRecordingStore.get(context)},
    /** Whether a BabbleScribe screen is on show. A meeting only starts from the visible Meeting screen. */
    private val visible:()->Boolean = {AppVisibility.isVisible},
    private val now:()->Long = {System.currentTimeMillis()},
    /** Told once per measured take, when its polished text is shown (onphone-speed S1a). Nothing is stored here; a later change saves it. Tests pass a probe. */
    private val takeTimings:(TakeTimings)->Unit = {},
    /** Loads the speech model for a take's preload (onphone-speed S2a). Tests pass a fake, so no native library is needed. */
    private val recognizerLoader:(RecognizerKey,Int)->AutoCloseable? = {key,threads->LocalTranscriber.create(context,key.model,key.language,threads)},
    /** The core count for a preload, read once per load (onphone-speed S2b). Tests pass a fixed one. */
    private val speechThreads:()->Int = {SpeechThreads.forLoad(context)},
    /** Whether the phone is short of memory right now; a preload never starts then. */
    private val lowMemory:()->Boolean = {LocalPolishConditions.read(context).lowMemory},
    /** Sends the polishing warm-up for a model id and ignores the answer (onphone-speed S3a). Tests pass a fake. */
    private val warmUpSender:suspend (String,String,()->Boolean)->Unit = {id,style,wanted->LocalPolishWarmup.send(ServiceRunner(context),id,style,wanted)},
    /** Total and free memory in bytes. */
    private val memoryFacts:()->Pair<Long,Long> = {android.app.ActivityManager.MemoryInfo().also {(context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(it)}.let {it.totalMem to it.availMem}},
    /** Why polishing on this phone would be skipped right now (heat, battery, battery saver, low memory), or null. */
    private val warmSkip:()->LocalPolishPlan.Skip? = {LocalPolishWarmup.skip(LocalPolishConditions.read(context))},
    /** The route for one language of the pair (language toggle). Used only while the pair is active; [FlowRun] is the run to share, or null for a new one. Tests pass a fake. */
    private val languageRoute:(String,FlowRun?)->StudioRoute = {language,run->StudioRoute.capture(context,language=language,run=run)},
    /** The route for a Transcribe again run that has no chosen speech route, captured for one language of the pair. */
    private val languageOverrideRoute:(RouteOverride,String)->StudioRoute = {override,language->StudioRoute.capture(context,override,language=language)},
    /** Where the recording's "complete" mark is written (before READY) and the rest of the bookkeeping runs (after READY); never the main thread. Tests pass a held one, to act at either point. */
    private val bookkeeping:kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
) {
    private val sessionScope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    /** Holds the jobs that run after READY. [close] and [cancel] never cancel it, so such a job always runs to its end; a test joins its children without cancelling them. */
    private val bookkeepingScope=CoroutineScope(SupervisorJob()+bookkeeping)
    private val mutable:MutableStateFlow<StudioState> = LiveTakeState(MutableStateFlow(StudioState()))
    /** Tells the review prompt (Play build only) when a take ends in an error, so no rating is asked right after one. */
    private val errorWatch=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined).launch {
        mutable.map {it.phase}.distinctUntilChanged().collect {if(it==StudioPhase.ERROR)runCatching {flavorReviewPrompt().dictationFailed(context)}}
    }
    /**
     * Follows [LanguagePair.state] for the controller's whole life (it is a process wide singleton), so a settings edit or a restore reaches an open
     * keyboard at once. It does not run on Main: the state is a thread safe flow, and a cancelled collector on Main would wait for that dispatcher.
     */
    private val pairWatch=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined).launch {
        LanguagePair.state.collect {pair->
            mutable.update {s->s.copy(pair=pair,nextLanguage=s.nextLanguage?.takeIf {n->pair!=null && n in pair})}
        }
    }
    val state:StateFlow<StudioState> get()=mutable
    @Volatile private var generation=0L
    private var active=AtomicBoolean(false)
    private var source:StudioAudioSource?=null
    private var processing:Job?=null
    @Volatile private var audio:CapturedAudio?=null
    private var route:StudioRoute?=null
    /** The one off choice of the current Transcribe again session; null for every other take. Never saved. */
    private var override:RouteOverride?=null
    private var document:CleanupDocument?=null
    private var policy:HistoryPolicy?=null
    /** The policy of the take whose microphone audio is [audio]; null when [audio] is a recording that was saved earlier (see [recover]). */
    /** A live take's own history policy, until the take ends. Null for a stored or retried take: once a take has ended as kept, only the person's own delete removes it. */
    private var capturedPolicy:HistoryPolicy?=null
    /** A take history stopped allowing while it was transcribed: marked, and deleted once its result is closed ([resetAudio]). */
    private var doomed:Pair<VoiceRecordingStore,String>?=null
    private var id=""
    private var created=0L
    /** [StudioState.commandPhrase] of the current take, taken once when it starts, so a Settings change mid take cannot make expansion and delivery disagree. */
    private var takePhrase:String?=null
    /** The marks of the current take when it is measured (a live recording ended by the user's Stop); null for every other take. Durations only, never text. */
    @Volatile private var timing:TakeTimings?=null
    /** A take that never began. A fresh state with an empty session id (as GuidedSetup expects), so nothing of an earlier take rides along into the error. */
    private fun setupFailure(old:StudioState,message:String,fault:StudioFault,source:String,quick:Boolean)=
        StudioState(phase=StudioPhase.ERROR,privateSession=old.privateSession,source=source,sessionId="",message=message,
            failure=StudioFailure(fault=fault),quickCapture=quick,retry=false).carry(old)
    /** A rebuilt state keeps the language pair, and the language chosen for the next recording unless [next] is false (a recording that starts consumes it). */
    private fun StudioState.carry(old:StudioState,next:Boolean=true)=copy(pair=old.pair,nextLanguage=if(next)old.nextLanguage else null)
    /** Refused while a Transcribe again waits for its note's source: the run was captured under today's setting and must not change under it. */
    fun privateSession(enabled:Boolean) {
        if(recoverPending.get()) {mutable.update {it.copy(message=RECOVER_WAIT_MESSAGE)};return}
        if(mutable.value.phase==StudioPhase.IDLE)mutable.update {it.copy(privateSession=enabled)}
    }
    /** Test only: sets the privacy flag without the pending read check, to prove the recheck after the read. */
    internal fun setPrivateSessionForTest(enabled:Boolean) {mutable.update {it.copy(privateSession=enabled)}}
    /** The job of the run in progress, so a test can wait for what it can see (the job ended) instead of a fixed time. */
    internal fun processingJobForTest():Job?=processing
    fun start(copyOnReady:Boolean=false,fromOverlay:Boolean=false,source:String=if(fromOverlay)"overlay" else "studio",ephemeral:Boolean=false) {
        if(mutable.value.phase in setOf(StudioPhase.RECORDING,StudioPhase.PROCESSING))return
        if((source==SURFACE_OVERLAY || source==SURFACE_KEYBOARD) && takeHeldFor(source)!=TakeHold.NONE)return
        // The switch arms this take. It stays on until the take's audio is captured, so a take that never begins (see [NEVER_BEGAN]) does not spend it. A finished take's flag is already off.
        val armed=mutable.value.privateSession
        if(!permission()) {mutable.update {setupFailure(it,context.getString(R.string.l10n_fin_a_mic_permission),StudioFault.MIC_PERMISSION,source,copyOnReady)};return}
        // With the language pair active the take starts on the language chosen for it (else the last used) and its route is captured for that language.
        val startLanguage=LanguagePair.current(context)?.let {pair->mutable.value.nextLanguage?.takeIf {n->n in pair} ?: pair.last}
        val forgetMark=PairedForgets.mark()
        val selected=runCatching {
            if(startLanguage!=null)languageRoute(startLanguage,null).also {
                // With a language pair a missing model gives a refusing step, not a throw: say so before a whole take is spoken.
                if(it.steps.isNotEmpty() && it.steps.all {s->s.engine is NoLanguageModelEngine} && phoneDownload(context)?.stopped==false)throw ModelUnavailable(Problems.MODEL_MISSING)
            } else routeProvider()
        }.getOrElse {failure->
            // A model that is still on its way is not a broken setup: say so instead of "missing".
            val downloading=failure is ModelUnavailable && phoneDownload(context)?.stopped==false
            val message=if(downloading)context.getString(R.string.model_still_downloading) else failure.message ?: context.getString(R.string.l10n_fin_a_choose_speech)
            val fault=if(failure is ModelUnavailable)StudioFault.MODEL_MISSING else StudioFault.NOT_CONFIGURED
            mutable.update {setupFailure(it,message,fault,source,copyOnReady).copy(failure=StudioFailure(fault=fault,downloading=downloading))};return}
            .let {gate(it,armed || ephemeral,source,again=false)}
        pairedPolishingSince=forgetMark.takeIf {selected.automaticCleanup?.paired!=null};retryNotice=null
        resetAudio();route=selected;override=null;rerunSession=false;timing=null;frozenLanguage=null;id=UUID.randomUUID().toString();created=System.currentTimeMillis()
        preloadFor(selected)
        policy=history.policy(armed || ephemeral);active=AtomicBoolean(true)
        val ticket=++generation
        takePhrase=commandPhrase(source);val phrase=takePhrase
        mutable.update {StudioState(phase=StudioPhase.RECORDING,privateSession=armed,takePrivate=armed && !ephemeral,quickCapture=copyOnReady,locked=!copyOnReady,sessionId=id,source=source,ephemeral=ephemeral,commandPhrase=phrase,
            takeLanguage=startLanguage,startLanguage=startLanguage).carry(it,next=false)}
        warmUpFor(selected,ticket)
        val taken=policy   // this take's own: a late callback must not read a newer take's
        val takeId=id
        val capture=audioFactory();this@StudioController.source=capture
        if(capture is AndroidStudioAudio)capture.configure(id,policy?.enabled==true) {history.policy().enabled}
        runCatching {capture.start(
            {level,millis->if(ticket==generation) {mutable.update {if(it.phase==StudioPhase.RECORDING)it.copy(level=level,durationMs=millis) else it};silenceCheck(ticket,level)}},
            {pcm->sessionScope.launch {if(ticket!=generation) {noteStopped(taken,pcm);pcm.dispose();return@launch}
                if(ticket==generation) {
                this@StudioController.source=null
                var heard=pcm
                var switchedOff=false
                if(pcm.recording!=null && pcm.store!=null && !pcm.temporary) {
                    if(keeps(taken,pcm.recording))VoiceSyncWorker.schedule(context)
                    else {
                        // History was switched off while recording. The take goes on like one started with it off: the policy saves nothing, and
                        // the mark keeps it out of Notes and sync until its result is closed (or the next start) deletes it.
                        val marked=withContext(bookkeeping) {runCatching {pcm.store.modify(pcm.recording.id) {it.copy(status=VoiceRecording.DISCARDED)}}.getOrNull()}
                        if(marked==null) {
                            // A take that cannot be marked is never processed: it is deleted now.
                            val gone=withContext(bookkeeping) {DiscardedTakes.purge(pcm.store,pcm.recording.id,enqueueServerDelete,deleteRecording)}
                            if(ticket!=generation) {pcm.dispose();return@launch}
                            val message=context.getString(if(gone)R.string.l10n_fin_a_discarded else R.string.leftover_delete_failed)
                            abandonTake();mutable.update {it.copy(phase=StudioPhase.ERROR,message=message,retry=false,failure=StudioFailure(fault=StudioFault.DISCARDED))};return@launch
                        }
                        heard=pcm.copy(recording=marked)
                        if(ticket!=generation) {noteStopped(taken,heard);pcm.dispose();return@launch}
                        switchedOff=true;doomed=pcm.store to marked.id;policy=HistoryPolicy(false,taken?.epoch ?: 0)
                    }
                }
                if(heard.empty || heard.peak<64) {
                    if(switchedOff)resetAudio()
                    abandonTake();pcm.dispose();mutable.update {it.copy(phase=StudioPhase.ERROR,message=context.getString(R.string.l10n_fin_a_no_speech),level=0f,retry=false,failure=StudioFailure(fault=StudioFault.NO_SPEECH))}
                } else {
                    audio=heard;capturedPolicy=taken
                    // The take's audio exists: the switch is spent (an ephemeral take never spends it). The take stays private through [StudioState.takePrivate].
                    if(!mutable.value.ephemeral)mutable.update {if(it.sessionId==id)it.copy(privateSession=false) else it}
                    if(selected.pairLanguage==null) {
                        runCatching {phoneOnlyRefresh(selected)}.onSuccess {process(ticket,heard,it)}.onFailure {noModelStop(ticket,it)}
                    } else finishPairTake(ticket,heard,selected)
                }
            }}},
            {error->sessionScope.launch {dropUnsavedTake(taken,takeId);if(ticket==generation) {this@StudioController.source=null;abandonTake();mutable.update {it.copy(phase=StudioPhase.ERROR,message=error,retry=false,level=0f,failure=StudioFailure(fault=if(Problems.isLowStorageMessage(error))StudioFault.LOW_STORAGE else StudioFault.MIC_UNAVAILABLE))}}}}
        )}.onSuccess {
            // The recording's language is stored with it from the start, so a recovery after a crash knows it. Saved recordings only; a failed write is ignored.
            if(startLanguage!=null && policy?.enabled==true)writeLanguage(recordings(),ticket,id,startLanguage)
        }.onFailure {failure->capture.cancel();this@StudioController.source=null;abandonTake();mutable.update {if(failure is ForegroundStartRefused)it.copy(phase=StudioPhase.ERROR,message=ForegroundStartRefused.MESSAGE,level=0f,retry=false,failure=StudioFailure(fault=StudioFault.START_REFUSED)) else if(failure is LowStorage)setupFailure(it,failure.message ?: Problems.LOW_STORAGE_START,StudioFault.LOW_STORAGE,source,copyOnReady) else it.copy(phase=StudioPhase.ERROR,message=failure.message ?: "Microphone unavailable",level=0f,retry=false,failure=StudioFailure(fault=StudioFault.MIC_UNAVAILABLE))}}
    }
    /** What the history rule did with a take. */
    private enum class Kept {YES,DELETED,DELETE_FAILED}
    /** A take stays only when history was on as it began ([taken]), is still on now, and the capture thread did not mark it [VoiceRecording.DISCARDED]. */
    private fun keeps(taken:HistoryPolicy?,record:VoiceRecording)=record.status!=VoiceRecording.DISCARDED && taken?.enabled==true && history.policy().enabled
    /** The one way a take in the library is settled, by the rule in [DiscardedTakes]. Only [Kept.YES] may be followed by a sync. */
    private fun applyHistory(taken:HistoryPolicy?,store:VoiceRecordingStore,record:VoiceRecording):Kept =
        if(keeps(taken,record))Kept.YES
        else if(DiscardedTakes.purge(store,record.id,enqueueServerDelete,deleteRecording))Kept.DELETED else Kept.DELETE_FAILED
    /**
     * The take failed without handing over its audio. When the last save failed, the folder is still there as `recording`, which a repair turns
     * into `interrupted` and sync uploads, so the history rule applies to it too.
     */
    private fun dropUnsavedTake(taken:HistoryPolicy?,recordingId:String) {
        if(taken?.enabled!=true)return
        bookkeepingScope.launch {runCatching {
            val library=recordings()
            if(library.exists(recordingId))applyHistory(taken,library,library.get(recordingId))
        }}
    }
    /**
     * A take that arrives after Cancel on the processing screen: [cancel] found no audio yet, so the note and the sync it gives a kept take are
     * given here, unless history was switched off. A take that ended interrupted keeps its own status and reason. A private take is only disposed.
     */
    private fun noteStopped(taken:HistoryPolicy?,pcm:CapturedAudio) {
        val record=pcm.recording ?: return
        val store=pcm.store ?: return
        if(pcm.temporary)return
        bookkeepingScope.launch {
            if(applyHistory(taken,store,record)!=Kept.YES)return@launch
            runCatching {store.modifyIf(record.id) {if(it.status=="saved")it.copy(message=RecordingMessages.TRANSCRIPTION_STOPPED_KEPT) else null}}
            runCatching {VoiceSyncWorker.schedule(context)}
        }
    }
    /**
     * On this phone only may be switched on while a take is being recorded. The audio has not been sent yet, so the route is captured again
     * and the take is transcribed on this phone (or stops with "download a model"), never on the connection it started with.
     */
    private fun phoneOnlyRefresh(selected:StudioRoute):StudioRoute {
        if(!PhoneOnly.isOn() || selected.steps.none {it.engine.caps.network!=EngineNetwork.NONE})return selected
        // Any failure stops the take: once On this phone only is on, the route the take started with is never processed.
        val fresh=routeProvider()
        return gate(fresh,selected.privateTake).also {route=it}
    }
    /** [PairedForgets.mark] from before the take began, while its polishing was the paired server's. */
    private var pairedPolishingSince:Long?=null
    /** A route captured again for a take that was to be polished by a server forgotten since: no other step polishes it by itself. */
    private fun keepingWords(next:StudioRoute)=
        if(pairedPolishingSince?.let(PairedForgets::stale)==true)next.copy(automaticCleanup=null,cleanupWarning=null) else next
    /** True while a take waits for a phone model: Retry captures the route again instead of reusing the one the take started with. */
    private var awaitingPhoneModel=false
    /** Stop with On this phone only turned on mid recording and no phone model: the same prompt as before recording, and the take stays for Retry. */
    private fun noModelStop(ticket:Long,failure:Throwable) {
        if(ticket!=generation)return
        awaitingPhoneModel=true
        markIfDisallowed()
        mutable.update {it.copy(phase=StudioPhase.ERROR,message=refreshMessage(failure),level=0f,retry=audio!=null,
            failure=StudioFailure(fault=if(failure is ModelUnavailable)StudioFault.MODEL_MISSING else StudioFault.NOT_CONFIGURED))}
    }
    /** No phone model installed gets the download prompt; any other failure to capture the route says what it said, or to choose speech. */
    private fun refreshMessage(failure:Throwable)=if(failure is ModelUnavailable)PhoneOnly.NO_MODEL else failure.message ?: context.getString(R.string.l10n_fin_a_choose_speech)
    /** Whether polishing may run for a note from [noteSource]: always for the person's own voice; for another person's words only a connection picked on purpose, never "as now". One rule for the start of a re-run and for every route gated after it. */
    private fun polishRuns(noteSource:String,override:RouteOverride?)=TranscriptSource.isOwnVoice(noteSource) || (override!=null && override.polish!=PolishChoice.AsNow)
    /**
     * The privacy rules for one route, in one place: a private take is marked, and its polishing never goes through a cloud connection, whatever the route
     * was captured as. Cloud steps are left out of the polishing flow, and a step that stays only because its address looks private is held to the real
     * address. Every route a recording is processed with passes through here, the one captured at start and any captured again when it ends.
     */
    private fun gate(captured:StudioRoute,privateTake:Boolean,source:String=mutable.value.source,again:Boolean=true):StudioRoute =
        // Every route captured again for a take passes here. Only the one it starts with has nothing from before to keep.
        (if(again)keepingWords(captured) else captured).let {if(privateTake)it.copy(privateTake=true) else it}
            .let {r->r.automaticCleanup?.let {c->
                CleanupRouting.gate(c,r.privateTake,r.cloudAllowed)?.let {g->r.copy(automaticCleanup=g)} ?: r.copy(automaticCleanup=null,cleanupWarning=CleanupRouting.privacyNotice())
            } ?: r}
            // A shared voice note is another person's words: automatic polishing is off whatever the settings say (PolishChoice.Off).
            .let {r->if(polishRuns(source,override))r else r.copy(automaticCleanup=null,cleanupWarning=null)}
    /** Writes [code] into the manifest of recording [recordingId] on a background thread. Never fails the take. */
    private fun writeLanguage(store:VoiceRecordingStore,ticket:Long,recordingId:String,code:String) {
        startLanguageWrite=sessionScope.launch(Dispatchers.IO) {runCatching {if(ticket==generation)store.setLanguage(recordingId,code)}}
    }
    /** The start language write of the current take. The frozen language write at the end waits for it, so a late start write can never overwrite the frozen language. */
    @Volatile private var startLanguageWrite:Job?=null
    /**
     * A flip of the language toggle (design language-toggle section 3). Only a language of the current pair counts. During a recording it sets the
     * recording's language, unless [forNext] is set (a hold to talk gesture), when it sets the next recording's. It changes state only: no model is released and no file is written.
     */
    fun setLanguage(code:String,forNext:Boolean=false) {
        val pair=LanguagePair.current(context) ?: return
        if(code !in pair)return
        mutable.update {s->when {
            s.phase==StudioPhase.PROCESSING || s.source=="meeting"->s
            s.phase==StudioPhase.RECORDING && !forNext && s.takeLanguage!=null->s.copy(takeLanguage=code,flipNoticeShown=s.flipNoticeShown || code!=s.takeLanguage)
            else->s.copy(nextLanguage=code)
        }}
    }
    /**
     * The recording ended on a take started with a language of the pair. The language shown in the toggle now is the language of the whole recording. The
     * route is captured again only when it changed (or Phone only was turned on); the held speech model is closed, after any running load, before another loads.
     */
    /** Drops the language chosen for the next recording, but only when it is still [only] (so a later choice is never lost). */
    fun clearNextLanguage(only:String?=null) {
        mutable.update {s->if(s.nextLanguage!=null && (only==null || s.nextLanguage==only))s.copy(nextLanguage=null) else s}
    }
    /**
     * The steps between "the route for the frozen language is known" and process(), shared by the end of a recording and Retry after a failed capture:
     * remember the language (never for a private take), and when the route was captured again close the held speech model, after any running load,
     * before another can load. Returns the language to show as "loading" when the model changed, else null.
     */
    private suspend fun handOver(start:StudioRoute,final:StudioRoute,lang:String):String? {
        // What a Whisper step loads under after a flip: auto. A model that does not read the language ignores it, so the key is the same either way.
        val loadLanguage=if(final.flipped)"" else lang
        // A private or ephemeral take leaves no trace of its language, not even the last used one.
        if(!start.privateTake)LanguagePair.remember(context,lang)
        if(final===start)return null
        val held=take ?: return null
        val phoneModel=SpeechPreload.phoneModel(final,PhoneOnly.isOn())
        val finalKey=phoneModel?.let {runCatching {RecognizerKey.of(context,it,loadLanguage)}.getOrNull()}
        val before=held.heldKey
        withContext(Dispatchers.IO) {if(finalKey!=null)held.get(finalKey) else {held.awaitLoaded();held.closeNow()}}
        return if(finalKey!=null && before!=null && before!=finalKey)lang else null
    }
    /** Whether the frozen language differs from the one the recording started in. Each phone step then decides for itself, by its own model, whether to ask Whisper to detect the language. */
    private fun flippedFrom(startLanguage:String?,lang:String)=startLanguage!=null && lang!=startLanguage
    /** The language a recording was frozen to when its route could not be captured at the end, so Retry captures for it and never reuses the start route. */
    private var frozenLanguage:String?=null
    private fun finishPairTake(ticket:Long,pcm:CapturedAudio,start:StudioRoute) {
        mutable.update {it.copy(phase=StudioPhase.PROCESSING,level=0f,message=context.getString(R.string.l10n_fin_a_turning))}
        // The take is processing from here, but process() runs only after the route is captured again and a speech model may have loaded. Ask now so a keyboard take stopped by screen off is never unprotected in between.
        runCatching(processingStarted)
        val state=mutable.value
        val lang=state.takeLanguage ?: start.pairLanguage!!
        val refresh=PhoneOnly.isOn() && start.steps.any {it.engine.caps.network!=EngineNetwork.NONE}
        val keep=lang==state.startLanguage && !refresh
        frozenLanguage=null
        // Lazy, so [processing] names this job before its body can hand over to process(), which replaces it.
        val job=sessionScope.launch(start=kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                // The frozen language goes into the recording first, synchronously and whatever happens next (even an immediate Cancel), so recovery uses it.
                if(pcm.recording!=null && pcm.store!=null && !pcm.temporary)withContext(Dispatchers.IO+kotlinx.coroutines.NonCancellable) {startLanguageWrite?.join();runCatching {pcm.store.setLanguage(pcm.recording.id,lang)}}
                val final=if(keep)start else {
                    val captured=try {
                        withContext(Dispatchers.IO) {gate(languageRoute(lang,start.run?.discardingSetup() ?: FlowRun()),start.privateTake)}
                    } catch(cancelled:CancellationException) {throw cancelled}
                    catch(_:Exception) {
                        // A connection removed during the recording: the start route is never used for a different language.
                        if(ticket==generation)frozenLanguage=lang
                        if(ticket==generation)markIfDisallowed()
                        if(ticket==generation)mutable.update {it.copy(phase=StudioPhase.ERROR,message=context.getString(R.string.l10n_fin_a_choose_speech),retry=audio!=null,level=0f,failure=StudioFailure(fault=StudioFault.NOT_CONFIGURED))}
                        return@launch
                    }
                    captured.copy(run=start.run,flipped=flippedFrom(state.startLanguage,lang))
                }
                route=final
                val loading=handOver(start,final,lang)
                if(ticket!=generation)return@launch
                process(ticket,pcm,final,loading=loading)
            } catch(cancelled:CancellationException) {throw cancelled}
            catch(_:Exception) {
                if(ticket==generation)markIfDisallowed()
                if(ticket==generation)mutable.update {it.copy(phase=StudioPhase.ERROR,message=interruptedMessage(),retry=audio!=null,failure=StudioFailure(fault=StudioFault.INTERRUPTED))}
            }
        }
        processing=job
        // The stuck guard: a job that ends with the take still PROCESSING is an error. Once it has handed over to process() the new job owns that guard.
        job.invokeOnCompletion {cause->
            if(cause is CancellationException)return@invokeOnCompletion
            if(ticket==generation && processing===job && mutable.value.phase==StudioPhase.PROCESSING)markIfDisallowed()
            mutable.update {if(ticket==generation && processing===job && it.phase==StudioPhase.PROCESSING)it.copy(phase=StudioPhase.ERROR,message=interruptedMessage(),retry=audio!=null,failure=StudioFailure(fault=StudioFault.INTERRUPTED)) else it}
        }
        job.start()
    }
    /**
     * [measured] is false for a stop that gets no timing record (the user did not ask for it, or the audio could not be paused). [fromService] is true only for
     * a stop the recording service makes itself because it is ending (refused, timed out, destroyed): that stop never asks for a service.
     */
    fun stop(measured:Boolean=true,fromService:Boolean=false) {
        if(mutable.value.phase!=StudioPhase.RECORDING)return
        // A meeting is never handed to the speech pipeline: the audio is finalized, saved, and the controller goes back to idle (finishMeeting).
        if(mutable.value.source=="meeting") {
            if(!mutable.value.saving) {mutable.update {it.copy(saving=true,paused=false,level=0f,message=context.getString(R.string.l10n_fin_a_saving_meeting))};source?.stop()}
            return
        }
        // The Stop mark. A private take is not measured at all.
        timing=if(measured && route?.privateTake==false)TakeTimings(stopAt=now()) else null
        mutable.update {it.copy(phase=StudioPhase.PROCESSING,level=0f,message=context.getString(R.string.l10n_fin_a_turning))}
        // The moment the user's Stop enters PROCESSING, before the audio is finished: a keyboard take has no microphone service and may be stopped by screen off. A repeat ask from process() is harmless.
        // A stop the service made itself (fromService: refused, timed out, destroyed) never asks here, as that service is ending; process() asks once the audio is finished.
        // Every other stop asks, also one whose timing is not recorded (a failed Pause leaves the person's own take with audio to finish).
        if(!fromService)runCatching(processingStarted)
        source?.stop()
    }
    /**
     * [rerun] is set only for the first pass of Transcribe again: it keeps the note's current text, then starts a fresh pass of parts.
     * [loadOnce] is set only by Retry, a recovered recording and Transcribe again: the run then loads the phone speech model once for all its parts. A
     * live take never sets it, so the end of a recording keeps loading per part when its early load was skipped, as before.
     */
    private fun process(ticket:Long,pcm:CapturedAudio,selected:StudioRoute,resume:Boolean=false,rerun:Boolean=false,loading:String?=null,loadOnce:Boolean=false) {
        mutable.update {it.copy(phase=StudioPhase.PROCESSING,level=0f,durationMs=pcm.durationMs,message=context.getString(R.string.l10n_fin_a_turning),retry=false,failure=null,flowNotice=null,stage=StudioStage.TRANSCRIBING,cleanupRetry=false,
            chunk=0,chunks=pcm.recording?.let {r->((r.durationMs+29_999)/30_000).toInt().coerceAtLeast(1)} ?: 1,section=0,sections=0,loadingLanguage=loading)}
        // Every take that enters PROCESSING here (the end of a recording, Retry, a recovered recording) asks for the foreground service and its wake lock.
        // Stop, the frozen language Retry and the language pair take ask earlier, as soon as the phase changes; this repeat call is harmless and is the only one
        // for Retry and a recovered recording. Android may refuse it, and a refused start never stops the work.
        runCatching(processingStarted)
        val permit=active
        ownsNote=false;rerunMessage=null
        var polishRan=false
        // On this phone only is read live when a chunk is sent. If the first step that can run the take is no longer This phone (or another model),
        // the early load is not going to be used, so release it now. A model that was still held is closed here on a background thread, so [stale] names it.
        var stale:TakeRecognizer?=null
        take?.let {held->if(SpeechPreload.phoneModel(selected,PhoneOnly.isOn())!=held.model) {if(held.started)stale=held;held.close()}}
        // A run with no recognizer of its own (Retry after the first pass ended, a recovered recording, Transcribe again) loads the phone speech model once
        // for all its parts, under the same guards as a live take's preload. It is the take's recognizer from here, so every end of the take closes it.
        // A run whose parts are all saved already sends none, so it loads nothing. A holder that is already closed (Retry closed the held model of another
        // key) counts as no holder. The model that was just closed releases its count only when its native close returns, which the job below waits for
        // before the run's load starts, so two models are never in memory together.
        // The limit: a Retry tapped while the failed run's model is still being closed meets the guard in [preloadFor] that never allows two models at once,
        // so it refuses the run's load and the parts of that Retry load their own model, as before this change. It costs time, never a result.
        var loadAfter:TakeRecognizer?=null
        if(loadOnce && take?.started!=true && !everyPartSaved(pcm,resume)) {
            take=null
            if(stale!=null)loadAfter=stale else preloadFor(selected)
        }
        var mine=take
        // A meeting note that is transcribed again keeps one part to a line, as the meeting pass writes it.
        val lines=mutable.value.source=="meeting"
        processing=sessionScope.launch {
            try {
                loadAfter?.let {it.awaitReleased();preloadFor(selected);mine=take}
                val text=withContext(Dispatchers.IO) {
                    // Only a note this run creates may be discarded when it is cancelled; a recovered recording's note existed before.
                    val before=history.entry(id)
                    ownsNote=before==null
                    if(rerun && pcm.recording!=null && pcm.store!=null) {
                        // ADR-006 section 2, steps 1 and 2: keep what the note says now, and only then reset the manifest. A failure here
                        // throws before anything else is touched, not even the manifest.
                        if(before!=null) {
                            val pages=runCatching {pcm.store.joinedPages(pcm.recording.id,lines) to pcm.store.joinedPages(pcm.recording.id,true).second}.getOrElse {throw VersionKeepException(it)}
                            history.keepBeforeRerun(id,pages.first,policy ?: history.policy(),oldShown=pages.second) {permit.get()}
                        }
                        pcm.store.restartPass(pcm.recording.id)
                    }
                    rerunBefore=before?.text
                    rerunVersionIds=if(rerunSession && before!=null)history.versionsOf(id).map {it.id}.toSet() else emptySet()
                    if(pcm.recording!=null && pcm.store!=null)pcm.store.modify(pcm.recording.id) {it.copy(status="transcribing",cleanupOutcome="none")}
                    val original=StringBuilder();val final=StringBuilder();var language:String?=null
                    var recognition=0L;var cleanup=0L;var previous="";var replaced=false;var warning:String?=pcm.recording?.message?.takeIf {it.isNotBlank()}
                    val record=pcm.recording;val store=pcm.store
                    var sentToEngine=false;var firstEngine:EngineFacts?=null
                    val dictionary=corrector(selected.vocabulary)
                    for((index,chunk) in pcm.chunks().withIndex()) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        mutable.update {it.copy(chunk=index+1)}
                        // A rerun from Notes is the user's explicit ask, so it skips the speech check but keeps the absolute silence check.
                        if(StudioPcm.peak(chunk)<64 || (!rerun && !rerunSession && !SpeechPresence.hasSpeech(chunk))) {
                            chunk.fill(0)
                            // The next part overlaps this silent one, so nothing said before the silence is compared with it.
                            previous=""
                            if(record!=null && store!=null && !(resume && index<store.get(record.id).transcriptChunks))store.text(record.id,index,StudioText(""))
                            continue
                        }
                        val cached=if(resume && record!=null && store!=null && index<store.get(record.id).transcriptChunks)store.text(record.id,index) else null
                        // A part from an earlier pass keeps whatever the user did to its page: it is never written back.
                        val firstPiece=cached==null && !sentToEngine
                        val spoken=try {cached ?: run {sentToEngine=true;speech.transcribe(CapturedAudio(chunk,chunkIndex=index,recognizer=mine),selected)}}
                            catch(_:NoSpeechRecognized) {StudioText("")} finally {chunk.fill(0)}
                        if(firstPiece) {firstEngine=spoken.engine;if(loading!=null)mutable.update {it.copy(loadingLanguage=null)}}
                        // Engines invent tags like [Music] for pieces without speech: treat a tag only result as empty.
                        val output=if(cached==null && NonSpeechTags.isOnlyTags(spoken.original))StudioText("") else spoken
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        val deduplicated=if(cached!=null)output.original else removeSpeechOverlap(previous,output.original);previous=output.original
                        val result=output.copy(original=deduplicated,text=if(cached!=null)output.text else deduplicated)
                        // The one place a take's words are corrected: on the raw words of a newly recognised part. A saved part already holds them in text.
                        val job=kotlinx.coroutines.currentCoroutineContext()
                        val cleaned=if(cached!=null)result else result.corrected(dictionary.correct(result.original) {job.ensureActive()})
                        if(record!=null && store!=null && cached==null)store.text(record.id,index,cleaned)
                        if(cleaned.heard!=null)replaced=true
                        if(lines) {original.appendLine(result.original,100_000);final.appendLine(cleaned.text,100_000)}
                        else {original.appendPart(result.original);final.appendPart(cleaned.text)}
                        language=language ?: result.language;recognition+=result.recognitionMs ?: 0;cleanup+=cleaned.textProcessingMs ?: 0
                        warning=cleaned.warning ?: warning
                        mutable.update {it.copy(message=if(record!=null)context.getString(R.string.l10n_fin_a_part_of,index+1,(record.durationMs+29_999)/30_000) else context.getString(R.string.l10n_fin_a_part_only,index+1))}
                    }
                    if(original.isBlank()) {
                        // Only a take that is kept (not private, history on) can be tried again from Notes.
                        val kept=record!=null && store!=null && !pcm.temporary && !onlyCopyHere(pcm) && history.policy().enabled
                        throw UserFacing(if(!sentToEngine)NOTHING_TO_TRANSCRIBE+(if(kept)" "+context.getString(R.string.studio_nothing_kept) else "")
                            else "No speech was recognized."+(if(kept)" "+context.getString(R.string.studio_no_speech_kept) else ""))
                    }
                    if(original.length>=100_000)warning=context.getString(R.string.l10n_fin_a_preview_limited)
                    // A command phrase can straddle two parts, which no one part shows: then the take keeps the words as recognised.
                    val heard=original.toString()
                    if(replaced && dictionary.changesCommand(heard,final.toString())) {
                        final.clear().append(heard)
                        if(record!=null && store!=null)for(index in 0 until store.get(record.id).transcriptChunks) {
                            val part=store.text(record.id,index)
                            if(part.heard!=null)store.text(record.id,index,part.copy(text=part.original,heard=null))
                        }
                    }
                    document=if(record!=null && store!=null)CleanupDocument({
                        val current=store.get(record.id)
                        (0 until current.transcriptChunks).asSequence().map {store.text(record.id,it).text}
                    },store,record.id,lines=lines) else CleanupDocument({sequenceOf(final.toString())})
                    val finished=StudioText(original.toString(),final.toString(),language,warning,recognition,cleanup.takeIf {it>0},
                        heard=final.toString().takeIf {it!=original.toString()})
                    // A whole take trigger makes no polishing call at all; otherwise polish, and expand snippets only after it.
                    // Speech is done: the model closes before polishing starts, so the speech and polishing models are never loaded together.
                    // A load that is still running (no part reached the speech engine) is waited for, so its model is gone before polishing loads its own.
                    mine?.let {it.closeNow();it.awaitReleased()}
                    val wholeTake=skipsPolishing(finished.heard ?: finished.original)
                    if((wholeTake || selected.automaticCleanup==null) && ticket==generation)cancelWarmUp()
                    // The speech done mark: the end of the piece loop, just before polishing. With no polishing it is also the READY mark.
                    polishRan=!wholeTake && selected.automaticCleanup!=null
                    timing=timing?.copy(speechDoneAt=now(),engine=firstEngine)
                    expandSnippets(if(wholeTake)finished.copy(cleanupOutcome="none") else finishCleanup(finished,selected))
                }
                if(ticket!=generation || !permit.get())return@launch
                // The READY mark: the polished text is final and is about to be saved and shown. Polishing off or skipped means READY is the speech done moment.
                // It is taken before the save so the note can hold it; the save adds only a few milliseconds to what the user waits for.
                val measured=timing?.let {t->t.copy(readyAt=if(polishRan)now() else t.speechDoneAt)};timing=null
                measured?.let {runCatching {takeTimings(it)}}
                val entry=entry(text,selected,pcm.durationMs,measured)
                // With history off the save is refused, so no note can come to name this audio.
                if((policy ?: history.policy(true)).enabled && history.policy().enabled)noteMayName=true
                val saved=runCatching {if(text.text.isBlank())false else history.save(entry,policy ?: history.policy(true)) {permit.get()}}
                if(saved.getOrDefault(false))keepSaved()
                if(saved.getOrDefault(false))suggestTitle(entry,text,selected,(policy ?: history.policy(true)).epoch)
                // The line says what was really saved: a new version, the same text, or a switch to an older version.
                rerunMessage=if(rerunSession && !ownsNote && saved.getOrDefault(false)) {
                    if(rerunBefore==text.text)RERUN_SAME_MESSAGE
                    else if(history.entry(id)?.activeVersionId in rerunVersionIds)RERUN_SWITCHED_MESSAGE else RERUN_SAVED_MESSAGE
                } else null
                if(ticket!=generation || !permit.get())return@launch
                // The recording is marked complete BEFORE READY is published, so nothing (the recording service ending, Android ending the process of
                // a take made in the background) can see a finished take that is still "transcribing". The write runs off the main thread and is waited for.
                // It is the ownership check too: under the store lock it writes only while this take is still the live one (the ticket and permit),
                // and a cancel or a newer start changes them before it writes its own status, so a late write never overwrites a newer status.
                // A Notes refresh that reconciled this take in the meantime (it was no longer held, still "transcribing") wrote "stopped": that heals too.
                // A failure is swallowed on purpose: the text is saved, so READY still shows, and it can never reach the catch that marks the take failed.
                val markComplete=pcm.recording!=null && pcm.store!=null && !pcm.temporary
                // A live take is held to the history rule here too: switched off while it was transcribed, it is marked instead, and not synced.
                val live=capturedPolicy;var dropped=false
                if(markComplete)withContext(bookkeeping) {runCatching {pcm.store!!.modifyIf(pcm.recording!!.id) {r->
                    if(ticket==generation && permit.get()) {
                        dropped=live!=null && !keeps(live,r)
                        r.copy(status=if(dropped)VoiceRecording.DISCARDED else "complete",message=if(r.message==RecordingMessages.TRANSCRIPTION_STOPPED)NO_MESSAGE else r.message)
                    } else null}}}
                // A cancel that arrived during the write ends the take as a cancel does.
                if(ticket!=generation || !permit.get())return@launch
                capturedPolicy=null
                if(dropped)doomed=pcm.store!! to pcm.recording!!.id
                // A one off choice must not change the "Back on X" notice that normal takes compare against.
                val notice=if(rerunSession)null else FlowNotice.decide(selected.run,selected.steps.firstOrNull()?.let {FlowNotice.nameOf(it)},context.appPrefs())
                // A private take shows its notice but never writes where audio went. Otherwise a shown notice is remembered by noticeShown.
                pendingProducer=if(selected.privateTake || rerunSession)null else selected.run?.noticeProducer();pendingSession=mutable.value.sessionId
                if(notice==null)commitPending()
                mutable.update {it.copy(phase=StudioPhase.READY,loadingLanguage=null,text=text,entryId=if(saved.getOrDefault(false))entry.id else null,flowNotice=notice,
                    message=when {text.cleanupOutcome=="empty"->context.getString(R.string.l10n_fin_a_only_filler)
                        cleanupNeedsRetry(text.cleanupOutcome)->text.noticeLine()
                        CleanupRouting.isPrivacyNotice(text.warning)->text.warning.orEmpty()
                        saved.exceptionOrNull() is VersionKeepException->VersionKeepException.MESSAGE
                        saved.isFailure->context.getString(R.string.l10n_fin_a_hist_unsaved_fail)
                        saved.getOrDefault(false)->rerunMessage ?: context.getString(R.string.l10n_fin_a_saved_phone)
                        it.privateResult->if(it.ephemeral)context.getString(R.string.l10n_fin_a_private_field) else context.getString(R.string.l10n_fin_a_private_session)
                        else->context.getString(R.string.l10n_fin_a_not_saved)},retry=false,cleanupRetry=cleanupNeedsRetry(text.cleanupOutcome),retryIsCustom=selected.usesCustomStyle(),copyPending=it.quickCapture && text.text.isNotBlank())}
                if(!rerunSession && mutable.value.source!="meeting")runCatching {flavorReviewPrompt().dictationFinished(context,text.text.isNotBlank(),mutable.value.privateResult)}
                // The take is finished, marked complete and shown. What follows is bookkeeping: it runs in its own job off the main thread, so this job
                // still ends at READY (failIfStuck must not see it end later, after a newer step of the same take began). The job is not cancelled with the
                // session, because it ends with the audio wipe, and a failure in it can never reach the catch below.
                bookkeepingScope.launch {runCatching {finishTakeBookkeeping(markComplete && !dropped,pcm)}}
            } catch(cancelled:CancellationException) {throw cancelled}
            catch(_:VersionKeepException) {
                // Nothing was changed, so the recording, its manifest and the note stay exactly as they were.
                if(ticket==generation)mutable.update {it.copy(phase=StudioPhase.ERROR,message=RERUN_KEEP_MESSAGE,retry=false,failure=StudioFailure())}
            }
            catch(failure:Exception) {if(ticket==generation) {
                cancelWarmUp()
                if(pcm.recording!=null && pcm.store!=null && !pcm.temporary) {
                    val dropped=endsDisallowed(pcm.store,pcm.recording)
                    runCatching {pcm.store.modify(pcm.recording.id) {it.copy(status=if(dropped)VoiceRecording.DISCARDED else "saved",message=RecordingMessages.TRANSCRIPTION_FAILED_KEPT)};if(!dropped)VoiceSyncWorker.schedule(context)}
                }
                val spoke=failure as? SpeechFailed
                val shown=if(spoke?.kind==FailureKind.NO_LANGUAGE_MODEL)noLanguageModelMessage(selected) else modelLoadMessage(spoke?.loadFailure) ?: Problems.speech(spoke?.kind,(failure as? UserFacing)?.message)
                mutable.update {it.copy(phase=StudioPhase.ERROR,message=shown,retry=audio!=null,loadingLanguage=null,
                    failure=StudioFailure(spoke?.kind,spoke?.delivery,loadFailure=spoke?.loadFailure,modelHint=spoke?.modelHint==true,stepId=spoke?.stepId))}
            }}
            finally {mine?.close();if(take===mine)take=null}
        }
        failIfStuck(processing,ticket)
    }
    /**
     * True when this run resumes a recording whose parts are all saved, so no part is sent to a speech engine. It reads the recording as it is in memory and
     * never the store: process() runs on the main thread, and the store decrypts under a lock that a writer holds across an fsync. A recovered recording comes
     * fresh from Notes, so this is exact there; on Retry the snapshot may be older and answer false, which only starts a load that the wait before polishing
     * already handles. After Transcribe again restarted the pass ([rerunSession]) the snapshot is not trusted at all: restartPass sets the stored count back
     * to zero and the snapshot keeps the old one, so a copy that says every part is saved there would be newer than the store, and wrong.
     */
    private fun everyPartSaved(pcm:CapturedAudio,resume:Boolean):Boolean {
        val record=pcm.recording
        if(!resume || record==null || rerunSession)return false
        val parts=((record.durationMs+29_999)/30_000).toInt().coerceAtLeast(1)
        return record.transcriptChunks>=parts
    }
    /**
     * The work after READY (the "complete" mark was written before it). It touches only this take's own recording and audio, never the screen state, so an
     * older take cannot change a newer one. Each step is separate: one that throws does not stop the next, and the audio in memory is always wiped. Failures
     * are swallowed on purpose: the text was produced and saved, and the app has no per take diagnostics code for this, so nothing (no exception text, no
     * dictated text) is shown or logged.
     *
     * A private take's stored audio is deleted here. If that fails twice, the audio is not lost track of: [audio] still holds the take, so the next
     * [resetAudio] (a new take, cancel, discard, recover or close) calls [CapturedAudio.dispose], which deletes the whole throwaway recording; and
     * [PrivateTakeRoots.sweepStale] at the next app start deletes the whole private-voice cache folder. Its AES key lives only in this process, so
     * until then the leftover is ciphertext nobody can read.
     */
    private fun finishTakeBookkeeping(scheduleSync:Boolean,pcm:CapturedAudio) {
        val record=pcm.recording;val store=pcm.store
        try {
            if(scheduleSync)runCatching {VoiceSyncWorker.schedule(context)}
        } finally {
            pcm.pcm.fill(0)
            if(pcm.temporary && record!=null && store!=null) {
                // One more try for a transient failure; the paths in the note above pick up what still fails.
                if(runCatching {store.discardAudio(record.id)}.isFailure)runCatching {store.discardAudio(record.id)}
            }
        }
    }
    /**
     * What a take says when This phone's model did not load, from the reason alone (never the engine's note). Null for a reason that has no sentence of its
     * own (the speech library did not start): the take then shows the generic speech failure. No `else`, so a new reason must be placed here.
     */
    private fun modelLoadMessage(why:ModelLoadFailure?):String? = when(why) {
        null->null
        ModelLoadFailure.MEMORY->context.getString(R.string.speech_model_out_of_memory)
        ModelLoadFailure.FILES->context.getString(R.string.speech_model_files_unusable)
        ModelLoadFailure.RUNTIME->null
    }
    /**
     * What a take with no phone model for its language says: no installed model lists the language, or the phone step's own model does not. Without a
     * pair language (a hand built route) it is the generic sentence.
     */
    private fun noLanguageModelMessage(selected:StudioRoute):String {
        val language=selected.pairLanguage ?: return Problems.speech(FailureKind.NO_LANGUAGE_MODEL)
        val name=TranscriptionLanguages.displayName(language)
        return if(ModelForLanguage.pickInstalled(context,language)==null)context.getString(R.string.speech_no_language_model,name)
            else context.getString(R.string.speech_step_model_language,name)
    }
    /**
     * The automatic title (ADR-006 section 3): only for a saved, polished note of at least [TitleSuggester.TITLE_MIN_WORDS] words that has no
     * title, never for a private take or a failed polish. It runs on the repository's worker after READY, so it never delays the dictation, and
     * it uses the polishing route this take used, and Remove fillers only makes no call.
     */
    private fun suggestTitle(entry:TranscriptEntry,text:StudioText,selected:StudioRoute,epoch:Long) {
        if(selected.privateTake || !TranscriptSource.isOwnVoice(entry.source) || text.cleanupOutcome !in setOf("cleaned","partial"))return
        // The words the model sees are the spoken ones: an expansion (an address, a link) never leaves the phone for a title.
        val spoken=text.spoken ?: text.text
        if(TranscriptWords.count(spoken)<TitleSuggester.TITLE_MIN_WORDS)return
        val used=selected.automaticCleanup ?: return
        // Remove fillers only runs on this phone and sends nothing from a take, so it makes no title call either. Only the button may send.
        if(used.onPhone)return
        val titleRoute=CleanupRouting.titleRoute(used,text.polishProducer,CleanupReport(selected.run?.id ?: UUID.randomUUID().toString(),false,epoch))
        val noteId=entry.id;val body=spoken;val savedHash=NoteLabels.hash(entry.text);val language=entry.reportedLanguage ?: entry.requestedLanguage ?: "auto"
        history.background {
            // Re-read the note: a title typed since the save (or kept through Transcribe again) means there is nothing to do.
            if(history.entry(noteId)?.title?.isBlank()!=true)return@background
            val title=titles.suggest(titleRoute,body,language) ?: return@background
            history.applySuggestedTitle(noteId,title,savedHash,epoch)
        }
    }
    /** A job that ends without a terminal phase must never leave the UI processing for ever. */
    private fun failIfStuck(job:Job?,ticket:Long) {
        job?.invokeOnCompletion {cause->
            if(cause is CancellationException)return@invokeOnCompletion
            if(ticket==generation && mutable.value.phase==StudioPhase.PROCESSING)markIfDisallowed()
            mutable.update {if(ticket==generation && it.phase==StudioPhase.PROCESSING)it.copy(phase=StudioPhase.ERROR,message=interruptedMessage(),retry=audio!=null,failure=StudioFailure(fault=StudioFault.INTERRUPTED)) else it}
        }
    }
    /** The voice command trigger phrase while voice commands are on. A take that holds it is a command, so no snippet touches it. */
    private fun commandPhrase(source:String=mutable.value.source):String? {
        // A shared voice note never runs the voice command check: a friend's words cannot be a command.
        if(!TranscriptSource.isOwnVoice(source))return null
        val prefs=context.appPrefs()
        return if(prefs.getBoolean("voice_commands_enabled",false))prefs.getString("command_trigger_phrase",context.getString(R.string.default_trigger_phrase)) else null
    }
    private fun corrector(vocabulary:List<String>):DictionaryCorrector =
        if(vocabulary.isEmpty())DictionaryCorrector(vocabulary) else DictionaryCorrector(vocabulary,snippetIndex(),takePhrase)
    /** Snippets are on, and this take is not an incognito field take ("Snippets are off in private fields"). A Private session take does expand: it is local and keeps nothing. */
    private fun snippetIndex():SnippetIndex? {
        if(mutable.value.ephemeral || !TranscriptSource.isOwnVoice(mutable.value.source) || !context.appPrefs().getBoolean(SnippetPrefs.ENABLED,SnippetPrefs.DEFAULT_ENABLED))return null
        return snippets(takePhrase)?.takeUnless {it.isEmpty}
    }
    /** The raw recognition alone already is a whole take trigger, so polishing makes no call and its words never reach a polishing connection. */
    private fun skipsPolishing(raw:String):Boolean = snippetIndex()?.let {SnippetMatcher.isWholeTake(raw,it)} == true
    /**
     * Expands snippets in the finished text, after polishing and its checks, so the checks compare the raw recognition with the polished text and never
     * see an expansion. Only what was said is expanded: the occurrence must also be in [StudioText.heard], else [StudioText.original]. The text before expansion is kept in [StudioText.spoken].
     */
    private fun expandSnippets(text:StudioText):StudioText {
        val clean=text.copy(spoken=null,snippetsUsed=0)
        if(clean.text.isBlank())return clean
        val index=snippetIndex() ?: return clean
        // The floating mic's detector matches the phrase without word boundaries, so test with it too, before and after: an expansion can never become a command.
        val phrase=takePhrase
        val said=clean.heard ?: clean.original
        if(SnippetRules.readsAsCommand(clean.text,phrase) || SnippetRules.readsAsCommand(said,phrase))return clean
        val result=SnippetMatcher.expand(clean.text,index,raw=said)
        if(result.changed && SnippetRules.readsAsCommand(result.text,phrase))return clean
        return if(result.changed)clean.copy(text=result.text,spoken=clean.text,snippetsUsed=result.used) else clean
    }
    private suspend fun finishCleanup(text:StudioText,selected:StudioRoute):StudioText {
        val selectedRoute=selected.automaticCleanup
        if(selectedRoute==null) {
            if(CleanupRouting.isPrivacyNotice(selected.cleanupWarning))return text.copy(warning=text.warning ?: selected.cleanupWarning,cleanupOutcome="none")
            return text.copy(cleanupOutcome=if(selected.cleanupWarning!=null)"raw_fallback" else "none")
        }
        val source=document ?: return text
        val ticket=generation;val session=id;val run=kotlinx.coroutines.currentCoroutineContext()[Job]
        val total=runCatching {FaithfulCleanup.sections(source.parts()).count()}.getOrDefault(0)
        val styleId=selectedRoute.style.id
        val opening=when(styleId) {PolishStyles.FILLERS->context.getString(R.string.l10n_fin_a_removing_filler);PolishStyles.CUSTOM->context.getString(R.string.l10n_fin_a_polishing_style);else->context.getString(R.string.l10n_fin_a_polishing_punct)}
        mutable.update {if(ticket==generation && it.phase==StudioPhase.PROCESSING && it.sessionId==session)it.copy(stage=StudioStage.CLEANING,message=opening,section=0,sections=if(styleId==PolishStyles.CUSTOM)0 else total) else it}
        // The same random run id as the take's speech rows, so a dictation's calls group together. A private take adds to the totals only.
        val reported=selectedRoute.copy(report=CleanupReport(selected.run?.id ?: UUID.randomUUID().toString(),selected.privateTake,selected.run?.epoch))
        val output=cleaner.clean(source,reported,selected.requestedLanguage() ?: text.language ?: "auto",Dictionary.recognitionTerms(selected.vocabulary)) {part->
            // Part 0 is a whole note in one request: there are no part numbers to show.
            mutable.update {if(run?.isActive!=false && ticket==generation && it.phase==StudioPhase.PROCESSING && it.sessionId==session)it.copy(message=if(part==0)opening else context.getString(R.string.l10n_fin_a_polishing_part,part),section=part,sections=if(part==0)0 else total) else it}
        }
        return text.copy(text=output.text,warning=output.warning ?: text.warning,textProcessingMs=output.elapsedMs,cleanupOutcome=output.outcome,cleanupModel=output.model,
            cleanupStyle=output.style?.takeIf {it!=PolishStyles.LIGHT && output.outcome in setOf("cleaned","partial","empty")},editStyleHint=output.editStyleHint,
            cleanupProvider=output.provider,polishSteps=output.steps,polishProducer=output.producer,polishRefusedStepId=output.refusedStepId)
    }
    private fun StudioRoute.usesCustomStyle()=automaticCleanup?.style?.id==PolishStyles.CUSTOM
    /** Explicit retry reuses only raw text. A delivered clipboard/field is never overwritten later. */
    fun retryCleanup() {
        val text=mutable.value.text ?: return
        val previous=route ?: return
        if(mutable.value.phase!=StudioPhase.READY || !mutable.value.cleanupRetry || document==null)return
        timing=null
        val chosen=(override?.polish as? PolishChoice.Step)
        // The switch may have been turned on since this take began: a retry never sends to the cloud once it is on.
        val cloudNow=previous.cloudAllowed && SpeechFlows.load(context).cloudAllowed
        val cleanup=runCatching {
            if(chosen!=null)CleanupRouting.captureChoice(context,chosen.target,chosen.model,override?.consentAt,cloudNow)
            else CleanupRouting.capture(context,previous.privateTake,cloudNow)
        }.getOrElse {
            mutable.update {s->s.copy(message=it.message ?: context.getString(R.string.l10n_fin_a_configure_polish))};return
        } ?: run {
            val refused=CleanupRouting.refusedForPrivacy(context,previous.privateTake,cloudNow)
            mutable.update {it.copy(message=if(refused)CleanupRouting.privacyNotice() else context.getString(R.string.studio_polish_off))};return
        }
        val selected=previous.copy(automaticCleanup=cleanup,cleanupWarning=null,cloudAllowed=cloudNow);route=selected
        val ticket=generation;val permit=active
        beforeCleanupRetry=mutable.value
        // As in the first pass: with history off the save is refused, so no note can come to name this audio.
        if((policy ?: history.policy(true)).enabled && history.policy().enabled)noteMayName=true
        mutable.update {it.copy(phase=StudioPhase.PROCESSING,stage=StudioStage.CLEANING,copyPending=false,cleanupRetry=false,section=0,sections=0)}
        runCatching(processingStarted)
        processing=sessionScope.launch {
            // Stop transcription cancels this job and nothing else of the take, so this run also asks whether it was stopped.
            val run=coroutineContext[Job]!!
            try {
                val output=withContext(Dispatchers.IO) {expandSnippets(finishCleanup(text.copy(warning=null),selected))}
                if(ticket!=generation || !permit.get())return@launch
                val saveResult=if(output.text.isNotBlank())runCatching {history.save(entry(output,selected,mutable.value.durationMs),policy ?: history.policy(true),
                    kind=VersionKind.POLISH) {permit.get() && run.isActive}} else Result.success(false)
                // The save waits off the main thread: a Stop or a close that came in meanwhile wins, and this run writes nothing more.
                if(ticket!=generation || !permit.get() || !run.isActive)return@launch
                val saved=saveResult.getOrDefault(false)
                if(saved && ticket==generation)keepSaved()
                if(saved)suggestTitle(entry(output,selected,mutable.value.durationMs),output,selected,(policy ?: history.policy(true)).epoch)
                // Blank output ("Only filler sounds") leaves a saved note exactly as it is.
                mutable.update {it.copy(phase=StudioPhase.READY,text=output,entryId=if(saved)id else mutable.value.entryId.takeIf {output.text.isBlank()},
                    cleanupRetry=cleanupNeedsRetry(output.cleanupOutcome),retryIsCustom=selected.usesCustomStyle(),copyPending=false,
                    message=if(saveResult.exceptionOrNull() is VersionKeepException)VersionKeepException.MESSAGE
                        else output.noticeLine().ifEmpty {null} ?: if(output.text.isBlank())context.getString(R.string.l10n_fin_a_only_filler) else context.getString(R.string.l10n_fin_a_polished_ready))}
                if(audio?.temporary!=true && audio?.recording!=null)VoiceSyncWorker.schedule(context)
            } catch(cancelled:CancellationException) {throw cancelled}
            catch(_:Exception) {if(ticket==generation)mutable.update {it.copy(phase=StudioPhase.READY,text=text,cleanupRetry=true,retryIsCustom=selected.usesCustomStyle(),message=context.getString(R.string.l10n_fin_a_polish_unavailable))}}
        }
        failIfStuck(processing,ticket)
    }
    /** The result as it was when the running Retry polishing began, for [stopTranscription]. */
    private var beforeCleanupRetry:StudioState?=null
    /**
     * The Recorder's Stop transcription would delete the only copy of this take's audio: it is not transcribed yet and it is temporary (a private
     * take, history off), or history was switched off during it. The screen asks before it calls [cancel].
     */
    fun stopLosesAudio():Boolean {
        val s=mutable.value
        if(s.phase!=StudioPhase.PROCESSING || s.text!=null)return false
        // No audio yet: the capture thread is still finishing the take, and the history rule it began with says whether it will be kept.
        val pcm=audio ?: return policy?.enabled!=true || !history.policy().enabled
        if(onlyCopyHere(pcm))return true
        // Not marked yet: history switched off during a first pass marks it only when the take ends.
        val record=pcm.recording ?: return false
        return capturedPolicy?.let {!keeps(it,record)}==true
    }
    /**
     * The Recorder's Stop transcription. While Retry polishing runs, the result that was already there comes back and nothing of the take is dropped.
     * Otherwise it is [cancel], which the other surfaces call directly. A tap that arrives after the take finished does nothing.
     */
    fun stopTranscription() {
        val s=mutable.value
        if(s.phase!=StudioPhase.PROCESSING)return
        if(s.text==null) {cancel();return}
        val before=beforeCleanupRetry?.takeIf {it.sessionId==s.sessionId} ?: return
        processing?.cancel();processing=null
        mutable.update {it.copy(phase=StudioPhase.READY,stage=before.stage,message=before.message,copyPending=before.copyPending,cleanupRetry=true,
            retryIsCustom=before.retryIsCustom,section=0,sections=0)}
    }
    @Volatile private var ownsNote=false
    /** The saved note's text when a Transcribe again pass began, and whether this pass produced a new version of it. */
    @Volatile private var rerunBefore:String?=null
    @Volatile private var rerunMessage:String?=null
    @Volatile private var rerunVersionIds:Set<String> = emptySet()
    /** True for the whole Transcribe again session, including Retry and Retry polishing. */
    private var rerunSession=false
    private var pendingProducer:String?=null
    private var pendingSession:String=""
    private fun commitPending() {pendingProducer?.let {FlowNotice.remember(context.appPrefs(),it)};pendingProducer=null}
    /** A surface has put this take's flow notice in front of the user, so the next take compares against this producer. */
    fun noticeShown(sessionId:String) {if(sessionId==pendingSession && pendingProducer!=null)commitPending()}
    /** Consume once on the foreground UI thread; rotation must not recopy an old result. */
    fun consumeClipboardText():String? {
        val state=mutable.value
        if(state.phase!=StudioPhase.READY || !state.copyPending)return null
        mutable.update {it.copy(copyPending=false)}
        return state.text?.text?.takeIf {it.isNotBlank()}
    }
    /** Called by the voice keyboard after it tried to insert the text. Touches only a READY keyboard session. */
    fun keyboardDelivered(inserted:Boolean) {
        mutable.update {
            if(it.phase!=StudioPhase.READY || it.source!="keyboard")it
            else it.copy(deliveredText=if(inserted)it.text?.text else null,message=if(!inserted)context.getString(R.string.l10n_fin_a_field_changed)
                else if(it.entryId!=null)context.getString(R.string.l10n_fin_a_inserted_saved) else context.getString(R.string.l10n_fin_a_inserted_unsaved))
        }
    }
    /**
     * The take's words were a voice command and a surface ran it: they are handled, not lost, so they no longer hold the next take. Touches only a READY result of
     * the take [sessionId], so a late answer never marks a newer take.
     */
    fun commandHandled(sessionId:String) {mutable.update {if(it.phase!=StudioPhase.READY || it.sessionId!=sessionId)it else it.copy(deliveredText=it.text?.text)}}
    /** A command that came with dictated words was answered: the take is handled only if the answer reached a field or the clipboard. */
    fun commandPlaced(sessionId:String,placement:Placement) {if(placement.reached)commandHandled(sessionId)}
    fun clipboardFinished(success:Boolean) {
        val before=mutable.value;val line=before.flowNotice?.takeIf {success && before.phase==StudioPhase.READY && before.quickCapture}
        mutable.update {
            if(it.phase!=StudioPhase.READY || !it.quickCapture)it
            else if(!success)it.copy(message=context.getString(R.string.l10n_fin_a_copy_failed))
            else {
                val copied=(if(it.text?.cleanupOutcome=="raw_fallback")context.getString(R.string.l10n_fin_a_copied_original) else if(it.text?.cleanupOutcome=="partial")context.getString(R.string.l10n_fin_a_copied_partial) else context.getString(R.string.l10n_fin_a_copied_clip))+
                    (if(it.entryId!=null) " · "+context.getString(R.string.l10n_fin_a_suffix_saved) else if(it.takePrivate || it.privateSession) " · "+context.getString(R.string.l10n_fin_a_suffix_private) else  " · "+context.getString(R.string.l10n_fin_a_suffix_nosave))
                it.copy(deliveredText=it.text?.text,message=copied+(line?.let {n->" · ${n.text()}"} ?: ""))
            }
        }
        // The banner shows this message, so the notice in it counts as shown.
        if(line!=null)noticeShown(before.sessionId)
    }
    private fun entry(text:StudioText,selected:StudioRoute,duration:Long,measured:TakeTimings?=null):TranscriptEntry {
        val producer=selected.run?.producer()
        // Audio deleted from Notes while the take was held is not claimed by the note, and is not read.
        val recording=audio?.recording?.takeIf {audio?.store?.exists(it.id)!=false}
        val stored=recording?.let {audio?.store?.get(it.id)}
        return TranscriptEntry(id=id,createdAt=created,text=text.text,original=text.original,
        durationMs=duration,model=producer?.model ?: selected.model,provider=producer?.name ?: selected.provider,source=mutable.value.source,
        recordingId=recording?.id,segmentCount=stored?.transcriptChunks ?: 0,
        originalWordCount=stored?.originalWords,
        languages=TranscriptWords.languages(text.original,text.language ?: selected.requestedLanguage() ?:
            if(selected.local)MODEL_CATALOG.firstOrNull {it.archive==selected.model}?.languages?.singleOrNull() else null),
        recognitionMs=text.recognitionMs,textProcessingMs=text.textProcessingMs,speechMode=if(producer?.local ?: selected.local)"phone" else "remote",
        cleanupOutcome=text.cleanupOutcome,cleanupModel=text.cleanupModel,cleanupWarning=text.warning,cleanupStyle=text.cleanupStyle,snippetsUsed=text.snippetsUsed,
        requestedLanguage=selected.requestedLanguage() ?: "auto",reportedLanguage=text.language,
        speechSteps=if(selected.privateTake)emptyList() else selected.run?.trace().orEmpty(),
        // A private take keeps no trace of where its words went, so it stores neither (ADR-004 section 3).
        cleanupProvider=if(selected.privateTake)null else text.cleanupProvider,polishSteps=if(selected.privateTake)emptyList() else text.polishSteps,
        usageRunId=DictationBreakdown.runIdToKeep(selected.privateTake,selected.run?.id),
        // A private take has no record (it is never measured); the check is repeated here so no path can store a time for one.
        stopToSpeechMs=measured?.takeIf {!selected.privateTake}?.stopToSpeechMs,stopToPolishedMs=measured?.takeIf {!selected.privateTake}?.stopToReadyMs)
    }
    /**
     * Retry for a surface that cannot show the user what a repeat costs (the floating mic). It goes ahead only for the session the
     * user is looking at and only when [OverlayErrors.retrySafe] says the repeat cannot send audio a provider may already have
     * processed. The audio is the one captured for this session; no recording starts.
     */
    fun retrySafely(sessionId:String):Boolean {
        val s=mutable.value
        if(s.sessionId!=sessionId || s.phase!=StudioPhase.ERROR || !s.retry || !OverlayErrors.retrySafe(s.failure))return false
        retry()
        return mutable.value.phase==StudioPhase.PROCESSING
    }
    /** What a take started from [asker] would replace: the one question the floating mic and the voice keyboard ask before they start. Memory only, so it is safe on the main thread. See [heldFor]. */
    fun takeHeldFor(asker:String):TakeHold=mutable.value.heldFor(asker,onlyCopyHere(audio))
    /**
     * Whether the Recorder holds the only copy of [pcm] the person can still use: a temporary recording, or one marked for deletion because history
     * was switched off during its take, which Notes does not show.
     */
    private fun onlyCopyHere(pcm:CapturedAudio?):Boolean = pcm!=null && (pcm.temporary || (pcm.recording!=null && doomed?.second==pcm.recording.id))
    /** Says the audio is in Notes only for a take that is listed there. */
    private fun interruptedMessage():String {
        val pcm=audio
        return context.getString(if(pcm?.recording!=null && !onlyCopyHere(pcm))R.string.studio_interrupted_kept else R.string.overlay_err_interrupted)
    }
    /** Drops a finished failure for [sessionId] and its in-memory audio. A saved recording stays in Notes. Does nothing for a newer session. */
    fun dismissError(sessionId:String) {
        val s=mutable.value
        if(s.phase==StudioPhase.ERROR && s.sessionId==sessionId)cancel()
    }
    /** The line that named where Retry goes after Forget, while it is what the take says. */
    private var retryNotice:String?=null
    /** Where the steps that line names send the audio: the same names with another address are named again. */
    private var retryNoticeRoute:String?=null
    /**
     * Retry for a take that Forget stopped takes the flow as it is now, behind the same gate. A step that would send the audio off this phone is
     * named first, and only the next tap sends.
     */
    private fun retryAfterForget(pcm:CapturedAudio,selected:StudioRoute) {
        val language=frozenLanguage ?: selected.pairLanguage
        // A server that is gone cannot be picked any more: the flow takes its place, and polishing picked there leaves the words as they are.
        val picked=override?.let {
            if(Connections.get(context,PAIRED_SERVER_ID)!=null)it
            else it.copy(speech=it.speech?.takeIf {s->s.target!=PAIRED_SERVER_ID},polish=if((it.polish as? PolishChoice.Step)?.target==PAIRED_SERVER_ID)PolishChoice.Off else it.polish)
        }
        val next=runCatching {
            val current=if(language==null)picked?.let(overrideRoute) ?: routeProvider()
                else picked?.let {languageOverrideRoute(it,language)} ?: languageRoute(language,null)
            val flipped=selected.flipped || (frozenLanguage!=null && flippedFrom(mutable.value.startLanguage,frozenLanguage!!))
            gate(current,selected.privateTake).copy(flipped=flipped)
        }.getOrNull()
        if(next==null) {mutable.update {it.copy(message=context.getString(R.string.l10n_fin_a_choose_speech),failure=StudioFailure())};retryNotice=mutable.value.message;return}
        val running=next.steps.filter {StepFilters.skip(it,next,next.languages,PhoneOnly.isOn())==null}
        if(running.any {it.engine.caps.network!=EngineNetwork.NONE}) {
            val line=context.getString(R.string.studio_retry_now_uses,running.joinToString(", ") {it.name})
            // A line that is new, or no longer names the same steps, is shown and nothing is sent yet.
            if(mutable.value.message!=line || retryNoticeRoute!=next.fingerprint) {retryNotice=line;retryNoticeRoute=next.fingerprint;mutable.update {it.copy(message=line,failure=StudioFailure())};return}
        }
        retryNotice=null;frozenLanguage=null;awaitingPhoneModel=false;override=picked;route=next;timing=null
        process(generation,pcm,next,resume=true,loadOnce=true)
    }
    fun retry() {
        val pcm=audio ?: return;val selected=route ?: return
        if(mutable.value.phase!=StudioPhase.ERROR || !mutable.value.retry)return
        // A kept take is listed in Notes while it is held here, and can be deleted there. Then there is nothing left to send.
        val stored=pcm.recording
        if(!pcm.temporary && stored!=null && pcm.store?.exists(stored.id)==false) {
            mutable.update {it.copy(message=context.getString(R.string.studio_retry_audio_deleted),retry=false)};return
        }
        capturedPolicy=null   // the take has ended: a Cancel of this retry never deletes it
        // Retry walks the take's own steps from the first again, so an earlier step that works now (or has a corrected key) is asked. Saved parts are not sent again.
        selected.run?.sticky=0
        // A step that holds a forgotten server's token never runs again, and the line about Forget does not say where Retry would go.
        if(selected.steps.any {it.forgotten} || mutable.value.message==Problems.SERVER_FORGOTTEN || mutable.value.message==retryNotice) {
            retryAfterForget(pcm,selected);return
        }
        val frozen=frozenLanguage
        if(frozen!=null && selected.pairLanguage!=frozen) {
            // The route at the end of the recording could not be captured: the start route is never used. Capture for the frozen language now, with the same privacy rules.
            val fresh=runCatching {gate(languageRoute(frozen,selected.run?.discardingSetup() ?: FlowRun()),selected.privateTake).copy(run=selected.run)}.getOrNull()?.let {it.copy(flipped=flippedFrom(mutable.value.startLanguage,frozen))}
            if(fresh==null) {settingsChanged(pcm);return}
            frozenLanguage=null;route=fresh;timing=null
            val ticket=generation
            mutable.update {it.copy(phase=StudioPhase.PROCESSING,message=context.getString(R.string.l10n_fin_a_turning),retry=false,failure=null)}
            // handOver() below can load a phone speech model for seconds before process() asks again.
            runCatching(processingStarted)
            val job=sessionScope.launch(start=kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    val loading=handOver(selected,fresh,frozen)
                    if(ticket!=generation)return@launch
                    process(ticket,pcm,fresh,resume=true,loading=loading,loadOnce=true)
                } catch(cancelled:CancellationException) {throw cancelled}
                catch(_:Exception) {
                    if(ticket==generation)mutable.update {it.copy(phase=StudioPhase.ERROR,message=interruptedMessage(),retry=audio!=null,failure=StudioFailure(fault=StudioFault.INTERRUPTED))}
                }
            }
            processing=job
            job.invokeOnCompletion {cause->
                if(cause is CancellationException)return@invokeOnCompletion
                mutable.update {if(ticket==generation && processing===job && it.phase==StudioPhase.PROCESSING)it.copy(phase=StudioPhase.ERROR,message=interruptedMessage(),retry=audio!=null,failure=StudioFailure(fault=StudioFault.INTERRUPTED)) else it}
            }
            job.start();return
        }
        if(awaitingPhoneModel) {
            val fresh=runCatching(routeProvider).getOrElse {failure->mutable.update {it.copy(message=refreshMessage(failure))};return}
            awaitingPhoneModel=false
            val next=gate(fresh,selected.privateTake).copy(run=selected.run ?: fresh.run).also {route=it}
            timing=null
            process(generation,pcm,next,resume=true,loadOnce=true)
            return
        }
        val language=selected.pairLanguage
        val current=runCatching {
            // The language travels with the route: a take captured for a language of the pair is compared with a fresh capture for the same language.
            if(language==null)override?.let(overrideRoute) ?: routeProvider()
            else override?.let {languageOverrideRoute(it,language)} ?: languageRoute(language,null)
        }.getOrNull()
        if(current==null || current.local!=selected.local || current.model!=selected.model || current.server!=selected.server || current.key!=selected.key || current.fingerprint!=selected.fingerprint) {
            // A service refused the model and the person picked another one: ADR 0017 says Retry uses it. Only when the route is the same in every other way.
            val failure=mutable.value.failure
            if(current!=null && failure?.modelHint==true && sameConnectionNewModel(selected,current,failure.stepId)) {
                val next=runCatching {gate(selected.copy(model=current.model,server=current.server,steps=current.steps,fingerprint=current.fingerprint),selected.privateTake).copy(run=selected.run ?: current.run)}.getOrNull()
                if(next==null) {mutable.update {it.copy(message=context.getString(R.string.l10n_fin_a_choose_speech))};return}
                route=next;timing=null
                process(generation,pcm,next,resume=true,loadOnce=true)
                return
            }
            // Only the key changed, whatever the take failed of: the tap sends the same audio to the same place with the new one.
            if(current!=null && sameRouteNewKey(selected,current)) {
                // Polishing through a connection whose key changed takes the new key too, or it would stop as a changed setting.
                val polish=selected.automaticCleanup?.withKeysFrom(current.automaticCleanup)
                val next=runCatching {gate(selected.copy(key=current.key,steps=current.steps,fingerprint=current.fingerprint,automaticCleanup=polish),selected.privateTake).copy(run=selected.run ?: current.run)}.getOrNull()
                if(next==null) {mutable.update {it.copy(message=context.getString(R.string.l10n_fin_a_choose_speech))};return}
                route=next;timing=null
                process(generation,pcm,next,resume=true,loadOnce=true)
                return
            }
            settingsChanged(pcm);return
        }
        timing=null // a retried take is not measured: its Stop to text time would include the wait
        process(generation,pcm,selected,resume=true,loadOnce=true)
    }
    /**
     * Retry is refused because the settings no longer say where this take was going, so nothing is sent. A take kept in Notes ends here. One held
     * only here is the only copy of its audio: Retry stays, so the old setting can be put back, and closing it asks first.
     */
    private fun settingsChanged(pcm:CapturedAudio) {
        val keep=onlyCopyHere(pcm)
        mutable.update {it.copy(message=context.getString(if(keep)R.string.studio_settings_changed_retry else R.string.l10n_fin_a_settings_changed),retry=keep)}
    }
    suspend fun exportText(out:java.io.OutputStream,original:Boolean=false)=withContext(Dispatchers.IO) {
        val source=document ?: error("Open a recording first")
        if(source.store!=null)source.store.exportText(source.id,out,original,lines=mutable.value.source=="meeting")
        else out.write((if(original)mutable.value.text?.original else mutable.value.text?.text).orEmpty().toByteArray())
    }
    /** An edit that changes the shown text ends the link to the words as spoken: Show as spoken would otherwise discard the edit. */
    private fun StudioText.edited(text:String)=if(text==this.text)this else copy(text=text,spoken=null,snippetsUsed=0)
    fun acceptEdits(text:String) {mutable.update {state->state.copy(text=state.text?.edited(text),message=context.getString(R.string.l10n_fin_a_saved_phone)).savedAs(text)}}
    /** The editor of the take [sessionId] now shows [words]. [typed] is false for words the app put there. */
    fun setDraft(sessionId:String,words:String,typed:Boolean=true) {mutable.update {state->
        val shown=state.text
        if(state.sessionId!=sessionId || shown==null)state
        else state.copy(draft=words,draftDirty=words!=shown.text || (state.pendingSave!=null && words!=state.pendingSave),draftBase=state.draftBase ?: NoteLabels.hash(shown.text),draftRewritten=state.draftRewritten || !typed)
    }}
    /** [words] are saved now. Anything typed since the save began is still a draft, over them. */
    private fun StudioState.savedAs(words:String):StudioState {
        val newer=draft?.takeIf {it!=words}
        return copy(draft=newer,draftDirty=newer!=null,draftBase=newer?.let {NoteLabels.hash(words)},draftRewritten=newer!=null && draftRewritten,pendingSave=null)
    }
    /** A save of the take [sessionId] outside this class (Save changes) began with [words]; [saveEnded] must follow, however it ends. */
    fun saveStarted(sessionId:String,words:String) {mutable.update {if(it.sessionId!=sessionId)it else it.copy(pendingSave=words)}}
    fun saveEnded(sessionId:String) {mutable.update {if(it.sessionId!=sessionId)it else it.copy(pendingSave=null)}}
    fun saveResult(edited:String?=null) {
        val original=mutable.value.text ?: return
        val text=original.edited(edited ?: original.text)
        if(text.text.isBlank())return
        val selected=route ?: return
        if(mutable.value.saving || mutable.value.privateResult)return
        val ticket=generation;val permit=active
        mutable.update {it.copy(saving=true,pendingSave=text.text)}
        noteMayName=true
        sessionScope.launch {
            runCatching {history.save(entry(text,selected,mutable.value.durationMs),history.policy(),kind=VersionKind.EDIT,visit="studio:$id") {permit.get()}}
                .onSuccess {saved->
                    if(saved && ticket==generation)keepSaved()
                    if(ticket==generation)mutable.update {it.copy(text=text,entryId=if(saved)id else null,saving=false,message=if(saved)context.getString(R.string.l10n_fin_a_saved_phone) else context.getString(R.string.l10n_fin_a_history_off)).savedAs(text.text)}}
                .onFailure {if(ticket==generation)mutable.update {s->s.copy(saving=false,pendingSave=null,
                    message=if(it is VersionKeepException)VersionKeepException.MESSAGE else context.getString(R.string.l10n_fin_a_save_failed))}}
        }
    }
    /** The recording service could not start after the take began (for example a microphone start from the background). Ends the take in ERROR. */
    fun startRefused(failure:ForegroundStartRefused) {
        if(mutable.value.phase!=StudioPhase.RECORDING)return
        // A meeting is never discarded, not even by a refused start: the audio so far is kept and the meeting goes back to interrupted (finishMeeting).
        if(mutable.value.source=="meeting") {meetingRefusal=failure.message ?: ForegroundStartRefused.MESSAGE;stop();return}
        source?.cancel();source=null;active.set(false);generation++;timing=null;abandonTake()
        mutable.update {it.copy(phase=StudioPhase.ERROR,message=failure.message ?: ForegroundStartRefused.MESSAGE,level=0f,retry=false,failure=StudioFailure(fault=StudioFault.START_REFUSED))}
    }
    fun cancel() {
        // Nothing discards a meeting: every way of leaving a recording one (Back, the service ending, a timeout) keeps what was captured.
        if(mutable.value.source=="meeting" && mutable.value.phase==StudioPhase.RECORDING) {stop();return}
        val discardPending=mutable.value.phase==StudioPhase.PROCESSING && mutable.value.text==null
        active.set(false);generation++
        // After Stop the capture thread is only finalizing the saved audio; discarding it here would delete the take.
        if(mutable.value.phase!=StudioPhase.PROCESSING)source?.cancel()
        source=null;processing?.cancel();processing=null
        if(discardPending && id.isNotBlank()) {
            if(ownsNote)history.discardPending(id)
            val captured=audio
            val taken=capturedPolicy
            val record=captured?.recording
            val store=captured?.store
            // Off the main thread: these reads and writes take the store lock and end in an fsync.
            if(record!=null && store!=null && !captured.temporary)bookkeepingScope.launch {
                if(taken==null || applyHistory(taken,store,record)==Kept.YES)runCatching {
                    store.modify(record.id) {it.copy(status="saved",message=RecordingMessages.TRANSCRIPTION_STOPPED_KEPT)}
                    VoiceSyncWorker.schedule(context)
                }
            }
        }
        // A note this run created is being discarded just above, so it does not count as keeping the audio.
        resetAudio(dropping=id.takeIf {discardPending && ownsNote});route=null;override=null;rerunSession=false;timing=null;frozenLanguage=null
        // A cancel ends the take and spends the switch, except for a keyboard (ephemeral) take, which never spent it, and a take that never began.
        mutable.update {StudioState(privateSession=it.privateSession && (it.ephemeral || (it.phase==StudioPhase.ERROR && it.failure?.fault in NEVER_BEGAN))).carry(it)}
    }
    fun reconcileHistory(ids:Set<String>) {
        val saved=mutable.value.entryId
        if(saved!=null && saved !in ids)mutable.update {it.copy(entryId=null,message=context.getString(R.string.l10n_fin_a_removed_history))}
    }
    fun lock() {if(mutable.value.phase==StudioPhase.RECORDING)mutable.update {it.copy(locked=true)}}
    private val silence=SilenceStop()
    /** A monotonic clock for the silence stop and the idle cap, so a wall clock change never ends or extends a take. Tests replace it. */
    internal var elapsed:()->Long = {SystemClock.elapsedRealtime()}
    /** Deletes a take that history does not allow. Tests make it fail. */
    internal var deleteRecording:(VoiceRecordingStore,String)->Unit={store,recordingId->store.delete(recordingId)}
    internal var enqueueServerDelete:(VoiceRecording)->Unit={VoiceDeletionQueue.enqueue(context,it)}
    /** Written on the main thread by [interacted], read on the microphone thread by the silence check. */
    @Volatile private var lastInteraction=0L
    /** The user touched the take (pause, resume, a panel action). Restarts the [SilenceStop.IDLE_CAP_MS] timer. */
    fun interacted() {lastInteraction=elapsed()}
    /** A quick tap locked the take. Silence for [SilenceStop.LIMIT_MS], or [SilenceStop.IDLE_CAP_MS] with no touch, then runs the normal Stop path, so the audio is kept and transcribed like any take. A meeting is never ended this way. */
    fun lockByTap() {
        if(mutable.value.phase!=StudioPhase.RECORDING || mutable.value.source=="meeting")return
        silence.reset();interacted()
        mutable.update {if(it.phase==StudioPhase.RECORDING)it.copy(locked=true,lockedByTap=true) else it}
    }
    private fun silenceCheck(ticket:Long,level:Float) {
        val current=mutable.value
        if(!current.lockedByTap || current.paused || current.phase!=StudioPhase.RECORDING) {silence.reset();return}
        val t=elapsed()
        if(silence.feed(level,t) || t-lastInteraction>=SilenceStop.IDLE_CAP_MS)sessionScope.launch {
            val live=mutable.value
            if(ticket==generation && live.phase==StudioPhase.RECORDING && live.lockedByTap && !live.paused)stop()
        }
    }
    fun pauseResume() {
        if(mutable.value.phase!=StudioPhase.RECORDING)return
        if(mutable.value.source=="meeting" && mutable.value.saving)return
        val wasPaused=mutable.value.paused
        // Checked before the microphone is touched: a resume that is too late ends the meeting without opening the microphone again.
        if(mutable.value.source=="meeting" && wasPaused && pauseTooLong()) {pauseLimitHit=true;pauseJob?.cancel();pauseJob=null;closePause();stop();return}
        runCatching {if(wasPaused)source?.resume() else source?.pause()}
            .onSuccess {silence.reset();interacted();if(mutable.value.source=="meeting")meetingPauseChanged(wasPaused);mutable.update {it.copy(paused=if(it.saving)false else !it.paused,locked=true,level=0f)}}
            .onFailure {stop(measured=false)}
    }
    fun onHidden() {if(mutable.value.phase==StudioPhase.RECORDING)lock()}
    /**
     * Transcribes a saved recording. A null [override] is today's behaviour (the saved flow; an unfinished recording continues after its
     * parts). With an [override] this is Transcribe again: the note's current text is kept first, then every part is run again on
     * exactly the chosen route. [noteId] names the note to update when it is not the recording's own id (a restored copy).
     */
    fun recover(record:VoiceRecording,override:RouteOverride?=null,noteId:String?=null) {
        if(mutable.value.phase in setOf(StudioPhase.RECORDING,StudioPhase.PROCESSING) || recoverPending.get())return
        // A saved recording is not a private take, and a private one must not reach cloud steps or polishing. Refuse and touch nothing else.
        if(mutable.value.blocksRecover) {mutable.update {it.copy(message=PRIVATE_RECOVER_MESSAGE)};return}
        // With the pair active a saved recording is processed in the language stored with it (not the one the toggle shows now), unless the user chose a route.
        val language=if(LanguagePair.current(context)!=null)record.language.takeIf {it.isNotBlank() && it in TranscriptionLanguages.CODES} else null
        // Before the route is captured, as in start(): the source read below leaves time for a Forget.
        val forgetMark=PairedForgets.mark()
        resetAudio();val selected=runCatching {
            if(override!=null)(if(language!=null && override.speech==null)languageOverrideRoute(override,language) else overrideRoute(override))
            else if(language!=null)languageRoute(language,null) else routeProvider()
        }.getOrElse {failure->mutable.update {setupFailure(it,failure.message.orEmpty(),if(failure is ModelUnavailable)StudioFault.MODEL_MISSING else StudioFault.NOT_CONFIGURED,"studio",false)};return}
        // A shared voice note stays a shared voice note when it is transcribed again: its source decides snippets, voice commands, polishing, the automatic
        // title and the Q5 question of the tools Studio shows afterwards. Read from the saved note, or from the job of a recording that has no note yet.
        // The read takes the repository lock and decrypts a row, so it runs off the main thread, and nothing starts until it answers (fail closed: a read that
        // fails answers as shared). The ticket and the phase are checked again afterwards, so a Cancel or a new take that came in meanwhile wins.
        if(!StudioSeams.sourceReadOffMain) {startRecover(record,override,noteId,selected,SharedSources.of(history,context,noteId ?: record.id,record.id),forgetMark);return}
        val ticket=generation
        if(!recoverPending.compareAndSet(false,true))return
        sessionScope.launch {
            val noteSource=try {withContext(Dispatchers.IO) {SharedSources.of(history,context,noteId ?: record.id,record.id)}} catch(e:CancellationException) {recoverPending.set(false);throw e} catch(e:Exception) {TranscriptSource.SHARED_LOCAL}
            recoverPending.set(false)
            if(ticket!=generation || mutable.value.phase in setOf(StudioPhase.RECORDING,StudioPhase.PROCESSING))return@launch
            // Checked again: a saved recording is never processed in a Private session, and the route above did not go through the private gate.
            if(mutable.value.blocksRecover) {mutable.update {it.copy(message=PRIVATE_RECOVER_MESSAGE)};return@launch}
            startRecover(record,override,noteId,selected,noteSource,forgetMark)
        }
    }
    /** True from the moment a recover asks for the note's source until it answers, so a second tap cannot start a second run. */
    private val recoverPending=AtomicBoolean(false)
    private fun startRecover(record:VoiceRecording,override:RouteOverride?,noteId:String?,selected:StudioRoute,noteSource:String,forgetMark:Long) {
        // Polishing "as now" is automatic polishing, which is off for another person's words. A connection the user picked on purpose still runs.
        val shown=if(polishRuns(noteSource,override))selected else selected.copy(automaticCleanup=null,cleanupWarning=null)
        timing=null;frozenLanguage=null;id=noteId ?: record.id;created=record.createdAt;route=shown;this.override=override;rerunSession=override!=null;policy=history.policy();active=AtomicBoolean(true)
        takePhrase=commandPhrase(noteSource)
        pairedPolishingSince=forgetMark.takeIf {shown.automaticCleanup?.paired!=null};retryNotice=null
        mutable.value=StudioState(sessionId=id,source=noteSource,durationMs=record.durationMs,locked=true,commandPhrase=takePhrase).carry(mutable.value)
        audio=CapturedAudio(recording=record,store=VoiceRecordingStore.get(context))
        // A finished recording re-transcribes in full (a deliberate choice, often with a new model). An unfinished one continues after its saved parts, so nothing is sent twice.
        // Transcribe again never resumes: it starts a fresh pass, so a later Retry continues from this pass's parts only.
        process(++generation,audio!!,shown,resume=override==null && record.status!="complete" && record.transcriptChunks>0,rerun=override!=null,loadOnce=true)
    }
    /** A live take ends here. True when history was switched off during it: it is then deleted once it is closed. */
    private fun endsDisallowed(store:VoiceRecordingStore,record:VoiceRecording):Boolean {
        val dropped=capturedPolicy?.let {!keeps(it,record)}==true
        capturedPolicy=null
        if(dropped)doomed=store to record.id
        return dropped
    }
    /** The mark step for an ending with no result and nothing else to write: the capture thread already stored the take as kept. */
    private fun markIfDisallowed() {
        val pcm=audio ?: return;val record=pcm.recording ?: return;val store=pcm.store ?: return
        if(!pcm.temporary && endsDisallowed(store,record))bookkeepingScope.launch {runCatching {store.modify(record.id) {it.copy(status=VoiceRecording.DISCARDED)}}}
    }
    /** The note of a take marked for history was just saved, so history is on: its audio stays and syncs like any kept take's. */
    private suspend fun keepSaved() {
        val (store,recordingId)=doomed ?: return
        doomed=null
        withContext(bookkeeping) {runCatching {store.keepAfterAll(recordingId)}}
        VoiceSyncWorker.schedule(context)
    }
    /** A save of the take that is held now began, so a note may name its audio although [keepSaved] never ran. */
    private var noteMayName=false
    private fun resetAudio(dropping:String?=null) {
        val saveBegun=noteMayName;noteMayName=false
        beforeCleanupRetry=null   // it holds the words of the take that ends here
        doomed?.let {(store,recordingId)->bookkeepingScope.launch {runCatching {
            // A save that was still running when the take was closed may have written the note. This read waits for it: audio a note names is kept.
            // Only asked after a save of this take began, so every other marked take is deleted in this one step.
            if(saveBegun) {
                // A lookup that fails, or a note that will not open and might name the audio, leaves it marked for the start sweep to decide.
                val users=history.audioUsers(recordingId)
                if(users.ids.any {it!=dropping}) {store.keepAfterAll(recordingId);VoiceSyncWorker.schedule(context);return@runCatching}
                if(users.unreadable>0)return@runCatching
            }
            DiscardedTakes.purge(store,recordingId,enqueueServerDelete,deleteRecording)
        }}}
        doomed=null;awaitingPhoneModel=false;audio?.dispose();audio=null;capturedPolicy=null;document=null;abandonTake()
    }
    /** A take that ends or is dropped before polishing: its speech model closes and a warm-up that is still running is stopped. */
    private fun abandonTake() {endTakeRecognizer();warmUp?.cancel();warmUp=null}
    @Volatile private var warmUp:Job?=null
    /** Polishing will not run for this take, so a warm-up that is still going is stopped. */
    private fun cancelWarmUp() {warmUp?.cancel();warmUp=null}
    /**
     * The polishing warm-up (onphone-speed S3a): at take start, once the speech preload has finished, never at Stop. It is sent only when
     * [LocalPolishWarmup.shouldWarm] says so, and its answer and failures are ignored. A cancelled take cancels it.
     */
    private fun warmUpFor(selected:StudioRoute,ticket:Long) {
        val switchOn=SpeedFlags.warmUp && SpeedFlags.enabled(context.appPrefs())
        if(!switchOn)return
        // The first step that can polish this take is already the first of the gated chain (a cloud step is gone for a private take or On this phone only).
        val first=selected.automaticCleanup?.steps()?.firstOrNull()
        val modelId=first?.takeIf {it.phoneModel && it.style.id!=PolishStyles.CUSTOM}?.phoneModelId ?: return
        val styleId=first.style.id
        val held=take
        // When the first step that can run the speech is This phone, the polishing engine is loaded only after this take's speech model has loaded, so the two
        // models are never loading at once. No preload (flag off, another recognizer still alive, key failure) or a failed load means no warm-up.
        val speechIsPhone=SpeechPreload.anyEligiblePhone(selected,PhoneOnly.isOn())
        warmUp=sessionScope.launch {
            val speechLoaded=held?.awaitLoaded() ?: false
            // Never at Stop, and never for a take that was cancelled while the model loaded.
            if(ticket!=generation || mutable.value.phase!=StudioPhase.RECORDING)return@launch
            val (total,avail)=runCatching(memoryFacts).getOrDefault(0L to 0L)
            val skip=runCatching(warmSkip).getOrElse {LocalPolishPlan.Skip.entries.first()}
            if(!LocalPolishWarmup.shouldWarm(total,avail,speechReady=!speechIsPhone || speechLoaded,firstEligibleIsPhone=true,allowed=true,skip=skip,meeting=mutable.value.source=="meeting",switchOn=switchOn,modelBytes=LocalPolishModels.find(modelId)?.bytes ?: 0L))return@launch
            try {warmUpSender(modelId,styleId) {ticket==generation && mutable.value.phase==StudioPhase.RECORDING}} catch(cancelled:CancellationException) {throw cancelled} catch(_:Exception) {}
        }
    }
    /** The speech model this take preloaded, if any. It never outlives the take: every path that ends or abandons a take calls [endTakeRecognizer]. */
    private var take:TakeRecognizer?=null
    private fun endTakeRecognizer() {take?.close();take=null}
    /** True while this take holds a preloaded or loading speech recognizer. Read by tests. */
    internal val preloading:Boolean get()=take?.started==true
    /**
     * Starts loading the speech model while the user talks, only when every condition holds: the switch and flag are on, the first step that can run
     * this take is This phone (so audio and the model never go to a step the user did not choose first), the phone is not short of memory.
     * A meeting never reaches this: it does not use [start].
     */
    private fun preloadFor(selected:StudioRoute) {
        if(!SpeedFlags.preload || !SpeedFlags.enabled(context.appPrefs()))return
        val model=SpeechPreload.phoneModel(selected,PhoneOnly.isOn()) ?: return
        if(runCatching(lowMemory).getOrDefault(true))return   // fail closed: when memory cannot be read, nothing loads early
        // Never queue behind another take's load, and never put a second model in memory next to one that is still loading or closing: that take loads at Stop.
        // For a run (Retry, a recovered recording, Transcribe again) a refusal here means its parts load their own model, as before: slower, never a different result.
        if(TakeRecognizer.alive.get()>0)return
        // A flipped recording loads Whisper under auto, as PhoneEngine asks for it; a live take is never flipped yet, and other models ignore the language.
        val language=if(selected.flipped)"" else selected.languages.singleOrNull().orEmpty()
        val key=runCatching {RecognizerKey.of(context,model,language)}.getOrNull() ?: return
        val threads=runCatching(speechThreads).getOrDefault(LocalTranscriber.DEFAULT_THREADS)
        take=TakeRecognizer().also {it.preload(key,threads) {recognizerLoader(key,threads)}}
    }
    companion object {
        const val PRIVATE_RECOVER_MESSAGE="Turn off Private session to transcribe saved recordings."
        const val RECOVER_WAIT_MESSAGE="Wait a moment, a saved recording is still being opened."
        const val RERUN_KEEP_MESSAGE="Could not keep the current version · nothing changed"
        const val RERUN_SAVED_MESSAGE="Saved as a new version · See versions"
        const val NOTHING_TO_TRANSCRIBE="Nothing to transcribe: no speech was heard, so nothing was sent."
        const val RERUN_SAME_MESSAGE="Same text as before · nothing new saved"
        const val RERUN_SWITCHED_MESSAGE="Same text as an earlier version · switched to it"
    }
    // ---- meetings (ADR-011 section 1) ----------------------------------------------------------------------------------------
    private var meetingCapture:MeetingCapture?=null
    private var meetingGaps=mutableListOf<MeetingGap>()
    private var meetingEpoch=0L
    private var meetingContinued=false
    private var pauseStartedAt=0L
    private val PAUSE_CHECK_MS=60_000L
    /** Set when Android refused the service start or a long pause ended the meeting: [finishMeeting] then says so and keeps the meeting interrupted or ended. */
    private var meetingRefusal:String?=null
    private var pauseLimitHit=false
    private var pauseJob:Job?=null
    private var pauseAtMs=0L
    /** How the microphone is to be opened for the current take: a [MeetingCapture] for a meeting, null for dictation. */
    internal fun meetingCapture():MeetingCapture?=if(mutable.value.source=="meeting")meetingCapture else null
    /** Clears the result of the last meeting once the screen has shown it. */
    fun dismissMeetingResult() {mutable.update {if(it.phase==StudioPhase.IDLE && it.meeting!=null)it.copy(meeting=null,message=NO_MESSAGE) else it}}
    /**
     * Starts a meeting, or continues the interrupted one named by [continueId]. Refusals (see [MeetingGate]) change nothing: they never
     * touch a take that is running. A meeting starts from the visible Meeting screen only: nothing else calls this.
     */
    fun startMeeting(continueId:String?=null):MeetingStart {
        val old=mutable.value
        MeetingGate.refusal(visible(),permission(),old.privateSession,history.policy().enabled,old.phase,old.source,RecordingLease.held(),
            // The keyboard keeps its session id after a take ends, so only a take still recording or processing counts.
            VoiceKeyboardPresence.owns(old.sessionId) && old.phase in setOf(StudioPhase.RECORDING,StudioPhase.PROCESSING))
            ?.let {return MeetingStart.Refused(it)}
        // A meeting replaces the take on the Recorder, so one that holds words or the only copy of its audio is finished first.
        if(takeHeldFor("")!=TakeHold.NONE)return MeetingStart.Refused(context.getString(R.string.vk_finish_last_take))
        val meetings=meetingStore() ?: return MeetingStart.Refused(MeetingGate.NO_STORE)
        val library=recordings()
        val epoch=history.policy().epoch
        val sessionId:String;var rate:Int?=null;val gaps=mutableListOf<MeetingGap>()
        // Checking that the meeting is still interrupted and moving it to recording is one step under the transition lock, so a Finish cannot slip in between.
        synchronized(MeetingSweep.transition) {
            if(continueId!=null) {
                val record=if(NoteLabels.ID.matches(continueId))runCatching {library.get(continueId)}.getOrNull() else null
                val meeting=if(record!=null)runCatching {meetings.getMeeting(continueId,epoch)}.getOrNull() else null
                if(record==null || meeting==null || record.status!="interrupted" || meeting.status!=MeetingStatus.INTERRUPTED)return MeetingStart.Refused(MeetingCapture.CANNOT_CONTINUE)
                sessionId=continueId;rate=record.sampleRate;gaps+=meeting.gaps
                // The time between the last saved audio and now is a gap on the meeting clock.
                val last=library.lastAudioWriteAt(continueId)
                if(last>0 && gaps.size<MeetingValidator.MAX_GAPS)(now()-last).takeIf {it>0}?.let {gaps+=MeetingGap(record.durationMs,minOf(it,MeetingValidator.MAX_MS))}
            } else sessionId=UUID.randomUUID().toString()
            // The row is written first, so a kill at any later point leaves something the next start can find. A failed start puts it back.
            val written=runCatching {meetings.putMeeting(MeetingRecord(sessionId,MeetingStatus.RECORDING,now(),gaps.toList()),epoch)}.getOrNull()
            if(written!=MeetingWrite.Saved)return MeetingStart.Refused(MeetingGate.NO_STORE)
        }
        resetAudio();route=null;override=null;rerunSession=false;id=sessionId;created=now()
        policy=history.policy();active=AtomicBoolean(true)
        meetingCapture=MeetingCapture(rate);meetingGaps=gaps;meetingEpoch=epoch;meetingContinued=continueId!=null;pauseStartedAt=0L;meetingRefusal=null;pauseLimitHit=false;pauseJob?.cancel();pauseJob=null
        val ticket=++generation
        mutable.update {StudioState(phase=StudioPhase.RECORDING,privateSession=false,locked=true,sessionId=sessionId,source="meeting",durationMs=if(rate!=null)(library.runCatching {get(sessionId).durationMs}.getOrDefault(0L)) else 0L).carry(it)}
        val capture=audioFactory();this@StudioController.source=capture
        if(capture is AndroidStudioAudio)capture.configure(sessionId,true,meetingCapture)
        runCatching {capture.start(
            {level,millis->if(ticket==generation)mutable.update {if(it.phase==StudioPhase.RECORDING)it.copy(level=level,durationMs=millis) else it}},
            {captured->sessionScope.launch {if(ticket==generation)finishMeeting(captured) else captured.dispose()}},
            {error->sessionScope.launch {if(ticket==generation)failMeeting(error)}})
        }.onFailure {failure->
            runCatching {capture.cancel()}
            if(ticket==generation) {
                this@StudioController.source=null;meetingCapture=null;generation++
                putBackMeeting(meetings,sessionId)
                mutable.update {StudioState(privateSession=false).carry(it)}
            }
            return MeetingStart.Refused(failure.message?.takeIf {it.isNotBlank() && (failure is LowStorage || failure is ForegroundStartRefused || failure is IllegalStateException)} ?: context.getString(R.string.l10n_fin_a_meeting_start_failed))
        }
        return MeetingStart.Started
    }
    /** A start that failed: a new meeting leaves no row, a continued one goes back to interrupted. */
    private fun putBackMeeting(meetings:MeetingStore,sessionId:String) {
        // A continue reopened the recording (status recording) before it failed: put it back, or it is neither offered nor finishable.
        if(meetingContinued)runCatching {recordings().let {lib->lib.get(sessionId).takeIf {it.status=="recording"}?.let {lib.modify(sessionId) {r->r.copy(status="interrupted")}}}}
        runCatching {
            if(meetingContinued)meetings.getMeeting(sessionId,meetingEpoch)?.let {meetings.putMeeting(it.copy(status=MeetingStatus.INTERRUPTED,updatedAt=now()),meetingEpoch)}
            else meetings.delete(sessionId)
        }
    }
    private fun meetingPauseChanged(wasPaused:Boolean) {
        if(!wasPaused) {
            pauseStartedAt=now();pauseAtMs=mutable.value.durationMs
            // A paused meeting keeps the service and its notification but records nothing: after a long pause it ends, with the audio kept.
            // The time is read from the wall clock, never counted down: a coroutine delay stops in deep sleep, so a pause could outlast it.
            val ticket=generation
            pauseJob?.cancel()
            pauseJob=sessionScope.launch {
                // (paused is only set once this function returns, so the first look comes after the first delay)
                while(ticket==generation) {kotlinx.coroutines.delay(PAUSE_CHECK_MS);if(!mutable.value.paused)break;checkPauseLimit()}
            }
        }
        else {
            pauseJob?.cancel();pauseJob=null
            closePause();persistMeeting(MeetingStatus.RECORDING)
        }
    }
    private fun pauseTooLong()=pauseStartedAt>0L && now()-pauseStartedAt>=MeetingLimits.MAX_PAUSE_MS
    /** Ends a meeting that has been paused for [MeetingLimits.MAX_PAUSE_MS], audio kept. Safe to call at any time: the screen calls it when it opens. */
    fun checkPauseLimit() {
        val s=mutable.value
        if(s.source=="meeting" && s.phase==StudioPhase.RECORDING && s.paused && !s.saving && pauseTooLong()) {pauseLimitHit=true;stop()}
    }
    private fun closePause() {
        if(pauseStartedAt<=0L)return
        val length=minOf(now()-pauseStartedAt,MeetingValidator.MAX_MS);pauseStartedAt=0L
        if(length>0 && meetingGaps.size<MeetingValidator.MAX_GAPS)meetingGaps+=MeetingGap(minOf(pauseAtMs,MeetingValidator.MAX_MS),length)
    }
    private fun persistMeeting(status:String):MeetingWrite? {
        val meetings=meetingStore() ?: return null
        return runCatching {meetings.putMeeting(MeetingRecord(id,status,now(),meetingGaps.toList()),meetingEpoch)}.getOrNull()
    }
    /** The audio is saved. A meeting makes no speech call here or later in this class: the speaker pass is a separate step. */
    private fun finishMeeting(captured:CapturedAudio) {
        this@StudioController.source=null
        val record=captured.recording
        pauseJob?.cancel();pauseJob=null
        closePause()
        if(record==null) {failMeeting(context.getString(R.string.l10n_fin_a_no_audio));return}
        val refusal=meetingRefusal
        // A refused start leaves the meeting interrupted, so the user can continue it; the recording is marked to match.
        val status=if(refusal!=null || record.status=="interrupted")MeetingStatus.INTERRUPTED else MeetingStatus.RECORDED
        if(refusal!=null)runCatching {recordings().modify(record.id) {it.copy(status="interrupted",message=refusal)}}
        val written=persistMeeting(status)
        val minutes=(record.durationMs/60_000).coerceAtLeast(1)
        val message=when {
            written!=MeetingWrite.Saved->context.getString(R.string.studio_meeting_details_unsaved)
            refusal!=null->refusal
            pauseLimitHit->MeetingLimits.PAUSE_LIMIT_MESSAGE
            record.message.isNotBlank()->record.message
            else->context.getString(R.string.l10n_fin_a_meeting_saved,minutes)
        }
        meetingCapture=null;meetingRefusal=null;pauseLimitHit=false
        mutable.update {StudioState(privateSession=false,message=message,meeting=MeetingResult(record.id,record.durationMs,status,message,written==MeetingWrite.Saved)).carry(it)}
    }
    /** The capture could not keep any audio (nothing was captured, or it failed before the first segment). */
    private fun failMeeting(error:String) {
        this@StudioController.source=null
        meetingStore()?.let {putBackMeeting(it,id)}
        val message=meetingRefusal ?: error
        pauseJob?.cancel();pauseJob=null;meetingCapture=null;meetingRefusal=null;pauseLimitHit=false
        mutable.update {StudioState(privateSession=false,message=message,meeting=MeetingResult(null,0L,null,message,false)).carry(it)}
    }

    fun close() {cancel();pairWatch.cancel();errorWatch.cancel();sessionScope.cancel()}
}

/** Activity instances observe the application session; their destruction never owns the microphone. */
class StudioViewModel internal constructor(private val controller:StudioController,private val owned:Boolean):ViewModel() {
    constructor(context:Context,history:TranscriptRepository,audioFactory:()->StudioAudioSource={AndroidStudioAudio(context)},
        speech:StudioSpeechProcessor=RoutedSpeech(context),routeProvider:()->StudioRoute={StudioRoute.capture(context)},
        permission:()->Boolean={micGranted(context)},
        snippets:(String?)->SnippetIndex?={command->kotlin.runCatching {SnippetStore.get(context).index(command)}.getOrNull()},
        languageRoute:(String,FlowRun?)->StudioRoute={language,run->StudioRoute.capture(context,language=language,run=run)},
        languageOverrideRoute:(RouteOverride,String)->StudioRoute={override,language->StudioRoute.capture(context,override,language=language)}):this(
        StudioController(context,history,audioFactory,speech,routeProvider,permission,snippets=snippets,languageRoute=languageRoute,languageOverrideRoute=languageOverrideRoute),true)
    val state get()=controller.state
    fun privateSession(enabled:Boolean)=controller.privateSession(enabled)
    /** [ephemeral] takes are private: never saved, never polished through a cloud connection. The guided first dictation uses one. */
    fun start(copyOnReady:Boolean=false,ephemeral:Boolean=false)=controller.start(copyOnReady,ephemeral=ephemeral)
    fun stop()=controller.stop()
    /** A flip of the language toggle; [forNext] is set while a hold to talk gesture is active. */
    fun setLanguage(code:String,forNext:Boolean=false)=controller.setLanguage(code,forNext)
    fun clearNextLanguage(only:String?=null)=controller.clearNextLanguage(only)
    fun lock()=controller.lock()
    /** See [StudioController.takeHeldFor]. */
    fun takeHeldFor(asker:String)=controller.takeHeldFor(asker)
    fun lockByTap()=controller.lockByTap()
    fun interacted()=controller.interacted()
    fun startMeeting(continueId:String?=null)=controller.startMeeting(continueId)
    fun checkPauseLimit()=controller.checkPauseLimit()
    fun dismissMeetingResult()=controller.dismissMeetingResult()
    fun pauseResume()=controller.pauseResume()
    fun cancel()=controller.cancel()
    fun retry()=controller.retry()
    fun retrySafely(sessionId:String)=controller.retrySafely(sessionId)
    fun dismissError(sessionId:String)=controller.dismissError(sessionId)
    fun retryCleanup()=controller.retryCleanup()
    suspend fun exportText(out:java.io.OutputStream,original:Boolean=false)=controller.exportText(out,original)
    fun recover(record:VoiceRecording,override:RouteOverride?=null,noteId:String?=null)=controller.recover(record,override,noteId)
    fun consumeClipboardText()=controller.consumeClipboardText()
    fun clipboardFinished(success:Boolean)=controller.clipboardFinished(success)
    fun noticeShown(sessionId:String)=controller.noticeShown(sessionId)
    fun reconcileHistory(ids:Set<String>)=controller.reconcileHistory(ids)
    fun acceptEdits(text:String)=controller.acceptEdits(text)
    fun setDraft(sessionId:String,words:String,typed:Boolean=true)=controller.setDraft(sessionId,words,typed)
    fun saveResult(edited:String?=null)=controller.saveResult(edited)
    fun saveStarted(sessionId:String,words:String)=controller.saveStarted(sessionId,words)
    fun saveEnded(sessionId:String)=controller.saveEnded(sessionId)
    fun stopLosesAudio()=controller.stopLosesAudio()
    fun stopTranscription()=controller.stopTranscription()
    fun onHidden()=controller.onHidden()
    override fun onCleared() {if(owned)controller.close();super.onCleared()}
    class Factory(private val context:Context,private val history:TranscriptRepository):ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T:ViewModel> create(modelClass:Class<T>):T=StudioViewModel(RecordingRuntime.get(context),false) as T
    }
}

/**
 * The controller's state flow, with one extra duty: whenever the session id changes it moves the take in and out of [LiveWork], under the same
 * lock as the write. The record is therefore the session id and nothing else can leave it stale, however a take ends (a throw, a cancel, a reset).
 */
internal class LiveTakeState(private val inner:MutableStateFlow<StudioState>):MutableStateFlow<StudioState> by inner {
    private val lock=Any()
    private var registered:String?=null
    private var running:String?=null
    private fun sync(next:StudioState) {
        val id=next.sessionId.takeIf {it.isNotBlank()}
        val busy=id?.takeIf {next.phase in ACTIVE_PHASES}
        if(busy!=running) {
            // The new one first, so a take that goes on under another id is never seen as not running.
            if(busy!=null)LiveWork.register(busy,LiveKind.TAKE_RUNNING)
            running?.let {LiveWork.unregister(it,LiveKind.TAKE_RUNNING)}
            running=busy
        }
        if(id==registered)return
        registered?.let {LiveWork.unregister(it,LiveKind.TAKE)}
        if(id!=null)LiveWork.register(id,LiveKind.TAKE)
        registered=id
    }
    /**
     * The one place a Private session ends on failure: a take that ended in an error with nothing left to retry is over, so the switch is off.
     * An error that still offers Retry keeps the flag, because the retry is the same take and must stay private. The take's own privacy lives
     * on its route ([StudioRoute.privateTake]) and does not depend on this flag.
     */
    private fun settle(written:StudioState):StudioState {
        // A draft that says what the text says (typed back, or a late result that matches it) is no draft.
        val next=if(written.draft!=null && written.draft==written.text?.text && (written.pendingSave==null || written.draft==written.pendingSave))written.copy(draft=null,draftDirty=false,draftBase=null,draftRewritten=false) else written
        if(!(next.privateSession || next.takePrivate) || next.phase!=StudioPhase.ERROR || next.retry)return next
        // A take that never began keeps the switch armed for the next try; any other error ends the take and the switch with it. An ephemeral take never spent the switch.
        val keep=next.ephemeral || next.failure?.fault in NEVER_BEGAN
        return next.copy(privateSession=next.privateSession && keep,takePrivate=false)
    }
    override var value:StudioState
        get()=inner.value
        set(next) {synchronized(lock) {val n=settle(next);inner.value=n;sync(n)}}
    override fun compareAndSet(expect:StudioState,update:StudioState):Boolean=synchronized(lock) {val n=settle(update);inner.compareAndSet(expect,n).also {if(it)sync(n)}}
    override fun tryEmit(value:StudioState):Boolean=synchronized(lock) {val n=settle(value);inner.tryEmit(n).also {if(it)sync(n)}}
    override suspend fun emit(value:StudioState) {synchronized(lock) {val n=settle(value);inner.value=n;sync(n)}}
}

/** Adds [part] on a line of its own, never past [limit] characters in all. */
private fun StringBuilder.appendLine(part:String,limit:Int) {if(length<limit) {if(isNotEmpty())append('\n');append(part.take(limit-length))}}
