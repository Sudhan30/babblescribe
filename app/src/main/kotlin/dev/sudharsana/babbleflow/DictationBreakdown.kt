package dev.sudharsana.babbleflow

import androidx.compose.ui.res.stringResource
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import dev.sudharsana.babbleflow.ui.components.CardBody
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Currency
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** One labelled value of the summary card. */
internal data class BreakdownRow(val label: String, val value: String)

/** A part, step or group of calls: a title and plain lines under it. */
internal data class BreakdownPart(val title: String, val lines: List<String>)

/**
 * Everything the breakdown sheet shows, as plain strings. It is built from a saved note's trace and the usage rows of its run.
 * It never holds the note's text, title or any word the user said: the builder never reads them.
 * [costs] is null while the usage rows are still loading.
 */
internal data class BreakdownContent(
    val title: String, val summary: List<BreakdownRow>, val speech: List<BreakdownPart>, val polish: List<BreakdownPart>,
    val costs: List<BreakdownPart>?, val costNote: String?,
)

internal object DictationBreakdown {
    /**
     * The run id a saved note keeps to find its usage rows: the take's random run id, or null for a private take (which writes no row and keeps
     * no trace) and for a take with no run. Anything that is not a plain id is dropped.
     */
    fun runIdToKeep(privateTake: Boolean, runId: String?): String? = runId?.takeIf { !privateTake && UsageSets.ID.matches(it) }

