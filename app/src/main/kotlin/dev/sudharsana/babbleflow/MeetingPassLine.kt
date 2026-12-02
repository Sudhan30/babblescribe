package dev.sudharsana.babbleflow

import android.content.Context

/** One speaker step as the line under the chips names it. [host] is the connection's host name, [costMicros] the price table estimate or null. */
internal class LineStep(val phone: Boolean, val provider: String, val host: String, val costMicros: Long?, val terms: Boolean = !phone)

internal enum class SpeechWhere { PHONE, SERVER, CLOUD }

/** The first eligible speech step, as the line names it. */
/** [later] are the speech steps behind it that a part may reach if it fails (D4: every place the audio can go is named). */
internal class LineSpeech(val where: SpeechWhere, val provider: String, val host: String, val costMicros: Long?, val later: List<LineStep> = emptyList())

/**
 * The one block of text under the chips of the End sheet (ADR-011 section 3, "The line under the chips", D4). It is built from the effective speaker
 * flow and the speech flow as they are when the sheet opens, always names every place the audio can reach, in order, and keeps "About" on every
 * number. Every sentence is a string resource. Pure apart from reading those resources.
 */
internal object MeetingPassLine {
    fun minutes(audioMs: Long): Int = ((audioMs + 59_999) / 60_000).toInt().coerceAtLeast(1)

    /** "about 25 min", "about 1 h 10 min", "about 2 h": the estimate rounded up to 5 minutes. */
    fun time(c: Context, ms: Long): String {
        val minutes = (((ms + 299_999) / 300_000) * 5).toInt().coerceAtLeast(5)
        val h = minutes / 60; val m = minutes % 60
        return when {
            h == 0 -> c.getString(R.string.meeting_time_about_min, m)
            m == 0 -> c.getString(R.string.meeting_time_about_h, h)
            else -> c.getString(R.string.meeting_time_about_hm, h, m)
        }
    }

    private fun cost(c: Context, micros: Long?): String =
        if (micros == null) "" else " " + c.getString(R.string.meeting_line_about_cost, UsageFormat().usd(micros))

    /** The turn mode request bound: one request per 1.5 s of audio plus 100 (ADR-011 section 3, "Alignment"). */
    fun requestCap(audioMs: Long): Long = audioMs / SpeakerAligner.MIN_MS_PER_CHUNK + SpeakerAligner.CHUNK_SLACK

    /**
     * @param speakers the speaker steps that can run, in order; empty means no step can find speakers
     * @param speech the first eligible speech step, or null when none can run
     * @param plan the mode the pass would choose ([PassModeChoice.choose])
     * @param phoneMs the phone estimate for the speaker step ([MeetingEstimate.phoneMs])
     */
    fun build(c: Context, audioMs: Long, speakers: List<LineStep>, speech: LineSpeech?, plan: PassPlan, phoneMs: Long): String {
        val n = minutes(audioMs)
        val first = speakers.firstOrNull()
        // No speaker step can run, or the first speech step is billed and gives no word times: the plain transcript is all there is.
        if (first == null || (plan == PassPlan.NONE && first.phone)) return c.getString(R.string.meeting_line_none, listOf(speechLine(c, n, speech), laterSentences(c, speech?.later.orEmpty())).filter { it.isNotEmpty() }.joinToString(" "))
        // No speech step can run at all: say so, never "stays on this phone".
        if (first.phone && speech == null) return c.getString(R.string.meeting_line_none, speechLine(c, n, null))
        val t = c.getString(R.string.meeting_time_plus_words, time(c, phoneMs))
        val head = when {
            !first.phone -> c.getString(R.string.meeting_line_cloud_speaker, n, first.provider, first.host, cost(c, first.costMicros))
            plan == PassPlan.TURNS && speech?.where == SpeechWhere.PHONE ->
                c.getString(R.string.meeting_line_turn_phone, requestCap(audioMs), t)
            plan == PassPlan.TURNS && speech != null ->
                c.getString(R.string.meeting_line_turn_server, requestCap(audioMs), speech.host, t)
            speech == null || speech.where == SpeechWhere.PHONE -> c.getString(R.string.meeting_line_phone_only, t)
            speech.where == SpeechWhere.SERVER -> c.getString(R.string.meeting_line_phone_server_words, t, n, speech.host)
            else -> c.getString(R.string.meeting_line_phone_cloud_words, t, n, speech.provider, speech.host, cost(c, speech.costMicros))
        }
        val later = laterSentences(c, speakers.drop(1) + (speech?.later.orEmpty()))
        return if (later.isEmpty()) head else "$head $later"
    }

    /** One sentence per step a part may reach if the first fails: who it is (a connection with its host), what it gets, and its terms when it is a cloud service. */
    internal fun laterSentences(c: Context, steps: List<LineStep>): String = steps.joinToString(" ") { next ->
        val who = if (next.phone) c.getString(R.string.meeting_step_this_phone) else if (next.host.isNotBlank()) "${next.provider} (${next.host})" else next.provider
        val what = if (next.phone) c.getString(R.string.meeting_line_next_phone_short)
        else c.getString(R.string.meeting_line_next_cloud_short) + (if (next.terms) " " + c.getString(R.string.meeting_line_terms) else "")
        c.getString(R.string.meeting_line_next, who, what)
    }

    private fun speechLine(c: Context, n: Int, speech: LineSpeech?): String = when {
        speech == null -> c.getString(R.string.meeting_line_speech_none)
        speech.where == SpeechWhere.PHONE -> c.getString(R.string.meeting_line_speech_phone)
        speech.where == SpeechWhere.SERVER -> c.getString(R.string.meeting_line_speech_server, speech.host)
        else -> c.getString(R.string.meeting_line_speech_cloud, n, speech.provider, speech.host, cost(c, speech.costMicros))
    }
}

