package dev.sudharsana.babbleflow

import android.content.Context

/** The speech route chosen for one "Transcribe again": a connection id, [PHONE_TARGET] or [PAIRED_SERVER_ID], its model and a language hint. */
data class SpeechChoice(val target:String,val model:String,val language:String?)

/** What polishing does in a re-run: today's capture, nothing at all, or one connection and model. */
sealed interface PolishChoice {
    data object AsNow:PolishChoice
    data object Off:PolishChoice
    data class Step(val target:String,val model:String):PolishChoice
}

/**
 * A one off route for Transcribe again (ADR-006 section 2). It is never saved: a null [speech] keeps the saved flow, and
 * [consentAt] is the moment the user confirmed a connection that is outside the flows, for this run only.
 */
data class RouteOverride(val speech:SpeechChoice?,val polish:PolishChoice=PolishChoice.AsNow,val consentAt:Long?=null)

/** A choice that would send audio or text somewhere the user has not agreed to. Thrown at capture, before anything is sent. */
class RouteRefused(message:String):IllegalStateException(message) {
    companion object {
        const val CLOUD_OFF="Phone and my server only is on · choose this phone or your server"
        const val PHONE_ONLY=PhoneOnly.ROUTE_PAUSED
        const val NEEDS_CONSENT="Confirm before sending to a connection that is not in your flow"
    }
}

