package dev.sudharsana.babbleflow

import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/** A flow step resolved for one take: the engine is built with the key captured when the take started. */
class RouteStep(
    val step: FlowStep,
    val name: String,
    val model: String,
    val engine: SpeechEngine,
    /** Legacy single selection fields, filled for the first step so older readers keep working. */
    val server: ServerConfig? = null,
    val key: String = "",
    /** The profile as stored, for the retry fingerprint. Holds no key. */
    val profileJson: String = "",
    /** Who the usage record names for this step. Null for a hand built step, which the record derives from the engine. */
    val usage: UsageIdentity? = null,
) {
    val local get() = step.isPhone
    /**
     * [PairedForgets.mark] from before the step's connection and key were read, so a Forget during that read or during the work is seen, also after
     * the server is paired again. A step built from saved settings gets it from [SpeechFlows.routeStep]; a sample with a typed key reads it here.
     */
    internal var since = PairedForgets.mark()
    /** This step holds the token of a server that has been forgotten since. */
    internal val forgotten get() = step.target == PAIRED_SERVER_ID && PairedForgets.stale(since)
}

/** One merged line of "How this was transcribed". Holds no key, URL, provider body or transcript text. */
data class SpeechStepRow(
    val chunkFrom: Int, val chunkTo: Int, val profile: String, val model: String,
    val outcome: String, val failure: String?, val status: Int?, val ms: Long, val audioMs: Long, val maybePaid: Boolean,
) {
    internal fun sameStep(o: SpeechStepRow) = profile == o.profile && model == o.model && outcome == o.outcome &&
        failure == o.failure && status == o.status && maybePaid == o.maybePaid

    fun json() = JSONObject().put("chunk_from", chunkFrom).put("chunk_to", chunkTo).put("profile", profile).put("model", model)
        .put("outcome", outcome).put("ms", ms).put("audio_ms", audioMs).put("maybe_paid", maybePaid)
        .apply { failure?.let { put("failure", it) }; status?.let { put("status", it) } }

    companion object {
        const val OK = "ok"
        const val SKIPPED = "skipped"
        /** The skip reason of a phone step that has no model ready: the fix is in Models, not in Connections. */
        const val SETUP_PHONE = "setup_phone"
        /** The paired server was busy with a theme run of ours; the step waited for it instead of failing. */
        const val WAITED = "waited"
        const val FAILED = "failed"
        const val MAX_ROWS = 64

        fun fromJson(j: JSONObject) = SpeechStepRow(
            j.getInt("chunk_from"), j.getInt("chunk_to"), j.getString("profile"), j.optString("model"), j.getString("outcome"),
            j.optString("failure").takeIf { !j.isNull("failure") && it.isNotEmpty() },
            if (j.has("status") && !j.isNull("status")) j.getInt("status") else null,
            j.optLong("ms"), j.optLong("audio_ms"), j.optBoolean("maybe_paid"),
        )

        fun listToJson(rows: List<SpeechStepRow>) = JSONArray().apply { rows.forEach { put(it.json()) } }
        fun listFromJson(a: JSONArray) = (0 until a.length()).map { fromJson(a.getJSONObject(it)) }
    }
}