/** What the End sheet needs to know, read from the live flows. */
/** [flow] is the key of the steps the line names ([MeetingPassFlow]); [plainLine] and [plainFlow] are the same for "Get the transcript without speakers". */
internal data class PassPlanView(val line: String, val plan: PassPlan, val packReady: Boolean, val hasSpeakerStep: Boolean, val phoneMs: Long, val flow: String = "", val plainLine: String = "", val plainFlow: String = "") {
    /** The line the End sheet shows: the speaker line when a speaker step can run, else the plain transcript line, which names the same steps the plain button may send to. */
    val shownLine: String get() = if (hasSpeakerStep) line else plainLine
}

/** A speaker step that can run, as the line and the key see it: [key] is [MeetingPassFlow.speakerKey]. */
internal class SpeakerLine(val key: String, val line: LineStep)

/** An eligible speech step with what the line needs to say about it. */
internal class SpeechDetail(val info: SpeechStepInfo, val costMicros: Long?)

internal object MeetingPassPlanner {
    /**
     * The pass plan from plain values: the line, the flow key and the plain transcript line and key. Pure, so every combination is tested without a flow.
     * [speech] is every eligible speech step in flow order, or null when no route could be captured.
     */
    fun planView(c: Context, audioMs: Long, speakers: List<SpeakerLine>, speech: List<SpeechDetail>?, packReady: Boolean, phoneMs: Long): PassPlanView {
        val infos = speech?.map { it.info }.orEmpty()
        val plan = if (speech == null) PassPlan.NONE else PassModeChoice.choose(infos)
        fun lineSpeech(subset: Subset): LineSpeech? {
            val list = speech.orEmpty().filter { PassModeChoice.allows(subset, it.info) }
            val f = list.firstOrNull() ?: return null
            fun where(n: EngineNetwork) = when (n) { EngineNetwork.NONE -> SpeechWhere.PHONE; EngineNetwork.PRIVATE -> SpeechWhere.SERVER; EngineNetwork.CLOUD -> SpeechWhere.CLOUD }
            val w = where(f.info.network)
            return LineSpeech(w, f.info.name, f.info.host, if (w == SpeechWhere.CLOUD) f.costMicros else null,
                later = list.drop(1).map { LineStep(it.info.network == EngineNetwork.NONE, it.info.name, it.info.host, null, terms = it.info.network == EngineNetwork.CLOUD) })
        }
        val subset = if (plan == PassPlan.NONE) Subset.ALL else PassModeChoice.subset(plan)
        return PassPlanView(
            MeetingPassLine.build(c, audioMs, speakers.map { it.line }, lineSpeech(subset), plan, phoneMs), plan, packReady, speakers.isNotEmpty(), phoneMs,
            flow = MeetingPassFlow.forPlan(speakers.map { it.key }, infos, plan),
            plainLine = MeetingPassLine.build(c, audioMs, emptyList(), lineSpeech(Subset.ALL), PassPlan.NONE, 0), plainFlow = MeetingPassFlow.forPlain(infos),
        )
    }

    /** Describes what a pass over [audioMs] of audio would do right now. Never throws: a flow that cannot be read gives the "no speakers" line. */
    fun describe(c: Context, audioMs: Long, language: String? = null, prefs: android.content.SharedPreferences = c.appPrefs()): PassPlanView {
        val route = SpeakerFlows.liveRoute(c)
        val seconds = ((audioMs + 999) / 1000).toInt()
        // The same filter the runner uses for its key, so the line and the pass agree on which speaker steps count.
        val steps = SpeakerFlowExecutor().runnable(runCatching { SpeakerFlows.resolve(c, SpeakerFlows.effective(c)) }.getOrDefault(emptyList()), route, seconds)
        val connections = Connections.all(c)
        val prices = runCatching { UsageSinks.prices(c)() }.getOrNull()
        val speakers = steps.map { s ->
            val connection = connections.firstOrNull { it.id == s.step.target }
            SpeakerLine(MeetingPassFlow.speakerKey(s), LineStep(s.local, s.name, connectionHost(s.address), connection?.let { prices?.estimateAudio(connectionPresetFor(it)?.title, s.model, audioMs)?.micros }))
        }
        val captured = runCatching { RoutedMeetingSpeech.capture(c, language) }.getOrNull()
        val details = captured?.let { speech ->
            speech.steps.zip(speech.eligibleFor(Subset.ALL)).map { (info, f) ->
                SpeechDetail(info, if (info.network == EngineNetwork.CLOUD) prices?.estimateAudio(f.step.usage?.preset, f.step.model, audioMs)?.micros else null)
            }
        }
        return planView(c, audioMs, speakers, details, SpeakerPack.isInstalled(c), MeetingEstimate.phoneMs(audioMs, MeetingEstimate.rtf(prefs)))
    }

    /** The first billed speech step and what it may have charged for this meeting, for the "may already have charged" line. Null when there is none. */
    fun billedStep(c: Context, audioMs: Long, language: String? = null): Pair<String, Long?>? = runCatching {
        val first = RoutedMeetingSpeech.capture(c, language).firstBilled() ?: return null
        first.step.name to runCatching { UsageSinks.prices(c)() }.getOrNull()?.estimateAudio(first.step.usage?.preset, first.step.model, audioMs)?.micros
    }.getOrNull()

    /** The language the recording was made in (the language pair), which the pass captures its speech flow with; the line and the key must be built the same way. */
    fun languageOf(c: Context, noteId: String, store: () -> VoiceRecordingStore = { VoiceRecordingStore.get(c) }): String? =
        runCatching { store().get(noteId).language.takeIf { it.isNotBlank() } }.getOrNull()

}
