package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.Card
import dev.sudharsana.babbleflow.ui.components.ChoiceChip
import dev.sudharsana.babbleflow.ui.components.EmptyState
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.SectionTone
import dev.sudharsana.babbleflow.ui.components.ToneBadge
import dev.sudharsana.babbleflow.ui.components.localizedContext
import dev.sudharsana.babbleflow.ui.components.topBarLift
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** The one quiet card in Insights that opens the recap. */
@Composable internal fun PeriodRecapCard(period: RecapPeriod, onOpen: () -> Unit) {
    val ctx = localizedContext()
    Card {
        ListRow(
            stringResource(R.string.routes_title_recap), Modifier.testTag("insight-period-recap"),
            supporting = recapPeriodName(ctx, period), supportingMaxLines = Int.MAX_VALUE, divider = false, onClick = onOpen,
            leading = { ToneBadge(SectionTone.INSIGHTS, null) },
            trailing = { Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) },
        )
    }
}

/** What the page shows: the periods that exist, the figures of the chosen one and the choice they were worked out for. */
private data class RecapPage(val periods: RecapPeriods, val figures: RecapFigures?, val asked: Pair<String, String>, val epoch: Long)

/**
 * The recap of one month or year, worked out on the phone from saved notes; nothing of it is stored. It counts all the person's own saved
 * dictations, whatever Insights is filtered to. [now] and [zone] default to the real clock; tests pass fixed values.
 */
@Composable internal fun RecapScreen(
    c: Context, prefs: SharedPreferences, entries: List<TranscriptEntry>, loading: Boolean, error: String,
    now: Instant? = null, zone: ZoneId = ZoneId.systemDefault(),
    /** Changes when the app is resumed, so the page reads the day again. */
    revision: Int = 0, work: CoroutineDispatcher = Dispatchers.Default,
    draw: (Context, RecapPictureText, ColorScheme) -> Bitmap = ::drawRecapPicture,
    /** The history number read together with [entries]. A picture of notes that were cleared since is never written. */
    loadedEpoch: Long? = null,
    unreadable: Int = 0,
) {
    // Empty until the person picks: the page then follows the card's lead period.
    var kind by rememberSaveable { mutableStateOf("") }
    var picked by rememberSaveable { mutableStateOf("") }
    var page by remember { mutableStateOf<RecapPage?>(null) }
    val typing = prefs.getInt("insights_typing_wpm", DEFAULT_TYPING_WPM)
    val today = (now ?: Instant.now()).atZone(zone).toLocalDate()
    val epoch = loadedEpoch ?: remember(entries) { recapEpoch(c) }
    // A newer choice cancels the calculation in hand: it then stops between steps and its figures are never shown.
    LaunchedEffect(entries, kind, picked, typing, today, zone, revision, epoch) {
        // The choice is taken now: the calculation must work out what was asked, not what the chips say by the time it runs.
        val asked = kind to picked
        val (wantKind, wantStart) = asked
        page = withContext(work) {
            val at = now ?: Instant.now()
            val periods = PeriodRecaps.periods(entries, at, zone)
            val lead = periods.lead
            val grain = InsightGrain.entries.firstOrNull { it.name == wantKind } ?: lead?.grain
                ?: if (periods.months.isNotEmpty()) InsightGrain.MONTH else InsightGrain.YEAR
            val list = periods.of(grain).ifEmpty { periods.months.ifEmpty { periods.years } }
            val period = list.firstOrNull { it.start.toString() == wantStart } ?: list.firstOrNull { it == lead } ?: list.firstOrNull()
            ensureActive()
            RecapPage(periods, period?.let { PeriodRecaps.figures(entries, it, at, zone, typing) }, asked, epoch)
        }
    }
    val scroll = rememberScrollState()
    Column(
        Modifier.topBarLift(scroll).fillMaxSize().verticalScroll(scroll)
            .padding(horizontal = Spacing.gutter).padding(top = Spacing.s16, bottom = Spacing.s24),
        verticalArrangement = Arrangement.spacedBy(Spacing.s16),
    ) {
        val shown = page
        val figures = shown?.figures
        // The figures and the picture to share leave these notes out, so it is said above them.
        UnreadableNotesLine(unreadable, "recap-unreadable")
        when {
            error.isNotBlank() -> {
                Text(error, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.error)
                MutedText(stringResource(R.string.insx_error_history))
            }
            shown == null || (loading && figures == null) -> LinearProgressIndicator(Modifier.fillMaxWidth())
            figures == null -> EmptyState(
                pluralStringResource(R.plurals.recap_empty_body, RECAP_MIN_NOTES, RECAP_MIN_NOTES), title = stringResource(R.string.recap_empty_title),
                icon = Icons.Rounded.BarChart, tone = SectionTone.INSIGHTS, modifier = Modifier.testTag("recap-empty"),
            )
            else -> {
                val period = figures.period
                // The figures below still belong to the last choice until the new ones land.
                val stale = shown.asked != kind to picked
                if (stale) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("recap-loading"))
                if (shown.periods.months.isNotEmpty() && shown.periods.years.isNotEmpty()) {
                    Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                        listOf(InsightGrain.MONTH, InsightGrain.YEAR).forEach {
                            ChoiceChip(stringResource(it.labelRes), period.grain == it, { kind = it.name; picked = "" }, Modifier.testTag("recap-kind-${it.name}"))
                        }
                    }
                }
                RecapStepper(shown.periods.of(period.grain), period) { kind = it.grain.name; picked = it.start.toString() }
                Column(Modifier.alpha(if (stale) 0.4f else 1f), verticalArrangement = Arrangement.spacedBy(Spacing.s16)) {
                    RecapFiguresBody(figures)
                    RecapPictureSection(c, figures, shown.epoch, !stale, draw)
                }
            }
        }
    }
}