    /**
     * [calls] are the usage rows of the note's run (null while loading); [names] maps a connection id to its live name. A connection that no longer
     * exists is labelled by its kind only, as on the Usage screen. Money is shown only as the store holds it: reported, estimated or not known.
     */
    fun build(
        c: android.content.Context, entry: TranscriptEntry, calls: List<UsageCall>?, names: Map<String, String>,
        locale: Locale = Locale.getDefault(), zone: TimeZone = TimeZone.getDefault(),
    ): BreakdownContent {
        val fmt = UsageFormat(locale)
        val money = Money(c, locale)
        val rows = calls.orEmpty()
        val polishCalls = rows.filter { it.feature == "polish" }
        val stamp = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).apply { timeZone = zone }.format(Date(entry.createdAt))
        val summary = listOf(
            BreakdownRow(c.getString(R.string.l10n_st_bd_length), if (entry.durationMs > 0) fmt.duration(entry.durationMs) else c.getString(R.string.insx_fig_not_recorded)),
            BreakdownRow(c.getString(R.string.l10n_st_bd_total_time), totalTime(c, entry, fmt)),
            BreakdownRow(c.getString(R.string.l10n_st_bd_total_cost), if (calls == null) c.getString(R.string.l10n_set_usage_loading) else money.total(rows)),
        ) + listOfNotNull(
            // Measured takes only: from the user's Stop to the raw text, and to the polished text.
            entry.stopToSpeechMs?.let { BreakdownRow(c.getString(R.string.l10n_st_bd_stop_text), fmt.latency(it)) },
            entry.stopToPolishedMs?.let { BreakdownRow(c.getString(R.string.l10n_st_bd_stop_polished), fmt.latency(it)) },
        )
        val note = when {
            calls == null -> null
            entry.usageRunId == null -> c.getString(R.string.l10n_st_bd_no_link)
            rows.isEmpty() -> c.getString(R.string.l10n_st_bd_no_rows, c.getString(R.string.notes_delete_all), c.getString(R.string.l10n_set_usage_clear_button))
            else -> null
        }
        return BreakdownContent(
            stamp, summary, speechParts(c, entry, fmt), polishParts(c, entry, polishCalls, fmt),
            if (calls == null) null else costParts(c, rows, names, fmt, money), note,
        )
    }

    private fun totalTime(c: Context, entry: TranscriptEntry, fmt: UsageFormat): String {
        val speech = entry.recognitionMs
        val polish = entry.textProcessingMs
        val total = fmt.latency((speech ?: 0L) + (polish ?: 0L))
        return when {
            speech != null && polish != null -> c.getString(R.string.l10n_st_bd_time_both, total, fmt.latency(speech), fmt.latency(polish))
            speech != null -> c.getString(R.string.l10n_st_bd_time_speech, total, fmt.latency(speech))
            polish != null -> c.getString(R.string.l10n_st_bd_time_polishing, total, fmt.latency(polish))
            else -> c.getString(R.string.insx_fig_not_recorded)
        }
    }

    // Every word this sheet shows follows the phone's language: titles, summary, step lines, reason words and cost lines. The stored reason and failure codes stay as they are; only the words shown change. The note page trace has its own wording in HistoryScreen.kt.
    private fun skipLabel(c: Context, reason: String?): String = when (reason) {
        "setup_phone" -> c.getString(R.string.l10n_st_bd_skip_setup_phone)
        else -> dev.sudharsana.babbleflow.skipLabel(c, reason)
    }

    private fun failureLabel(c: Context, kind: String?): String =
        if (kind == "NO_LANGUAGE_MODEL") c.getString(R.string.l10n_st_bd_fail_no_language_model) else dev.sudharsana.babbleflow.failureLabel(c, kind)

    private fun partLabel(c: Context, r: SpeechStepRow) =
        if (r.chunkFrom == r.chunkTo) c.getString(R.string.trace_part, r.chunkFrom) else c.getString(R.string.trace_parts, r.chunkFrom, r.chunkTo)

    private fun speechParts(c: Context, entry: TranscriptEntry, fmt: UsageFormat): List<BreakdownPart> =
        entry.speechSteps.take(SpeechStepRow.MAX_ROWS).mapIndexed { i, r ->
            val later = entry.speechSteps.drop(i + 1).firstOrNull { it.outcome == SpeechStepRow.OK && it.chunkTo >= r.chunkFrom }
            val result = when (r.outcome) {
                SpeechStepRow.OK -> c.getString(R.string.l10n_st_bd_done)
                SpeechStepRow.SKIPPED -> c.getString(R.string.trace_skipped, skipLabel(c, r.failure))
                SpeechStepRow.WAITED -> c.getString(R.string.l10n_st_bd_waited)
                else -> trouble(c, r.profile, failureLabel(c, r.failure), later?.profile, r.maybePaid)
            }
            BreakdownPart(
                c.getString(R.string.l10n_st_bd_pair, partLabel(c, r), r.profile),
                listOfNotNull(
                    r.model.takeIf { it.isNotBlank() }?.let { c.getString(R.string.l10n_st_bd_model, it) },
                    if (r.audioMs > 0) c.getString(R.string.l10n_st_bd_audio, fmt.duration(r.audioMs)) else null,
                    if (r.outcome != SpeechStepRow.SKIPPED) c.getString(R.string.l10n_st_bd_time_taken, fmt.latency(r.ms)) else null,
                    c.getString(R.string.l10n_st_bd_result, result),
                ),
            )
        }

    private fun trouble(c: Context, who: String, what: String, tookOver: String?, maybePaid: Boolean): String {
        val line = if (tookOver != null) c.getString(R.string.l10n_st_bd_trouble_took_over, who, what, tookOver) else c.getString(R.string.l10n_st_bd_trouble_alone, who, what)
        return if (maybePaid) c.getString(R.string.trace_charged, line) else line
    }

    private fun polishSkipLabel(c: Context, reason: String?): String = when (reason) {
        "cloud_off" -> c.getString(R.string.trace_skip_cloud_off)
        "skipped_for_run" -> c.getString(R.string.l10n_st_bd_polish_skip_run)
        "cooling" -> c.getString(R.string.l10n_st_bd_polish_skip_cooling)
        else -> c.getString(R.string.trace_skip_other)
    }

    private fun polishParts(c: Context, entry: TranscriptEntry, calls: List<UsageCall>, fmt: UsageFormat): List<BreakdownPart> =
        entry.polishSteps.take(PolishStepRow.MAX_ROWS).mapIndexed { i, r ->
            val later = entry.polishSteps.drop(i + 1).firstOrNull { it.outcome == PolishStepRow.OK }
            val mine = if (r.connection.isEmpty()) emptyList() else calls.filter { it.connectionId == r.connection }
            val result = when (r.outcome) {
                PolishStepRow.OK -> c.resources.getQuantityString(R.plurals.l10n_st_bd_polished_sections, r.sections, r.sections)
                PolishStepRow.SKIPPED -> c.getString(R.string.trace_skipped, polishSkipLabel(c, r.failure))
                else -> trouble(c, r.profile, failureLabel(c, r.failure), later?.profile, false)
            }
            BreakdownPart(
                r.profile,
                listOfNotNull(
                    r.model.takeIf { it.isNotBlank() }?.let { c.getString(R.string.l10n_st_bd_model, it) },
                    if (r.outcome != PolishStepRow.SKIPPED) {
                        if (mine.isEmpty()) c.getString(R.string.l10n_st_bd_time_not_recorded) else c.getString(R.string.l10n_st_bd_time_taken, fmt.latency(mine.sumOf { it.latencyMs }))
                    } else null,
                    c.getString(R.string.l10n_st_bd_result, result),
                ),
            )
        }

    private fun costParts(c: android.content.Context, rows: List<UsageCall>, names: Map<String, String>, fmt: UsageFormat, money: Money): List<BreakdownPart> {
        data class Key(val feature: String, val connection: String, val kind: String, val model: String, val status: String, val failure: String?, val source: String, val maybePaid: Boolean)
        return rows.groupBy { Key(it.feature, it.connectionId, it.connectionKind, it.model, it.status, it.failure, it.costSource, it.maybePaid) }.map { (k, group) ->
            val own = k.connection == UsageReport.PHONE_ID || k.kind == "paired" || k.connection == PAIRED_SERVER_ID
            val audio = group.sumOf { it.audioMs ?: 0L }
            val tokensIn = group.sumOf { it.inputTokens ?: 0L }
            val tokensOut = group.sumOf { it.outputTokens ?: 0L }
            val credits = group.sumOf { it.credits ?: 0L }
            val micros = group.mapNotNull { it.costMicros }
            BreakdownPart(
                c.getString(R.string.l10n_st_bd_pair, UsageReport.featureLabel(c, k.feature), UsageReport.nameOf(c, k.connection, k.kind, names)),
                listOfNotNull(
                    k.model.takeIf { it.isNotBlank() }?.let { c.getString(R.string.l10n_st_bd_model, it) },
                    c.resources.getQuantityString(R.plurals.l10n_fin_b_calls, group.size, group.size.toString()),
                    c.getString(R.string.l10n_st_bd_time_taken, fmt.latency(group.sumOf { it.latencyMs })),
                    if (audio > 0) c.getString(R.string.l10n_st_bd_audio, fmt.duration(audio)) else null,
                    if (tokensIn + tokensOut > 0) c.getString(R.string.l10n_st_bd_tokens, tokensIn, tokensOut) else null,
                    when (k.status) {
                        "ok" -> null
                        "failed" -> c.getString(R.string.trace_failed, failureLabel(c, k.failure))
                        "cancelled" -> c.getString(R.string.l10n_st_lr_cancelled)
                        else -> c.getString(R.string.l10n_st_bd_status_rejected)
                    },
                    when {
                        own -> c.getString(R.string.l10n_st_bd_cost_own)
                        k.maybePaid -> micros.takeIf { it.isNotEmpty() }?.let { c.getString(R.string.l10n_st_bd_cost_maybe_about, money.usd(it.sum())) } ?: c.getString(R.string.l10n_st_bd_cost_maybe)
                        k.source == "reported" -> c.getString(R.string.l10n_st_bd_cost_line_reported, money.usd(micros.sum()))
                        k.source == "estimated" -> c.getString(R.string.l10n_st_bd_cost_line_estimated, money.usd(micros.sum()))
                        else -> c.getString(R.string.l10n_st_bd_cost_line_unknown)
                    },
                    if (credits > 0 && !own) c.getString(R.string.l10n_st_bd_credits, credits) else null,
                ),
            )
        }
    }

    /** US dollars in the phone's number style. Places follow the Usage screen: 2, 3 or 4 by size, so a small call is never shown as zero. */
    internal class Money(private val c: Context, locale: Locale) {
        private val usdFormat = NumberFormat.getCurrencyInstance(locale).apply { currency = Currency.getInstance("USD") }

        fun usd(micros: Long): String {
            val places = when { micros == 0L || micros >= 10_000 -> 2; micros >= 1_000 -> 3; else -> 4 }
            return synchronized(usdFormat) {
                usdFormat.minimumFractionDigits = places
                usdFormat.maximumFractionDigits = places
                usdFormat.format(micros / 1_000_000.0)
            }
        }

        /**
         * Reported and estimated money are added apart, never mixed: "$0.42, reported by the service", "about $0.10, estimated", or both.
         * A call that may have been charged after a failure stays out of the total. No cost at all reads "Not known". The words come from resources.
         */
        fun total(rows: List<UsageCall>): String {
            val counted = rows.filter { !it.maybePaid && it.costMicros != null }
            val reported = counted.filter { it.costSource == "reported" }
            val estimated = counted.filter { it.costSource == "estimated" }
            val credits = rows.filter { !it.maybePaid }.sumOf { it.credits ?: 0L }
            val money = when {
                reported.isNotEmpty() && estimated.isNotEmpty() ->
                    c.getString(R.string.l10n_st_bd_cost_both, usd(reported.sumOf { it.costMicros!! }), usd(estimated.sumOf { it.costMicros!! }))
                reported.isNotEmpty() -> c.getString(R.string.l10n_st_bd_cost_reported, usd(reported.sumOf { it.costMicros!! }))
                estimated.isNotEmpty() -> c.getString(R.string.l10n_st_bd_cost_estimated, usd(estimated.sumOf { it.costMicros!! }))
                else -> null
            }
            val extra = if (credits > 0) c.getString(R.string.l10n_fin_b_about_credits, credits.toString()) else null
            return when {
                money != null && extra != null -> c.getString(R.string.l10n_st_bd_cost_and_credits, money, extra)
                else -> money ?: extra ?: c.getString(R.string.l10n_st_bd_not_known)
            }
        }
    }
}

