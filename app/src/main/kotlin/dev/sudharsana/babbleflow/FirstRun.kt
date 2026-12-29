package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.LocalCardInset
import dev.sudharsana.babbleflow.ui.components.bleed
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.Card
import dev.sudharsana.babbleflow.ui.components.SectionTone
import dev.sudharsana.babbleflow.ui.components.ToneBadge
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.theme.Spacing
import java.util.Locale

/** The three ways BabbleScribe can turn speech into text. [key] is what gets stored; [route] is where the choice leads. */
internal enum class FirstRunChoice(val key: String, val route: String, val label: String) {
    PHONE("phone", Routes.MODELS, "On my phone"),
    CLOUD("cloud", Routes.PROVIDERS, "My cloud key"),
    SERVER("server", Routes.SERVER, "My GPU server"),
}

/**
 * First launch decides how speech is recognised before any pairing UI appears. The choice is stored once under
 * [KEY] and the chooser never returns on its own. Installs that already have a route, a paired server or a
 * model that is selected are treated as chosen. A downloaded model alone is not: nothing would use it yet.
 */
internal object FirstRun {
    const val KEY = "speech_choice"

    /** The cloud or server choice that was made but not yet backed by a saved connection or server. It holds no key and no address. */
    const val PENDING_KEY = "speech_choice_pending"

    fun saved(prefs: SharedPreferences): FirstRunChoice? =
        FirstRunChoice.entries.firstOrNull { it.key == prefs.getString(KEY, null) }

    /** True when the chooser should replace Home: nothing stored and nothing already set up. */
    fun needed(c: Context, prefs: SharedPreferences): Boolean {
        if (prefs.contains(KEY)) return false
        if (prefs.getString("model_name", "").orEmpty().isNotBlank()) return false
        // A model can finish installing while setup is cut short. With no model selected it is not yet a working route.
        if (prefs.getString("selected_speech_profile", "").orEmpty().isNotBlank()) return false
        if (prefs.getString("server_url", "").orEmpty().isNotBlank() || prefs.getBoolean("server_enabled", false)) return false
        // A Gemini connection made for polishing is also speech capable, but it is no speech route until a step in the flow uses it.
        val inFlow = SpeechFlows.load(c).steps.map { it.target }.toSet()
        return Connections.all(c).none { it.supports(Task.SPEECH) && (it.kind != ConnectionKind.GEMINI || it.id in inFlow) }
    }

    /** Parakeet 110M for English phones, otherwise the multilingual Whisper that the Models screen already suggests. */
    fun suggestedModel(locale: Locale = Locale.getDefault(), prefs: SharedPreferences? = null): Model {
        // With a language pair set (the "I dictate in two languages" row), the model Language 1 needs is the one setup offers, so the model step
        // never proposes a third download next to the pair's own models.
        prefs?.let { LanguagePair.read(it) }?.let { pair -> ModelForLanguage.pick(pair.first, MODEL_CATALOG, "") }?.let { return it }
        val english = locale.language == "en"
        return MODEL_CATALOG.first { if (english) it.recommended else it.archive == RECOMMENDED_ARCHIVE }
    }

    /**
     * Returns the route to open for [choice]. The phone choice stores itself and preselects a model; nothing is downloaded. A cloud or server
     * choice stores nothing that finishes First Run: it only notes the choice as pending, and [completeSaved] finishes it once a connection or
     * server is really saved. Backing out of that screen therefore leaves First Run unfinished.
     */
    fun choose(prefs: SharedPreferences, choice: FirstRunChoice, locale: Locale = Locale.getDefault()): String {
        val edit = prefs.edit()
        if (choice == FirstRunChoice.PHONE) {
            val current = MODEL_CATALOG.any { it.archive == prefs.getString("model_name", "") }
            edit.putString(KEY, choice.key).remove(PENDING_KEY).putBoolean("use_local", true)
            if (!current) edit.putString("model_name", suggestedModel(locale, prefs).archive)
        } else {
            edit.putString(PENDING_KEY, choice.key)
        }
        edit.apply()
        return choice.route
    }

