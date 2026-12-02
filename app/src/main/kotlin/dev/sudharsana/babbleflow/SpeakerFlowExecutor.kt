package dev.sudharsana.babbleflow

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * What the executor needs to know about one meeting's rules. Every rule is a function read at the moment of the call, never a copy taken when the
 * pass started, because a pass can run for hours and a switch made meanwhile must hold for the next step:
 * [cloudAllowed] is the speech flow's "Phone and my server only" switch inverted ([SpeechFlow.cloudAllowed]), [phoneOnly] is "On this phone only",
 * [packReady] is the speaker pack, and [stillActive] re-reads the stored step and its connection (held, off, deleted or moved means false).
 */
internal class SpeakerRoute(
    val cloudAllowed: () -> Boolean,
    val packReady: () -> Boolean,
    val phoneOnly: () -> Boolean = { PhoneOnly.isOn() },
    val stillActive: (SpeakerRouteStep) -> Boolean,
)

/** One line of "How speakers were found". Holds a step name, a model and a reason code: never a key, an address, a provider body or text. */
internal data class SpeakerStepRow(val step: String, val model: String, val outcome: String, val failure: String?, val ms: Long, val maybePaid: Boolean) {
    companion object {
        const val OK = "ok"
        const val SKIPPED = "skipped"
        const val FAILED = "failed"
    }
}

/** The answer and what led to it. [producer] is the step that answered, or null when none did. */
internal class SpeakerFlowResult(val outcome: SpeakerOutcome, val trace: List<SpeakerStepRow>, val producer: SpeakerRouteStep?) {
    /** True when a step that failed may already have received the meeting (and so may have been charged): the screen says so and never resends on its own. */
    val maybeCharged get() = trace.any { it.maybePaid }
}

/**
 * Walks the speaker flow for one meeting. The switching rules are ADR-002 section 3, as [FlowExecutor] applies them to a dictation:
 * every failure moves to the next step except empty and cancelled; a step is never asked twice, except one short Retry After wait on the last
 * eligible step; a failure that may have been billed taints whatever failure is reported last, and is never retried here. Filters run before any
 * request, so a step they reject never sees the audio. Nothing is kept between meetings.
 */
internal class SpeakerFlowExecutor(private val wait: suspend (Long) -> Unit = { delay(it) }, private val clock: () -> Long = System::nanoTime) {
    /**
     * [onBilledSend] runs right before a cloud step is handed the meeting, outside the step's own error handling: when it throws (the record of "may
     * have been charged" could not be written) nothing is sent and the pass fails, as in [FlowExecutor].
     */
    suspend fun execute(route: SpeakerRoute, steps: List<SpeakerRouteStep>, audio: MeetingAudio, speakers: Int?, onBilledSend: () -> Unit = {}): SpeakerFlowResult {
        val seconds = ((audio.totalMs + 999) / 1000).toInt()
        val skips = mutableListOf<String?>()
        val trace = mutableListOf<SpeakerStepRow>()
        var best: SpeakerOutcome.Failed? = null
        var bestName = ""
        var failedSteps = 0
        var anyMaybeProcessed = false
        for ((index, step) in steps.withIndex()) {
            // Read the rules now, not before the walk began: an earlier step may have taken hours.
            val skip = skipReason(step, route, seconds)
            skips += skip
            if (skip != null) {
                trace += SpeakerStepRow(step.name, step.model, SpeakerStepRow.SKIPPED, skip, 0, false)
                continue
            }
            val later = (index + 1 until steps.size).any { skipReason(steps[it], route, seconds) == null }
            var outcome = attempt(step, audio, speakers, trace, onBilledSend)
            if (outcome is SpeakerOutcome.Failed && outcome.kind == FailureKind.RATE_LIMITED && !later &&
                outcome.delivery != Delivery.MAYBE_PROCESSED && outcome.retryAfterMs != null && outcome.retryAfterMs <= SHORT_WAIT_MS
            ) {
                wait(outcome.retryAfterMs) // the only time one step is asked twice for the same meeting
                // The wait is time too: the rules are read again before the meeting is sent a second time.
                if (skipReason(step, route, seconds) == null) outcome = attempt(step, audio, speakers, trace, onBilledSend)
            }
            // Before any early return: a step that may have been billed must taint whatever failure is reported last.
            if (outcome is SpeakerOutcome.Failed && outcome.delivery == Delivery.MAYBE_PROCESSED) anyMaybeProcessed = true
            when (outcome) {
                is SpeakerOutcome.Words, is SpeakerOutcome.Turns -> return SpeakerFlowResult(outcome, trace, step)
                is SpeakerOutcome.Failed -> when (outcome.kind) {
                    FailureKind.CANCELLED, FailureKind.EMPTY ->
                        return SpeakerFlowResult(outcome.copy(delivery = if (anyMaybeProcessed) Delivery.MAYBE_PROCESSED else outcome.delivery), trace, null)
                    else -> {
                        failedSteps++
                        if (best == null || rank(outcome.kind) > rank(best.kind)) {
                            best = outcome
                            bestName = step.name
                        }
                    }
                }
            }
        }
        if (best != null) {
            val delivery = if (anyMaybeProcessed) Delivery.MAYBE_PROCESSED else best.delivery
            val failed = if (failedSteps > 1) best.copy(note = "$bestName: ${best.note}", delivery = delivery) else best.copy(delivery = delivery)
            return SpeakerFlowResult(failed, trace, null)
        }
        return SpeakerFlowResult(SpeakerOutcome.Failed(FailureKind.BAD_REQUEST, Delivery.NOT_SENT, noStepNote(skips)), trace, null)
    }

