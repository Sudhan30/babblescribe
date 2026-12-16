package dev.sudharsana.babbleflow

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