/** Per-take state: the sticky step and the trace. A retry of the same take shares it. */
class FlowRun(
    /** The history epoch when the take began, so a row of a take that Clear history overtook is dropped. */
    val epoch: Long? = null,
) {
    /** Random per take and shared by its retries, so a dictation's usage rows group together. Never derived from a note id. */
    val id: String = java.util.UUID.randomUUID().toString()
    /** Index of the step that last succeeded. Later chunks start there. */
    @Volatile var sticky = 0
        internal set
    /** The last step that answered, or -1. Retry goes back to the first step but keeps this: a Forget of that step still ends the take's work. */
    @Volatile var lastWorked = -1
        internal set
    /** The paired server's step when the take's first route began with it. It outlives a route captured again for the same take. */
    @Volatile internal var startedOn: RouteStep? = null
    private val rows = mutableListOf<SpeechStepRow>()
    private val audio = LinkedHashMap<Triple<String, String, Boolean>, Long>()

    @Synchronized internal fun record(row: SpeechStepRow) {
        val last = rows.lastOrNull()
        if (last != null && last.sameStep(row)) {
            rows[rows.lastIndex] = last.copy(chunkTo = maxOf(last.chunkTo, row.chunkTo), ms = last.ms + row.ms, audioMs = last.audioMs + row.audioMs)
        } else if (rows.size < SpeechStepRow.MAX_ROWS) rows += row
    }

    @Synchronized internal fun credit(step: RouteStep, audioMs: Long) {
        val key = Triple(step.name, step.model, step.local)
        audio[key] = (audio[key] ?: 0L) + audioMs
    }

    // Notice tracking keeps names and reason codes only, and also runs for private takes, which keep no trace.
    private val heard = LinkedHashMap<String, Long>()
    private val trouble = LinkedHashMap<String, FlowNotice.Reason>()

    @Synchronized internal fun observeOk(name: String, audioMs: Long) { heard[name] = (heard[name] ?: 0L) + audioMs }
    @Synchronized internal fun observeTrouble(name: String, reason: FlowNotice.Reason) { trouble.putIfAbsent(name, reason) }
    @Synchronized fun noticeProducer(): String? = heard.maxByOrNull { it.value }?.key
    @Synchronized fun noticeTrouble(): Map<String, FlowNotice.Reason> = LinkedHashMap(trouble)

    @Synchronized fun trace(): List<SpeechStepRow> = rows.toList()

    /** A throwaway run for a route captured again when a recording ends: its setup rows are never kept, the take keeps the first run's. */
    fun discardingSetup(): FlowRun = FlowRun(epoch)

    /** The step that produced the most audio, which becomes the history entry's provider and model. */
    @Synchronized fun producer(): Producer? = audio.maxByOrNull { it.value }?.key?.let { Producer(it.first, it.second, it.third) }

    data class Producer(val name: String, val model: String, val local: Boolean)
}

/**
 * The sticky rule of a shared file (design share-audio-in, Q6): the step that worked keeps the whole file. When it fails, the same step is asked again
 * up to [maxRetries] times, never past [budgetMs] in all, honouring a provider's Retry-After; only then does the flow move on to the next step, and
 * that step keeps the rest of the file. A rejected key or a used up allowance moves on at once, as in dictation. Dictation passes no policy and
 * keeps its own rules.
 */
class StickyPolicy(
    val maxRetries: Int = 3,
    val budgetMs: Long = 120_000,
    /** The wait before retry number `n` (1 based) when the provider gave no Retry-After. */
    val backoffMs: (Int) -> Long = { n -> 5_000L * n },
    /** Monotonic milliseconds. A test passes a fake. */
    val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Called once when a later step takes over after [from] failed: the names of the two steps. */
    val onSwitch: (from: String, to: String) -> Unit = { _, _ -> },
    /**
     * Asked before every step and before every retry: true ends the call with a cancelled outcome and nothing sent. A shared file passes "a dictation is
     * live", so no retry wait can end in a call that the dictation should have had the server for.
     */
    val stop: () -> Boolean = { false },
    /**
     * "Phone and my server only", read live before every attempt including every retry. False turns the route's cloud steps off from that attempt on, so a
     * switch turned on during a retry wait is held before the next call, not after it.
     */
    var cloudAllowedNow: () -> Boolean = { true },
    /** Called just before every retry of the same step, so a caller can hold the paired server's job slot again for the new call. */
    var beforeAttempt: () -> Unit = {},
) {
    /** [route] as it must run now: the privacy switch can only get stricter while a job waits. */
    internal fun live(route: StudioRoute): StudioRoute = if (route.cloudAllowed && !cloudAllowedNow()) route.copy(cloudAllowed = false) else route

    /** Failures that a retry of the same step can cure. Everything else moves on at once. */
    internal fun retryable(kind: FailureKind) = when (kind) {
        FailureKind.OFFLINE, FailureKind.SERVER_ERROR, FailureKind.DEADLINE_OR_BAD_RESPONSE, FailureKind.RATE_LIMITED -> true
        else -> false
    }
}

