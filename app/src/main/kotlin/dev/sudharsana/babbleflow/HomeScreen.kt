package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.EmptyState
import dev.sudharsana.babbleflow.ui.components.localizedContext
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SectionTone
import dev.sudharsana.babbleflow.ui.theme.Spacing
import dev.sudharsana.babbleflow.ui.theme.tabular
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId

/** The one thing Home asks the user to do next. Null when setup is complete. */
internal enum class HomeStep(@StringRes val labelRes: Int, @StringRes val headlineRes: Int) {
    CHOOSE_MODEL(R.string.l10n_su_choose_model, R.string.home_head_model),
    CHOOSE_PROVIDER(R.string.l10n_st_choose_speech_connection, R.string.home_head_connection),
    ALLOW_MICROPHONE(R.string.l10n_su_g_mic_head, R.string.home_head_mic),
    /** On this phone only is on and no speech model is installed: one tap starts the recommended download. */
    PHONE_ONLY_MODEL(R.string.home_step_download_model, R.string.home_head_download),
    /** The phone's speech model is on its way. Models shows the progress and holds the Cancel. */
    MODEL_DOWNLOADING(R.string.home_step_see_download, R.string.home_head_downloading),
    /** The download failed or paused: one tap retries it. */
    MODEL_STOPPED(R.string.share_job_retry, R.string.home_head_download_stopped);

    fun label(c: Context): String = c.getString(labelRes)
}

internal data class HomeNote(val id: String, val title: String, val meta: String)
internal data class HomeWeek(val words: Int, val notes: Int, val goal: Int)


internal data class HomeUiState(
    val step: HomeStep? = null,
    /** Empty means "no speech model" (shown from a resource), so the state holds no English. */
    val speech: String = "",
    /** Empty means automatic detection (shown from a resource). */
    val language: String = "",
    val polishing: Boolean = false,
    val recent: List<HomeNote> = emptyList(),
    val week: HomeWeek? = null,
    val error: String = "",
    /** How many notes are stored but will not open, so are not in [recent]. */
    val unreadable: Int = 0,
    /** Label for reopening a take (open recorder, resume recording, open recording, open transcript), or null. */
    @StringRes val takeLabel: Int? = null,
    /** What the recorder is doing, so the heading can follow a take. */
    val studio: StudioState = StudioState(),
    /** Offer the two ways to dictate in other apps. False by default so existing layouts are unchanged. */
    val otherApps: Boolean = false,
    /** Last week in one line, until the owner dismisses it for this week. */
    /** On this phone only. Always shown on Home, whatever else is set up. */
    val phoneOnly: Boolean = false,
    /** The step the speech chip names is this phone, so the chip opens Models; otherwise it opens Connections. */
    val speechOnPhone: Boolean = false,
    /** A polishing step on this phone still runs while On this phone only is on. */
    val phoneStepRuns: Boolean = false,
    /** A Google account backup is connected, so the card says it still runs. */
    val backupRuns: Boolean = false,
) {
    /** Setup is done and no take is open: the one state where Home offers to start recording. */
    val canRecord: Boolean get() = step == null && takeLabel == null

    /** The heading resource for the setup step, or null when Home follows the recorder or is ready. */
    @get:StringRes val headlineRes: Int? get() = step?.headlineRes

    fun headline(c: Context): String = headlineFor(c, studio)

    /** What a screen reader says for [headline]: the phase without a step counter, so a long take is not read out step by step. */
    fun announcement(c: Context): String = headlineFor(c, studio.copy(chunk = 0, section = 0))

    private fun headlineFor(c: Context, studio: StudioState): String = when {
        step != null -> c.getString(step.headlineRes)
        studio.phase == StudioPhase.RECORDING || studio.phase == StudioPhase.PROCESSING -> studioHeadline(c, studio, true)
        else -> c.getString(R.string.home_head_ready)
    }
}