data class StudioRoute(
    val local:Boolean,val model:String,val provider:String,val server:ServerConfig?=null,val key:String="",
    val languages:Set<String> = emptySet(),val vocabulary:List<String> = emptyList(),
    val cleanupWarning:String?=null,val automaticCleanup:DictationCleanupRoute?=null,
    /** The flow resolved at take start. Empty means a hand built route, which runs as one step from the fields above. */
    val steps:List<RouteStep> = emptyList(),val run:FlowRun?=null,val cloudAllowed:Boolean=true,val onEmpty:OnEmpty=OnEmpty.STOP,
    /** Private session or private field: steps may skip it and no trace is kept. */
    val privateTake:Boolean=false,
    /** Identifies the flow for Retry. Holds hashes, never a key. */
    val fingerprint:String="",
    /** The language of the pair this route was captured for, or null for every route captured the usual way (language toggle). Retry captures again for it. */
    val pairLanguage:String?=null,
    /**
     * Set at the end of a recording whose language was flipped (the frozen language differs from the start language). Each phone step then asks multilingual
     * Whisper to detect the language ("" for the key and the load) instead of forcing one, because Whisper told the wrong language writes wrong text (design Q2).
     * The step decides from its own model, so a phone step that runs after a failed server or cloud step is treated the same. Other steps ignore it.
     */
    val flipped:Boolean=false,
) {
    /** The language the take asked for, in the order polishing and the note use: the first step's own non auto language, then the pair language, then the one saved language. */
    fun requestedLanguage():String?=server?.language?.takeIf {it!="auto"} ?: pairLanguage ?: languages.singleOrNull()
    /** Never prints the keys. */
    override fun toString()="StudioRoute(provider=$provider, model=$model, local=$local, steps=${steps.size}, privateTake=$privateTake)"
    companion object {
        /**
         * The route for one re-run. A null [override] is today's capture. A [SpeechChoice] becomes a one step flow in memory: no phone
         * last resort and no fallback, since the user picked exactly this route. Refuses (closed) a cloud choice while "Phone and my
         * server only" is on, and a connection outside the flows without [RouteOverride.consentAt].
         */
        fun capture(c:Context,override:RouteOverride,language:String?=null,run:FlowRun?=null):StudioRoute {
            val prefs=c.appPrefs()
            val saved=SpeechFlows.load(c)
            val choice=override.speech
            if(choice!=null && choice.target!=PHONE_TARGET && PhoneOnly.isOn(c))throw RouteRefused(RouteRefused.PHONE_ONLY)
            // A chosen route is exactly what the user picked: the recording's language never changes it.
            val pairLanguage=if(choice==null)language else null
            val flow=if(choice==null)SpeechFlows.effective(c,pairLanguage) else SpeechFlow(2,listOf(onceStep(c,saved,choice,override.consentAt)),OnEmpty.STOP,saved.cloudAllowed)
            val flowRun=run ?: FlowRun(prefs.getLong("history_epoch",0))
            val steps=SpeechFlows.resolve(c,flow,flowRun,pairLanguage)
            if(run==null)flowRun.startedOn=steps.firstOrNull()?.takeIf {it.step.target==PAIRED_SERVER_ID}
            if(choice!=null && !flow.cloudAllowed && steps.any {it.engine.caps.network==EngineNetwork.CLOUD})throw RouteRefused(RouteRefused.CLOUD_OFF)
            val first=steps.first()
            var cleanupWarning:String?=null
            val cleanup=when(val polish=override.polish) {
                PolishChoice.Off->null
                PolishChoice.AsNow->runCatching {CleanupRouting.capture(c,cloudAllowed=flow.cloudAllowed)}.also {r->
                    cleanupWarning=r.exceptionOrNull()?.let {PolishNotices.SETUP_NEEDED}
                        ?: if(r.getOrNull()==null && CleanupRouting.refusedForPrivacy(c,false,flow.cloudAllowed))CleanupRouting.privacyNotice() else null
                }.getOrNull()
                is PolishChoice.Step->if(PhoneOnly.isOn(c) && polish.target!=PHONE_TARGET){cleanupWarning=CleanupRouting.privacyNotice();null} else CleanupRouting.captureChoice(c,polish.target,polish.model,override.consentAt,flow.cloudAllowed)
            }
            return StudioRoute(first.local,first.model,first.name,first.server,first.key,
                if(pairLanguage!=null)setOf(pairLanguage) else TranscriptionLanguages.saved(prefs),Dictionary.load(prefs),
                cleanupWarning=cleanupWarning,automaticCleanup=cleanup,
                steps=steps,run=flowRun,cloudAllowed=flow.cloudAllowed,onEmpty=flow.onEmpty,fingerprint=FlowFingerprint.of(flow,steps,FlowFingerprint.salt(prefs)),pairLanguage=pairLanguage)
        }
        /** The step id is fixed so a retry captures the same fingerprint. The phone needs no consent; any other connection outside the flow does. */
        private fun onceStep(c:Context,saved:SpeechFlow,choice:SpeechChoice,consentAt:Long?):FlowStep {
            val language=choice.language?.ifBlank {null} ?: "auto"
            if(choice.target==PHONE_TARGET)return FlowStep(PHONE_TARGET,addedAt=0,id="once-phone",model=choice.model.trim(),language=language)
            val inFlow=saved.steps.firstOrNull {it.target==choice.target && !it.held}
            val addedAt=inFlow?.addedAt?.takeIf {it>0} ?: consentAt?.takeIf {it>0} ?: throw RouteRefused(RouteRefused.NEEDS_CONSENT)
            return FlowStep(choice.target,addedAt=addedAt,id="once-${choice.target}",model=choice.model.trim(),language=language)
        }
        /**
         * Today's route when [language] is null. A non-null [language] (one language of the pair) captures the route for that language: the
         * route's languages are just that one, phone steps with no model of their own use the pick rule, and [pairLanguage] records it.
         * [run] lets the end of a recording capture again without writing a second set of setup rows.
         */
        fun capture(c:Context,language:String?=null,run:FlowRun?=null):StudioRoute {
            val prefs=c.appPrefs()
            val flow=SpeechFlows.effective(c,language)
            val flowRun=run ?: FlowRun(prefs.getLong("history_epoch",0))
            val steps=SpeechFlows.resolve(c,flow,flowRun,language)
            if(run==null)flowRun.startedOn=steps.firstOrNull()?.takeIf {it.step.target==PAIRED_SERVER_ID}
            val first=steps.first()
            val cleanup=runCatching {CleanupRouting.capture(c,cloudAllowed=flow.cloudAllowed)}
            val refused=cleanup.isSuccess && cleanup.getOrNull()==null && CleanupRouting.refusedForPrivacy(c,false,flow.cloudAllowed)
            return StudioRoute(first.local,first.model,first.name,first.server,first.key,
                if(language!=null)setOf(language) else TranscriptionLanguages.saved(prefs),Dictionary.load(prefs),
                cleanupWarning=cleanup.exceptionOrNull()?.let {PolishNotices.SETUP_NEEDED} ?: if(refused)CleanupRouting.privacyNotice() else null,automaticCleanup=cleanup.getOrNull(),
                steps=steps,run=flowRun,cloudAllowed=flow.cloudAllowed,onEmpty=flow.onEmpty,fingerprint=FlowFingerprint.of(flow,steps,FlowFingerprint.salt(prefs)),pairLanguage=language)
        }
    }
}
data class StudioText(val original:String,val text:String=original,val language:String?=null,val warning:String?=null,
    val recognitionMs:Long?=null,val textProcessingMs:Long?=null,val cleanupOutcome:String="none",val cleanupModel:String?=null,
    /** The polishing style that really ran, when it is not Light cleanup. Null means Light or no polishing. */
    val cleanupStyle:String?=null,
    /** A Custom style was rejected: the message points at where to edit it. */
    val editStyleHint:Boolean=false,
    /** The text as it read before snippets were expanded (ADR-010 BW-006). Null when no snippet was used. Held in the session only: Studio's "Show as spoken" and the automatic title use it. */
    val spoken:String?=null,
    /** The recognised words after the dictionary's sounds-like spellings were replaced and before polishing. Null when nothing was replaced. A saved part keeps only that it was so. */
    val heard:String?=null,
    /** How many snippets were expanded into [text]. */
    val snippetsUsed:Int=0,
    /** The polishing step that polished the most sections, and how each step went (ADR-004). Held in the session; the entry drops them for a private take. */
    val cleanupProvider:String?=null,val polishSteps:List<PolishStepRow> = emptyList(),
    /** Which step of the polishing flow polished the text (an index into the route's steps), so the automatic title goes to that step. Session only. */
    val polishProducer:Int?=null,
    /** Word and segment times of this part, chunk relative milliseconds, when a meeting asked for them and the step gave them (ADR-011 M3). Saved with the part. */
    val words:List<TimedWord>?=null,val segments:List<TimedSegment>?=null,
    /** How This phone's recognizer started for this part (onphone-speed S1a). Session only: never written to the part file or the entry. */
    val engine:EngineFacts?=null,
    /** The [FlowStep.id] of the polishing step whose model was refused, in memory only. */
    val polishRefusedStepId:String?=null) {
    /** This recognition with the dictionary's result as its shown text. */
    fun corrected(fixed:String)=copy(text=fixed,heard=fixed.takeIf {it!=original})
    /** [warning] as the Studio message shows it. The saved warning stays the plain notice. */
    fun noticeLine()=warning.orEmpty()+(if(editStyleHint)" · "+EDIT_STYLE_HINT else "")
    companion object {const val EDIT_STYLE_HINT="Edit your style in Settings › Polishing"}
}
/** A provider answered with a failure. Keeps the engine's own [FailureKind] and [Delivery] for the surface that offers recovery. */
class SpeechFailed(val kind:FailureKind,val delivery:Delivery,note:String,
    /** Why This phone's model did not load, when that is why the step failed. The screen renders it; [note] is never shown. */
    val loadFailure:ModelLoadFailure?=null,
    /** The service refused the step's model (the strict rule of [ModelRefusal]) and the id of the step that failed. Memory only: nothing about a refusal is stored. */
    val modelHint:Boolean=false,val stepId:String?=null):IllegalStateException(note)