/**
 * Walks the flow for one chunk. Switching rules follow ADR-002 section 3.
 *
 * Every engine call reports to [sink] from [call] (ADR-006 section 4). Seam for persisted health (ADR-002 phase 4): skip a cooling or
 * used up step next to the filters in [skipReason]. Nothing here keeps state between takes.
 */
class FlowExecutor(
    private val sink: UsageSink = UsageSink.NONE,
    private val prices: () -> PriceTable? = { null },
    /**
     * Called just before a billed (cloud) step is handed a chunk. Only a meeting's pass sets it, so the meeting can record "may have been charged" before
     * a kill could hide it (ADR-011 section 3). Dictation leaves the default, which does nothing. Kept before [wait] so a trailing lambda is still the wait.
     */
    private val onBilledSend: () -> Unit = {},
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun execute(route: StudioRoute, steps: List<RouteStep>, run: FlowRun, req: SpeechRequest, chunk: Int, sticky: StickyPolicy? = null): SpeechOutcome {
        val audioMs = req.pcm.size / 32L
        val seconds = ((req.pcm.size + 31_999) / 32_000)
        val skips = steps.map { skipReason(it, route, req, seconds) }
        var best: SpeechOutcome.Failed? = null
        var bestName = ""
        var failedSteps = 0
        var anyMaybeProcessed = false
        var sawEmpty = false
        var failedName: String? = null
        for (index in run.sticky until steps.size) {
            val step = steps[index]
            // The step that last did the work was forgotten: nothing else is asked in its place, also when a Retry began before it.
            if (steps.getOrNull(run.lastWorked)?.forgotten == true) return stopped(anyMaybeProcessed)
            // A shared file asks again before every step: the privacy switch may have been turned on since the piece began.
            val liveRoute = sticky?.live(route) ?: route
            val skip = if (sticky != null) skipReason(step, liveRoute, req, seconds) else skips[index]
            if (step.forgotten) {
                // The step that was doing the work: the work stops here. A fallback that was never needed is passed over.
                if (index == run.sticky) return stopped(anyMaybeProcessed)
                continue
            }
            if (sticky != null && sticky.stop()) return SpeechOutcome.Failed(FailureKind.CANCELLED, if (anyMaybeProcessed) Delivery.MAYBE_PROCESSED else Delivery.NOT_SENT, note = "")
            if (skip != null) {
                if (!route.privateTake) run.record(SpeechStepRow(chunk, chunk, step.name, step.model, SpeechStepRow.SKIPPED, skip, null, 0, 0, false))
                continue
            }
            val later = (index + 1 until steps.size).any { skips[it] == null }
            val deadline = if (later) shortDeadline(step, seconds) else StepDeadline.SINGLE_STEP
            // A theme run holds the server's one GPU gate for its whole call. A busy answer then means "wait", not "move on".
            val labelWait = LabelGate.holding() && step.step.target == PAIRED_SERVER_ID
            var outcome: SpeechOutcome
            if (labelWait) {
                val first = call(liveRoute, step, req, deadline)
                outcome = if (first.outcome is SpeechOutcome.Failed && first.outcome.kind == FailureKind.RATE_LIMITED) {
                    waitForLabelRun(liveRoute, run, step, req, chunk, audioMs, deadline, first.outcome)
                } else first.outcome.also { record(liveRoute, run, step, it, chunk, audioMs, first.ms) }
            } else outcome = attempt(liveRoute, run, step, req, chunk, audioMs, deadline)
            if (sticky != null && outcome is SpeechOutcome.Failed && sticky.retryable(outcome.kind) && !step.forgotten) {
                outcome = retrySameStep(sticky, route, run, step, req, chunk, audioMs, seconds, deadline, outcome)
            }
            if (sticky == null && outcome is SpeechOutcome.Failed && outcome.kind == FailureKind.RATE_LIMITED && !later &&
                outcome.retryAfterMs != null && outcome.retryAfterMs <= SHORT_WAIT_MS
            ) {
                wait(outcome.retryAfterMs) // the only time one step is asked twice for the same chunk
                outcome = attempt(route, run, step, req, chunk, audioMs, deadline)
            }
            // A Forget while this step worked ends the take's work: the next step is not asked in its place.
            if (outcome is SpeechOutcome.Failed && step.forgotten) return stopped(anyMaybeProcessed || outcome.delivery == Delivery.MAYBE_PROCESSED)
            // Before any early return: a step that may have been billed must taint whatever failure is reported last.
            if (outcome is SpeechOutcome.Failed && outcome.delivery == Delivery.MAYBE_PROCESSED) anyMaybeProcessed = true
            when (outcome) {
                is SpeechOutcome.Text -> {
                    run.sticky = index
                    if (steps.getOrNull(run.lastWorked)?.forgotten != true) run.lastWorked = index
                    if (sticky != null) failedName?.let { sticky.onSwitch(it, step.name) }
                    return outcome
                }
                is SpeechOutcome.Failed -> when (outcome.kind) {
                    FailureKind.CANCELLED -> return outcome.copy(delivery = if (anyMaybeProcessed) Delivery.MAYBE_PROCESSED else outcome.delivery)
                    FailureKind.EMPTY -> {
                        if (route.onEmpty == OnEmpty.STOP) return outcome.copy(delivery = if (anyMaybeProcessed) Delivery.MAYBE_PROCESSED else outcome.delivery)
                        sawEmpty = true
                    }
                    else -> {
                        failedSteps++
                        failedName = step.name
                        if (best == null || rank(outcome.kind) > rank(best.kind)) {
                            // Names the step that failed, for the notice a refused model gets. Memory only.
                            best = outcome.copy(stepId = step.step.id)
                            bestName = step.name
                        }
                    }
                }
            }
        }
        // One failed step keeps today's wording; several name the step the message is about.
        // The kept failure may be a step that sent nothing while another step may already have been billed; a retry must see that.
        if (best != null) {
            val delivery = if (anyMaybeProcessed) Delivery.MAYBE_PROCESSED else best.delivery
            return if (failedSteps > 1) best.copy(note = "$bestName: ${best.note}", delivery = delivery) else best.copy(delivery = delivery)
        }
        if (sawEmpty) return SpeechOutcome.Failed(FailureKind.EMPTY, Delivery.MAYBE_PROCESSED, note = "")
        // A phone step sat out because its own model does not list the recording's language: that is the honest answer, ahead of the Phone only and cloud off notes.
        if (skips.any { it == "model_language" }) return SpeechOutcome.Failed(FailureKind.NO_LANGUAGE_MODEL, Delivery.NOT_SENT, note = "No phone model in your flow covers this language.")
        return SpeechOutcome.Failed(FailureKind.BAD_REQUEST, Delivery.NOT_SENT, note = noStepNote(skips))
    }

    private fun stopped(maybeProcessed: Boolean) = SpeechOutcome.Failed(
        FailureKind.BAD_REQUEST, if (maybeProcessed) Delivery.MAYBE_PROCESSED else Delivery.NOT_SENT, note = Problems.SERVER_FORGOTTEN, serverForgotten = true,
    )

    /**
     * The sticky rule: asks [step] again after a failure that a retry can cure, up to [StickyPolicy.maxRetries] times and never past the budget. A
     * Retry-After longer than what is left of the budget ends the retries at once, so the flow moves on instead of waiting past the limit. Returns the
     * last answer, which is the first success or the last failure.
     */
    private suspend fun retrySameStep(
        sticky: StickyPolicy, route: StudioRoute, run: FlowRun, step: RouteStep, req: SpeechRequest, chunk: Int, audioMs: Long, seconds: Int, deadline: StepDeadline,
        first: SpeechOutcome.Failed,
    ): SpeechOutcome {
        val startedAt = sticky.clock()
        var last: SpeechOutcome = first
        var tries = 0
        while (tries < sticky.maxRetries) {
            val failure = last as? SpeechOutcome.Failed ?: break
            if (!sticky.retryable(failure.kind)) break
            val pause = failure.retryAfterMs ?: sticky.backoffMs(tries + 1)
            if (sticky.clock() - startedAt + pause > sticky.budgetMs) break
            wait(pause)
            if (step.forgotten) break
            if (sticky.stop()) return SpeechOutcome.Failed(FailureKind.CANCELLED, if (failure.delivery == Delivery.MAYBE_PROCESSED) Delivery.MAYBE_PROCESSED else Delivery.NOT_SENT, note = "")
            // The settings as they are now: a step the live privacy switch no longer allows is not called again, and the flow moves on (and stops there too).
            val skip = skipReason(step, sticky.live(route), req, seconds)
            if (skip != null) {
                if (!route.privateTake) run.record(SpeechStepRow(chunk, chunk, step.name, step.model, SpeechStepRow.SKIPPED, skip, null, 0, 0, false))
                return SpeechOutcome.Failed(FailureKind.BAD_REQUEST, Delivery.NOT_SENT, note = noStepNote(listOf(skip)))
            }
            tries++
            sticky.beforeAttempt()
            last = attempt(sticky.live(route), run, step, req, chunk, audioMs, deadline)
        }
        return last
    }

    /**
     * The paired server is busy with our own theme call. Re-sending the audio on every poll would upload it again and again, so this
     * asks the server's health instead (no audio) and sends the take once more only when the server says it is free, or after a short
     * fixed wait when the server cannot say. The deadline is
     * wall time on a monotonic clock, and the take is uploaded at most twice in all.
     */
    private suspend fun waitForLabelRun(
        route: StudioRoute, run: FlowRun, step: RouteStep, req: SpeechRequest, chunk: Int, audioMs: Long, deadline: StepDeadline,
        first: SpeechOutcome.Failed,
    ): SpeechOutcome {
        val probe = LabelGate.probe
        val startedAt = LabelGate.clock()
        val limit = minOf(LabelGate.remainingMs() + LABEL_MARGIN_MS, LABEL_WAIT_MAX_MS)
        // Free: the server said so. Unknown (an older server, a redirect, an error): after a short fixed wait, assume it has let go.
        var free = false
        var unknown = false
        while (probe != null && !free && !step.forgotten && LabelGate.clock() - startedAt < limit) {
            wait(LABEL_POLL_MS)
            when (probe()) {
                true -> free = true
                null -> unknown = true
                false -> {}
            }
            if (unknown && !free && LabelGate.clock() - startedAt >= LABEL_FALLBACK_MS) free = true
        }
        val waited = LabelGate.clock() - startedAt
        var last = Timed(first, 0)
        if (free) last = call(route, step, req, deadline)
        // One line for the wait, then the answer that ended it. The busy answers in between are not failures and leave no rows.
        if (!route.privateTake) run.record(SpeechStepRow(chunk, chunk, step.name, step.model, SpeechStepRow.WAITED, "label_run", 429, waited, 0, false))
        record(route, run, step, last.outcome, chunk, audioMs, last.ms)
        return last.outcome
    }

    private class Timed(val outcome: SpeechOutcome, val ms: Long)

    /** One engine call, timed, with nothing recorded. */
    private suspend fun call(route: StudioRoute, step: RouteStep, req: SpeechRequest, deadline: StepDeadline): Timed {
        val started = System.nanoTime()
        // Under "Phone and my server only" a network step may have to prove where its name points before it sees audio.
        val sent = if (!route.cloudAllowed && step.engine.caps.network == EngineNetwork.PRIVATE) req.privateOnly() else req
        if (step.engine.caps.network == EngineNetwork.CLOUD) onBilledSend()
        // TODO(ADR-006): a coroutine cancelled while the upload is in flight throws out of here and leaves no row (follow-up, not U2).
        val outcome = step.engine.transcribe(sent, deadline)
        val ms = ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(0)
        reportUsage(route, step, outcome, req.pcm.size / 32L, ms)
        return Timed(outcome, ms)
    }

    /**
     * One usage row per engine call, here and not in [record]: the first busy answer of the theme wait never reaches [record], yet its audio
     * did reach the server. The private gate is the first thing decided, so a private take builds a daily total and never a row.
     * Nothing here may fail or change the outcome.
     */
    private fun reportUsage(route: StudioRoute, step: RouteStep, outcome: SpeechOutcome, audioMs: Long, ms: Long) {
        try {
            // Decided first: a private take builds counters only, with no run id and no model, so nothing else can reach a `calls` row.
            if (route.privateTake) {
                sink.recordPrivate(SpeechUsageRows.buildPrivate(step, outcome, audioMs, prices()) ?: return)
            } else {
                sink.record((SpeechUsageRows.build(route.run?.id ?: java.util.UUID.randomUUID().toString(), step, outcome, audioMs, ms, prices()) ?: return).copy(epoch = route.run?.epoch))
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun attempt(
        route: StudioRoute, run: FlowRun, step: RouteStep, req: SpeechRequest, chunk: Int, audioMs: Long, deadline: StepDeadline,
    ): SpeechOutcome {
        val timed = call(route, step, req, deadline)
        record(route, run, step, timed.outcome, chunk, audioMs, timed.ms)
        return timed.outcome
    }

    private fun record(route: StudioRoute, run: FlowRun, step: RouteStep, outcome: SpeechOutcome, chunk: Int, audioMs: Long, ms: Long) {
        when (outcome) {
            is SpeechOutcome.Text -> run.observeOk(FlowNotice.nameOf(step), audioMs)
            is SpeechOutcome.Failed -> FlowNotice.reasonOf(outcome)?.let { run.observeTrouble(FlowNotice.nameOf(step), it) }
        }
        if (route.privateTake) return
        val row = when (outcome) {
            is SpeechOutcome.Text -> SpeechStepRow(chunk, chunk, step.name, step.model, SpeechStepRow.OK, null, null, ms, audioMs, false)
            is SpeechOutcome.Failed -> if (outcome.addressRefused) {
                SpeechStepRow(chunk, chunk, step.name, step.model, SpeechStepRow.SKIPPED, "private_address", null, ms, 0, false)
            } else SpeechStepRow(
                chunk, chunk, step.name, step.model, SpeechStepRow.FAILED, outcome.kind.name, outcome.status, ms,
                if (outcome.delivery == Delivery.MAYBE_PROCESSED) audioMs else 0, outcome.delivery == Delivery.MAYBE_PROCESSED,
            )
        }
        run.record(row)
        if (outcome is SpeechOutcome.Text) run.credit(step, audioMs)
    }

    /** Filters that need no network. A step they reject is recorded as skipped and never sees the audio. */
    internal fun skipReason(step: RouteStep, route: StudioRoute, req: SpeechRequest, seconds: Int): String? {
        val caps = step.engine.caps
        // On this phone only is read live at the moment of the call: a switch made during a take holds for the next chunk.
        StepFilters.skip(step, route, req.languages, PhoneOnly.isOn())?.let { return it }
        return when {
            caps.maxSeconds != null && seconds > caps.maxSeconds -> "too_long"
            caps.maxBytes != null && req.pcm.size + WAV_HEADER_BYTES > caps.maxBytes -> "too_long"
            else -> null
        }
    }

    private fun shortDeadline(step: RouteStep, seconds: Int) = StepDeadline(
        connectMs = if (step.engine.caps.network == EngineNetwork.PRIVATE) 2_500 else 5_000,
        callMs = 8_000 + 500L * seconds,
    )

    /** Higher wins. A provider that answered and needs the user to act says more than one that never answered. */
    private fun rank(kind: FailureKind) = when (kind) {
        FailureKind.KEY_REJECTED -> 8
        FailureKind.BAD_REQUEST -> 7
        FailureKind.QUOTA_EXHAUSTED -> 6
        FailureKind.TOO_LONG -> 5
        FailureKind.RATE_LIMITED -> 4
        FailureKind.SERVER_ERROR -> 3
        FailureKind.DEADLINE_OR_BAD_RESPONSE -> 2
        // Below every other failure: if any other step also failed, that step's message wins.
        FailureKind.NO_LANGUAGE_MODEL -> 0
        else -> 1
    }

    private fun noStepNote(skips: List<String?>) = when {
        skips.any { it == "phone_only" } -> PhoneOnly.NO_MODEL
        skips.any { it == "cloud_off" } -> "Phone and my server only is on, and no step in your flow stays on this phone or your server."
        else -> "No step in your flow can take this recording."
    }

    companion object {
        const val SHORT_WAIT_MS = 1_500L
        const val LABEL_POLL_MS = 1_000L
        /** When the server cannot say whether it is busy, this is the longest the take waits before it is sent once more. */
        const val LABEL_FALLBACK_MS = 5_000L
        /** Past the label call's own budget, a little more for the server to notice the cancelled request. */
        const val LABEL_MARGIN_MS = 2_000L
        const val LABEL_WAIT_MAX_MS = 65_000L
        private const val WAV_HEADER_BYTES = 44
    }
}

/**
 * The filters of [FlowExecutor.skipReason] that need neither the network nor the audio. One copy, used by the executor when a chunk is sent and by
 * [SpeechPreload] when a take starts, so the early model load can never pick a different first step than the send does.
 */
internal object StepFilters {
    /** True for a This phone step that has a model of its own, known to the catalog, whose language list does not hold [language]. */
    private fun ownModelMissesLanguage(step: RouteStep, language: String): Boolean {
        if (step.engine !is PhoneEngine || step.step.model.isBlank()) return false
        val model = ModelDownloader.find(step.step.model) ?: return false
        return language !in model.languages
    }

    fun skip(step: RouteStep, route: StudioRoute, languages: Set<String>, phoneOnly: Boolean): String? {
        val network = step.engine.caps.network
        val stepLanguages = step.step.languages
        return when {
            !step.step.active -> "disabled"
            phoneOnly && network != EngineNetwork.NONE -> "phone_only"
            route.privateTake && step.step.skipInPrivate -> "private_take"
            !route.cloudAllowed && network == EngineNetwork.CLOUD -> "cloud_off"
            stepLanguages != null && (languages.isEmpty() || languages.none { it in stepLanguages }) -> "language"
            // Only a route captured for a pair language: a phone step's own model that does not list the language sits out (language toggle D7).
            route.pairLanguage != null && ownModelMissesLanguage(step, route.pairLanguage) -> "model_language"
            else -> null
        }
    }
}

/** What identifies a take's routing for Retry: the steps, each profile as stored, and a keyed hash of each key. Never a raw key. */
object FlowFingerprint {
    private const val SALT_PREF = "flow_fingerprint_salt"

    /** A random per-install salt, so a fingerprint cannot be used to guess a key offline. */
    fun salt(p: android.content.SharedPreferences): ByteArray {
        p.getString(SALT_PREF, null)?.let { stored -> if (stored.length == 64) return stored.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }
        val fresh = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        p.edit().putString(SALT_PREF, fresh.joinToString("") { "%02x".format(it) }).apply()
        return fresh
    }

    fun of(flow: SpeechFlow, steps: List<RouteStep>, salt: ByteArray): String = flow.json().toString() + ofSteps(steps, salt)

    /** [fingerprint] with each step's key hash left out: what two routes share when only a key differs. */
    fun withoutKeys(fingerprint: String): String = fingerprint.replace(Regex("(:[0-9a-f]{64}):[0-9a-f]{64}:"), "$1::")

    /** The steps part alone: each step's connection profile and a hash of its key, never the key. A shared file without a flow uses it for its two steps. */
    fun ofSteps(steps: List<RouteStep>, salt: ByteArray): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256").apply { init(javax.crypto.spec.SecretKeySpec(salt, "HmacSHA256")) }
        fun hash(text: String) = mac.doFinal(text.toByteArray()).joinToString("") { "%02x".format(it) }
        return steps.joinToString("|", prefix = "#") { "${it.step.target}:${hash(it.profileJson)}:${hash(it.key)}:${it.model}" }
    }
}