    /** One engine call, timed and traced. An engine that throws is a failed step, never a reason to skip the steps behind it. */
    private suspend fun attempt(step: SpeakerRouteStep, audio: MeetingAudio, speakers: Int?, trace: MutableList<SpeakerStepRow>, onBilledSend: () -> Unit): SpeakerOutcome {
        val started = clock()
        if (step.engine.caps.network == EngineNetwork.CLOUD) onBilledSend()
        val outcome = try {
            step.engine.label(audio, speakers, StepDeadline.SINGLE_STEP)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The meeting may have reached a network step before the throw, so it is treated as maybe processed there.
            SpeakerOutcome.Failed(
                FailureKind.SERVER_ERROR, if (step.engine.caps.network == EngineNetwork.NONE) Delivery.NOT_SENT else Delivery.MAYBE_PROCESSED,
                "This step stopped unexpectedly.",
            )
        }
        val ms = ((clock() - started) / 1_000_000).coerceAtLeast(0)
        trace += when (outcome) {
            is SpeakerOutcome.Failed -> SpeakerStepRow(step.name, step.model, SpeakerStepRow.FAILED, outcome.kind.name, ms, outcome.delivery == Delivery.MAYBE_PROCESSED)
            else -> SpeakerStepRow(step.name, step.model, SpeakerStepRow.OK, null, ms, false)
        }
        return outcome
    }

    /** Filters that need no network. A step they reject is recorded as skipped and never sees the audio. */
    /** The steps that can run now for a meeting of [seconds]: what the line under the chips names and what the pass's flow key holds. */
    internal fun runnable(steps: List<SpeakerRouteStep>, route: SpeakerRoute, seconds: Int): List<SpeakerRouteStep> = steps.filter { skipReason(it, route, seconds) == null }

    internal fun skipReason(step: SpeakerRouteStep, route: SpeakerRoute, seconds: Int): String? {
        val caps = step.engine.caps
        return when {
            !step.step.active -> "disabled"
            !route.stillActive(step) -> "changed"
            // On this phone only, read live: nothing that is not this phone gets the meeting.
            route.phoneOnly() && caps.network != EngineNetwork.NONE -> "phone_only"
            // Phone and my server only: a cloud step never gets the meeting. A network step at a private address (my server) may.
            !route.cloudAllowed() && caps.network == EngineNetwork.CLOUD -> "cloud_off"
            step.step.isPhone && !route.packReady() -> "no_pack"
            caps.maxSeconds != null && seconds > caps.maxSeconds -> "too_long"
            else -> null
        }
    }

    /** Higher wins. A provider that answered and needs the user to act says more than one that never answered. */
    private fun rank(kind: FailureKind) = when (kind) {
        FailureKind.KEY_REJECTED -> 8
        FailureKind.BAD_REQUEST -> 7
        FailureKind.QUOTA_EXHAUSTED -> 6
        FailureKind.TOO_LONG -> 5
        FailureKind.RATE_LIMITED -> 4
        FailureKind.SERVER_ERROR -> 3
        FailureKind.DEADLINE_OR_BAD_RESPONSE -> 2
        else -> 1
    }

    private fun noStepNote(skips: List<String?>) = when {
        skips.any { it == "no_pack" } -> "The speaker pack is not on this phone. Download it in Models on this phone to find who spoke."
        skips.any { it == "phone_only" } -> "On this phone only is on, and no speaker step runs on this phone."
        skips.any { it == "cloud_off" } -> "Phone and my server only is on, and no speaker step stays on this phone or your server."
        skips.any { it == "too_long" } -> "This meeting is longer than any speaker step can take."
        else -> "No speaker step can take this meeting."
    }

    companion object {
        const val SHORT_WAIT_MS = 1_500L
    }
}
