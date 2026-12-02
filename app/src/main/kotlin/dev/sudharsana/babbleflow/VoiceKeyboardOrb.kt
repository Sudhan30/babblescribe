package dev.sudharsana.babbleflow

import android.view.HapticFeedbackConstants
import dev.sudharsana.babbleflow.ui.MicOrbState

/** The orb state for a panel state. Derived, never stored: the session owns the real state. */
internal fun micOrbStateOf(ui: PanelUi): MicOrbState = when {
    ui.mic == MicAction.STOP || ui.mic == MicAction.STOP_OTHER || ui.mic == MicAction.OPEN_MEETING -> MicOrbState.LISTENING
    ui.mode == PanelMode.WORKING || (ui.mode == PanelMode.BUSY && ui.mic == MicAction.DISABLED) -> MicOrbState.PROCESSING
    ui.mode == PanelMode.RESULT && ui.icon == PillKind.DONE -> MicOrbState.INSERTED
    ui.icon == PillKind.ERROR -> MicOrbState.ERROR
    ui.mic == MicAction.DISABLED -> MicOrbState.BLOCKED
    else -> MicOrbState.READY
}

/** A haptic the keyboard performs when the orb changes state. [constant] is a [HapticFeedbackConstants] value. */
internal enum class HapticCue(val constant: Int) {
    LISTEN(HapticFeedbackConstants.GESTURE_START),
    INSERTED(HapticFeedbackConstants.CONFIRM),
    ERROR(HapticFeedbackConstants.REJECT),
}

internal fun hapticCueFor(from: MicOrbState, to: MicOrbState): HapticCue? = when {
    from == to -> null
    to == MicOrbState.LISTENING && from != MicOrbState.LISTENING -> HapticCue.LISTEN
    to == MicOrbState.INSERTED -> HapticCue.INSERTED
    to == MicOrbState.ERROR -> HapticCue.ERROR
    else -> null
}
