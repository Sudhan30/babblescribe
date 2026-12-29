package dev.sudharsana.babbleflow

import android.content.Context
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * What a text call reports to the usage log (ADR-006 section 4). [privateTake] is decided first: a private call builds counters only,
 * with no run id and no model. [protocol] is null for the paired server, which reports no usage. Pass no spec at all for a request that is
 * not logged: model discovery, Test connection, `/capabilities` and `/health` probes.
 */
class TextUsageSpec(
    val feature: String, val identity: UsageIdentity, val model: String, val runId: String, val privateTake: Boolean,
    val protocol: CleanupProviderConfig.Provider?, val sink: UsageSink, val prices: () -> PriceTable? = { null },
    /** The history epoch when the take (or this call) began; see [UsageCall.epoch]. */
    val epoch: Long? = null,
    /** The connection's own address is the provider whose `usage.cost` we trust (OpenRouter at openrouter.ai). Never stores the address. */
    val costTrusted: Boolean = false,
)

/** How one text request ended. Callers turn it into their own exceptions or messages, so nothing a caller shows or retries on changes. */
sealed interface TextResult {
    val latencyMs: Long

    /** A 2xx answer whose body fit the cap. [usage] is [ProviderUsage.NONE] when nothing was asked for, reported or readable. */
    class Ok(val body: String, val status: Int, val usage: ProviderUsage, override val latencyMs: Long) : TextResult

    /**
     * A non 2xx answer. [body] is empty when the caller asked for no error body; [bodyLost] is true when it asked for one and the body was
     * past the cap or could not be read.
     */
    class Http(val status: Int, val headers: Headers, val body: String, val bodyLost: Boolean, override val latencyMs: Long) : TextResult

    /** A 2xx answer past the body cap. Nothing past the cap is kept. */
    class TooLarge(override val latencyMs: Long) : TextResult

    /** The request never produced an answer: no connection, an address refused by the network rules, a timeout, or a read error. */
    class Failed(val error: IOException, override val latencyMs: Long) : TextResult
}

/**
 * The one place a text request is sent and its answer read (ADR-006 section 4). Every client is derived by [client] from a shared base: private HTTP only
 * (plain HTTP reaches only a resolved private address), no redirects (a redirect would carry the key to another host), the caller's call
 * timeout and, when the cloud gate is on, [ownNetworkOnly]. The body is bounded while it is read. Cancelling the coroutine cancels the call.
 */
object TextCall {
    /** The text body cap every caller used before this class existed, except labels (64 KB), which keeps its stricter one. */
    const val MAX_BODY = 1_000_000L

    /** Test seam: sees every client [client] builds, so a test can check the rules each caller really got. Never set in the app. */
    @VisibleForTesting internal var built: ((OkHttpClient) -> Unit)? = null

    /** Test seam: the resolver the own network rule asks. A test that needs "this name is public" must not depend on live DNS. Never set in the app. */
    @VisibleForTesting internal var ownNetworkDns: okhttp3.Dns = okhttp3.Dns.SYSTEM

    /**
     * Two base clients, built on first use, one per rule set. Every [client] is derived from one with `newBuilder()`, which keeps every
     * interceptor, the dispatcher, the proxy and the DNS, and shares the base's connection pool. So two polishing requests to one host reuse one
     * connection instead of paying a new TLS handshake each. The two bases keep SEPARATE pools: a connection opened under one rule set can
     * never serve a request under the other. Only the call timeout differs per call, and it is set on the derived copy, never on a base.
     */
    @Volatile private var privateBase = newPrivateBase()

    /** The own network base. It asks [ownNetworkDns] at lookup time, not when it is built, so a test that swaps the resolver is still heard. */
    @Volatile private var ownNetworkBase = newOwnNetworkBase()

    private fun newPrivateBase() = lazy { OkHttpClient.Builder().privateHttpOnly().sendBodyOnce().followRedirects(false).followSslRedirects(false).build() }