/** "Today 14:02 · 1:24 · English". Duration and language drop out when unknown. */
internal fun noteMeta(c: Context, entry: TranscriptEntry, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
    val time = Instant.ofEpochMilli(entry.createdAt).atZone(zone)
    val today = now.atZone(zone).toLocalDate()
    val day = when (time.toLocalDate()) {
        today -> c.getString(R.string.day_today)
        today.minusDays(1) -> c.getString(R.string.day_yesterday)
        else -> shortDayText(time.toLocalDate())
    }
    val parts = mutableListOf("$day ${clockText(time)}")
    if (entry.durationMs > 0) parts += recordingTime(entry.durationMs)
    val languages = entry.languages.filter { it != "und" }.joinToString(" + ") { TranscriptWords.languageName(c, it) }
    if (languages.isNotBlank()) parts += languages
    return parts.joinToString(" · ")
}

/** The label for reopening the current take; a live recording opens the recorder (Resume only while paused), a finished one opens its transcript. */
@StringRes internal fun takeLabel(studio: StudioState, hasTake: Boolean = true): Int? = when {
    studio.phase == StudioPhase.READY -> R.string.home_take_open_transcript
    studio.phase == StudioPhase.RECORDING -> if (studio.paused) R.string.l10n_st_resume_recording else R.string.home_take_open_recorder
    hasTake -> R.string.notes_open_recording
    else -> null
}

internal fun homeState(
    c: Context, prefs: SharedPreferences, score: WeeklyScorecard, studio: StudioState, historyError: String,
    entries: List<TranscriptEntry>, microphone: Boolean, unreadableNotes: Int = 0,
): HomeUiState {
    // One function says where speech runs. With the language toggle on, "ready" means both pair languages have a step that can run, and the
    // model shown is the one for the last used language.
    val pair = LanguagePair.current(c)
    val speech = SpeechFlows.choice(c, pair?.last)
    val notReady = if (pair != null) listOf(pair.first, pair.second).map { SpeechFlows.choice(c, it) }.firstOrNull { it.runs == null } else speech.takeIf { it.runs == null }
    val phoneOnly = PhoneOnly.isOn(c)
    val download = if (notReady != null && (phoneOnly || notReady.first?.isPhone == true)) phoneDownload(c) else null
    val step = when {
        download != null -> if (download.stopped) HomeStep.MODEL_STOPPED else HomeStep.MODEL_DOWNLOADING
        notReady != null && phoneOnly -> HomeStep.PHONE_ONLY_MODEL
        notReady?.status == SpeechStatus.NEEDS_MODEL -> HomeStep.CHOOSE_MODEL
        notReady != null -> HomeStep.CHOOSE_PROVIDER
        !microphone -> HomeStep.ALLOW_MICROPHONE
        else -> null
    }
    val named = speech.runs ?: speech.first
    val hasTake = studio.phase in setOf(StudioPhase.RECORDING, StudioPhase.PROCESSING, StudioPhase.READY) || studio.retry
    val goal = prefs.getInt("weekly_word_goal", 1000)
    val now = Instant.now()
    return HomeUiState(
        step = step,
        // The parenthetical ("(multilingual)") is detail for the model library, not for a status line.
        // While the model is on its way there is nothing to name: "No speech model" would contradict the heading.
        speech = if (download != null && speech.runsName.isBlank() && speech.firstName.isBlank()) "" else (speech.runsName.ifBlank { speech.firstName }.ifBlank {
            c.getString(if (named?.isPhone == true) R.string.home_chip_no_model else R.string.home_chip_no_connection)
        }).substringBefore(" ("),
        // The chip opens Models when the step it names is this phone, else Connections.
        speechOnPhone = named?.isPhone == true,
        // With the pair on, Language 1 is listed first.
        language = (pair?.let { listOf(it.first, it.second) } ?: TranscriptionLanguages.saved(prefs).toList()).joinToString(" + ") { TranscriptionLanguages.displayName(it) },
        polishing = PolishFlows.load(c).enabled,
        phoneOnly = phoneOnly,
        phoneStepRuns = phoneOnly && CleanupRouting.phoneStepRuns(c),
        backupRuns = phoneOnly && googleBackupConnected(c),
        recent = entries.take(5).map { HomeNote(it.id, it.displayTitle.ifBlank { c.getString(R.string.untitled_dictation) }, noteMeta(c, it, now)) },
        week = if (score.words > 0 || score.sessions > 0 || entries.isNotEmpty()) HomeWeek(score.words, score.sessions, goal) else null,
        error = historyError,
        unreadable = unreadableNotes,
        takeLabel = takeLabel(studio, hasTake),
        studio = studio,
        otherApps = step == null && DictationOverlayService.instance == null && !prefs.getBoolean("other_apps_offer_dismissed", false) &&
            ImeSetup.status(c) == ImeStatus.OFF,
    )
}

