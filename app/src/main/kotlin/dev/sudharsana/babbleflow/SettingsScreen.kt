package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.AppTopBar
import dev.sudharsana.babbleflow.ui.components.ChooserOption
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.SettingsChooser
import dev.sudharsana.babbleflow.ui.components.ToneBadge
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SectionTone
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.SwitchRow
import dev.sudharsana.babbleflow.ui.theme.Spacing
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The one-line current value shown under each Settings row. Pure, so it is easy to test. */
internal class SettingsSummary(
    val speechModels: String,
    val languages: String,
    val providers: String,
    val polishStyle: String,
    val snippetsOn: Boolean,
    val speechFlow: String,
    val instructions: String,
    val dictionary: String,
    val commands: String,
    val floatingMic: String,
    val bubble: String,
    val setup: String,
    val server: String,
    val backup: String,
    val voiceKeyboard: String,
    /** The status board lines, one per step of a recording's path. */
    val speech: String,
    val polishing: String,
    val writing: String,
    val typing: String,
    val advanced: String,
)

/** Turns a server model id such as "whisper-large-v3" into "Whisper large v3". */
internal fun friendlyModelName(id: String): String =
    id.replace('-', ' ').replace('_', ' ').trim().replaceFirstChar { it.uppercase() }

/**
 * The name of what a step runs, for [SpeechFlows.choice]: the model a phone step names, installed or not (empty when none is chosen, and with a
 * captured [language] a step that names no model follows the model the pick rule gives for it, the one to download when none installed serves it), or a connection step's connection name.
 * Null when it cannot be named, so a caller falls back to its own words.
 */
internal fun speechStepName(c: Context, step: FlowStep, language: String? = null): String? = when {
    // With a captured language a step that names no model follows the pick rule alone: the model to download when none installed serves the
    // language, never `model_name`, which may be installed and still not serve it.
    step.isPhone && language != null && step.model.isBlank() -> (ModelForLanguage.pickInstalled(c, language) ?: ModelForLanguage.toDownload(c, language))?.name
    step.isPhone -> MODEL_CATALOG.firstOrNull { it.archive == step.model.ifBlank { c.appPrefs().getString("model_name", "").orEmpty() } }?.name
    else -> Connections.get(c, step.target)?.let { speechProfile(it, step).name }
}

/** A model's name for a status line: the parenthetical ("(multilingual)") is detail for the model library. */
private fun shortName(name: String) = name.substringBefore(" (")

/** The words for a first step that cannot run: no model, a model to download, no phone engine, or a service that needs setup. Null when none apply. */
internal fun speechProblemLine(c: Context, out: SpeechChoiceOutput): String? = when (out.status) {
    SpeechStatus.NEEDS_MODEL -> phoneProblemLine(c, out.firstName)
    SpeechStatus.PHONE_UNSUPPORTED -> c.getString(R.string.phone_speech_unsupported_short)
    SpeechStatus.NEEDS_KEY -> c.getString(R.string.flow_reason_setup, out.firstName)
    else -> null
}

/** "No model chosen yet", or the model's name over "Download needed" when one is chosen and not on the phone yet. */
private fun phoneProblemLine(c: Context, modelName: String): String =
    if (modelName.isBlank()) c.getString(R.string.settings_speech_model_none) else "${shortName(modelName)} · ${c.getString(R.string.phone_status_needs_model)}"

/** The title of the mixed state, no card marked: the first step's name, then "and 2 more". A phone step reads "On my phone". */
internal fun speechMixedTitle(c: Context, out: SpeechChoiceOutput): String {
    val first = if (out.firstClass == StepClass.PHONE) c.getString(R.string.settings_speech_choice_phone) else shortName(out.firstName)
    return if (out.more > 0) c.getString(R.string.settings_speech_choice_more, first, out.more) else first
}