    private fun newOwnNetworkBase() = lazy {
        OkHttpClient.Builder().privateHttpOnly().sendBodyOnce().ownNetworkOnly(object : okhttp3.Dns { override fun lookup(hostname: String) = ownNetworkDns.lookup(hostname) })
            .followRedirects(false).followSslRedirects(false).build()
    }

    /**
     * Test seam: gives the next [client] fresh bases with fresh, empty pools. An eviction pass captures the pools that exist when it is
     * started, so a pass a test left behind (a delayed second pass fires 1.5 seconds later, on its own thread) can then only reach the old
     * pools and never a connection the next test counts. A test that asserts on pooled connections calls this first. Never called in the app.
     */
    @VisibleForTesting internal fun resetForTest() { privateBase = newPrivateBase(); ownNetworkBase = newOwnNetworkBase() }

    /** [waitAll] lets a long answer use the whole of [seconds] before its first byte, past OkHttp's own 10 second read limit. */
    fun client(seconds: Long, ownNetworkOnly: Boolean = false, waitAll: Boolean = false): OkHttpClient =
        (if (ownNetworkOnly) ownNetworkBase.value else privateBase.value).newBuilder().callTimeout(seconds, TimeUnit.SECONDS)
            .apply { if (waitAll) readTimeout(seconds, TimeUnit.SECONDS) }.build()
            .also { built?.invoke(it) }

    /** How long after the first pass the second one runs, so a connection freed by the cancelled calls is closed too. */
    internal const val EVICT_RETRY_MS = 1_500L

    /**
     * Test seam: where an eviction pass runs. The app starts a short lived daemon thread that waits [delayMs] first (closing a TLS socket can
     * touch the network, so never on the caller's thread). A test runs the pass at once, so it needs no wait and no sleep. Never set in the app.
     */
    internal val defaultEvictOn: (Long, Runnable) -> Unit = { delayMs, pass ->
        Thread({
            try { if (delayMs > 0) Thread.sleep(delayMs); pass.run() } catch (_: InterruptedException) { /* the JVM is going away */ }
        }, "text-call-evict").apply { isDaemon = true }.start()
    }

    @VisibleForTesting internal var evictOn: (delayMs: Long, pass: Runnable) -> Unit = defaultEvictOn

    /**
     * Closes the idle connections both bases hold, now and once more after [EVICT_RETRY_MS]. Called when On this phone only goes on, so a
     * socket to a cloud host does not linger for the pool's keep alive time. The app sends no request, key or text on an idle connection: the
     * gate refuses first. Closing ends the socket (a TLS goodbye at most). Until it closes, an open HTTP/2 connection may still answer the
     * server's protocol level control frames (PING or SETTINGS acknowledgements), which carry no request, key or text. The second pass catches
     * a connection that was busy at the first one: cancelling a call frees its connection only a moment later. Does nothing when no client was
     * ever built.
     */
    internal fun evictIdleConnections() {
        val pools = listOf(privateBase, ownNetworkBase).filter { it.isInitialized() }.map { it.value.connectionPool }
        if (pools.isEmpty()) return
        val pass = Runnable { pools.forEach { it.evictAll() } }
        evictOn(0, pass)
        evictOn(EVICT_RETRY_MS, pass)
    }

