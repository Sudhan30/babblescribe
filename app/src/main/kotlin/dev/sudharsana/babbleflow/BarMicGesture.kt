package dev.sudharsana.babbleflow

/** What the bar's record button does to the recorder. Kept apart from Compose so a plain test can drive it. */
internal interface BarMicActions {
    /** Start a take that copies when it is ready. False when nothing started (no permission, busy). */
    fun start(): Boolean
    fun stop()
    /** Discards the audio. Only an explicit swipe left reaches this. */
    fun cancel()
    /** A quick tap locked the take. The silence stop may end it. */
    fun lockByTap()
    /** A swipe up or a screen reader locked the take. Nothing ends it but the user. */
    fun lock()
}

/**
 * The record button's gesture, built on the voice keyboard's [MicGesture] so both mics give the same command for the same input times.
 * A release under [MicGesture.HOLD_MS] locks the take, a longer hold stops it, a touch on a locked take stops it.
 */
internal class BarMicGesture(private val actions: BarMicActions, private val gesture: MicGesture = MicGesture()) {
    private var active = false
    private var settled = false

    /** True when this touch is consumed. [phase] and [locked] describe the take as the screen last saw it. */
    fun down(now: Long, phase: StudioPhase, locked: Boolean): Boolean {
        settled = false
        if (phase == StudioPhase.PROCESSING) { active = false; return true }
        // The gesture only knows its own locks. A take that ended or was locked elsewhere (Home, the panel, a swipe) must not leave it stale.
        if (phase != StudioPhase.RECORDING) gesture.reset()
        if (phase == StudioPhase.RECORDING && locked) { gesture.reset(); active = false; actions.stop(); return true }
        active = when (gesture.down(now)) {
            MicCommand.START -> actions.start().also { if (!it) gesture.reset() }
            MicCommand.STOP -> { actions.stop(); false }
            else -> false
        }
        return true
    }

    /** True the one time the swipe locks the take, so the caller gives the haptic tick once. */
    fun swipeUp(): Boolean {
        if (!active || settled) return false
        settled = true
        gesture.reset()
        actions.lock()
        return true
    }

    /** True the one time the swipe discards the take, so the caller gives the haptic tick once. */
    fun swipeLeft(): Boolean {
        if (!active || settled) return false
        settled = true
        if (gesture.cancel() != MicCommand.CANCEL) return false
        actions.cancel()
        return true
    }

    fun up(now: Long, locked: Boolean) {
        if (active && !settled) {
            when (gesture.up(now)) {
                MicCommand.LOCK -> actions.lockByTap()
                MicCommand.STOP -> if (!locked) actions.stop()
                else -> {}
            }
        }
        active = false
    }

    /** The system took the touch away (shade, dialog, screen off). The take is kept: it stops through the normal path and is transcribed, never discarded. A locked take is left alone. */
    fun cancel(locked: Boolean) {
        if (active && !settled && !locked && gesture.cancel() == MicCommand.CANCEL) actions.stop()
        active = false
    }

    /** Screen reader click: start and lock, or stop. Returns false when nothing could happen. */
    fun click(phase: StudioPhase): Boolean {
        if (phase == StudioPhase.PROCESSING) return false
        if (phase == StudioPhase.RECORDING) { gesture.reset(); actions.stop(); return true }
        gesture.reset()
        return when (gesture.click()) {
            MicCommand.START -> actions.start().also { if (it) actions.lock() else gesture.reset() }
            else -> false
        }
    }

    /** The button left the screen with a finger still down on an unlocked take. */
    fun dispose(locked: Boolean) = cancel(locked)
}

/**
 * The button left the screen while Space or Enter was held. The take is kept and stops through the normal path, like the touch path in
 * [BarMicGesture.cancel], never discarded. A locked take is left alone. Returns true when it stopped the take.
 */
internal fun stopKeyboardTakeOnLeave(capturing: Boolean, locked: Boolean, actions: BarMicActions): Boolean {
    if (!capturing || locked) return false
    actions.stop()
    return true
}

/**
 * Ends a take that a quick tap locked, once the live level stays under the silence floor for [LIMIT_MS].
 * The floor matches the stop path's `pcm.peak < 64`, and the level is the peak divided by 16000.
 */
internal class SilenceStop {
    private var quietSince = -1L
    private var lastFeed = -1L

    @Synchronized fun feed(level: Float, now: Long): Boolean {
        // The capture thread sends no levels while paused. A gap means the quiet run was broken, so it starts over.
        if (lastFeed >= 0 && now - lastFeed > GAP_MS) quietSince = -1L
        lastFeed = now
        if (level >= FLOOR) { quietSince = -1L; return false }
        if (quietSince < 0) quietSince = now
        return now - quietSince >= LIMIT_MS
    }

    @Synchronized fun reset() { quietSince = -1L; lastFeed = -1L }

    companion object {
        const val LIMIT_MS = 15_000L
        /** A take a quick tap locked, with no touch, pause, resume or panel action for this long, stops and is saved. Covers a noisy room where silence never comes. */
        const val IDLE_CAP_MS = 30 * 60_000L
        const val GAP_MS = 1_000L
        const val FLOOR = 64f / 16000f
    }
}
