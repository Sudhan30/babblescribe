package dev.sudharsana.babbleflow

import android.content.Context
import java.io.File

/**
 * Finds who spoke when on this phone (ADR-011 section 3, path B, step 1), with the downloaded speaker pack, in the `:speaker` process
 * ([SpeakerClient]). Audio never leaves the phone, so the step is allowed under "Phone and my server only". It answers [SpeakerOutcome.Turns]: the
 * words come from the speech flow. The app side clock ([SpeakerClient.defaultDeadlineMs]) ends a pass that hangs, so [StepDeadline] is not used.
 *
 * Not wired to a flow yet (M5 does that).
 */
internal class PhoneSpeakerEngine(private val packDir: () -> File, private val client: SpeakerRunner) : SpeakerEngine {
    override val caps = SpeakerCaps(network = EngineNetwork.NONE, maxSeconds = (SpeakerProtocol.MAX_TOTAL_MS / 1000).toInt(), maxBytes = null, allInOne = false)

    override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome {
        if (audio.totalMs < MIN_MS) return failed(SpeakerFailure.NO_AUDIO)
        if (audio.totalMs > SpeakerProtocol.MAX_TOTAL_MS) return SpeakerOutcome.Failed(FailureKind.TOO_LONG, Delivery.NOT_SENT, "This meeting is too long to find speakers on this phone.")
        val count = speakers?.takeIf { it in 1..SpeakerSegments.MAX_SPEAKERS }
        return when (val r = client.run(SpeakerProtocol.Request(packDir(), audio.totalMs, count), audio.feed)) {
            is SpeakerRunOutcome.Done -> if (r.turns.isEmpty()) failed(SpeakerFailure.NO_AUDIO) else SpeakerOutcome.Turns(r.turns, r.speakers)
            is SpeakerRunOutcome.Failed -> failed(r.reason)
        }
    }

    private fun failed(reason: SpeakerFailure) = SpeakerOutcome.Failed(kindOf(reason), Delivery.NOT_SENT, reason.text)

    companion object {
        const val MIN_MS = 1_000L

        fun create(context: Context): PhoneSpeakerEngine =
            PhoneSpeakerEngine({ SpeakerPack.dir(context.applicationContext) }, SpeakerClient(ServiceSpeakerConnector(context)))

        /** How a flow should treat each failure: a missing pack or a bad request is not retried; the rest move on to the next step. */
        fun kindOf(reason: SpeakerFailure): FailureKind = when (reason) {
            SpeakerFailure.MISSING_PACK -> FailureKind.BAD_REQUEST
            SpeakerFailure.NO_AUDIO -> FailureKind.EMPTY
            SpeakerFailure.CANCELLED -> FailureKind.CANCELLED
            SpeakerFailure.TIMEOUT, SpeakerFailure.BAD_ANSWER -> FailureKind.DEADLINE_OR_BAD_RESPONSE
            SpeakerFailure.CRASHED, SpeakerFailure.PROCESS_ERROR, SpeakerFailure.REFUSED -> FailureKind.SERVER_ERROR
        }
    }
}