    /**
     * Sends [request] on [client] and reads the answer. With a [usage] spec exactly one row is written, whatever the outcome; without one
     * nothing is. [accept] checks or parses a 2xx body inside the call: when it throws, the row says `rejected` (the caller's guard refused
     * the words) or `failed`, and the exception goes on to the caller unchanged. Reporting never fails or delays the call.
     */
    suspend fun send(
        client: OkHttpClient, request: Request, usage: TextUsageSpec? = null, maxBody: Long = MAX_BODY, maxErrorBody: Long = 0,
        accept: ((String) -> Unit)? = null,
    ): TextResult {
        val started = System.nanoTime()
        // On this phone only: refused before anything is built, logged or counted. The client's own gate would refuse too.
        if (PhoneOnly.isOn()) return TextResult.Failed(PhoneOnlyRefused(), 0)
        val result = try {
            exchange(client, request, maxBody, maxErrorBody, started)
        } catch (e: CancellationException) {
            // A deadline we set ourselves is a failure; the caller giving up is a cancellation.
            val timedOut = e is TimeoutCancellationException
            report(usage, TextOutcome(if (timedOut) "failed" else "cancelled", if (timedOut) FailureKind.DEADLINE_OR_BAD_RESPONSE else FailureKind.CANCELLED), elapsed(started))
            throw e
        }
        when (result) {
            is TextResult.Ok -> {
                val reported = if (usage == null) ProviderUsage.NONE else ProviderUsage.parse(usage.protocol, result.body)
                try {
                    accept?.invoke(result.body)
                } catch (e: CancellationException) {
                    report(usage, TextOutcome("cancelled", FailureKind.CANCELLED, usage = reported), elapsed(started))
                    throw e
                } catch (e: Exception) {
                    val kind = TextFailure.of(e).kind
                    report(usage, TextOutcome(if (kind == FailureKind.REJECTED) "rejected" else "failed", kind, usage = reported), elapsed(started))
                    throw e
                }
                report(usage, TextOutcome("ok", null, usage = reported), result.latencyMs)
                return TextResult.Ok(result.body, result.status, reported, result.latencyMs)
            }
            is TextResult.Http -> {
                val (kind, _) = ProviderFailures.kind(result.status, result.headers, result.body.take(4096), System.currentTimeMillis())
                report(usage, TextOutcome("failed", kind, result.status, maybePaid = kind == FailureKind.SERVER_ERROR), result.latencyMs)
            }
            // The provider answered with more than we keep, so it may well have charged for it.
            is TextResult.TooLarge -> report(usage, TextOutcome("failed", FailureKind.DEADLINE_OR_BAD_RESPONSE, maybePaid = true), result.latencyMs)
            is TextResult.Failed -> {
                // Refused by our own network rules before a connection: nothing was sent, so nothing is logged.
                val refused = generateSequence<Throwable>(result.error) { it.cause }.any { it is PrivateAddressRefused || it is PhoneOnlyRefused || it.message == PrivateNetwork.HTTP_REFUSED }
                if (!refused) report(usage, TextOutcome("failed", TextFailure.of(result.error).kind), result.latencyMs)
            }
        }
        return result
    }

    private fun elapsed(started: Long) = ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(0)

    private suspend fun exchange(client: OkHttpClient, request: Request, maxBody: Long, maxErrorBody: Long, started: Long): TextResult =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(TextResult.Failed(if (call.isCanceled() && PhoneOnly.isOn()) PhoneOnlyRefused() else e, elapsed(started)))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { read(it, maxBody, maxErrorBody, elapsed(started)) }
                    } catch (e: Exception) {
                        TextResult.Failed(e as? IOException ?: IOException(e.message, e), elapsed(started))
                    }
                    if (continuation.isActive) continuation.resume(result)
                }
            })
        }

    private fun read(response: Response, maxBody: Long, maxErrorBody: Long, latencyMs: Long): TextResult {
        if (!response.isSuccessful) {
            if (maxErrorBody <= 0) return TextResult.Http(response.code, response.headers, "", false, latencyMs)
            return try {
                val source = response.body!!.source()
                source.request(maxErrorBody + 1)
                if (source.buffer.size > maxErrorBody) TextResult.Http(response.code, response.headers, "", true, latencyMs)
                else TextResult.Http(response.code, response.headers, source.buffer.readUtf8(), false, latencyMs)
            } catch (_: IOException) {
                TextResult.Http(response.code, response.headers, "", true, latencyMs)
            }
        }
        val source = response.body!!.source()
        source.request(maxBody + 1)
        if (source.buffer.size > maxBody) return TextResult.TooLarge(latencyMs)
        return TextResult.Ok(source.buffer.readUtf8(), response.code, ProviderUsage.NONE, latencyMs)
    }

    /** Sends to the sink without ever throwing. The private gate comes first, so a private call can only build counters. */
    private fun report(spec: TextUsageSpec?, outcome: TextOutcome, latencyMs: Long) {
        if (spec == null) return
        try {
            if (spec.privateTake) TextUsageRows.buildPrivate(spec, outcome, spec.prices())?.let { spec.sink.recordPrivate(it) }
            else TextUsageRows.build(spec, outcome, latencyMs, spec.prices())?.let { spec.sink.record(it) }
        } catch (_: Exception) {
            // usage never fails or delays a call
        }
    }
}

