package dev.sudharsana.babbleflow

enum class PillKind { HIDDEN, PROGRESS, DONE, NOTICE, ERROR }

/** What the compact floating pill shows. Pure data so the mapping is testable without a WindowManager. */
data class PillState(val kind:PillKind=PillKind.HIDDEN,val text:String="",val spinner:Boolean=false,val holdMs:Long=0,
    /** Shown after this one has had its hold, so two notices from one take are each read in turn. */
    val then:PillState?=null,
    /** An overlay error with a recovery panel behind it: a tap opens the panel instead of dismissing the pill. */
    val recoverable:Boolean=false,
    /** The small chip an error settles into once it has been read. It has no hold, so it stays until acted on. */
    val collapsed:Boolean=false,
    /** A plain "Inserted" with Undo behind it: a tap opens the Undo panel instead of dismissing the pill. */
    val undo:Boolean=false,
    /** The provider notice this pill says, so a surface decides it was shown by comparing values and never by reading the words (ADR 0018, rule 4). */
    val flow:FlowNotice?=null)

/** What the overlay did with the words of a take. The words on the pill come from [PillWords], never from a label the caller made up. */
enum class PillDone { INSERTED, NOT_INSERTED, COPY_FAILED }

/**
 * The phone's words for a pill, so [OverlayPill] stays free of an Android context and holds no English. The floating mic backs it with string
 * resources; a JVM test passes a fake that returns the resource id and the arguments.
 */
interface PillWords {
    /** The string resource [id] with its [args], in the phone's language. */
    fun text(id:Int,vararg args:Any):String
    /** A frozen message or key that a take stored, in the phone's language. Text that no table knows is returned as written ([userText]). */
    fun stored(key:String):String
    /** The provider notice a take ended with, in the phone's language. */
    fun flow(notice:FlowNotice):String
}

object OverlayPill {
    const val DONE_MS=1500L
    const val NOTICE_MS=2500L
    /** The voice keyboard's own error notice; the floating mic uses [ERROR_READ_MS] and then keeps a chip. */
    const val ERROR_MS=2500L
    /** How long a floating mic error shows its message before it settles into a chip. */
    const val ERROR_READ_MS=6000L
    /** The text of the chip a floating mic error settles into. */
    val CHIP_RES=R.string.overlay_pill_chip
    /** Long enough to read after the text has landed, short enough not to cover the field for long. */
    const val FLOW_NOTICE_MS=FlowNotice.HOLD_MS
    const val CONFIRM_MS=3000L
    /** How long a step may show the same progress before the pill offers to cancel (decided on 2026-12-10, the owner delegated the decision: one minute, not three). */
    const val STALL_MS=60_000L
    /** The prompt after the first tap on Cancel, and the hint after [STALL_MS] on one step. */
    val CONFIRM_RES=R.string.vk_confirm_cancel
    val STALLED_RES=R.string.vk_stalled
    fun command(words:PillWords)=PillState(PillKind.PROGRESS,words.text(R.string.overlay_pill_command),spinner=true)

    /** index 0 means unknown, so the text has no "n of m". */
    data class PillProgress(val cleaning:Boolean,val index:Int,val total:Int)

    fun progress(s:StudioState):PillProgress = if(s.stage==StudioStage.CLEANING) {
        if(s.sections>1 && s.section>0) PillProgress(true,s.section.coerceAtMost(s.sections),s.sections) else PillProgress(true,0,0)
    } else {
        if(s.chunks>1 && s.chunk>0) PillProgress(false,s.chunk.coerceAtMost(s.chunks),s.chunks) else PillProgress(false,0,0)
    }

    /**
     * The language shown on the floating mic (language toggle D6): the recording's language while recording, else the next recording's. Null when the
     * language pair is not active. Read from controller state only: no node, event or action of the accessibility service is involved.
     */
    fun languageLabel(s:StudioState):String? {
        val pair=s.pair ?: return null
        // A meeting never has the toggle, and a take that started before the pair was on has no language of its own: no label for either.
        if(s.source=="meeting")return null
        if(s.phase==StudioPhase.RECORDING)return s.takeLanguage?.takeIf {it in pair}
        return LanguageToggleRules.shown(s)
    }

    fun progressText(s:StudioState,words:PillWords):String {
        val p=progress(s)
        return when {
            p.index>0 -> words.text(if(p.cleaning)R.string.vk_polishing_progress else R.string.vk_transcribing_progress,p.index,p.total)
            else -> words.text(if(p.cleaning)R.string.vk_polishing else R.string.vk_transcribing)
        }
    }

