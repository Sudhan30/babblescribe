package dev.sudharsana.babbleflow

import android.view.MotionEvent
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.platform.LocalView
import dev.sudharsana.babbleflow.ui.MicOrb
import dev.sudharsana.babbleflow.ui.MicOrbState
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.KeyboardReturn
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.SpaceBar
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.remember
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.RequestDisallowInterceptTouchEvent
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import androidx.compose.foundation.gestures.detectTapGestures
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sin

/** Everything the panel can do. The panel holds no state of its own beyond gesture bookkeeping. */
internal class PanelActions(
    val micDown: () -> Unit = {},
    val micUp: () -> Unit = {},
    val micCancel: () -> Unit = {},
    val micClick: () -> Unit = {},
    val discard: () -> Unit = {},
    val statusTap: () -> Unit = {},
    val openApp: () -> Unit = {},
    val backspace: () -> Unit = {},
    val space: () -> Unit = {},
    val enter: () -> Unit = {},
    val switchKeyboard: () -> Unit = {},
    val pickKeyboard: () -> Unit = {},
    val undo: () -> Unit = {},
    val dock: (KeyboardDock) -> Unit = {},
    /** A tap on a side of the language toggle. */
    val setLanguage: (String) -> Unit = {},
    /** A tap on a "not downloaded" marker: opens the app on Models for that language. */
    val openModels: (String) -> Unit = {},
)

@Composable private fun statusText(ui: PanelUi): String = when (ui.status) {
    StatusId.HINT_IDLE -> stringResource(R.string.vk_hint_idle)
    StatusId.HINT_TAP -> stringResource(R.string.vk_hint_recording_tap)
    StatusId.HINT_HOLD -> stringResource(R.string.vk_hint_recording_hold)
    StatusId.PAUSED -> stringResource(R.string.vk_paused)
    StatusId.CONFIRM_CANCEL -> stringResource(R.string.vk_confirm_cancel)
    StatusId.STALLED -> stringResource(R.string.vk_stalled)
    StatusId.TRANSCRIBING -> stringResource(R.string.vk_transcribing)
    StatusId.TRANSCRIBING_PROGRESS -> stringResource(R.string.vk_transcribing_progress, ui.index, ui.total)
    StatusId.POLISHING -> stringResource(R.string.vk_polishing)
    StatusId.POLISHING_PROGRESS -> stringResource(R.string.vk_polishing_progress, ui.index, ui.total)
    StatusId.INSERTED -> stringResource(R.string.vk_inserted)
    StatusId.UNDONE -> stringResource(R.string.vk_undone)
    StatusId.UNDONE_KEPT -> stringResource(R.string.vk_undone_kept)
    StatusId.UNDO_CHANGED -> stringResource(R.string.overlay_undo_changed)
    StatusId.UNDO_REFUSED -> stringResource(R.string.overlay_undo_unsupported)
    StatusId.UNDO_UNCONFIRMED -> stringResource(R.string.overlay_undo_unconfirmed)
    StatusId.CANCELLED_KEPT -> stringResource(R.string.vk_cancelled_kept)
    StatusId.CANCELLED -> stringResource(R.string.vk_cancelled)
    StatusId.KEPT -> stringResource(R.string.vk_kept)
    StatusId.PRIVATE_DISCARDED -> stringResource(R.string.vk_private_discarded)
    StatusId.BUSY_OVERLAY -> stringResource(R.string.vk_busy_overlay)
    StatusId.BUSY_STUDIO -> stringResource(R.string.vk_busy_studio)
    StatusId.BUSY_MEETING -> stringResource(R.string.vk_busy_meeting)
    StatusId.BUSY_PROCESSING -> stringResource(R.string.vk_busy_processing)
    StatusId.LOADING_LANGUAGE_MODEL -> stringResource(R.string.speech_loading_language_model, TranscriptionLanguages.displayName(ui.literal))
    StatusId.LOCKED -> stringResource(R.string.vk_locked)
    StatusId.PASSWORD -> stringResource(R.string.vk_password_blocked)
    StatusId.NO_MIC_FIELD -> stringResource(R.string.vk_no_mic_field)
    StatusId.MIC_NEEDED -> stringResource(R.string.vk_mic_needed)
    StatusId.FLOW_BACK -> stringResource(R.string.flow_back, flowName(ui.flow?.producer))
    StatusId.FLOW_SWITCHED -> ui.flow?.let { n ->
        val who = flowName(n.trouble)
        stringResource(
            R.string.flow_switched, flowName(n.producer),
            when (n.reason) {
                FlowNotice.Reason.UNAVAILABLE -> stringResource(R.string.flow_reason_unavailable, who)
                FlowNotice.Reason.KEY -> stringResource(R.string.flow_reason_key, who)
                FlowNotice.Reason.USED_UP -> stringResource(R.string.flow_reason_used_up, who)
                FlowNotice.Reason.NETWORK -> stringResource(R.string.flow_reason_network, who)
                FlowNotice.Reason.SETUP -> stringResource(R.string.flow_reason_setup, who)
            },
        )
    }.orEmpty()
    StatusId.ERROR_GENERIC -> stringResource(R.string.vk_error_generic)
    StatusId.NOTHING_TO_INSERT -> stringResource(R.string.vk_nothing_to_insert)
    StatusId.FINISH_LAST_TAKE -> stringResource(R.string.vk_finish_last_take)
    StatusId.LITERAL -> userText(androidx.compose.ui.platform.LocalContext.current, ui.literal)
}