/** One call as the usage log wants to know it. [status] is `ok`, `failed`, `cancelled` or `rejected`. */
internal class TextOutcome(
    val status: String, val failure: FailureKind?, val httpStatus: Int? = null, val usage: ProviderUsage = ProviderUsage.NONE,
    val maybePaid: Boolean = false,
)

/** Builds the usage record for one text call (cost rules of ADR-006 section 4). Pure: no clock, no I/O. */
internal object TextUsageRows {
    const val OPENROUTER_PRESET = "OpenRouter"
    private class Cost(val micros: Long?, val source: String, val version: String?)

    /** The paired server and this phone show time only: no tokens and no money. */
    private fun timeOnly(spec: TextUsageSpec) = spec.identity.route == RouteType.PAIRED_SERVER || spec.identity.route == RouteType.ON_DEVICE

    private fun cost(spec: TextUsageSpec, usage: ProviderUsage, prices: PriceTable?): Cost {
        if (timeOnly(spec)) return Cost(null, "none", null)
        // Only OpenRouter reports a cost we trust. Any other endpoint can put anything in `usage.cost`, so it is ignored.
        usage.costMicros?.takeIf { spec.costTrusted && spec.identity.preset == OPENROUTER_PRESET }?.let { return Cost(it, "reported", null) }
        if (prices != null && (usage.inputTokens != null || usage.outputTokens != null)) {
            prices.estimateTokens(spec.identity.preset, spec.model, usage.inputTokens ?: 0, usage.outputTokens ?: 0)?.let { return Cost(it.micros, "estimated", it.version) }
        }
        return Cost(null, "none", null)
    }

    fun build(spec: TextUsageSpec, outcome: TextOutcome, latencyMs: Long, prices: PriceTable?): UsageCall? {
        val usage = if (timeOnly(spec)) ProviderUsage.NONE else outcome.usage
        val cost = cost(spec, usage, prices)
        return UsageCall(
            runId = spec.runId, feature = spec.feature, connectionId = spec.identity.connectionId, connectionKind = spec.identity.kind,
            route = spec.identity.route.name, model = UsageSets.model(spec.model), status = outcome.status,
            latencyMs = latencyMs.coerceAtLeast(0), failure = outcome.failure?.name, httpStatus = outcome.httpStatus,
            inputTokens = usage.inputTokens, outputTokens = usage.outputTokens,
            costMicros = cost.micros, costSource = cost.source, priceVersion = cost.version, maybePaid = outcome.maybePaid, epoch = spec.epoch,
        )
    }

    /**
     * The row of one answered on phone polishing request (onphone-speed S1b): the whole request time (engine start plus the model's own total),
     * whether the engine was warm and the processor. No text, tokens or money. Null for a private take: it writes no row at all.
     */
    fun buildPhone(spec: TextUsageSpec, t: LocalReplyTimings): UsageCall? {
        if (spec.privateTake) return null
        return UsageCall(
            runId = spec.runId, feature = spec.feature, connectionId = spec.identity.connectionId, connectionKind = spec.identity.kind,
            route = spec.identity.route.name, model = UsageSets.model(spec.model), status = "ok",
            latencyMs = (t.engineStartMs.coerceAtLeast(0) + t.totalMs.coerceAtLeast(0)), epoch = spec.epoch,
            warm = t.warm, backend = t.backend?.name, reused = t.reused,
        )
    }

