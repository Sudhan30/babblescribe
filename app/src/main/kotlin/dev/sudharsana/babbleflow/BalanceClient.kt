package dev.sudharsana.babbleflow

import androidx.annotation.VisibleForTesting
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * What a provider said about an account at [fetchedAt] (epoch millis). [unit] is `usd_micros` (OpenRouter) or `credits` (ElevenLabs).
 * [resetsAt] is epoch millis. Numbers only: no provider text is ever kept.
 */
data class BalanceSnapshot(
    val connectionId: String, val fetchedAt: Long, val unit: String, val used: Long?, val cap: Long?, val remaining: Long?, val resetsAt: Long? = null,
)

/** How a balance check ended. The messages are ours; nothing the provider wrote is shown. */
sealed interface BalanceResult {
    class Ok(val snapshot: BalanceSnapshot) : BalanceResult
    /** 401 or 403: the key cannot read the balance. */
    object NotAvailable : BalanceResult
    /** The connection is not a provider balance checks cover, or its address is not that provider's. No request was made. */
    object Refused : BalanceResult
    /** No answer, a redirect, another error status, a body past the cap or numbers that did not parse. */
    object Failed : BalanceResult
}

/**
 * The user tap only balance check (ADR-006 section 4). It runs for a connection whose preset is OpenRouter or ElevenLabs and whose host is that
 * provider's API host. The key travels in its usual header and nowhere else. No redirects: a redirect would carry the key to another host.
 * Blocking; call it off the main thread.
 */
object BalanceClient {
    const val MAX_BODY = 64L * 1024
    const val TIMEOUT_SECONDS = 10L
    const val OPENROUTER = "OpenRouter"
    const val ELEVENLABS = "ElevenLabs"
    const val UNIT_USD = "usd_micros"
    const val UNIT_CREDITS = "credits"

    /** Preset title to the one host its balance may be read from. */
    val PROVIDER_HOSTS = mapOf(OPENROUTER to "openrouter.ai", ELEVENLABS to "api.elevenlabs.io")

    /** The host the button names, or null when the connection gets no balance check. */
    fun host(connection: Connection): String? = target(connection, PROVIDER_HOSTS, false)?.first?.host

    /** Test seam: a stand in host map and plain http, so a local server can play the provider. Production calls [host]. */
    @VisibleForTesting internal fun hostFor(connection: Connection, hosts: Map<String, String>, plainHttp: Boolean): String? = target(connection, hosts, plainHttp)?.first?.host

    private fun target(connection: Connection, hosts: Map<String, String>, plainHttp: Boolean): Pair<HttpUrl, String>? {
        val preset = connectionPresetFor(connection)?.title ?: return null
        val expected = hosts[preset] ?: return null
        val base = connection.baseUrl.trim().toHttpUrlOrNull() ?: return null
        if (!base.host.equals(expected, ignoreCase = true)) return null
        // A provider's API host is always https, whatever the connection's own http switch says. [plainHttp] exists for tests against a local server.
        if (!base.isHttps && !plainHttp) return null
        if (!plainHttp && base.port != 443) return null   // the key goes to the provider's own port only
        val path = base.encodedPath.trimEnd('/')
        // The ElevenLabs preset ends in /v1 already, so the documented /v1/user/subscription is joined without doubling it.
        val suffix = when (preset) {
            OPENROUTER -> "/key"
            else -> if (path.endsWith("/v1")) "/user/subscription" else "/v1/user/subscription"
        }
        val url = base.newBuilder().encodedPath(path + suffix).query(null).fragment(null).build()
        return url to preset
    }