/** The phone has no connection name, so its notice name is a localised phrase. */
@Composable private fun flowName(name: String?): String =
    if (name == FlowNotice.PHONE_NAME) stringResource(R.string.flow_this_phone) else name.orEmpty()

@Composable private fun enterLabel(enter: EnterAction): String? = when (enter.kind) {
    EnterAction.Kind.EDITOR_ACTION -> enter.label ?: when (enter.action) {
        EditorInfo.IME_ACTION_GO -> stringResource(R.string.vk_cd_go)
        EditorInfo.IME_ACTION_SEARCH -> stringResource(R.string.vk_cd_search)
        EditorInfo.IME_ACTION_SEND -> stringResource(R.string.vk_cd_send)
        EditorInfo.IME_ACTION_NEXT -> stringResource(R.string.vk_cd_next)
        EditorInfo.IME_ACTION_PREVIOUS -> stringResource(R.string.vk_cd_previous)
        EditorInfo.IME_ACTION_DONE -> stringResource(R.string.vk_cd_done)
        else -> null
    }
    else -> null
}

/** Top corners of the keyboard surface (Material 3 extra large). */
private val PanelCorner = 28.dp

/**
 * The whole keyboard: a top row (language, status, privacy slot), one big microphone and four keys. It never shows dictated text.
 * Stateless: [ui] comes from [VoiceKeyboardSession] and every tap goes out through [actions]. [preview] is the speech flow read only.
 */