/** The title of the card the function marks, or the mixed title when no card is marked, or the words for a flow that holds nothing to run. */
internal fun speechChoiceTitle(c: Context, out: SpeechChoiceOutput): String = when (out.card) {
    SpeechCard.PHONE -> c.getString(R.string.settings_speech_choice_phone)
    SpeechCard.CLOUD -> c.getString(R.string.settings_speech_choice_cloud)
    SpeechCard.SERVER -> c.getString(R.string.settings_speech_choice_server)
    null -> if (out.first != null) speechMixedTitle(c, out)
    else c.getString(if (out.status == SpeechStatus.NEEDS_OK) R.string.settings_speech_choice_needs_ok else R.string.settings_writing_not_set)
}

/** The Speech line of the status board, from the function's answer. */
internal fun speechChoiceLine(c: Context, out: SpeechChoiceOutput): String = when (out.card) {
    SpeechCard.PHONE ->
        if (out.status == SpeechStatus.READY) c.getString(if (out.lockedByPhoneOnly) R.string.settings_speech_on_phone_only else R.string.settings_speech_on_phone, shortName(out.firstName))
        else speechProblemLine(c, out).orEmpty()
    SpeechCard.CLOUD ->
        if (out.status == SpeechStatus.READY) "${c.getString(R.string.settings_speech_choice_cloud)} · ${out.firstName}" else speechProblemLine(c, out).orEmpty()
    SpeechCard.SERVER ->
        if (out.status == SpeechStatus.READY) c.getString(R.string.settings_speech_choice_server) else speechProblemLine(c, out).orEmpty()
    null -> speechChoiceTitle(c, out) + (speechProblemLine(c, out)?.takeIf { out.first != null }?.let { " · $it" }.orEmpty())
}

/**
 * The line of Advanced's "Models on this phone" row: the model when the phone runs here, the problem when a phone step in the flow cannot, the words
 * of the Speech choice when the effective list is empty (nothing handles speech, so no service is named), else who handles speech.
 */
internal fun speechModelsLine(c: Context, out: SpeechChoiceOutput): String = when {
    out.first == null -> speechChoiceTitle(c, out)
    out.phone != null && out.phoneRuns -> c.getString(R.string.settings_speech_on_phone, shortName(out.phoneName))
    out.phone != null -> if (out.phoneSupported) phoneProblemLine(c, out.phoneName) else c.getString(R.string.phone_speech_unsupported_short)
    else -> c.getString(R.string.settings_speech_not_in_use, out.runsName.ifBlank { out.firstName }.ifBlank { c.getString(R.string.settings_speech_connection_unnamed) })
}

