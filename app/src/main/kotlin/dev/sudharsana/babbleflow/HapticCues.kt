package dev.sudharsana.babbleflow

import android.view.HapticFeedbackConstants
import dev.sudharsana.babbleflow.ui.MicOrbState

/** A haptic the voice keyboard and the floating mic perform when the orb changes state. [constant] is a [HapticFeedbackConstants] value. */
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

/**
 * The orb state the floating mic's haptic cues follow, so [hapticCueFor] gives it the keyboard's cues. Only a take that began on the floating mic
 * counts: a take from the voice keyboard, the Recorder or a meeting is READY here, so it never makes the floating mic vibrate. INSERTED is not derived
 * from the session: the service reaches it when its own words were typed into the field.
 */
internal fun overlayHapticOrb(source: String, phase: StudioPhase): MicOrbState = when {
    source != "overlay" -> MicOrbState.READY
    phase == StudioPhase.RECORDING -> MicOrbState.LISTENING
    phase == StudioPhase.PROCESSING -> MicOrbState.PROCESSING
    phase == StudioPhase.ERROR -> MicOrbState.ERROR
    else -> MicOrbState.READY
}
