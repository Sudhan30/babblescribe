package dev.sudharsana.babbleflow

import android.content.Context
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Everything the Usage screen reads from the store in one pass. Plain data, so the report below is a pure function of it. */
internal data class UsageData(
    val today: List<UsageTotal>, val week: List<UsageTotal>, val month: List<UsageTotal>, val recent: List<RecentCall>,
    val latency: List<LatencyStat>, val balances: Map<String, BalanceSnapshot>, val kinds: Map<String, String>, val priceVersion: String?,
    /** The median phone polishing request time of the newest rows, warm and cold. Null when there are no such rows. */
    val phonePolish: PhonePolishLatency? = null,
) {
    companion object {
        val EMPTY = UsageData(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyMap(), emptyMap(), null)

        fun load(log: UsageLog, priceVersion: String?) = UsageData(
            log.totals(1), log.totals(7), log.totals(30), log.recent(UsageReport.RECENT_LIMIT), log.latency(30), log.latestBalances(), log.kinds(), priceVersion, log.phonePolishLatency(),
        )
    }
}

/** One card on the Usage screen. [timeOnly] cards (your server, this phone) never show audio, tokens or money. */
internal data class UsageCard(
    val id: String, val title: String, val timeOnly: Boolean, val periods: List<Pair<String, String>>, val latency: List<String>,
    /** Set only for OpenRouter and ElevenLabs connections with a matching host; the button reads "Check balance with <host>". */
    val balanceHost: String? = null, val balanceLine: String? = null,
    /** False when no call has ever been counted for this card. The Usage screen then leaves out the fixed Server and Phone cards instead of drawing rows of "No calls". */
    val hasCalls: Boolean = true,
)

internal data class UsageReport(
    val intro: String, val cards: List<UsageCard>, val server: UsageCard, val phone: UsageCard, val recent: List<String>, val footnotes: List<String>,
) {
    companion object {
        const val RECENT_LIMIT = 50
        const val PHONE_ID = "phone"

        /** Cards for the current connections, then for deleted ones that still have totals. Names are read here, from [connections], never stored. */
        fun build(
            c: Context, data: UsageData, connections: List<Connection>, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault(),
            now: Long = System.currentTimeMillis(),
        ): UsageReport {
            val fmt = UsageFormat(locale)
            fun card(id: String, title: String, timeOnly: Boolean, connection: Connection?): UsageCard {
                val periods = listOf(c.getString(R.string.l10n_fin_b_period_today) to data.today, c.getString(R.string.l10n_fin_b_period_7) to data.week, c.getString(R.string.l10n_fin_b_period_30) to data.month).map { (label, rows) ->
                    label to fmt.period(c, rows.filter { it.connectionId == id }.fold(UsageCounters(), ::plus), timeOnly)
                }
                val latency = data.latency.filter { it.connectionId == id }.map { "${featureLabel(c, it.feature)} · ${fmt.latency(c, it)}" } +
                    if (id == PHONE_ID) fmt.phonePolish(c, data.phonePolish) else emptyList()
                val host = connection?.let { BalanceClient.host(it) }
                val balance = if (host == null) null else data.balances[id]?.let { fmt.balance(c, it, zone) }
                val hasCalls = listOf(data.today, data.week, data.month).any { rows -> rows.any { it.connectionId == id && it.counters.calls > 0 } }
                return UsageCard(id, title, timeOnly, periods, latency, host, balance, hasCalls)
            }
            val current = connections.filter { it.id != PAIRED_SERVER_ID }
            val currentIds = connections.map { it.id }.toSet() + PAIRED_SERVER_ID + PHONE_ID
            val deletedIds = data.month.map { it.connectionId }.distinct().filter { it !in currentIds }
            val cards = current.map { card(it.id, it.name, false, it) } + deletedIds.map { card(it, deletedLabel(c, data.kinds[it]), false, null) }
            val names = connections.associate { it.id to it.name }
            val recent = data.recent.map { fmt.recentLine(c, it, nameOf(c, it.call.connectionId, it.call.connectionKind, names), zone, now) }
            val priceNote = data.priceVersion?.let { c.getString(R.string.l10n_fin_b_footnote_prices_from, it) } ?: c.getString(R.string.l10n_fin_b_footnote_prices)
            return UsageReport(
                c.getString(R.string.l10n_fin_b_intro), cards, card(PAIRED_SERVER_ID, c.getString(R.string.l10n_fin_b_your_server), true, null), card(PHONE_ID, c.getString(R.string.l10n_fin_b_this_phone), true, null), recent,
                listOf(c.getString(R.string.l10n_fin_b_footnote_private), priceNote),
            )
        }

        private fun plus(a: UsageCounters, b: UsageTotal) = b.counters.let { c ->
            UsageCounters(a.calls + c.calls, a.failures + c.failures, a.privateCalls + c.privateCalls, a.audioMs + c.audioMs, a.billedMs + c.billedMs,
                a.inputTokens + c.inputTokens, a.outputTokens + c.outputTokens, a.reportedMicros + c.reportedMicros, a.estimatedMicros + c.estimatedMicros,
                a.credits + c.credits, a.maybePaidMicros + c.maybePaidMicros)
        }

        fun featureLabel(c: Context, feature: String) = c.getString(when (feature) {
            "speech" -> R.string.l10n_fin_b_f_speech; "polish" -> R.string.l10n_fin_b_f_polish; "title" -> R.string.l10n_fin_b_f_title; "rewrite" -> R.string.l10n_fin_b_f_rewrite
            "command" -> R.string.l10n_fin_b_f_command; "labels" -> R.string.l10n_fin_b_f_labels; "speakers" -> R.string.l10n_fin_b_f_speakers
            else -> R.string.l10n_fin_b_f_other
        })

        private fun kindLabel(c: Context, kind: String?) = when (kind) {
            "openai_compatible" -> c.getString(R.string.l10n_fin_b_k_openai_compatible); "paired" -> c.getString(R.string.l10n_fin_b_k_gpu_server); "elevenlabs" -> "ElevenLabs"; "sarvam" -> "Sarvam"; "deepgram" -> "Deepgram"; "anthropic" -> "Anthropic"
            "openai_responses" -> "OpenAI Responses"; "gemini" -> "Gemini"
            else -> null
        }

        /** The kind is all the record keeps of a deleted connection, so the label cannot name the provider more closely than that. */
        fun deletedLabel(c: Context, kind: String?) = kindLabel(c, kind)?.let { c.getString(R.string.l10n_fin_b_deleted_kind, it) } ?: c.getString(R.string.l10n_fin_b_deleted)

        /** The live name for an id, or the placeholder for a connection that no longer exists. */
        fun nameOf(c: Context, id: String, kind: String?, names: Map<String, String>): String = when {
            id == PHONE_ID -> c.getString(R.string.l10n_fin_b_this_phone)
            else -> names[id] ?: if (id == PAIRED_SERVER_ID) c.getString(R.string.l10n_fin_b_your_server) else deletedLabel(c, kind)
        }
    }
}

