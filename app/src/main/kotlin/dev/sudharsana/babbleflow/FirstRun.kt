package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.semantics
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
            SpeechFlows.selectPhone(prefs)
            if (!current) edit.putString("model_name", suggestedModel(locale, prefs).archive)
        } else {
            edit.putString(PENDING_KEY, choice.key)
        }
        edit.apply()
        return choice.route
    }

    /**
     * Finishes a pending cloud or server [choice] after a connection or server was actually saved. Returns true when this call finished the
     * choice; false when no such choice was pending. It never writes the legacy `use_local` mirror (the speech flow owns that and resets it on
     * its next save): nothing reads the saved choice to say where speech runs, [SpeechFlows.choice] reads the flow.
     */
    fun completeSaved(prefs: SharedPreferences, choice: FirstRunChoice): Boolean {
        if (choice == FirstRunChoice.PHONE || prefs.getString(PENDING_KEY, null) != choice.key) return false
        prefs.edit().putString(KEY, choice.key).remove(PENDING_KEY).apply()
        return true
    }
}

/** Names of the providers that choosing "On my phone" would take out of the flow. Empty when the phone choice loses nothing. */
internal fun FirstRun.providersLostByPhone(c: Context, prefs: SharedPreferences): List<String> {
    val others = SpeechFlows.read(prefs).steps.filterNot { it.isPhone }
    if (others.isEmpty()) return emptyList() // reads nothing else, so the untouched chooser writes nothing
    val connections = Connections.all(c)
    return others.map { s -> connections.firstOrNull { it.id == s.target }?.name ?: c.getString(R.string.first_run_removed_connection) }.distinct()
}

/** The chooser. Shown full screen on first launch and reopened from Settings. */
@Composable internal fun SpeechChoiceContent(onChoose: (FirstRunChoice) -> Unit, sizeMb: Int? = null) {
    val c = LocalContext.current
    // Read again on every composition: the two language row above can set a pair, which changes the model on offer.
    val sizeMb = sizeMb ?: FirstRun.suggestedModel(prefs = c.appPrefs()).sizeMb
    var lost by remember { mutableStateOf<List<String>?>(null) }
    // "On my phone" collapses the whole flow, so a flow with other providers asks first and names what goes.
    val choose = { choice: FirstRunChoice ->
        val names = if (choice == FirstRunChoice.PHONE) FirstRun.providersLostByPhone(c, c.appPrefs()) else emptyList()
        if (names.isEmpty()) onChoose(choice) else lost = names
    }
    lost?.let { names ->
        EditorialDialog(
            stringResource(R.string.first_run_phone_only_title), onDismiss = { lost = null },
            confirmText = stringResource(R.string.first_run_phone_only_confirm),
            onConfirm = { lost = null; SpeechFlows.selectPhone(c.appPrefs()); onChoose(FirstRunChoice.PHONE) },
        ) {
            DialogText(stringResource(R.string.first_run_phone_only_body, names.joinToString(", ")))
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
        // Three separate cards, one per route. Each line says only what PRIVACY.md says about that route: on phone recognition sends no audio;
        // a cloud key sends audio to that company under its terms; a paired server gets the audio under its operator's policy.
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s12)) {
            // A device the on phone engine cannot run on says so and does not offer the download; cloud and server stay open.
            val phoneSupported = NativeEngine.abiSupported()
            ChoiceCard(
                FirstRunChoice.PHONE, SectionTone.CAPTURE, Icons.Rounded.PhoneAndroid,
                stringResource(R.string.settings_speech_choice_phone),
                if (phoneSupported) stringResource(R.string.first_run_phone_line, sizeMb) else stringResource(R.string.phone_speech_unsupported),
                enabled = phoneSupported,
            ) { choose(FirstRunChoice.PHONE) }
            ChoiceCard(
                FirstRunChoice.CLOUD, SectionTone.WRITING, Icons.Rounded.Key,
                stringResource(R.string.settings_speech_choice_cloud), stringResource(R.string.first_run_cloud_line),
            ) { onChoose(FirstRunChoice.CLOUD) }
            ChoiceCard(
                FirstRunChoice.SERVER, SectionTone.INSIGHTS, Icons.Rounded.Dns,
                stringResource(R.string.settings_speech_choice_server), stringResource(R.string.first_run_server_line),
            ) { onChoose(FirstRunChoice.SERVER) }
        }
        // Optional and skippable on every route: it sits under the three choices and writes nothing until Download is tapped. Hidden while the feature is off.
        TwoLanguagesRow()
    }
}

/** One route as its own card: a tonal medallion, the name, one capability line and a chevron. The whole card is one button. */
@Composable internal fun ChoiceCard(
    choice: FirstRunChoice, tone: SectionTone, icon: ImageVector, title: String, line: String, enabled: Boolean = true, onClick: () -> Unit,
) {
    // A disabled route must not look like a button: its badge and title go quiet, the reason line stays at full strength, and TalkBack hears the reason as the state.
    val quiet = if (enabled) 1f else 0.45f
    Card(Modifier.testTag("first-run-card-${choice.key}")) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 72.dp).clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(vertical = Spacing.s16)
                .semantics { if (!enabled) stateDescription = line },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s12),
        ) {
            ToneBadge(tone, icon, Modifier.alpha(quiet), size = 40.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
                Text(title, Modifier.alpha(quiet), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (enabled) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