class NoSpeechRecognized:IllegalStateException("No speech was recognized. Try speaking a little closer to the microphone.")
fun interface StudioSpeechProcessor {suspend fun transcribe(audio:CapturedAudio,route:StudioRoute):StudioText}

class RoutedSpeech(private val c:Context,private val executor:FlowExecutor=FlowExecutor(sink=UsageSinks.sink(c),prices=UsageSinks.prices(c))):StudioSpeechProcessor {
    private fun legacyStep(route:StudioRoute):RouteStep {
        val engine:SpeechEngine=if(route.local)PhoneEngine(c,route.model) else OpenAiTranscriptionEngine(route.server,route.key)
        return RouteStep(FlowStep(if(route.local)PHONE_TARGET else "route",addedAt=0),route.provider,route.model,engine)
    }
    private suspend fun speak(audio:CapturedAudio,route:StudioRoute):Triple<String,String?,EngineFacts?> {
        // A route captured again at the end of a recording must not take the next step for a server forgotten meanwhile. Said once: the next tap goes on.
        route.run?.takeIf {it.sticky==0 && it.startedOn?.forgotten==true}?.let {it.startedOn=null;throw UserFacing(Problems.SERVER_FORGOTTEN)}
        val steps=route.steps.ifEmpty {listOf(legacyStep(route))}
        val request=SpeechRequest(audio.pcm,route.languages,route.vocabulary,recognizer=audio.recognizer,flipped=route.flipped)
        return when(val outcome=executor.execute(route,steps,route.run ?: FlowRun(),request,audio.chunkIndex+1)) {
            is SpeechOutcome.Text->Triple(outcome.text,outcome.language,outcome.engine)
            // A sentence of the app's own, which the screen shows as it is. The audio stays for a retry, which the person starts.
            is SpeechOutcome.Failed->if(outcome.serverForgotten)throw UserFacing(Problems.SERVER_FORGOTTEN) else if(outcome.kind==FailureKind.EMPTY)throw NoSpeechRecognized() else throw SpeechFailed(outcome.kind,outcome.delivery,outcome.note,outcome.loadFailure,outcome.modelHint,outcome.stepId)
        }
    }
    override suspend fun transcribe(audio:CapturedAudio,route:StudioRoute):StudioText {
        val started=System.nanoTime()
        val raw=speak(audio,route)
        val text=raw.first.trim();if(text.isEmpty())throw NoSpeechRecognized()
        val recognitionMs=((System.nanoTime()-started)/1_000_000).coerceAtLeast(0)
        return StudioText(text,language=raw.second,warning=route.cleanupWarning,recognitionMs=recognitionMs,engine=raw.third)
    }
}