/** Number and money wording of the Usage screen. Money is micro USD; no field here ever prints more than the store holds. */
internal class UsageFormat(private val locale: Locale = Locale.getDefault()) {
    private val numbers = NumberFormat.getIntegerInstance(locale)

    fun usd(micros: Long): String {
        val dollars = micros / 1_000_000.0
        val places = when { micros >= 10_000 -> 2; micros >= 1_000 -> 3; else -> 4 }
        return "$" + String.format(Locale.US, "%.${places}f", dollars)
    }

    fun duration(ms: Long): String = when {
        ms < 60_000 -> "${(ms + 500) / 1000} s"
        else -> String.format(locale, "%.1f", ms / 60_000.0).removeSuffix(".0").removeSuffix(",0") + " min"
    }

    fun latency(ms: Long): String = if (ms < 1000) "$ms ms" else String.format(locale, "%.1f s", ms / 1000.0)
    private fun calls(c: Context, n: Long) = c.resources.getQuantityString(R.plurals.l10n_fin_b_calls, n.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), numbers.format(n))
    /** The This phone card's polishing request lines: warm (model already loaded) and cold (model starting), each only when it has requests. */
    fun phonePolish(c: Context, p: PhonePolishLatency?): List<String> {
        if (p == null) return emptyList()
        fun line(label: String, ms: Long?, n: Int) = ms?.let { c.getString(R.string.l10n_fin_b_polish_request, label, latency(it), c.resources.getQuantityString(R.plurals.l10n_fin_b_requests, n, n)) }
        return listOfNotNull(line(c.getString(R.string.l10n_fin_b_model_loaded), p.warmMs, p.warmCount), line(c.getString(R.string.l10n_fin_b_model_starting), p.coldMs, p.coldCount))
    }
    fun latency(c: Context, s: LatencyStat) = c.getString(R.string.l10n_fin_b_latency_stat, latency(s.medianMs), latency(s.p95Ms), calls(c, s.calls.toLong()))

    /** Reported "$0.42", estimated "about $0.40", both "$0.42 plus about $0.10", neither "not reported". */
    fun cost(c: Context, u: UsageCounters): String = when {
        u.reportedMicros > 0 && u.estimatedMicros > 0 -> c.getString(R.string.l10n_fin_b_cost_both, usd(u.reportedMicros), usd(u.estimatedMicros))
        u.reportedMicros > 0 -> usd(u.reportedMicros)
        u.estimatedMicros > 0 -> c.getString(R.string.l10n_fin_b_about, usd(u.estimatedMicros))
        else -> c.getString(R.string.l10n_fin_b_not_reported)
    }

    fun period(c: Context, u: UsageCounters, timeOnly: Boolean): String {
        if (u.calls == 0L) return c.getString(R.string.l10n_fin_b_no_calls)
        val parts = mutableListOf(calls(c, u.calls))
        if (!timeOnly) {
            if (u.audioMs > 0) parts += duration(u.audioMs)
            val tokens = u.inputTokens + u.outputTokens
            if (tokens > 0) parts += c.getString(R.string.l10n_fin_b_tokens, numbers.format(tokens))
            if (u.credits > 0) parts += c.getString(R.string.l10n_fin_b_about_credits, numbers.format(u.credits))
            parts += cost(c, u)
        }
        if (u.failures > 0) parts += c.getString(R.string.l10n_fin_b_failed, numbers.format(u.failures))
        if (!timeOnly && u.maybePaidMicros > 0) parts += c.getString(R.string.l10n_fin_b_maybe_charged, usd(u.maybePaidMicros))
        return parts.joinToString(" · ")
    }

    fun balance(c: Context, b: BalanceSnapshot, zone: ZoneId): String {
        val checked = c.getString(R.string.l10n_fin_b_checked, Instant.ofEpochMilli(b.fetchedAt).atZone(zone).format(DateTimeFormatter.ofPattern("HH:mm", locale)))
        val parts = mutableListOf<String>()
        if (b.unit == BalanceClient.UNIT_CREDITS) {
            parts += if (b.cap != null) c.getString(R.string.l10n_fin_b_credits_of, numbers.format(b.used ?: 0), numbers.format(b.cap)) else c.getString(R.string.l10n_fin_b_credits_used, numbers.format(b.used ?: 0))
            b.resetsAt?.let { parts += c.getString(R.string.l10n_fin_b_resets, Instant.ofEpochMilli(it).atZone(zone).format(DateTimeFormatter.ofPattern("MMM d", locale))) }
        } else {
            parts += if (b.cap != null) c.getString(R.string.l10n_fin_b_used_of_limit, usd(b.used ?: 0), usd(b.cap)) else c.getString(R.string.l10n_fin_b_used, usd(b.used ?: 0))
            parts += if (b.remaining != null) c.getString(R.string.l10n_fin_b_left, usd(b.remaining)) else c.getString(R.string.l10n_fin_b_no_limit)
        }
        return (parts + checked).joinToString(" · ")
    }

    /** The word for a stored status. The stored values stay as they are; one this build does not know is shown as stored. */
    private fun statusLabel(c: Context, status: String): String = when (status) {
        "failed" -> c.getString(R.string.usage_call_failed)
        "cancelled" -> c.getString(R.string.usage_call_cancelled)
        "rejected" -> c.getString(R.string.usage_call_rejected)
        else -> status
    }

    /** "14:02 · Speech · Groq · whisper-large-v3 · 30 s · about $0.001 · 1.2 s". Your server and this phone show time only. */
    fun recentLine(c: Context, row: RecentCall, name: String, zone: ZoneId, now: Long): String {
        val call = row.call
        val at = Instant.ofEpochMilli(row.at).atZone(zone)
        val sameDay = at.toLocalDate() == Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val time = at.format(DateTimeFormatter.ofPattern(if (sameDay) "HH:mm" else "MMM d HH:mm", locale))
        val timeOnly = call.route == RouteType.ON_DEVICE.name || call.route == RouteType.PAIRED_SERVER.name
        val parts = mutableListOf(time, UsageReport.featureLabel(c, call.feature), name, call.model)
        if (!timeOnly) {
            val tokens = (call.inputTokens ?: 0) + (call.outputTokens ?: 0)
            val audio = call.audioMs ?: 0
            if (audio > 0) parts += duration(audio) else if (tokens > 0) parts += c.getString(R.string.l10n_fin_b_tokens, numbers.format(tokens))
            parts += when {
                call.costMicros == null -> c.getString(R.string.l10n_fin_b_not_reported)
                call.maybePaid -> c.getString(R.string.l10n_fin_b_maybe_charged, usd(call.costMicros))
                call.costSource == "reported" -> usd(call.costMicros)
                call.costSource == "estimated" -> c.getString(R.string.l10n_fin_b_about, usd(call.costMicros))
                else -> c.getString(R.string.l10n_fin_b_not_reported)
            }
        }
        if (call.status != "ok") parts += statusLabel(c, call.status)
        parts += latency(call.latencyMs)
        return parts.joinToString(" · ")
    }
}