@Composable internal fun HomeScreen(
    c: Context, prefs: SharedPreferences, revision: Int, score: WeeklyScorecard, studio: StudioState, historyError: String,
    entries: List<TranscriptEntry>, requestMic: () -> Unit, navigate: (String) -> Unit,
    openNote: (String) -> Unit = { navigate("history") },
    /** Starts a take on the app's one recorder session, the same entry the bottom mic uses. */
    onRecord: () -> Unit = {},
    unreadableNotes: Int = 0,
) {
    val microphone = remember(revision) { micGranted(c) }
    val phoneOnly by PhoneOnly.state.collectAsState()
    // Rebuilt every revision so changes made in Settings show on return.
    // The phone's language is a key too: the strings in the state are built in it.
    val language = localizedContext().resources.configuration.locales.toLanguageTags()
    // The kind of each state, not the percentage: Home says only that a download runs, stopped or finished, so progress never recomposes it.
    val downloadKinds by remember { ModelDownloader.states.map { states -> states.mapValues { it.value.javaClass } }.distinctUntilChanged() }
        .collectAsState(remember { ModelDownloader.states.value.mapValues { it.value.javaClass } })
    val ui = remember(revision, score, studio.phase, studio.retry, historyError, entries, microphone, phoneOnly, language, downloadKinds, unreadableNotes) {
        homeState(c, prefs, score, studio, historyError, entries, microphone, unreadableNotes)
    }
    // Shared files that are running, waiting or failed, so progress is visible even when notifications are off.
    val shareRows = rememberShareJobRows(c)
    // The languages dialog opens over Home, so closing it leaves the user where they were.
    var showLanguages by rememberSaveable { mutableStateOf(false) }
    if (showLanguages) PreferencesDialog(c, prefs, "languages", openModels = { navigate(Routes.models(it)) }) { showLanguages = false }
    // The recommended download asks first on mobile data, then opens Models; declining stays on Home.
    val recommendedGate = rememberSpeechDownloadGate(c) { startRecommendedDownload(c); navigate("models") }
    val retryGate = rememberSpeechDownloadGate(c) { ModelDownloader.download(c.applicationContext, it); navigate("models") }
    HomeContent(
        ui,
        onStep = {
            when (it) {
                HomeStep.CHOOSE_MODEL -> navigate("models")
                HomeStep.CHOOSE_PROVIDER -> navigate(Routes.SPEECH)
                HomeStep.ALLOW_MICROPHONE -> requestMic()
                HomeStep.PHONE_ONLY_MODEL -> recommendedGate(FirstRun.suggestedModel(prefs = prefs))
                HomeStep.MODEL_DOWNLOADING -> navigate("models")
                HomeStep.MODEL_STOPPED -> phoneDownload(c)?.let { found -> retryGate(found.model) }
            }
        },
        onPhoneOnly = { PhoneOnly.set(c, it) },
        onSpeech = { navigate(if (ui.speechOnPhone) Routes.MODELS else Routes.SPEECH) },
        onLanguage = { showLanguages = true },
        onPolishing = { navigate(Routes.POLISHING) },
        onOpenTake = { navigate("studio") },
        onRecord = onRecord,
        onMeeting = { navigate(Routes.MEETING) },
        onSeeAll = { navigate("history") },
        onNote = { openNote(it.id) },
        onWeek = { navigate("insights") },
        onOtherApps = { navigate("setup") },
        onDismissOtherApps = { prefs.edit().putBoolean("other_apps_offer_dismissed", true).apply() },
        shareRows = shareRows, onShareAction = { action, id -> ShareJobRows.perform(c, action, id) },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun HomeContent(
    ui: HomeUiState,
    onStep: (HomeStep) -> Unit = {}, onSpeech: () -> Unit = {}, onLanguage: () -> Unit = {}, onPolishing: () -> Unit = {},
    onOpenTake: () -> Unit = {}, onSeeAll: () -> Unit = {}, onNote: (HomeNote) -> Unit = {},
    onWeek: () -> Unit = {}, onOtherApps: () -> Unit = {}, onDismissOtherApps: () -> Unit = {},
    onRecord: () -> Unit = {}, onMeeting: () -> Unit = {},
    onPhoneOnly: (Boolean) -> Unit = {},
    /** Shared voice notes that are running, waiting, paused or failed. Empty draws nothing. */
    shareRows: List<ShareJobRow> = emptyList(), onShareAction: (ShareJobAction, String) -> Unit = { _, _ -> },
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Spacing.gutter).padding(top = Spacing.s16, bottom = Spacing.s24),
        verticalArrangement = Arrangement.spacedBy(Spacing.section),
    ) {
        // First and always there: the privacy switch is one tap from anywhere on Home.
        PhoneOnlyPill(
            ui.phoneOnly, onPhoneOnly, tag = "phone-only-card",
            line = stringResource(if (ui.phoneOnly && ui.backupRuns) R.string.po_stays_backup else if (ui.phoneOnly) R.string.po_stays else R.string.po_off_line),
        )

        Column(
            Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large)
                .background(MaterialTheme.colorScheme.primaryContainer).padding(Spacing.s16),
            verticalArrangement = Arrangement.spacedBy(Spacing.s8),
        ) {
            val context = localizedContext()
            val current = ui.headline(context)
            // A line already fading out keeps the lambda it was made with, so ask the latest line through state, not a captured value.
            val latest by rememberUpdatedState(current)
            // One node that stays put and changes in place, so the reader sees a change to a live region (a new Text per line would not raise one).
            // The box announces the phase alone (no step counter), once per change. The visible line is plain text the reader reads in full when touched, counter included.
            // A line fading out is hidden from the reader so only the current line is ever read.
            Box(Modifier.testTag("home-headline").semantics { liveRegion = LiveRegionMode.Polite; contentDescription = ui.announcement(context) }) {
                Crossfade(current, animationSpec = tween(180), label = "recording-headline") { headline ->
                    Text(headline, if (headline == latest) Modifier else Modifier.semantics { hideFromAccessibility() }, style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                }
            }
            val downloadStep = ui.step == HomeStep.MODEL_DOWNLOADING || ui.step == HomeStep.MODEL_STOPPED
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Spacing.s4),
                verticalArrangement = Arrangement.spacedBy(Spacing.s8),
            ) {
                listOfNotNull(
                    if (downloadStep && ui.speech.isBlank()) null else ui.speech.ifBlank { stringResource(R.string.home_chip_no_model) } to onSpeech,
                    ui.language.ifBlank { stringResource(R.string.home_chip_auto_language) } to onLanguage,
                    stringResource(if (ui.polishing && ui.phoneOnly && !ui.phoneStepRuns) R.string.settings_polishing_state_paused else if (ui.polishing) R.string.l10n_srv_seg_pol_on else R.string.l10n_srv_seg_pol_off) to onPolishing,
                ).forEach { (label, open) ->
                    AssistChip(
                        onClick = open,
                        label = { Text(label, style = MaterialTheme.typography.labelLarge) },
                        trailingIcon = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(AssistChipDefaults.IconSize)) },
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = MaterialTheme.colorScheme.surface,
                            labelColor = MaterialTheme.colorScheme.onSurface,
                        ),
                        border = null,
                    )
                }
            }
            // Exactly one filled button, whatever the state: setup, resume or open the take, or start one.
            val cta = Modifier.fillMaxWidth().padding(top = Spacing.s16)
            if (ui.step != null) {
                PrimaryButton(stringResource(ui.step.labelRes), { onStep(ui.step) }, cta.testTag("home-cta"))
            } else if (ui.takeLabel != null) {
                PrimaryButton(stringResource(ui.takeLabel), onOpenTake, cta.testTag("home-cta"))
            } else {
                PrimaryButton(
                    stringResource(R.string.insx_empty_none_action), onRecord, cta.testTag("home-cta"),
                    icon = Icons.Rounded.Mic,
                )
            }
            // A quiet text button, so the screen still has exactly one filled button.
            if (ui.step == null) TextButton(onMeeting, Modifier.fillMaxWidth().testTag("home-meeting")) { Text(stringResource(R.string.bar_mic_action_meeting)) }
        }

        ShareJobsSection(shareRows, onShareAction)

        Section(stringResource(R.string.home_recent_title), tone = SectionTone.WRITING, style = GroupStyle.Quiet, action = {
            if (ui.recent.isNotEmpty()) TextButton(onSeeAll, contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) { Text(stringResource(R.string.home_see_all), style = MaterialTheme.typography.labelLarge) }
        }) {
            when {
                ui.error.isNotBlank() -> EmptyState(ui.error, icon = null)
                // "No notes yet" would be untrue while stored notes will not open; the line below says so.
                ui.recent.isEmpty() && ui.unreadable > 0 -> Unit
                ui.recent.isEmpty() -> EmptyState(stringResource(
                    // Record cannot work until the model is here, so the line does not offer it.
                    if (ui.step == HomeStep.MODEL_DOWNLOADING || ui.step == HomeStep.MODEL_STOPPED) R.string.home_recent_empty_wait else R.string.home_recent_empty,
                ), icon = Icons.Rounded.Mic, tone = SectionTone.CAPTURE)
                else -> ui.recent.forEachIndexed { index, note ->
                    // No hairline under the last row: the section ends there.
                    ListRow(note.title, titleMaxLines = 2, supporting = note.meta, supportingMaxLines = 2, onClick = { onNote(note) }, divider = index < ui.recent.lastIndex)
                }
            }
            UnreadableNotesLine(ui.unreadable, "home-unreadable")
        }

        if (ui.week != null) {
            Section(stringResource(R.string.home_week_title), tone = SectionTone.INSIGHTS, style = GroupStyle.Quiet) { WeekRow(ui.week, onWeek) }
        }

        if (ui.otherApps) {
            Section(stringResource(R.string.home_other_apps_title), tone = SectionTone.CAPTURE, style = GroupStyle.Quiet) {
                NavRow(stringResource(R.string.settings_typing_keyboard_title), stringResource(R.string.home_other_keyboard_note), onOtherApps)
                NavRow(stringResource(R.string.settings_typing_floating_title), stringResource(R.string.home_other_floating_note), onOtherApps, divider = false)
                TextButton(onDismissOtherApps, contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) { Text(stringResource(R.string.corr_not_now), style = MaterialTheme.typography.labelLarge) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun WeekRow(week: HomeWeek, onClick: () -> Unit) {
    val format = remember { NumberFormat.getIntegerInstance() }
    val goalState = stringResource(R.string.insx_goal_percent, ((week.words.toFloat() / week.goal.coerceAtLeast(1)).coerceIn(0f, 1f) * 100).toInt())
    val summary = "${wordsLabel(localizedContext(), week.words, format.format(week.words))} · ${pluralStringResource(R.plurals.notes_week_count, week.notes, week.notes)}"
    Column(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = stringResource(R.string.home_week_open), onClick = onClick).padding(vertical = Spacing.s16).testTag("home-week-card"),
        verticalArrangement = Arrangement.spacedBy(Spacing.s12),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
                Text(summary, style = MaterialTheme.typography.bodyLarge.tabular(), color = MaterialTheme.colorScheme.onSurface)
                if (week.goal > 0) Text(stringResource(R.string.home_week_goal, format.format(week.goal)), style = MaterialTheme.typography.bodySmall.tabular(), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (week.goal > 0) {
            val fraction = (week.words.toFloat() / week.goal).coerceIn(0f, 1f)
            Box(
                Modifier.fillMaxWidth().height(6.dp).clip(MaterialTheme.shapes.small).background(MaterialTheme.colorScheme.tertiaryContainer)
                    .semantics { stateDescription = goalState },
            ) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(MaterialTheme.colorScheme.tertiary))
            }
        }
    }
}

/**
 * Starts the download of the recommended model. It changes no setting: the saved speech flow and chosen model stay as they are, and while
 * On this phone only is on a take uses any installed phone model without saving that choice ([SpeechFlows.phoneOnlyFlow]).
 */
internal fun startRecommendedDownload(c: Context) {
    ModelDownloader.download(c.applicationContext, FirstRun.suggestedModel(prefs = c.appPrefs()))
}
