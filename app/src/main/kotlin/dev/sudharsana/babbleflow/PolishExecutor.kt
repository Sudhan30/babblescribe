package dev.sudharsana.babbleflow

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/** One polishing step as the executor sees it. [cloud] is true for a connection that is not on the user's own network. */
internal class PolishStepInfo(val name: String, val model: String, val cloud: Boolean, val paired: Boolean, val id: String = "")

/** One line of a note's polishing trace: which step was asked and how it went. Holds no key, address, provider body or text. */
data class PolishStepRow(
    val profile: String, val model: String, val outcome: String, val failure: String?, val sections: Int,
    /** The connection's id, for matching a row to a connection when two share a name. Never shown. Blank on a row from an older build. */
    val connection: String = "",
) {
    fun json() = JSONObject().put("profile", profile).put("model", model).put("outcome", outcome).put("sections", sections)
        .apply { failure?.let { put("failure", it) }; if (connection.isNotEmpty()) put("connection", connection) }

    /** Cut to the contract, so a long name from an old or foreign backup cannot make the whole backup unreadable. Control and direction override characters are removed. */
    fun clamped() = copy(profile = clean(profile), model = clean(model), outcome = outcome.takeIf { it in OUTCOMES } ?: FAILED,
        failure = failure?.take(MAX_TEXT), sections = sections.coerceIn(0, MAX_SECTIONS), connection = clean(connection).take(MAX_ID))

    /** True when the row is already within the contract; [failure] must be a failure kind or a skip reason this build writes. */
    fun valid() = profile == clean(profile) && model == clean(model) && outcome in OUTCOMES && (failure == null || failure in FAILURES) &&
        sections in 0..MAX_SECTIONS && connection == clean(connection).take(MAX_ID)

    companion object {
        const val OK = "ok"
        const val FAILED = "failed"
        const val SKIPPED = "skipped"
        private val OUTCOMES = setOf(OK, FAILED, SKIPPED)
        const val MAX_ROWS = 16
        const val MAX_TEXT = 200
        const val MAX_SECTIONS = 100_000
        const val MAX_ID = 64
        /** Every value a row's failure can hold: a [FailureKind] name, or why a step was skipped. */
        val FAILURES: Set<String> = FailureKind.values().map { it.name }.toSet() + setOf("cloud_off", "skipped_for_run", "cooling")

        /** [text] cut to [MAX_TEXT] with control characters and the bidirectional controls removed, so a name from a backup cannot reorder or hide what is shown. */
        fun clean(text: String): String = text.filterNot {
            Character.isISOControl(it) || it in '\u200E'..'\u200F' || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' || it == '\u061C' || it == '\u2028' || it == '\u2029'
        }.take(MAX_TEXT)

        fun fromJson(j: JSONObject) = PolishStepRow(
            j.getString("profile"), j.optString("model"), j.getString("outcome"),
            j.optString("failure").takeIf { !j.isNull("failure") && it.isNotEmpty() }, j.optInt("sections"), j.optString("connection"),
        ).clamped().takeIf { it.failure == null || it.failure in FAILURES }

        fun listToJson(rows: List<PolishStepRow>) = JSONArray().apply { rows.take(MAX_ROWS).forEach { put(it.json()) } }
        /** A row whose failure is not a known word is dropped. */
        fun listFromJson(a: JSONArray) = (0 until minOf(a.length(), MAX_ROWS)).mapNotNull { fromJson(a.getJSONObject(it)) }
    }
}

internal sealed interface PolishOutcome<out T> {
    class Ok<T>(val value: T, val step: Int) : PolishOutcome<T>

    /** [error] is the most telling failure, or null when no step was eligible and nothing was sent. [step] is the step it came from. */
    class Failed(
        val error: Throwable?, val step: Int, val failedSteps: Int,
        /** The earliest step that failed for this section and its error: the one a user-facing notice names. -1 and null when none failed. */
        val firstStep: Int = -1, val firstError: Throwable? = null,
        /** The steps that were asked and failed. */
        val tried: Set<Int> = emptySet(),
    ) : PolishOutcome<Nothing>

    /** A large part must be asked again in sections, from [step] on. [before] holds the steps that failed for it before that one. */
    class Split(val step: Int, val before: Failed) : PolishOutcome<Nothing>
}

/**
 * Walks the polishing flow for one run (ADR-004 section 3). Each section asks the steps in order, starting at the one that last worked.
 * A guard rejection moves on and leaves the step's health alone. A rejected key, a used up allowance or a step that is not set up is
 * skipped for the rest of the run, a rate limit cools the step, and offline or server trouble skips it after two in a row (one for a
 * step on the user's own network when it is offline). A step that is cloud while [cloudOff] is set is never asked.
 *
 * Requests never exceed sections times eligible steps, plus one short rate limit wait and one wait for a Themes run. A large part adds at most one
 * request per step that can take one, before its sections are asked (ADR-004 amendment of 2026-12-21).
 * Nothing here reads the network, so a test drives it with fakes.
 */