internal fun settingsSummary(c: Context, prefs: SharedPreferences): SettingsSummary {
    // One function says where speech runs, for the language used last when the pair is on.
    val pair = LanguagePair.current(c)
    val speech = SpeechFlows.choice(c, pair?.last)
    val speechModels = speechModelsLine(c, speech)
    val languageCodes = TranscriptionLanguages.saved(prefs)
    val languages = if (languageCodes.isEmpty()) c.getString(R.string.settings_speech_languages_auto) else languageCodes.joinToString { TranscriptionLanguages.displayName(it) }
    val polishing = PolishFlows.load(c).enabled
    val phoneOnly = PhoneOnly.isOn(c)
    val polishPaused = polishing && phoneOnly && !CleanupRouting.phoneStepRuns(c)
    val runStep = speech.runs ?: speech.first
    val speechRoute = when {
        runStep == null -> c.getString(R.string.settings_speech_route_connection)
        runStep.isPhone -> c.getString(R.string.settings_speech_route_phone)
        else -> (if (speech.runs != null) speech.runsName else speech.firstName).ifBlank { c.getString(R.string.settings_speech_route_connection) }
    }
    val providers = c.getString(
        R.string.settings_more_connections_summary, speechRoute,
        c.getString(if (polishPaused) R.string.settings_polishing_state_paused else if (polishing) R.string.settings_polishing_state_on else R.string.settings_polishing_state_off),
    )
    val speechLine = speechChoiceLine(c, speech)
    val words = Dictionary.load(prefs).size
    val commandsOn = prefs.getBoolean("voice_commands_enabled", false)
    // The pause switch is a preference that defaults to on; the floating mic only exists while the Android accessibility service is on too.
    val serviceOn = FloatingMicSetup.enabled(c)
    val masterOn = prefs.getBoolean("service_master_enabled", true)
    val percent = BubbleSize.preferencePercent(prefs.getInt(BubbleSize.PREFERENCE_KEY, BubbleSize.DEFAULT_PERCENT))
    val seeThrough = BubbleOpacity.seeThroughPercent(prefs.getInt(BubbleOpacity.PREFERENCE_KEY, BubbleOpacity.DEFAULT_PERCENT))
    val side = c.getString(if (prefs.getBoolean(BubbleSize.ON_LEFT_KEY, false)) R.string.settings_typing_side_left else R.string.settings_typing_side_right)
    val progress = setupProgress(c, prefs)
    // Real pairing only: the legacy server_* prefs are a mirror of the flow's first step and name a cloud provider as often as a server.
    val pairedServer = Connections.get(c, PAIRED_SERVER_ID)?.takeIf { it.kind == ConnectionKind.PAIRED }
    val lastBackup = prefs.getLong("last_file_backup", 0)
    val keyboardStatus = ImeSetup.status(c)
    return SettingsSummary(
        speechModels = speechModels,
        languages = languages,
        providers = providers,
        polishStyle = PolishStyleCopy.summary(c, PolishStyles.storedId(c), PolishStyles.read(c)),
        snippetsOn = prefs.getBoolean(SnippetPrefs.ENABLED, SnippetPrefs.DEFAULT_ENABLED),
        speechFlow = flowSummary(c, SpeechFlows.load(c), Connections.all(c), SpeechFlows.phoneModelAvailable(c)),
        instructions = c.getString(if (prefs.getString("custom_instructions", "").orEmpty().isBlank()) R.string.settings_writing_instructions_unset else R.string.settings_writing_instructions_saved),
        dictionary = c.getString(R.string.settings_typing_dictionary_summary, words),
        commands = c.getString(if (commandsOn) R.string.settings_typing_commands_on else R.string.settings_typing_commands_off),
        floatingMic = if (!serviceOn) c.getString(R.string.settings_floating_mic_off) else c.getString(if (masterOn) R.string.settings_typing_floating_on else R.string.settings_typing_floating_paused),
        bubble = c.getString(R.string.settings_typing_bubble_summary, percent, seeThrough, side),
        setup = if (progress.done >= progress.total) c.getString(R.string.settings_more_setup_all, progress.total) else c.getString(R.string.settings_more_setup_progress, progress.done, progress.total),
        server = if (pairedServer != null) c.getString(R.string.settings_more_server_paired, friendlyModelName(SpeechFlows.load(c).steps.firstOrNull { it.target == PAIRED_SERVER_ID }?.model?.takeIf { it.isNotBlank() } ?: PAIRED_DEFAULT_MODEL)) else c.getString(R.string.settings_more_server_unpaired),
        backup = if (lastBackup > 0) {
            c.getString(R.string.settings_more_backup_last, Instant.ofEpochMilli(lastBackup).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.getDefault())))
        } else c.getString(if (flavorCloudBackup(c) != null) R.string.settings_more_backup_none else R.string.settings_more_backup_none_local),
        voiceKeyboard = voiceKeyboardSummary(c, keyboardStatus),
        speech = "$speechLine · $languages",
        polishing = if (polishPaused) c.getString(R.string.settings_polishing_paused) else if (polishing) PolishStyleCopy.summary(c, PolishStyles.storedId(c), PolishStyles.read(c)) else c.getString(R.string.settings_polishing_off),
        writing = writingSummary(c),
        typing = c.getString(
            R.string.settings_typing_summary,
            c.getString(if (keyboardStatus == ImeStatus.OFF) R.string.settings_state_off else R.string.settings_state_on),
            c.getString(if (serviceOn && masterOn) R.string.settings_state_on else R.string.settings_state_off),
        ),
        advanced = c.getString(R.string.settings_board_advanced_helper),
    )
}

