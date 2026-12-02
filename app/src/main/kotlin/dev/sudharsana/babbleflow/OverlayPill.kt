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
    val undo:Boolean=false)

object OverlayPill {
    const val DONE_MS=1500L
    const val NOTICE_MS=2500L
    /** The voice keyboard's own error notice; the floating mic uses [ERROR_READ_MS] and then keeps a chip. */
    const val ERROR_MS=2500L
    /** How long a floating mic error shows its message before it settles into a chip. */
    const val ERROR_READ_MS=6000L
    const val CHIP_TEXT="Tap for options"
    /** Long enough to read after the text has landed, short enough not to cover the field for long. */
    const val FLOW_NOTICE_MS=FlowNotice.HOLD_MS
    const val CONFIRM_MS=3000L
    const val STALL_MS=180_000L
    const val CONFIRM_TEXT="Tap again to cancel"
    const val STALLED_TEXT="Still working… tap to cancel"
    val command=PillState(PillKind.PROGRESS,"Running command…",spinner=true)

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

    /** The default words for the pill while a speech model loads after a flip; the floating mic passes its string resource instead, so this file stays free of Android. */
    fun defaultLoadingText(language:String)="Loading the ${TranscriptionLanguages.displayName(language)} model"

    fun progressText(s:StudioState):String {
        val p=progress(s)
        val verb=if(p.cleaning)"Polishing" else "Transcribing"
        return if(p.index>0)"$verb ${p.index} of ${p.total}" else "$verb…"
    }

    /** Changes whenever real progress is made; the stall watchdog restarts on a new key. */
    fun progressKey(s:StudioState)="${s.sessionId}:${s.stage}:${s.chunk}:${s.section}"

    /** [doneLabel] is non-null only when the overlay actually delivered the text ("Inserted" or "Copied"). */
    fun forSession(s:StudioState,doneLabel:String?=null,source:String="overlay",loadingText:(String)->String=::defaultLoadingText):PillState = when {
        s.phase==StudioPhase.PROCESSING -> PillState(PillKind.PROGRESS,s.loadingLanguage?.let(loadingText) ?: progressText(s),spinner=true)
        s.phase==StudioPhase.READY && s.source==source -> {
            val text=s.text
            val warning=text?.warning.orEmpty()
            when {
                text==null || text.text.isBlank() -> PillState(PillKind.NOTICE,s.message.ifBlank {"Nothing to copy"},holdMs=NOTICE_MS)
                warning.isNotBlank() && text.cleanupOutcome in setOf("raw_fallback","partial") -> {
                    val cleanup=PillState(PillKind.NOTICE,warning,holdMs=NOTICE_MS)
                    // Where the audio went comes first; the cleanup warning follows once it has had its time.
                    if(s.flowNotice!=null)PillState(PillKind.NOTICE,s.flowNotice.text(),holdMs=FLOW_NOTICE_MS,then=cleanup) else cleanup
                }
                doneLabel!=null && s.flowNotice!=null -> PillState(PillKind.NOTICE,"$doneLabel · ${s.flowNotice.text()}",holdMs=FLOW_NOTICE_MS)
                doneLabel!=null -> PillState(PillKind.DONE,doneLabel,holdMs=DONE_MS)
                else -> PillState()
            }
        }
        s.phase==StudioPhase.ERROR && s.source==source -> {
            val message=s.message.ifBlank {"Something went wrong"}.take(90)
            // The floating mic keeps its error until the user acts: the message, then a chip that never times out.
            if(source=="overlay")PillState(PillKind.ERROR,message,holdMs=ERROR_READ_MS,recoverable=true,then=PillState(PillKind.ERROR,CHIP_TEXT,recoverable=true,collapsed=true))
            else PillState(PillKind.ERROR,message,holdMs=ERROR_MS)
        }
        else -> PillState()
    }

    /** Identifies a finished session's pill so later emissions of the same result do not re-show it. An error also keys on its message, so a refused Retry is heard. */
    fun terminalKey(s:StudioState)="${s.sessionId}:${s.phase}"+if(s.phase==StudioPhase.ERROR)":${s.message}" else ""

    fun terminal(p:PillState)=p.kind==PillKind.DONE || p.kind==PillKind.NOTICE || p.kind==PillKind.ERROR
}
