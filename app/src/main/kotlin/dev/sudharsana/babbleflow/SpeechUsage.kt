package dev.sudharsana.babbleflow

import android.content.Context
import androidx.annotation.VisibleForTesting
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Where the executor reports a call (ADR-006 section 4). The caller picks [record] or [recordPrivate] from the route's `privateTake`
 * flag before anything else is built, so a private take can never reach a `calls` row. An implementation may throw; the caller swallows it.
 */
interface UsageSink {
    fun record(call: UsageCall)
    fun recordPrivate(usage: PrivateUsage)

    companion object {
        val NONE: UsageSink = object : UsageSink {
            override fun record(call: UsageCall) {}
            override fun recordPrivate(usage: PrivateUsage) {}
        }
    }
}

/**
 * Who a step talks to, as the usage record may keep it: the connection id, its kind, the route type and the preset title for the price
 * lookup. Never the connection's name, URL or host.
 */
data class UsageIdentity(val connectionId: String, val kind: String, val route: RouteType, val preset: String?)

/** Groq bills at least this many seconds of audio per request. */
internal const val GROQ_MIN_BILLED_SECONDS = 10

/** Billing minimum per request for a connection's preset, 0 when none is known. */
internal fun speechMinBilledSeconds(preset: String?): Int = if (preset == "Groq") GROQ_MIN_BILLED_SECONDS else 0

internal fun Connection.routeType(): RouteType = when {
    kind == ConnectionKind.PAIRED || id == PAIRED_SERVER_ID -> RouteType.PAIRED_SERVER
    isPrivate() -> RouteType.OWN_NETWORK
    else -> RouteType.CLOUD
}

internal fun Connection.usageIdentity() = UsageIdentity(id, kind.wire, routeType(), connectionPresetFor(this)?.title)

/** Builds the usage record for one speech engine call (cost rules of ADR-006 section 4). Pure: no clock, no I/O. */
internal object SpeechUsageRows {
    fun identity(step: RouteStep): UsageIdentity = step.usage ?: UsageIdentity(
        connectionId = step.step.target.takeIf { UsageSets.ID.matches(it) } ?: "unknown",
        kind = "unknown",
        route = when (step.engine.caps.network) {
            EngineNetwork.NONE -> RouteType.ON_DEVICE
            EngineNetwork.PRIVATE -> RouteType.OWN_NETWORK
            EngineNetwork.CLOUD -> RouteType.CLOUD
        },
        preset = null,
    )

    /** Everything about a call that both a row and a private daily total need. */
    private class Figures(
        val id: UsageIdentity, val maybePaid: Boolean, val audioMs: Long?, val billedMs: Long?, val inputTokens: Long?, val outputTokens: Long?,
        val cost: Long?, val source: String, val version: String?,
    )

    private fun figures(step: RouteStep, outcome: SpeechOutcome, localAudioMs: Long, prices: PriceTable?): Figures? {
        if (outcome is SpeechOutcome.Failed && outcome.addressRefused) return null
        // The refusing step did nothing: no row, and no daily total either.
        if (outcome is SpeechOutcome.Failed && outcome.kind == FailureKind.NO_LANGUAGE_MODEL) return null
        val id = identity(step)
        val maybePaid = outcome is SpeechOutcome.Failed && outcome.delivery == Delivery.MAYBE_PROCESSED
        // This phone and the paired server show time only (ADR-006 section 4): no audio, tokens or money.
        if (id.route == RouteType.ON_DEVICE || id.route == RouteType.PAIRED_SERVER) return Figures(id, maybePaid, null, null, null, null, null, "none", null)
        val reported = (outcome as? SpeechOutcome.Text)?.reported
        // Audio counts only when the provider got it: a success, or a failure after the whole body left the phone.
        val reached = outcome is SpeechOutcome.Text || maybePaid
        // A provider length far beyond what was sent is a bug or a lie; the local length stands.
        val audioMs = if (!reached) null else reported?.audioMs?.takeIf { it <= maxOf(localAudioMs * 4, localAudioMs + 60_000) } ?: localAudioMs
        val billedMs = audioMs?.let { maxOf(step.engine.caps.minBilledSeconds * 1000L, it) }
        var cost: Long? = null
        var source = "none"
        var version: String? = null
        if (reported?.costMicros != null) {
            cost = reported.costMicros;source = "reported"
        } else if (reached && prices != null && audioMs != null) {
            val estimate = prices.estimateAudio(id.preset, step.model, audioMs)
                ?: prices.estimateTokens(id.preset, step.model, reported?.inputTokens ?: 0, reported?.outputTokens ?: 0)
            if (estimate != null) {
                cost = estimate.micros;source = "estimated";version = estimate.version
            }
        }
        return Figures(id, maybePaid, audioMs, billedMs, reported?.inputTokens, reported?.outputTokens, cost, source, version)
    }

