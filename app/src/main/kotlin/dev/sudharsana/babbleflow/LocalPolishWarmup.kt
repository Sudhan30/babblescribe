package dev.sudharsana.babbleflow

/**
 * The polishing warm-up (onphone-speed S3a): while the user talks, the `:polish` process loads its model, so the first real request does not pay for it.
 * It is an ordinary [LocalPhoneRunner.polish] request with the real phone instructions and a fixed one word message that holds no user text. The answer is
 * thrown away: never shown, logged, cached or written as a usage row.
 */
internal object LocalPolishWarmup {
    private const val GIB = 1024L * 1024 * 1024
    /** Total memory of an 8 GB class phone: below this the engine loads at the first request, as before, and no phone has both models loading at once. */
    const val MIN_TOTAL_BYTES = 7 * GIB
    /** The least free memory a warm-up needs at the moment it is sent (2.5 GiB), whatever the model. */
    const val MIN_AVAILABLE_BYTES = 5 * GIB / 2
    /** The model file plus a quarter for the working memory of the engine (the conversation and its caches). */
    private const val MODEL_HEADROOM_PERCENT = 125L

    /** The free memory a warm-up of a model whose file is [modelBytes] needs: its size and a quarter more, never below [MIN_AVAILABLE_BYTES]. */
    fun requiredAvailableBytes(modelBytes: Long): Long = maxOf(MIN_AVAILABLE_BYTES, modelBytes.coerceAtLeast(0L) * MODEL_HEADROOM_PERCENT / 100)

    /**
     * True only when every condition holds: an 8 GB class phone with the free memory [requiredAvailableBytes] asks for, the speech preload finished, the first step that can polish this take is
     * This phone and polishing on the phone is allowed for it (a private take is allowed: nothing leaves the phone), the phone is not hot, low on battery,
     * in battery saver or short of memory ([skip] is null), the take is not a meeting, and the speed switch and the warm-up flag are on.
     */
    fun shouldWarm(
        totalMem: Long, availMem: Long, speechReady: Boolean, firstEligibleIsPhone: Boolean, allowed: Boolean,
        skip: LocalPolishPlan.Skip?, meeting: Boolean, switchOn: Boolean,
        /** The size of the polishing model file this warm-up would load; 0 when unknown, which leaves the 2.5 GiB floor. */
        modelBytes: Long = 0L,
    ): Boolean = totalMem >= MIN_TOTAL_BYTES && availMem >= requiredAvailableBytes(modelBytes) && speechReady && firstEligibleIsPhone && allowed &&
        skip == null && !meeting && switchOn

    /** The deadline of the first request of a take, which already includes the engine start. */
    fun deadlineMs(system: String): Long =
        LocalPolishPlan.deadlineMs(LocalPolishPlan.WARMUP_CHARS, null, true, LocalPolishPlan.estimateTokens(system) + LocalPolishPlan.estimateTokens(LocalPolishPlan.WARMUP_USER))

    /**
     * The reason to skip the warm-up: the ordinary rule of [LocalPolishPlan.skip], and also a battery level that cannot be read (a real request goes ahead
     * on that, a speculative one does not).
     */
    fun skip(c: LocalPolishPlan.Conditions): LocalPolishPlan.Skip? =
        LocalPolishPlan.skip(c) ?: if (c.batteryPercent < 0) LocalPolishPlan.Skip.BATTERY_LOW else null

    /**
     * Sends the warm-up and ignores the answer. False when nothing was sent: the installed file's marker is not current (the re-hash is left to the real
     * request, and the warm-up never hashes or takes the file lock), the engine is probably still warm, or [stillWanted] says the take is over (checked
     * last, right before the request). Never throws for a runtime failure (the client reports those as a kind); a cancelled caller cancels the request.
     */
    suspend fun send(runner: LocalPhoneRunner, modelId: String, styleId: String = PolishStyles.LIGHT, stillWanted: () -> Boolean = { true }): Boolean {
        if (runner.engineProbablyWarm()) return false
        if (!runner.ready(modelId)) return false
        if (!stillWanted()) return false
        // The instructions the take's own step will send, so the template this builds is the one the real request copies (S3b).
        val model = LocalPolishModels.find(modelId)
        val system = if (model != null) PolishPrompts.phoneFor(styleId, model) else PolishPrompts.phone()
        // The same question is asked again inside the connection's lock, just before the send: the request may wait there behind another one.
        runner.polishGuarded(modelId, system, LocalPolishPlan.WARMUP_USER, LocalPolishPlan.WARMUP_MAX_TOKENS, deadlineMs(system), stillWanted)
        return true
    }
}
