package dev.sudharsana.babbleflow

import android.view.HapticFeedbackConstants

/**
 * The haptic grammar of the app screens, the same three cues the keyboard uses: a firm tick when listening starts, a double
 * knock when nothing was heard or the take failed (silence), and a soft confirm when the words are ready.
 * [constant] is a [HapticFeedbackConstants] value, so the system haptic setting still applies.
 */
internal enum class AppHaptic(val constant: Int) {
    START(HapticFeedbackConstants.GESTURE_START),
    SILENCE(HapticFeedbackConstants.REJECT),
    DONE(HapticFeedbackConstants.CONFIRM),
}

internal object AppHaptics {
    /** The cue for a recorder that moved from phase [from] to [to]. Null for every move that should stay quiet. */
    fun cueFor(from: StudioPhase, to: StudioState): AppHaptic? = when {
        from == to.phase -> null
        to.phase == StudioPhase.RECORDING -> AppHaptic.START
        to.phase == StudioPhase.ERROR -> AppHaptic.SILENCE
        from == StudioPhase.PROCESSING && to.phase == StudioPhase.READY && to.text != null -> AppHaptic.DONE
        else -> null
    }
}