/**
 * The one line for the Writing step, shared by the status board and the Writing screen so both say the same for the same state: the chosen
 * connection and its model; "Paired server" when none is chosen and a server is paired; "Missing connection" when the choice points at a
 * connection that is gone; otherwise "Not set up". Writing never runs on its own.
 */
internal fun writingSummary(c: Context): String {
    val choice = WritingChoices.load(c)
    val target = choice?.target.orEmpty()
    val connection = Connections.all(c).firstOrNull { it.id == target && it.supports(Task.WRITING) }
    return when {
        connection != null -> c.getString(R.string.settings_writing_connection_summary, connection.name, choice?.model.orEmpty().ifBlank { c.getString(R.string.settings_writing_choose_model) })
        target.isNotEmpty() -> c.getString(R.string.settings_writing_missing)
        Connections.get(c, PAIRED_SERVER_ID) != null -> c.getString(R.string.settings_writing_paired_summary)
        else -> c.getString(R.string.settings_writing_not_set)
    }
}

internal fun voiceKeyboardSummary(c: Context, status: ImeStatus): String = c.getString(
    when (status) {
        ImeStatus.OFF -> R.string.settings_typing_keyboard_off
        ImeStatus.ENABLED -> R.string.settings_typing_keyboard_enabled
        ImeStatus.CURRENT -> R.string.settings_typing_keyboard_current
    },
)

/** The status board: On this phone only, then one row per step of a recording's path, each showing its current choice. */
@Composable internal fun SettingsScreen(
    c: Context, prefs: SharedPreferences, revision: Int, navigate: (String) -> Unit,
) {
    val summary = remember(revision) { settingsSummary(c, prefs) }
    Column(Modifier.fillMaxSize()) {
    AppTopBar(c.getString(R.string.routes_title_settings))
    Box(Modifier.weight(1f)) {
    SettingsColumn {
        Section(c.getString(R.string.settings_board_privacy_title), tone = SectionTone.CAPTURE, icon = Icons.Rounded.Lock, style = GroupStyle.Primary) {
            val phoneOnly by PhoneOnly.state.collectAsState()
            val backup = remember(phoneOnly) { phoneOnly && googleBackupConnected(c) }
            SwitchRow(
                c.getString(R.string.vk_phone_only),
                c.getString(if (phoneOnly && backup) R.string.po_stays_backup else if (phoneOnly) R.string.po_stays else R.string.po_settings_off),
                phoneOnly, { PhoneOnly.set(c, it) }, Modifier.testTag("settings-phone-only"), divider = false,
            )
            LearnMoreSettings(c.getString(R.string.po_help))
        }

        Section(c.getString(R.string.settings_board_title), style = GroupStyle.Primary) {
            for ((index, step) in SettingsBoard.primarySteps.withIndex()) {
                val (tone, icon) = SettingsBoard.badge(step)
                NavRow(
                    c.getString(Routes.destination(step).titleRes), summary.line(step), { navigate(step) },
                    Modifier.testTag("settings-step-$step"), divider = index < SettingsBoard.primarySteps.lastIndex,
                    leading = { ToneBadge(tone, icon, Modifier.testTag("settings-badge-$step"), size = 36.dp) },
                )
            }
        }

        Section(label = "", style = GroupStyle.Primary) {
            for ((index, step) in SettingsBoard.secondarySteps.withIndex()) {
                val (tone, icon) = SettingsBoard.badge(step)
                NavRow(
                    c.getString(Routes.destination(step).titleRes), summary.line(step), { navigate(step) },
                    Modifier.testTag("settings-step-$step"), divider = index < SettingsBoard.secondarySteps.lastIndex,
                    leading = { ToneBadge(tone, icon, Modifier.testTag("settings-badge-$step"), size = 36.dp) },
                )
            }
        }
    }
    }
    }
}

