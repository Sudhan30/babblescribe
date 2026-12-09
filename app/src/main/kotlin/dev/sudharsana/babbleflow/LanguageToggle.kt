package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * What the toggle shows (design language-toggle section 8): the pair, the selected side, and whether it can be used right now.
 * [markerTappable] is false during a recording, so the "not downloaded" marker can never end it by opening another screen.
 * [flipNotice] is true once the user flipped during this recording; the surface then shows one line naming [shown].
 */
data class ToggleUi(
    val pair: PairState,
    val shown: String,
    val enabled: Boolean,
    val markerTappable: Boolean,
    val flipNotice: Boolean,
    /** A flip during a hold sets the next recording: the language it will start on, shown so the pending choice is visible. Null when none is pending. */
    val next: String? = null,
)

/** The rules the recorder and the voice keyboard share, so both show the same selection. Pure apart from [missing]. */
internal object LanguageToggleRules {
    /** The language the toggle shows: the take's language while recording, otherwise the next recording's. Null when the pair is not active. */
    fun shown(s: StudioState): String? {
        val pair = s.pair ?: return null
        val code = if (s.phase == StudioPhase.RECORDING) s.takeLanguage else s.nextLanguage ?: pair.last
        return code?.takeIf { it in pair } ?: pair.last
    }

    /**
     * The toggle for [s], or null when the pair is not active. It is disabled while the phone is locked, while a recording is processing,
     * during a meeting, in a password field or a field with no microphone ([field]), and (on the keyboard) while another surface owns the recording ([own] false).
     */
    fun toggle(s: StudioState, keyguardLocked: Boolean, own: Boolean = true, field: FieldPolicy = FieldPolicy()): ToggleUi? {
        val pair = s.pair ?: return null
        val shown = shown(s) ?: return null
        val recording = s.phase == StudioPhase.RECORDING
        val processing = s.phase == StudioPhase.PROCESSING
        // A password field and a field that asked for no microphone get a toggle that does nothing: it is disabled and its marker cannot be tapped.
        val fieldOk = !field.password && !field.noMic
        val enabled = fieldOk && !keyguardLocked && !processing && s.source != "meeting" && (!recording || own)
        // The marker opens the app, so it is never tappable while the phone is locked, while recording, or while a recording is processing.
        val marker = fieldOk && !keyguardLocked && !recording && !processing
        val next = s.nextLanguage?.takeIf { recording && it in pair && it != s.takeLanguage }
        return ToggleUi(pair, shown, enabled, markerTappable = marker, // The notice says the whole take changes language; once the user flips back to the language it started on, there is nothing to say.
            flipNotice = recording && s.flipNoticeShown && s.takeLanguage != s.startLanguage, next = next)
    }

    /** The pair languages that no step of the speech flow can run right now. Reads the flow and the model files; call it off the main thread. */
    fun missing(c: Context, pair: PairState): Set<String> =
        listOf(pair.first, pair.second).filter { runCatching { SpeechFlows.firstRunnable(c, it) }.getOrNull() == null }.toSet()
}

/**
 * The language toggle: both language names (never codes) as two sides of one control, the selected side filled. A side whose language has
 * no model shows "not downloaded"; tapping that marker calls [onMarker] when [ToggleUi.markerTappable]. No globe icon. Each side is a
 * 48dp target and announces "I'm speaking {language}".
 */
@Composable internal fun LanguageToggle(
    ui: ToggleUi,
    missing: Set<String>,
    onPick: (String) -> Unit,
    onMarker: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().selectableGroup().testTag("language-toggle"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (code in listOf(ui.pair.first, ui.pair.second)) {
                Side(code, selected = code == ui.shown, absent = code in missing, ui = ui, onPick = onPick, onMarker = onMarker, modifier = Modifier.weight(1f))
            }
        }
        // A flip during a hold sets the next recording, not this one, so the pending language is named under the toggle.
        ui.next?.let { next ->
            Text(
                stringResource(R.string.lang_next_hint, TranscriptionLanguages.displayName(next)),
                Modifier.fillMaxWidth().padding(top = 4.dp).testTag("lang-next-hint"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable private fun Side(
    code: String, selected: Boolean, absent: Boolean, ui: ToggleUi,
    onPick: (String) -> Unit, onMarker: (String) -> Unit, modifier: Modifier,
) {
    val name = TranscriptionLanguages.displayName(code)
    val speaking = stringResource(R.string.lang_toggle_cd_speaking, name)
    val colors = MaterialTheme.colorScheme
    val alpha = if (ui.enabled) 1f else 0.5f
    Box(
        modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp))
            .background((if (selected) colors.primaryContainer else colors.surfaceVariant).copy(alpha = alpha))
            // A side whose model is missing also opens Models for that language when the marker is tappable (idle): the 15dp marker is too small to hit alone.
            .selectable(selected = selected, enabled = ui.enabled, role = Role.RadioButton, onClick = { onPick(code); if (absent && ui.markerTappable) onMarker(code) })
            .semantics { contentDescription = speaking }.testTag("lang-toggle-$code"),
        contentAlignment = Alignment.Center,
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
            )
            if (absent) {
                val description = stringResource(R.string.lang_toggle_cd_not_downloaded, name)
                Text(
                    stringResource(R.string.lang_toggle_not_downloaded), style = MaterialTheme.typography.labelSmall, maxLines = 1,
                    color = colors.error,
                    modifier = Modifier.then(
                        if (ui.markerTappable) Modifier.clickable(role = Role.Button, onClickLabel = description) { onMarker(code) } else Modifier,
                    ).semantics { contentDescription = description }.testTag("lang-marker-$code"),
                )
            }
        }
    }
}

/** The one line shown after the first flip during a recording. */
@Composable internal fun FlipNotice(language: String, modifier: Modifier = Modifier) {
    Text(
        stringResource(R.string.lang_flip_notice, TranscriptionLanguages.displayName(language)),
        modifier.fillMaxWidth().testTag("lang-flip-notice"),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