@Composable internal fun VoiceKeyboardPanel(
    ui: PanelUi, actions: PanelActions, preview: SpeechPreview? = null, dock: KeyboardDock = KeyboardDock.CENTER,
    /** The pair languages with no speech model, for the toggle's markers. Only read while [PanelUi.toggle] is set. */
    missingLanguages: Set<String> = emptySet(),
    /** On this phone only, the same state Home shows. A tap flips it for the very next request. */
    phoneOnly: Boolean = false, onPhoneOnly: (Boolean) -> Unit = {},
) {
    val landscape = LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val orb = micOrbStateOf(ui)
    val view = LocalView.current
    // A haptic when the orb changes state. The first composition has nothing to compare with, so it is silent.
    var previous by remember { mutableStateOf(orb) }
    LaunchedEffect(orb) {
        hapticCueFor(previous, orb)?.let { view.performHapticFeedback(it.constant) }
        previous = orb
    }
    val tap = remember(view) { { view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); Unit } }
    // Docking narrows the keyboard in portrait. Landscape is already wide and keeps the full width.
    val docked = if (landscape) KeyboardDock.CENTER else dock
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
    if (docked == KeyboardDock.RIGHT) DockStrip(docked, actions, Modifier.weight(1f - KeyboardDock.DOCKED_WIDTH))
    // The surface owns the colour under the navigation bar: padding for the inset sits inside it.
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = PanelCorner, topEnd = PanelCorner),
        shadowElevation = 3.dp,
        modifier = (if (docked == KeyboardDock.CENTER) Modifier.weight(1f) else Modifier.weight(KeyboardDock.DOCKED_WIDTH)).testTag("voice-keyboard"),
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(start = 12.dp, end = 12.dp, top = if (landscape) 4.dp else 8.dp, bottom = if (landscape) 4.dp else 8.dp),
            verticalArrangement = Arrangement.spacedBy(if (landscape) 2.dp else 4.dp),
        ) {
            TopRow(ui, actions, preview, orb)
            if (ui.audioKept) Text(
                stringResource(R.string.notes_audio_kept), Modifier.align(Alignment.CenterHorizontally).padding(horizontal = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }.testTag("vk-audio-kept"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
            )
            ui.toggle?.let { toggle ->
                LanguageToggle(toggle, missingLanguages, onPick = actions.setLanguage, onMarker = actions.openModels)
                if (toggle.flipNotice) FlipNotice(toggle.shown)
            }
            PhoneOnlyPill(phoneOnly, onPhoneOnly, locked = ui.keyguardLocked)
            if (ui.openApp != null) TextButton(actions.openApp, Modifier.align(Alignment.CenterHorizontally)) { Text(stringResource(R.string.vk_open_app)) }
            Row(
                Modifier.fillMaxWidth().height(if (landscape) 72.dp else 112.dp).padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                if (ui.undo) {
                    val description = stringResource(R.string.vk_cd_undo)
                    Key(
                        Modifier.width(72.dp).testTag("vk-undo"), description, actions.undo, tap = tap,
                        container = MaterialTheme.colorScheme.primaryContainer,
                    ) { Text(stringResource(R.string.vk_undo), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimaryContainer) }
                } else {
                    Key(Modifier.width(72.dp), stringResource(R.string.vk_cd_switch), actions.switchKeyboard, onLong = actions.pickKeyboard, tap = tap) {
                        Icon(Icons.Rounded.Keyboard, null)
                    }
                }
                MicButton(ui, actions, orb, if (landscape) 56 else 84, tap)
                Key(Modifier.width(72.dp), stringResource(R.string.vk_cd_backspace), actions.backspace, repeat = true, tap = tap) {
                    Icon(Icons.AutoMirrored.Rounded.Backspace, null)
                }
            }
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Key(Modifier.weight(1f).fillMaxHeight(), stringResource(R.string.vk_cd_space), actions.space, tap = tap) { Icon(Icons.Rounded.SpaceBar, null) }
                val label = enterLabel(ui.enter)
                Key(Modifier.width(96.dp).fillMaxHeight(), label ?: stringResource(R.string.vk_cd_enter), actions.enter, tap = tap) {
                    if (label != null) Text(label, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    else Icon(Icons.AutoMirrored.Rounded.KeyboardReturn, null)
                }
            }
        }
    }
    if (docked == KeyboardDock.LEFT) DockStrip(docked, actions, Modifier.weight(1f - KeyboardDock.DOCKED_WIDTH))
    }
}

/**
 * The empty side of a docked keyboard: two buttons, one to go back to full width and one to move to the other side. The strip is
 * transparent, so the app behind stays visible, but it still takes touches like the rest of the keyboard window.
 */