/**
 * The breakdown of one saved dictation: time and cost per part, from the note's trace and the usage rows of its run. It shows no words of the
 * note. "Open note" is the confirm action. [loadCalls] reads the usage rows off the main thread; a failed read shows the plain "not stored" note.
 */
@Composable internal fun DictationBreakdownSheet(
    c: Context, entry: TranscriptEntry, onOpenNote: () -> Unit, onClose: () -> Unit,
    loadCalls: suspend (String) -> List<UsageCall> = { id -> UsageSinks.log(c).callsForRun(id).map { it.call } },
) {
    var calls by remember(entry.id, entry.usageRunId) { mutableStateOf<List<UsageCall>?>(null) }
    val names = remember { Connections.all(c).associate { it.id to it.name.trim() } }
    LaunchedEffect(entry.id, entry.usageRunId) {
        calls = withContext(Dispatchers.IO) { entry.usageRunId?.let { id -> runCatching { loadCalls(id) }.getOrDefault(emptyList()) }.orEmpty() }
    }
    val content = remember(entry, calls, names, c) { DictationBreakdown.build(c, entry, calls, names) }
    EditorialDialog(
        content.title, onClose, stringResource(R.string.l10n_st_bd_open_note), onOpenNote, Modifier.testTag("breakdown-sheet"), dismissText = stringResource(R.string.l10n_st_bd_close),
    ) {
        Section(stringResource(R.string.l10n_st_bd_summary), style = GroupStyle.Primary) {
            CardBody(Modifier.testTag("breakdown-summary"), spacing = Spacing.s12) {
                content.summary.forEach { row ->
                    val rowDescription = stringResource(R.string.l10n_st_bd_row, row.label, row.value)
                    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = rowDescription }) {
                        Text(row.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(row.value, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
        if (content.speech.isNotEmpty()) PartsSection(stringResource(R.string.routes_title_speech), content.speech, "breakdown-speech")
        if (content.polish.isNotEmpty()) PartsSection(stringResource(R.string.routes_title_polishing), content.polish, "breakdown-polish")
        content.costs?.takeIf { it.isNotEmpty() }?.let { PartsSection(stringResource(R.string.l10n_st_bd_calls_cost), it, "breakdown-costs") }
        content.costNote?.let {
            Text(it, Modifier.testTag("breakdown-cost-note"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable private fun PartsSection(label: String, parts: List<BreakdownPart>, tag: String) {
    Section(label, style = GroupStyle.Primary) {
        CardBody(Modifier.testTag(tag), spacing = Spacing.s16) {
            parts.forEach { part ->
                Column(
                    Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = (listOf(part.title) + part.lines).joinToString(". ") },
                ) {
                    Text(part.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                    part.lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
    }
}

/** The chevron at the end of a row that opens the breakdown. Decorative: the row's own click label says what it does. */
@Composable internal fun BreakdownArrow() {
    androidx.compose.material3.Icon(
        androidx.compose.material.icons.Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