    /** The private call's counters. It takes no run id and no model, so nothing it returns can name the take or the model. */
    fun buildPrivate(spec: TextUsageSpec, outcome: TextOutcome, prices: PriceTable?): PrivateUsage? {
        val usage = if (timeOnly(spec)) ProviderUsage.NONE else outcome.usage
        val cost = cost(spec, usage, prices)
        return PrivateUsage(
            connectionId = spec.identity.connectionId, feature = spec.feature, failed = outcome.status != "ok" && outcome.failure != FailureKind.CANCELLED,
            inputTokens = usage.inputTokens, outputTokens = usage.outputTokens, costMicros = cost.micros, costSource = cost.source, maybePaid = outcome.maybePaid,
        )
    }
}

/** Who a text call talks to, and where its row goes. */
object TextUsage {
    /** Test seam: where rows go. The app uses the shared [UsageSinks] sink. */
    @VisibleForTesting internal var sinkFor: (Context) -> UsageSink = { UsageSinks.sink(it) }
    @VisibleForTesting internal var pricesFor: (Context) -> (() -> PriceTable?) = { UsageSinks.prices(it) }

    /** Connection id, kind and route type of the paired server. No name, URL or host. */
    val PAIRED = UsageIdentity(PAIRED_SERVER_ID, ConnectionKind.PAIRED.wire, RouteType.PAIRED_SERVER, null)
    /** This phone's own polishing model: time only. */
    val PHONE = UsageIdentity(PHONE_TARGET, "phone", RouteType.ON_DEVICE, null)
    private val UNKNOWN_CLOUD = UsageIdentity("unknown", "unknown", RouteType.CLOUD, null)

    /** The usage identity of the connection a text profile came from (a profile keeps its connection's id). */
    fun identity(c: Context, profile: ProviderProfile): UsageIdentity {
        if (profile.id == PAIRED_SERVER_ID) return PAIRED
        runCatching { Connections.all(c).firstOrNull { it.id == profile.id }?.usageIdentity() }.getOrNull()?.let { return it }
        return UsageIdentity(
            profile.id.takeIf { UsageSets.ID.matches(it) } ?: "unknown", "unknown",
            if (profile.isPrivateStep()) RouteType.OWN_NETWORK else RouteType.CLOUD, null,
        )
    }

    fun unknownIdentity() = UNKNOWN_CLOUD

    fun spec(
        c: Context, feature: String, identity: UsageIdentity, model: String, protocol: CleanupProviderConfig.Provider?,
        privateTake: Boolean, runId: String = UUID.randomUUID().toString(), epoch: Long? = currentEpoch(c), costTrusted: Boolean = false,
    ) = TextUsageSpec(feature, identity, model, runId, privateTake, protocol, sinkFor(c), pricesFor(c), epoch, costTrusted)

    /** True when the profile's address is OpenRouter's own host, so its reported cost can be believed. */
    fun openRouterHost(profile: ProviderProfile): Boolean = profile.baseUrl.trim().toHttpUrlOrNull()?.host == "openrouter.ai"

    private fun currentEpoch(c: Context): Long? = runCatching { c.appPrefs().getLong("history_epoch", 0) }.getOrNull()

    /** A call to the paired server. The model is not known to the phone, so the row says "server". */
    fun paired(c: Context, feature: String, privateTake: Boolean = false, runId: String = UUID.randomUUID().toString()) =
        spec(c, feature, PAIRED, "server", null, privateTake, runId)
}