    /** Records the chosen route ([choice]) and clears any pending flag. */
    fun finish(prefs: SharedPreferences, choice: FirstRunChoice) {
        prefs.edit().putString(KEY, choice.key).remove(PENDING_KEY).apply()
    }

    /**
     * Finishes a pending cloud or server [choice] after a connection or server was actually saved. Returns true when this call finished the
     * choice; false when no such choice was pending. It never writes the legacy `use_local` mirror (the speech flow owns that and resets it on
     * its next save): nothing reads the saved choice to say where speech runs, [SpeechFlows.choice] reads the flow.
     */
    fun completeSaved(prefs: SharedPreferences, choice: FirstRunChoice): Boolean {
        if (choice == FirstRunChoice.PHONE || prefs.getString(PENDING_KEY, null) != choice.key) return false
        finish(prefs, choice)
        return true
    }
}

/** The chooser. Shown full screen on first launch. */
@Composable internal fun SpeechChoiceContent(onChoose: (FirstRunChoice) -> Unit, sizeMb: Int? = null) {
    val c = LocalContext.current
    // Read again on every composition: the two language row above can set a pair, which changes the model on offer.
    val sizeMb = sizeMb ?: FirstRun.suggestedModel(prefs = c.appPrefs()).sizeMb
    var lost by remember { mutableStateOf<List<String>?>(null) }
    var saveError by remember { mutableStateOf("") }
    var choiceVersion by remember { mutableIntStateOf(0) }
    val phoneOnly by PhoneOnly.state.collectAsState()
    val out = remember(choiceVersion) { if (c.appPrefs().contains(SpeechFlows.KEY)) SpeechFlows.choice(c) else null }
    // On a fresh install the flow only holds the phone step the migration stored; nobody chose it, so no card is marked until someone does.
    val untouched = remember(choiceVersion) { out != null && FirstRun.needed(c, c.appPrefs()) }
    val choose = { choice: FirstRunChoice ->
        saveError = ""
        val names = if (choice == FirstRunChoice.PHONE && c.appPrefs().contains(SpeechFlows.KEY)) {
            SpeechFlows.switchedOffBy(c, PHONE_TARGET)
        } else emptyList()
        if (names.isEmpty()) onChoose(choice) else lost = names
    }
    lost?.let { names ->
        val saveErrorText = stringResource(R.string.l10n_fin_c_bk_save_change)
        EditorialDialog(
            stringResource(R.string.first_run_phone_only_title), onDismiss = { lost = null },
            confirmText = stringResource(R.string.first_run_phone_only_confirm),
            onConfirm = {
                lost = null
                runCatching { SpeechFlows.useFirst(c, PHONE_TARGET) }
                    .onSuccess { choiceVersion++; onChoose(FirstRunChoice.PHONE) }
                    .onFailure { saveError = saveErrorText }
            }, protectTaps = true
        ) {
            DialogText(stringResource(R.string.speech_use_switches_off, names.joinToString(", ")))
        }
    }
    SettingsColumn {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            Text(
                stringResource(R.string.first_run_title),
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                stringResource(R.string.first_run_subtitle),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (saveError.isNotBlank()) {
            dev.sudharsana.babbleflow.ui.components.InlineStatus(saveError, kind = dev.sudharsana.babbleflow.ui.components.StatusKind.Problem)
        }
        // Three separate cards, one per route. Each line says only what PRIVACY.md says about that route: on phone recognition sends no audio;
        // a cloud key sends audio to that company under its terms; a paired server gets the audio under its operator's policy.
        SpeechChoiceCards(
            selectedCard = if (untouched) null else out?.card,
            phoneSupported = NativeEngine.abiSupported(),
            sizeMb = sizeMb,
            cloudEnabled = !phoneOnly && !(out?.cloudOff ?: false),
            cloudLine = when {
                phoneOnly -> stringResource(R.string.po_stays)
                out?.cloudOff == true -> stringResource(R.string.speech_cloud_off_line)
                else -> stringResource(R.string.first_run_cloud_line)
            },
            serverEnabled = !phoneOnly,
            serverLine = if (phoneOnly) stringResource(R.string.po_stays) else stringResource(R.string.first_run_server_line),
            clickableWhenSelected = true,
            onPhone = { choose(FirstRunChoice.PHONE) },
            onCloud = { onChoose(FirstRunChoice.CLOUD) },
            onServer = { onChoose(FirstRunChoice.SERVER) },
        )
    }
}

/** The three speech route cards, shared by first run and Settings, Speech. */
@Composable internal fun SpeechChoiceCards(
    selectedCard: SpeechCard?,
    phoneSupported: Boolean,
    sizeMb: Int,
    cloudEnabled: Boolean = true,
    cloudLine: String = stringResource(R.string.first_run_cloud_line),
    serverEnabled: Boolean = true,
    serverLine: String = stringResource(R.string.first_run_server_line),
    clickableWhenSelected: Boolean = false,
    onPhone: () -> Unit,
    onCloud: () -> Unit,
    onServer: () -> Unit,
    phoneContent: (@Composable () -> Unit)? = null,
    cloudContent: (@Composable () -> Unit)? = null,
    serverContent: (@Composable () -> Unit)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s12)) {
        ChoiceCard(
            FirstRunChoice.PHONE, SectionTone.CAPTURE, Icons.Rounded.PhoneAndroid,
            stringResource(R.string.settings_speech_choice_phone),
            if (phoneSupported) stringResource(R.string.first_run_phone_line, sizeMb) else stringResource(R.string.phone_speech_unsupported),
            enabled = phoneSupported, selected = selectedCard == SpeechCard.PHONE, clickableWhenSelected = clickableWhenSelected, statusContent = phoneContent, onClick = onPhone,
        )
        ChoiceCard(
            FirstRunChoice.CLOUD, SectionTone.WRITING, Icons.Rounded.Key,
            stringResource(R.string.settings_speech_choice_cloud), cloudLine,
            enabled = cloudEnabled, selected = selectedCard == SpeechCard.CLOUD, clickableWhenSelected = clickableWhenSelected, statusContent = cloudContent, onClick = onCloud,
        )
        ChoiceCard(
            FirstRunChoice.SERVER, SectionTone.INSIGHTS, Icons.Rounded.Dns,
            stringResource(R.string.settings_speech_choice_server), serverLine,
            enabled = serverEnabled, selected = selectedCard == SpeechCard.SERVER, clickableWhenSelected = clickableWhenSelected, statusContent = serverContent, onClick = onServer,
        )
    }
}