    /** Null when nothing left the phone for this step: a refused address writes no row. */
    fun build(runId: String, step: RouteStep, outcome: SpeechOutcome, localAudioMs: Long, latencyMs: Long, prices: PriceTable?): UsageCall? {
        val f = figures(step, outcome, localAudioMs, prices) ?: return null
        val failed = outcome as? SpeechOutcome.Failed
        return UsageCall(
            runId = runId, feature = "speech", connectionId = f.id.connectionId, connectionKind = f.id.kind, route = f.id.route.name,
            model = UsageSets.model(step.model),
            status = when {
                failed == null -> "ok"
                failed.kind == FailureKind.CANCELLED -> "cancelled"
                else -> "failed"
            },
            latencyMs = latencyMs.coerceAtLeast(0), failure = failed?.kind?.name, httpStatus = failed?.status,
            audioMs = f.audioMs, billedMs = f.billedMs, inputTokens = f.inputTokens, outputTokens = f.outputTokens,
            costMicros = f.cost, costSource = f.source, priceVersion = f.version, maybePaid = f.maybePaid,
            // Only This phone reports engine facts: the cloud and the paired server leave this null.
            warm = (outcome as? SpeechOutcome.Text)?.engine?.warm,
        )
    }

    /** The private take's counters. It takes no run id and no model, so nothing it returns can name the take or the model. */
    fun buildPrivate(step: RouteStep, outcome: SpeechOutcome, localAudioMs: Long, prices: PriceTable?): PrivateUsage? {
        val f = figures(step, outcome, localAudioMs, prices) ?: return null
        return PrivateUsage(
            connectionId = f.id.connectionId, feature = "speech", failed = outcome is SpeechOutcome.Failed && outcome.kind != FailureKind.CANCELLED,
            audioMs = f.audioMs, billedMs = f.billedMs, inputTokens = f.inputTokens, outputTokens = f.outputTokens,
            costMicros = f.cost, costSource = f.source, maybePaid = f.maybePaid,
        )
    }
}

/**
 * Writes through to a [UsageLog] on one background thread, in order. A failed write is dropped: usage never fails or delays a call.
 * Retention and Clear history run on the same thread, so they land after every write already queued.
 */