internal class PolishExecutor(
    private val steps: List<PolishStepInfo>,
    /** A private take, or "Phone and my server only": cloud steps are never asked. */
    private val cloudOff: Boolean,
    private val wait: suspend (Long) -> Unit = { delay(it) },
    private val now: () -> Long = System::currentTimeMillis,
    /** Runs immediately before every request, including after a wait. It throws to end the run (the flow changed, the take was cancelled). */
    private val beforeRequest: suspend () -> Unit = {},
) {
    private class State {
        var dead = false
        var coolUntil = 0L
        var streak = 0
        var ok = 0
        var failed = 0
        var skipped = 0
        var lastFailure: String? = null
    }

    private val state = steps.map { State() }

    /** Index of the step that last worked. Later sections start there. */
    @Volatile var sticky = 0
        private set

    /** Calls made, including the short waits. */
    var requests = 0
        private set

    private fun skipReason(index: Int): String? {
        val step = steps[index]
        val s = state[index]
        return when {
            cloudOff && step.cloud -> "cloud_off"
            s.dead -> "skipped_for_run"
            s.coolUntil > now() -> "cooling"
            else -> null
        }
    }

    /** True when no step can be asked any more this run, so the remaining sections fail at once with no request. */
    fun exhausted() = (sticky until steps.size).none { skipReason(it) == null }

    /** The step the next request would go to, or null when none can be asked. */
    fun next(without: Set<Int> = emptySet()): Int? = (sticky until steps.size).firstOrNull { it !in without && skipReason(it) == null }

    /**
     * [weight] is how many sections this request covers. Only steps [allowed] are asked. A failure [splits] accepts ends the walk at once with
     * [PolishOutcome.Split] and leaves the step's health alone: the same step is then asked for the sections.
     */
    suspend fun <T> run(
        weight: Int = 1, allowed: (Int) -> Boolean = { true }, splits: (Int, Throwable) -> Boolean = { _, _ -> false }, call: suspend (Int) -> T,
    ): PolishOutcome<T> {
        var best: Throwable? = null
        var bestRank = -1
        var bestStep = -1
        var failedSteps = 0
        var firstStep = -1
        var firstError: Throwable? = null
        val tried = mutableSetOf<Int>()
        for (index in sticky until steps.size) {
            if (!allowed(index)) continue
            if (skipReason(index) != null) {
                state[index].skipped++
                continue
            }
            val later = (index + 1 until steps.size).any { skipReason(it) == null }
            var result = attempt(index, weight, splits, call)
            if (result is Attempt.Err) {
                val failure = TextFailure.of(result.error)
                if (failure.kind == FailureKind.RATE_LIMITED && !later && failure.retryAfterMs != null && failure.retryAfterMs <= SHORT_WAIT_MS) {
                    // The only time one step is asked twice for the same section, and only when it is the last one left.
                    wait(failure.retryAfterMs)
                    result = attempt(index, weight, splits, call)
                }
            }
            when (result) {
                is Attempt.Done<*> -> {
                    sticky = index
                    @Suppress("UNCHECKED_CAST")
                    return PolishOutcome.Ok(result.value as T, index)
                }
                is Attempt.Err -> {
                    if (splits(index, result.error)) return PolishOutcome.Split(index, PolishOutcome.Failed(best, bestStep, failedSteps, firstStep, firstError, tried))
                    tried += index
                    failedSteps++
                    if (firstError == null) { firstStep = index; firstError = result.error }
                    val rank = rank(TextFailure.of(result.error).kind)
                    if (best == null || rank > bestRank) {
                        best = result.error
                        bestRank = rank
                        bestStep = index
                    }
                }
            }
        }
        return PolishOutcome.Failed(best, bestStep, failedSteps, firstStep, firstError, tried)
    }

    private sealed interface Attempt {
        class Done<T>(val value: T) : Attempt
        class Err(val error: Throwable) : Attempt
    }

    private suspend fun <T> attempt(index: Int, weight: Int, splits: (Int, Throwable) -> Boolean, call: suspend (Int) -> T): Attempt {
        var result = one(index, call)
        // A Themes run holds the paired server's one GPU gate. A busy answer then means "wait", not "move on" (ADR-003).
        if (result is Attempt.Err && steps[index].paired && LabelGate.holding() && TextFailure.of(result.error).kind == FailureKind.RATE_LIMITED) {
            if (waitForThemes()) result = one(index, call)
        }
        when (result) {
            is Attempt.Done<*> -> state[index].apply { ok += weight; streak = 0 }
            is Attempt.Err -> if (!splits(index, result.error)) record(index, result.error)
        }
        return result
    }

    private suspend fun <T> one(index: Int, call: suspend (Int) -> T): Attempt {
        beforeRequest()
        requests++
        return try {
            Attempt.Done(call(index))
        } catch (e: TimeoutCancellationException) {
            // The step's own deadline is a step failure. An outer timeout (or a cancelled take) cancelled this coroutine: rethrow it.
            currentCoroutineContext().ensureActive()
            Attempt.Err(e)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Attempt.Err(e)
        }
    }

    /** Asks the server's health instead of sending the text again and again, as the speech flow does. */
    /** True when the server said it is free, or could not say and a fixed wait has passed. */
    private suspend fun waitForThemes(): Boolean {
        val probe = LabelGate.probe
        val startedAt = LabelGate.clock()
        val limit = minOf(LabelGate.remainingMs() + FlowExecutor.LABEL_MARGIN_MS, FlowExecutor.LABEL_WAIT_MAX_MS)
        var free = false
        var unknown = false
        while (probe != null && !free && LabelGate.clock() - startedAt < limit) {
            wait(FlowExecutor.LABEL_POLL_MS)
            when (probe()) {
                true -> free = true
                null -> unknown = true
                false -> {}
            }
            if (unknown && !free && LabelGate.clock() - startedAt >= FlowExecutor.LABEL_FALLBACK_MS) free = true
        }
        return free
    }

    private fun record(index: Int, error: Throwable) {
        val s = state[index]
        val failure = TextFailure.of(error)
        s.failed++
        s.lastFailure = failure.kind.name
        when {
            neverWorksAgain(index, error) -> s.dead = true
            failure.kind == FailureKind.REJECTED || failure.kind == FailureKind.TOO_LONG -> {} // the step's health is unchanged
            failure.kind == FailureKind.KEY_REJECTED || failure.kind == FailureKind.QUOTA_EXHAUSTED -> s.dead = true
            failure.kind == FailureKind.RATE_LIMITED -> s.coolUntil = now() + (failure.retryAfterMs ?: DEFAULT_COOL_MS)
            failure.kind == FailureKind.OFFLINE -> {
                s.streak++
                if (s.streak >= (if (steps[index].cloud) 2 else 1)) s.dead = true
            }
            else -> {
                s.streak++
                if (s.streak >= 2) s.dead = true
            }
        }
    }

    /**
     * A step that is not set up, a style it cannot follow, a prompt it refuses or a model the service refused (the strict rule of [ModelRefusal],
     * ADR-0017 section 4) fails the same way on every section. Nothing else sets a refused model: a context length error never does.
     */
    private fun neverWorksAgain(index: Int, e: Throwable): Boolean = when {
        e is CleanupFailure && (e.kind == TextFailure.UNCONFIGURED || e.kind == AndroidDictationCleaner.CUSTOM_UNSUPPORTED) -> true
        e is CleanupHttpException && e.code == 503 && e.outcome == TextFailure.UNCONFIGURED -> true
        e is CleanupHttpException && e.modelRefused -> true
        e is CleanupHttpException && e.code == 422 && e.kind == "prompt" -> true
        e is CleanupHttpException && e.code == 422 && e.kind == "overflow" && state[index].ok == 0 -> true
        else -> false
    }

    /** Higher wins. A provider that answered and needs the user to act says more than one that never answered. */
    private fun rank(kind: FailureKind) = when (kind) {
        FailureKind.KEY_REJECTED -> 8
        FailureKind.BAD_REQUEST -> 7
        FailureKind.QUOTA_EXHAUSTED -> 6
        FailureKind.TOO_LONG -> 5
        FailureKind.RATE_LIMITED -> 4
        FailureKind.SERVER_ERROR -> 3
        FailureKind.REJECTED -> 3
        FailureKind.DEADLINE_OR_BAD_RESPONSE -> 2
        else -> 1
    }

    /** The trace of this run: one row per step that was asked or skipped. A step that was never reached has no row. */
    fun rows(): List<PolishStepRow> = steps.indices.mapNotNull { i ->
        val s = state[i]
        val step = steps[i]
        when {
            s.ok > 0 -> PolishStepRow(step.name, step.model, PolishStepRow.OK, null, s.ok, step.id)
            s.failed > 0 -> PolishStepRow(step.name, step.model, PolishStepRow.FAILED, s.lastFailure, 0, step.id)
            cloudOff && step.cloud -> PolishStepRow(step.name, step.model, PolishStepRow.SKIPPED, "cloud_off", 0, step.id)
            s.skipped > 0 -> PolishStepRow(step.name, step.model, PolishStepRow.SKIPPED, if (s.dead) "skipped_for_run" else "cooling", 0, step.id)
            else -> null
        }
    }

    /** The step that polished the most sections, or null when none did. */
    fun producer(): Int? = steps.indices.filter { state[it].ok > 0 }.maxByOrNull { state[it].ok }

    fun okCount(index: Int) = state[index].ok

    companion object {
        const val SHORT_WAIT_MS = 1_500L
        const val DEFAULT_COOL_MS = 60_000L
    }
}