/** One route as its own card: a tonal medallion, the name, one capability line and a chevron (or check when selected). */
@Composable internal fun ChoiceCard(
    choice: FirstRunChoice,
    tone: SectionTone,
    icon: ImageVector,
    title: String,
    line: String,
    enabled: Boolean = true,
    selected: Boolean = false,
    clickableWhenSelected: Boolean = false,
    statusContent: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    // A disabled route must not look like a button: its badge and title go quiet, the reason line stays at full strength, and TalkBack hears the reason as the state.
    val quiet = if (enabled) 1f else 0.45f
    Card(Modifier.testTag("first-run-card-${choice.key}")) {
        val inset = LocalCardInset.current
        Column {
            Row(
                Modifier.fillMaxWidth().bleed(inset).heightIn(min = 72.dp).clickable(enabled = enabled && (!selected || clickableWhenSelected), role = Role.Button, onClick = onClick)
                    .padding(horizontal = inset, vertical = Spacing.s16)
                    .semantics {
                        if (selected) this.selected = true
                        if (!enabled) stateDescription = line
                    },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s12),
            ) {
                ToneBadge(tone, icon, Modifier.alpha(quiet), size = 40.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
                    Text(title, Modifier.alpha(quiet), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                when {
                    selected -> Icon(Icons.Rounded.Check, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    enabled -> Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            statusContent?.invoke()
        }
    }
}