@Composable private fun DockStrip(dock: KeyboardDock, actions: PanelActions, modifier: Modifier) {
    Column(modifier.navigationBarsPadding().padding(bottom = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val full = stringResource(R.string.vk_cd_dock_full)
        val move = stringResource(if (dock == KeyboardDock.LEFT) R.string.vk_cd_dock_right else R.string.vk_cd_dock_left)
        DockButton(Icons.Rounded.OpenInFull, full, { actions.dock(KeyboardDock.CENTER) }, "vk-dock-full")
        DockButton(if (dock == KeyboardDock.LEFT) Icons.AutoMirrored.Rounded.KeyboardArrowRight else Icons.AutoMirrored.Rounded.KeyboardArrowLeft, move, { actions.dock(dock.opposite) }, "vk-dock-move")
    }
}

@Composable private fun DockButton(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, onClick: () -> Unit, tag: String) {
    Box(
        Modifier.size(48.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surface.copy(alpha = 0.92f))
            .combinedClickableSafe(description, onClick).testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
}

/** Language text on the left, the status live region in the middle and the privacy slot on the right. */
@Composable private fun TopRow(ui: PanelUi, actions: PanelActions, preview: SpeechPreview?, orb: MicOrbState) {
    Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).testTag("vk-top-row"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // The toggle replaces the chip while the language pair is on; it has its own row below.
        if (preview != null && ui.toggle == null) LanguageChip(preview)
        StatusText(ui, actions, orb, Modifier.weight(1f))
        PrivacySlot(ui)
    }
}

/**
 * The take's language as quiet text. It is display only, so it is not drawn like the tappable chips: no fill, no pill, the muted text colour.
 * The text starts on the panel's content edge. The trailing 24 dp is what the old pill's side padding took, so the status text keeps its place.
 */
@Composable private fun LanguageChip(preview: SpeechPreview) {
    val text = preview.tag ?: stringResource(R.string.vk_language_auto)
    val description = stringResource(R.string.vk_cd_language, text)
    Text(
        text,
        Modifier.padding(end = 24.dp).semantics { contentDescription = description }.testTag("vk-language"),
        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
    )
}

/**
 * Reserved for the "On this phone only" switch, which another change owns. Until it lands this shows the existing private field
 * indicator as a compact lock, so the slot is never empty when it carries information.
 */
@Composable private fun PrivacySlot(ui: PanelUi) {
    if (!ui.privateBadge) return
    val description = stringResource(R.string.vk_private_badge)
    Icon(
        Icons.Rounded.Lock, null,
        Modifier.size(32.dp).padding(6.dp).semantics { contentDescription = description }.testTag("vk-private"),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable private fun StatusText(ui: PanelUi, actions: PanelActions, orb: MicOrbState, modifier: Modifier) {
    val text = statusText(ui)
    val working = ui.mode == PanelMode.WORKING
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        if (ui.showDiscard) {
            Box(
                Modifier.size(48.dp).clip(CircleShape)
                    .combinedClickableSafe(stringResource(R.string.vk_cd_discard), actions.discard).testTag("vk-discard"),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.Close, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        when (ui.icon) {
            PillKind.DONE -> Icon(Icons.Rounded.CheckCircle, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
            PillKind.NOTICE -> Icon(Icons.Rounded.Info, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            PillKind.ERROR -> Icon(Icons.Rounded.ErrorOutline, null, Modifier.size(18.dp), tint = BabbleScribe.colors.recording)
            else -> if (ui.mode == PanelMode.BLOCKED) Icon(Icons.Rounded.Lock, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val shown = if (ui.timer != null && ui.mode != PanelMode.BUSY) "${ui.timer} \u00b7 $text" else text
        Text(
            shown,
            Modifier.padding(horizontal = 8.dp).weight(1f, fill = false)
                .semantics { liveRegion = LiveRegionMode.Polite }
                // While working the words are a button (a tap arms the cancel), so the target is 48dp tall; the words stay centred in it, where they already sat.
                .let { if (working) it.combinedClickableSafe(null, actions.statusTap).heightIn(min = 48.dp).wrapContentHeight(Alignment.CenterVertically) else it }
                .testTag("vk-status"),
            style = MaterialTheme.typography.bodyMedium,
            color = if (orb == MicOrbState.ERROR) BabbleScribe.colors.recording else MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableSafe(description: String?, onClick: () -> Unit): Modifier =
    this.combinedClickable(onClick = onClick).semantics {
        if (description != null) contentDescription = description
        role = Role.Button
    }

@OptIn(ExperimentalComposeUiApi::class)
@Composable private fun MicButton(ui: PanelUi, actions: PanelActions, orb: MicOrbState, size: Int, tap: () -> Unit) {
    val down by rememberUpdatedState(actions.micDown)
    val up by rememberUpdatedState(actions.micUp)
    val cancel by rememberUpdatedState(actions.micCancel)
    val click by rememberUpdatedState(actions.micClick)
    val action by rememberUpdatedState(ui.mic)
    val enabled = ui.mic != MicAction.DISABLED
    val description = when (ui.mic) {
        MicAction.STOP, MicAction.STOP_OTHER -> stringResource(R.string.vk_cd_stop)
        MicAction.ALLOW -> stringResource(R.string.vk_allow_mic)
        MicAction.OPEN_MEETING -> stringResource(R.string.vk_busy_meeting)
        else -> stringResource(R.string.vk_cd_start)
    }
    val stateText = when (orb) {
        MicOrbState.LISTENING -> stringResource(R.string.vk_state_listening)
        MicOrbState.PROCESSING -> stringResource(R.string.vk_state_working)
        MicOrbState.READY -> stringResource(R.string.vk_state_ready)
        else -> statusText(ui)
    }
    val level = remember { mutableFloatStateOf(0f) }
    SideEffect { level.floatValue = ui.level }
    val progress = if (orb == MicOrbState.PROCESSING && ui.total > 0) { { (ui.index.toFloat() / ui.total).coerceIn(0f, 1f) } } else null
    val tracking = remember { intArrayOf(-1) }
    val disallowIntercept = remember { RequestDisallowInterceptTouchEvent() }
    Box(Modifier.size((size + 28).dp), contentAlignment = Alignment.Center) {
        MicOrb(
            state = orb, label = description, stateText = stateText,
            size = size.dp, level = remember { { level.floatValue } }, progress = progress, enabled = enabled,
            modifier = Modifier.testTag("vk-mic")
                .semantics { onClick(label = description) { if (enabled) { click(); true } else false } }
                .pointerInteropFilter(disallowIntercept) { event ->
                    fun finish(cancelled: Boolean): Boolean {
                        val held = tracking[0] >= 0
                        tracking[0] = -1
                        disallowIntercept(false)
                        if (held) { if (cancelled) cancel() else up() }
                        return held
                    }
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            if (!enabled && action != MicAction.ALLOW) false
                            else { tracking[0] = event.getPointerId(event.actionIndex); disallowIntercept(true); tap(); down(); true }
                        }
                        MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_DOWN -> tracking[0] >= 0
                        MotionEvent.ACTION_POINTER_UP -> {
                            if (event.getPointerId(event.actionIndex) == tracking[0]) finish(false) else tracking[0] >= 0
                        }
                        MotionEvent.ACTION_UP -> finish(event.getPointerId(event.actionIndex) != tracking[0])
                        MotionEvent.ACTION_CANCEL -> finish(true)
                        else -> tracking[0] >= 0
                    }
                },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun Key(
    modifier: Modifier,
    description: String,
    onClick: () -> Unit,
    onLong: (() -> Unit)? = null,
    repeat: Boolean = false,
    tap: () -> Unit = {},
    container: androidx.compose.ui.graphics.Color = androidx.compose.ui.graphics.Color.Unspecified,
    content: @Composable () -> Unit,
) {
    val click by rememberUpdatedState(onClick)
    val long by rememberUpdatedState(onLong)
    var base = modifier.heightIn(min = 52.dp).clip(RoundedCornerShape(14.dp)).background(container.takeIf { it.isSpecified } ?: MaterialTheme.colorScheme.surfaceVariant)
    base = if (repeat) {
        base.pointerInput(Unit) {
            // Press and hold repeats: first after 400 ms, then every 50 ms. Lifting or cancelling stops it.
            detectTapGestures(onPress = {
                tap(); click()
                coroutineScope {
                    val job = launch {
                        var n = 0
                        while (true) { delay(RepeatSchedule.delayBefore(n++)); click() }
                    }
                    tryAwaitRelease()
                    job.cancel()
                }
            })
        }
    } else base.combinedClickable(onClick = { tap(); click() }, onLongClick = onLong?.let { { long?.invoke() } }, onLongClickLabel = description)
    Box(
        base.semantics { this.contentDescription = description; role = Role.Button; if (repeat) onClick(label = description) { click(); true } },
        contentAlignment = Alignment.Center,
    ) { androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides MaterialTheme.colorScheme.onSurface) { content() } }
}