    /** Changes whenever real progress is made; the stall watchdog restarts on a new key. */
    fun progressKey(s:StudioState)="${s.sessionId}:${s.stage}:${s.chunk}:${s.section}"

    /** Several notices from one take, each held in turn: the first has its hold, then the next, and so on. */
    private fun inTurn(notices:List<PillState>):PillState=notices.reduceRight {head,tail->head.copy(then=tail)}

    /** [done] is non-null only when the overlay tried to deliver the text: into the field, to the clipboard, or neither. */
    fun forSession(s:StudioState,words:PillWords,done:PillDone?=null,source:String="overlay"):PillState = when {
        s.phase==StudioPhase.PROCESSING -> PillState(PillKind.PROGRESS,s.loadingLanguage?.let {words.text(R.string.speech_loading_language_model,TranscriptionLanguages.displayName(it))} ?: progressText(s,words),spinner=true)
        s.phase==StudioPhase.READY && s.source==source -> {
            val text=s.text
            val warning=text?.warning.orEmpty()
            val flow=s.flowNotice
            // One notice for polishing that did not run, whether or not it left words: a raw fallback with no warning still says so, because nothing else does.
            val cleanup=when {
                text==null -> null
                text.cleanupOutcome=="raw_fallback" -> PillState(PillKind.NOTICE,if(warning.isNotBlank())words.stored(warning) else words.text(R.string.note_polish_unavailable),holdMs=NOTICE_MS)
                text.cleanupOutcome=="partial" && warning.isNotBlank() -> PillState(PillKind.NOTICE,words.stored(warning),holdMs=NOTICE_MS)
                else -> null
            }
            // Where the audio went comes first; the cleanup warning follows once it has had its time.
            val flowNotice=flow?.let {PillState(PillKind.NOTICE,words.flow(it),holdMs=FLOW_NOTICE_MS,flow=it)}
            // Words that could not be put into the field are on the clipboard: say so first, then what the person has to do.
            // A refused clipboard write says so instead: the words are still in the Recorder.
            val failed=when(done) {PillDone.NOT_INSERTED->R.string.overlay_pill_copied_paste;PillDone.COPY_FAILED->R.string.l10n_fin_a_copy_failed;else->null}
            val paste=failed?.let {PillState(PillKind.NOTICE,words.text(it),holdMs=NOTICE_MS)}
            when {
                text==null || text.text.isBlank() -> PillState(PillKind.NOTICE,if(s.message.isBlank())words.text(R.string.overlay_pill_nothing_to_copy) else words.stored(s.message),holdMs=NOTICE_MS)
                cleanup!=null -> inTurn(listOfNotNull(paste,flowNotice,cleanup))
                done==PillDone.INSERTED && flow!=null -> PillState(PillKind.NOTICE,words.text(R.string.overlay_pill_with_notice,words.text(R.string.vk_inserted),words.flow(flow)),holdMs=FLOW_NOTICE_MS,flow=flow)
                paste!=null -> inTurn(listOfNotNull(paste,flowNotice))
                done==PillDone.INSERTED -> PillState(PillKind.DONE,words.text(R.string.vk_inserted),holdMs=DONE_MS)
                else -> PillState()
            }
        }
        s.phase==StudioPhase.ERROR && s.source==source -> {
            val message=(if(s.message.isBlank())words.text(R.string.vk_error_generic) else words.stored(s.message)).take(90)
            // The floating mic keeps its error until the user acts: the message, then a chip that never times out.
            if(source=="overlay")PillState(PillKind.ERROR,message,holdMs=ERROR_READ_MS,recoverable=true,then=PillState(PillKind.ERROR,words.text(CHIP_RES),recoverable=true,collapsed=true))
            else PillState(PillKind.ERROR,message,holdMs=ERROR_MS)
        }
        else -> PillState()
    }

    /** True when [flow] is on this pill or on a notice that follows it. Compares values, never the words. */
    fun says(p:PillState,flow:FlowNotice):Boolean=generateSequence(p) {it.then}.any {it.flow==flow}

    /** Identifies a finished session's pill so later emissions of the same result do not re-show it. An error also keys on its message, so a refused Retry is heard. */
    fun terminalKey(s:StudioState)="${s.sessionId}:${s.phase}"+if(s.phase==StudioPhase.ERROR)":${s.message}" else ""

    fun terminal(p:PillState)=p.kind==PillKind.DONE || p.kind==PillKind.NOTICE || p.kind==PillKind.ERROR
}
