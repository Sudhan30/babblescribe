package dev.sudharsana.babbleflow

/** When the Play build may ask for a rating. Pure, so the rules are tested without Android. */
internal object ReviewGate {
    const val MIN_SUCCESSES = 10
    const val MIN_AGE_MS = 24L * 60 * 60 * 1000
    /** How long after an error nothing is asked. */
    const val ERROR_QUIET_MS = 60L * 60 * 1000

    /** A take that produced text and was not private is one successful dictation. */
    fun counts(producedText: Boolean, privateTake: Boolean): Boolean = producedText && !privateTake

    fun shouldAsk(
        successes: Int, requested: Boolean, installedAtMs: Long, lastErrorAtMs: Long, nowMs: Long, phase: StudioPhase,
        privateSession: Boolean = false, ephemeral: Boolean = false, phoneOnly: Boolean = false,
    ): Boolean =
        !requested && !privateSession && !ephemeral && !phoneOnly &&
            successes >= MIN_SUCCESSES &&
            nowMs - installedAtMs >= MIN_AGE_MS &&
            (lastErrorAtMs <= 0L || nowMs - lastErrorAtMs >= ERROR_QUIET_MS) &&
            (phase == StudioPhase.IDLE || phase == StudioPhase.READY)

    /** Checked again when Play's flow is ready, which can be a moment later: the app must still be in front and no take may have started. */
    fun mayLaunch(resumed: Boolean, phase: StudioPhase?): Boolean = resumed && (phase == StudioPhase.IDLE || phase == StudioPhase.READY)
}