/** Steps through the periods that have a recap, so no step lands on an empty one. */
@Composable private fun RecapStepper(list: List<RecapPeriod>, period: RecapPeriod, onPick: (RecapPeriod) -> Unit) {
    val ctx = localizedContext()
    val noun = stringResource(period.grain.nounRes)
    val index = list.indexOf(period)
    val older = list.getOrNull(index + 1)
    val newer = if (index > 0) list[index - 1] else null
    val olderText = stringResource(R.string.insx_prev_period, noun, older?.let { recapPeriodName(ctx, it) }.orEmpty())
    val newerText = stringResource(R.string.insx_next_period, noun, newer?.let { recapPeriodName(ctx, it) } ?: stringResource(R.string.insx_period_latest, noun))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton({ older?.let(onPick) }, Modifier.size(48.dp).testTag("recap-previous"), enabled = older != null) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, olderText)
        }
        Text(
            recapPeriodName(ctx, period),
            Modifier.weight(1f).testTag("recap-period").semantics { heading(); liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center,
        )
        IconButton({ newer?.let(onPick) }, Modifier.size(48.dp).testTag("recap-next"), enabled = newer != null) {
            Icon(Icons.AutoMirrored.Rounded.ArrowForward, newerText)
        }
    }
}

@Composable private fun RecapFiguresBody(figures: RecapFigures) {
    val ctx = localizedContext()
    figures.savedMs?.let { saved ->
        Column(Modifier.testTag("recap-saved").semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
            Text(
                ctx.getString(R.string.insights_head_saved_past, insightDuration(ctx, saved)),
                style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface,
            )
            MutedText(stringResource(R.string.insights_saved_note, figures.typingWpm))
        }
    }
    Card {
        recapRows(ctx, figures).forEach { row -> ValueRow(row.label, row.value, tag = "recap-${row.tag}") }
    }
    recapChangeLine(ctx, figures)?.let { MutedText(it, Modifier.testTag("recap-change")) }
}

/** A drawn picture, the words in it and the history it was drawn from. */
private data class Drawn(val text: RecapPictureText, val picture: Bitmap, val epoch: Long)

/** The picture as it will be sent, and the button that sends that same picture. */
@Composable private fun RecapPictureSection(
    c: Context, figures: RecapFigures,
    /** The history number the figures were worked out from. */
    epoch: Long,
    /** False while the figures above still belong to the last choice. */
    current: Boolean, draw: (Context, RecapPictureText, ColorScheme) -> Bitmap,
) {
    val ctx = localizedContext()
    val scheme = MaterialTheme.colorScheme
    val locale = LocalConfiguration.current.locales[0]
    var drawn by remember { mutableStateOf<Drawn?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var failed by remember(figures) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var sharing by remember { mutableStateOf(false) }
    LaunchedEffect(figures, epoch, scheme, locale, attempt) {
        drawn = null
        failed = false
        drawn = withContext(Dispatchers.Default) {
            runCatching { recapPictureText(ctx, figures).let { Drawn(it, draw(ctx, it, scheme), epoch) } }.getOrNull()
        }
        if (drawn == null) failed = true
    }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s12)) {
        Text(
            stringResource(R.string.recap_picture_heading), Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface,
        )
        drawn?.let { (text, picture, _) ->
            val image = remember(picture) { picture.asImageBitmap() }
            Image(
                image, text.description,
                Modifier.align(Alignment.CenterHorizontally).widthIn(max = PREVIEW_MAX_WIDTH).fillMaxWidth()
                    .aspectRatio(RECAP_PICTURE_WIDTH.toFloat() / RECAP_PICTURE_HEIGHT).testTag("recap-picture"),
                contentScale = ContentScale.Fit,
            )
        }
        MutedText(stringResource(R.string.recap_picture_note))
        PrimaryButton(
            stringResource(R.string.recap_share_picture),
            {
                // After a picture that could not be drawn, the button draws it again.
                val shown = drawn ?: run { attempt++; return@PrimaryButton }
                sharing = true
                failed = false
                scope.launch {
                    failed = !shareRecapPicture(c, shown.picture, ctx.getString(R.string.recap_share_picture), shown.epoch)
                    sharing = false
                }
            },
            Modifier.fillMaxWidth().testTag("recap-share"), enabled = current && !sharing && (drawn != null || failed),
        )
        if (failed) {
            Text(
                stringResource(R.string.recap_share_failed), Modifier.testTag("recap-share-failed").semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

private val PREVIEW_MAX_WIDTH = 360.dp