class UsageLogSink(
    private val log: UsageLog, private val onThread: (Runnable) -> Unit = ASYNC, private val clock: () -> Long = System::currentTimeMillis,
    private val lastPruned: () -> Long = { 0L }, private val setLastPruned: (Long) -> Unit = {},
    /** The current history epoch. A call stamped with an older one keeps its totals and loses its row. */
    private val epoch: () -> Long = { 0L },
    /**
     * A Clear history whose row delete has not finished, as the epoch of that clear (0 for none). Marked synchronously and cleared by the
     * delete only if it is still the same epoch, so a second clear or process death cannot lose or fake the mark.
     */
    private val pendingClear: () -> Long = { 0L }, private val markClear: (Long) -> Unit = {}, private val clearIfPending: (Long) -> Unit = {},
) : UsageSink {
    // Retention and the write are separate: a failing prune never drops the row.
    override fun record(call: UsageCall) = onThread(Runnable {
        runCatching { prune() }
        runCatching {
            val priced = runCatching { withCreditEstimate(call) }.getOrDefault(call)   // an odd rate costs the credits, never the row
            if (call.epoch != null && call.epoch != epoch()) log.recordTotalsOnly(priced) else log.record(priced)
        }
    })
    /** An ElevenLabs speech call gets credits from the calibrated rate (billed audio hours times credits per hour), when a rate exists. An estimate, shown as "about". */
    private fun withCreditEstimate(call: UsageCall): UsageCall {
        if (call.credits != null || call.status != "ok" || call.feature != "speech" || call.connectionKind != ConnectionKind.ELEVENLABS.wire) return call
        val billed = call.billedMs?.takeIf { it > 0 } ?: return call
        val rate = runCatching { log.rates().firstOrNull { it.connectionId == call.connectionId && it.model == call.model.take(UsageSets.MAX_MODEL) } }.getOrNull() ?: return call
        return call.copy(credits = Math.multiplyExact(rate.creditsPerAudioHour, billed) / 3_600_000L)
    }
    override fun recordPrivate(usage: PrivateUsage) = onThread(Runnable {
        runCatching { prune() }
        runCatching { log.recordPrivate(usage) }
    })

    /** Retention, at most once a day, and a Clear history that was interrupted. Enqueued, so it never runs on the caller's thread. */
    fun maintain() = onThread(Runnable {
        runCatching { val pending = pendingClear(); if (pending != 0L) {log.clearCalls();clearIfPending(pending)} }
        runCatching { prune() }
    })
    /** Clear history: the per call rows go, the totals stay. The pending mark is written before the task is queued. */
    fun clearCalls() {
        val mark = maxOf(epoch(), 1L)
        runCatching { markClear(mark) }
        onThread(Runnable { runCatching { log.clearCalls();clearIfPending(mark) } })
    }
    /** Retention now, for the Usage screen opening, whatever the once a day mark says. */
    fun pruneNow() = onThread(Runnable { runCatching { log.prune();setLastPruned(clock()) } })
    /** A balance the user asked for: stored with its time, and an ElevenLabs credit rate re-derived from the stored snapshots. */
    fun saveBalance(snapshot: BalanceSnapshot, generation: Int) = onThread(Runnable {
        if (generation != wipes) return@Runnable   // Clear usage record ran since the check began: the answer belongs to the old file
        runCatching { log.saveBalance(snapshot) }
        if (snapshot.unit == BalanceClient.UNIT_CREDITS) runCatching { log.recalibrate(snapshot.connectionId) }
    })
    /** Clear usage record: the whole file. */
    fun wipe() {
        wipes++   // bumped here, on the caller's thread, so any save queued after this call sees the new count when it runs
        onThread(Runnable { runCatching { log.wipe() } })
    }
    /** How many times the record was cleared. A balance check reads it before it starts and passes it to [saveBalance]. */
    fun generation(): Int = wipes
    @Volatile private var wipes = 0

    private fun prune() {
        val now = clock()
        val last = lastPruned()
        if (now >= last && now - last < DAY_MS) return   // a clock that moved backwards prunes too
        log.prune();setLastPruned(now)
    }

    companion object {
        private const val DAY_MS = 24L * 60 * 60 * 1000

        /**
         * Test seam: queues a marker on the shared usage-log thread and waits for it. Tasks run in order, so when it returns every write, prune and clear queued
         * before the call (by any sink, including the one the application creates at start) has finished. True when the marker ran within [timeoutMillis].
         */
        @VisibleForTesting internal fun awaitQueuedWork(timeoutMillis: Long): Boolean {
            val reached = CountDownLatch(1)
            ASYNC(Runnable { reached.countDown() })
            return reached.await(timeoutMillis, TimeUnit.MILLISECONDS)
        }
        private val ASYNC: (Runnable) -> Unit by lazy {
            val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "usage-log").apply { isDaemon = true } }
            ({ task -> runCatching { pool.execute(task) } }) // a refused task is dropped like a failed write
        }
    }
}

/** The app wide log, sink and price table. One handle only: every write, prune, clear and wipe goes through the sink's thread. */
object UsageSinks {
    private const val PRUNED_PREF = "usage_last_pruned"
    private const val CLEAR_PENDING_PREF = "usage_calls_clear_pending"
    private val clearLock = Any()
    @Volatile private var shared: UsageLog? = null
    @Volatile private var sink: UsageLogSink? = null
    @Volatile private var table: Lazy<PriceTable?>? = null

    /** The single [UsageLog]. Read it only for queries; mutate through [sink]. */
    fun log(c: Context): UsageLog = shared ?: synchronized(this) {
        shared ?: UsageLog(UsageDatabase(c.applicationContext)).also { shared = it }
    }

    fun sink(c: Context): UsageLogSink = sink ?: synchronized(this) {
        sink ?: run {
            val prefs = c.applicationContext.appPrefs()
            UsageLogSink(log(c), lastPruned = { prefs.getLong(PRUNED_PREF, 0L) }, setLastPruned = { prefs.edit().putLong(PRUNED_PREF, it).apply() },
                epoch = { prefs.getLong("history_epoch", 0) },
                pendingClear = { prefs.getLong(CLEAR_PENDING_PREF, 0L) },
                markClear = { synchronized(clearLock) { prefs.edit().putLong(CLEAR_PENDING_PREF, it).commit() } },
                clearIfPending = { mark -> synchronized(clearLock) { if (prefs.getLong(CLEAR_PENDING_PREF, 0L) == mark) prefs.edit().remove(CLEAR_PENDING_PREF).commit() } })
        }.also { sink = it;it.maintain() }
    }

    /** Test seam: forget the shared handles so a test can seed its own. */
    @VisibleForTesting internal fun resetForTest() = synchronized(this) { shared = null; sink = null; table = null }

    fun prices(c: Context): () -> PriceTable? {
        val lazy = table ?: synchronized(this) {
            table ?: lazy { runCatching { PriceTable.load(c.applicationContext) }.getOrNull() }.also {
                table = it
                // Read the small asset now, off the caller's thread, so the first dictation does not pay for it.
                runCatching { Thread { it.value }.apply { isDaemon = true }.start() }
            }
        }
        return { lazy.value }
    }
}