    fun client(): OkHttpClient = OkHttpClient.Builder().privateHttpOnly()
        .followRedirects(false).followSslRedirects(false).callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS).build()

    fun fetch(connection: Connection, key: String, client: OkHttpClient = client(), clock: () -> Long = System::currentTimeMillis): BalanceResult =
        fetchFor(connection, key, client, clock, PROVIDER_HOSTS, false)

    /** Test seam behind [fetch]; see [hostFor]. */
    @VisibleForTesting internal fun fetchFor(
        connection: Connection, key: String, client: OkHttpClient, clock: () -> Long, hosts: Map<String, String>, plainHttp: Boolean,
    ): BalanceResult {
        val (url, preset) = target(connection, hosts, plainHttp) ?: return BalanceResult.Refused
        if (key.isBlank() || key.any { it !in '!'..'~' }) return BalanceResult.NotAvailable
        val request = Request.Builder().url(url).get().apply {
            if (preset == OPENROUTER) header("Authorization", "Bearer $key") else header("xi-api-key", key)
        }.build()
        return try {
            client.newCall(request).execute().use { response ->
                when {
                    response.code == 401 || response.code == 403 -> BalanceResult.NotAvailable
                    !response.isSuccessful -> BalanceResult.Failed   // a 3xx lands here too: redirects are never followed
                    else -> {
                        val source = response.body!!.source()
                        source.request(MAX_BODY + 1)
                        if (source.buffer.size > MAX_BODY) return@use BalanceResult.Failed
                        val body = source.readUtf8()
                        val snapshot = if (preset == OPENROUTER) parseOpenRouter(connection.id, clock(), body) else parseElevenLabs(connection.id, clock(), body)
                        if (snapshot == null) BalanceResult.Failed else BalanceResult.Ok(snapshot)
                    }
                }
            }
        } catch (_: IOException) {
            BalanceResult.Failed
        }
    }

    /** `data.usage`, `data.limit` and `data.limit_remaining` in USD, kept as micro USD. A field that is present but not a number refuses the whole body. */
    fun parseOpenRouter(connectionId: String, now: Long, body: String): BalanceSnapshot? = runCatching {
        val data = JsonGuard.objectValue(body).optJSONObject("data") ?: return null
        fun usd(name: String, required: Boolean): Long? {
            if (!data.has(name) || data.isNull(name)) return if (required) throw IllegalArgumentException() else null
            val n = data.get(name) as? Number ?: throw IllegalArgumentException()
            val v = n.toDouble()
            require(v.isFinite() && v >= 0 && v < 1e9)
            return Math.round(v * 1_000_000)
        }
        BalanceSnapshot(connectionId, now, UNIT_USD, usd("usage", true), usd("limit", false), usd("limit_remaining", false))
    }.getOrNull()

    /** `character_count`, `character_limit` and `next_character_count_reset_unix` (seconds). All three must be numbers. */
    fun parseElevenLabs(connectionId: String, now: Long, body: String): BalanceSnapshot? = runCatching {
        val root = JsonGuard.objectValue(body)
        fun number(name: String): Long {
            val n = root.get(name) as? Number ?: throw IllegalArgumentException()
            val v = n.toDouble()
            require(v.isFinite() && v >= 0 && v < 1e15)
            return n.toLong()
        }
        val used = number("character_count")
        val cap = number("character_limit")
        BalanceSnapshot(connectionId, now, UNIT_CREDITS, used, cap, (cap - used).coerceAtLeast(0), number("next_character_count_reset_unix") * 1000)
    }.getOrNull()
}

/** A logged call as the calibration sees it. */
data class CalibrationCall(val at: Long, val connectionId: String, val kind: String, val feature: String, val model: String, val status: String, val billedMs: Long)

/** Credits per audio hour measured for one model, from [samples] pairs of snapshots. */
data class Rate(val creditsPerAudioHour: Long, val samples: Int)

data class RateRow(val connectionId: String, val model: String, val creditsPerAudioHour: Long, val samples: Int, val updatedAt: Long)

/**
 * Turns balance snapshots into an ElevenLabs credit rate (ADR-006 section 4). Pure. A pair of consecutive snapshots is a sample only when the
 * credits went up inside one reset period, at least one call was logged between them, and every call logged between them (on any connection)
 * was a successful ElevenLabs speech call of this connection and one model. Anything else (another provider, a failure, a second model, TTS or
 * another app on the same account that the log cannot see) would skew the figure, so the pair is skipped.
 */
object RateCalibration {
    const val KEEP = 5
    /** Credits per audio hour past this is a bad pair of snapshots, not a price. */
    const val MAX_RATE = 1_000_000_000L
    private const val MS_PER_HOUR = 3_600_000L

    fun samples(connectionId: String, snapshots: List<BalanceSnapshot>, calls: List<CalibrationCall>): List<Pair<String, Long>> =
        snapshots.sortedBy { it.fetchedAt }.zipWithNext().mapNotNull { (a, b) ->
            val before = a.used ?: return@mapNotNull null
            val after = b.used ?: return@mapNotNull null
            if (a.unit != BalanceClient.UNIT_CREDITS || b.unit != BalanceClient.UNIT_CREDITS || after <= before || a.resetsAt != b.resetsAt) return@mapNotNull null
            val between = calls.filter { it.at > a.fetchedAt && it.at <= b.fetchedAt }
            if (between.isEmpty()) return@mapNotNull null
            if (between.any { it.connectionId != connectionId || it.kind != ConnectionKind.ELEVENLABS.wire || it.feature != "speech" || it.status != "ok" }) return@mapNotNull null
            val model = between.map { it.model }.toSet().singleOrNull() ?: return@mapNotNull null
            val billed = between.sumOf { it.billedMs }
            if (billed <= 0) return@mapNotNull null
            val perHour = try {Math.multiplyExact(after - before, MS_PER_HOUR) / billed} catch (_: ArithmeticException) {return@mapNotNull null}
            if (perHour > MAX_RATE) return@mapNotNull null
            model to perHour
        }

    /** Per model, the median of the last [KEEP] samples. */
    fun rates(samples: List<Pair<String, Long>>): Map<String, Rate> =
        samples.groupBy({ it.first }, { it.second }).mapValues { (_, list) -> list.takeLast(KEEP).let { Rate(median(it), it.size) } }

    fun median(values: List<Long>): Long {
        val sorted = values.sorted()
        val n = sorted.size
        return if (n % 2 == 1) sorted[n / 2] else (sorted[n / 2 - 1] + sorted[n / 2]) / 2
    }
}