/** The board rows in the order a recording travels, then More and Advanced. */
internal object SettingsBoard {
    val primarySteps: List<String> = listOf(Routes.SPEECH, Routes.POLISHING, Routes.TYPING)
    val secondarySteps: List<String> = listOf(Routes.MORE, Routes.ADVANCED)
    val steps: List<String> = primarySteps + secondarySteps

    /**
     * The one badge a board row carries, in its leading slot: a role colour and a glyph of its own, so no icon repeats on the page.
     * The step pages below it carry no badge (docs/UI-THEME.md: a coloured section has its badge once).
     */
    fun badge(step: String): Pair<SectionTone, ImageVector> = when (step) {
        Routes.SPEECH -> SectionTone.CAPTURE to Icons.Rounded.Mic
        Routes.POLISHING -> SectionTone.WRITING to Icons.Rounded.AutoAwesome
        Routes.WRITING -> SectionTone.WRITING to Icons.Rounded.Edit
        Routes.TYPING -> SectionTone.CAPTURE to Icons.Rounded.Keyboard
        Routes.ADVANCED -> SectionTone.NEUTRAL to Icons.Rounded.Tune
        else -> SectionTone.NEUTRAL to Icons.Rounded.MoreHoriz
    }
}

/** The one line the board shows under [step]. More has no choice of its own. */
internal fun SettingsSummary.line(step: String): String? = when (step) {
    Routes.SPEECH -> speech
    Routes.POLISHING -> polishing
    Routes.WRITING -> writing
    Routes.TYPING -> typing
    Routes.ADVANCED -> advanced
    else -> null
}

/** One handed use: where the voice keyboard sits in portrait. Saved at once; the keyboard reads it each time it opens. */
@Composable internal fun KeyboardPositionRow(prefs: SharedPreferences) {
    var dock by remember { mutableStateOf(KeyboardDock.read(prefs)) }
    val options = listOf(
        KeyboardDock.LEFT to stringResource(R.string.settings_typing_position_left),
        KeyboardDock.CENTER to stringResource(R.string.settings_typing_position_centre),
        KeyboardDock.RIGHT to stringResource(R.string.settings_typing_position_right),
    ).map { (value, label) -> ChooserOption(value.wire, label, "dock-${value.wire}") }
    Column(Modifier.padding(top = Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
        Text(stringResource(R.string.settings_typing_position_title), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        Text(
            stringResource(R.string.settings_typing_position_hint),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SettingsChooser(
            options, dock.wire, { wire -> KeyboardDock.parse(wire).let { dock = it; KeyboardDock.write(prefs, it) } },
            Modifier.testTag("keyboard-position"),
        )
    }
}

/**
 * The Appearance preference. The stored value is data and stays exactly "System", "Light" or "Dark" in every language (the app shell and
 * [dev.sudharsana.babbleflow.ui.theme.appearanceIsDark] read it); only the label on the chip follows the phone's language.
 */
internal object AppearanceChoice {
    const val PREF = "appearance"
    const val SYSTEM = "System"
    const val LIGHT = "Light"
    const val DARK = "Dark"

    /** Every value the preference may hold, in chip order. */
    val STORED: List<String> = listOf(SYSTEM, LIGHT, DARK)

    fun label(c: Context, value: String): String = c.getString(
        when (value) {
            LIGHT -> R.string.settings_more_appearance_light
            DARK -> R.string.settings_more_appearance_dark
            else -> R.string.settings_more_appearance_system
        },
    )

    fun options(c: Context): List<dev.sudharsana.babbleflow.ui.components.ChooserOption> =
        STORED.map { dev.sudharsana.babbleflow.ui.components.ChooserOption(it, label(c, it)) }
}

/** The Appearance chips. Labels follow the phone's language; picking one stores the matching [AppearanceChoice.STORED] value. */
@Composable internal fun AppearanceChooser(c: Context, prefs: SharedPreferences) {
    SettingsChooser(
        AppearanceChoice.options(c), prefs.getString(AppearanceChoice.PREF, AppearanceChoice.SYSTEM),
        { prefs.edit().putString(AppearanceChoice.PREF, it).apply() }, Modifier.testTag("settings-appearance"),
    )
}
