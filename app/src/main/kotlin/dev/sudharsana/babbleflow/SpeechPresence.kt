package dev.sudharsana.babbleflow

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Decides whether a piece of 16-bit little-endian mono PCM plausibly contains speech, so a silent or noise only piece is never sent to a
 * speech engine (a phone model or a billed cloud call).
 *
 * Method: cut the audio into [FRAME_MS] frames, measure each frame's RMS in dBFS, take the [FLOOR_PERCENTILE] percentile as the noise floor,
 * and call a frame active when it is both above [ABSOLUTE_DBFS] and at least [ABOVE_FLOOR_DB] over that floor. Speech is present when the
 * active frames add up to at least [MIN_ACTIVE_MS].
 *
 * Every threshold is deliberately lenient. A wrong "no speech" verdict only costs the user a tap on Transcribe again (which bypasses this
 * check), but dropping quiet real speech loses their words. So a whisper at about -40 dBFS still passes, and only 200 ms of it is needed.
 * In a loud environment the floor+8 dB rule can reject normal speech, so when the noise floor is at or above [NOISY_FLOOR_DBFS] the check
 * fails open: it returns true and lets the engine decide (the NonSpeechTags filter still catches "[Music]"). Losing real words is worse than
 * one extra call.
 * Pure Kotlin, no Android imports.
 */
object SpeechPresence {
    const val FRAME_MS = 20
    /** Absolute gate: frames quieter than this are never speech. */
    const val ABSOLUTE_DBFS = -45.0
    /** A frame must also stand this far above the noise floor, so steady hum and room noise do not count. */
    const val ABOVE_FLOOR_DB = 8.0
    /** The noise floor is this percentile of the frame levels (0.20 is the 20th). */
    const val FLOOR_PERCENTILE = 0.20
    /** Active frames must total at least this long, which rejects a single click or cough. */
    const val MIN_ACTIVE_MS = 200
    /**
     * When the noise floor is at or above this level (car, cafe, loud music), the floor+8 dB rule could reject normal speech, so the check
     * returns true and lets the engine decide. A wrongly sent piece costs one call, a dropped piece loses real words.
     */
    const val NOISY_FLOOR_DBFS = -35.0
    /** Level used for a frame of pure digital silence. */
    private const val SILENT_DBFS = -120.0

    fun hasSpeech(pcm: ByteArray, sampleRate: Int = 16000): Boolean {
        val frameSamples = sampleRate * FRAME_MS / 1000
        if (frameSamples <= 0) return false
        val frames = pcm.size / 2 / frameSamples
        if (frames == 0) return false
        val levels = DoubleArray(frames)
        for (f in 0 until frames) {
            var sum = 0.0
            val base = f * frameSamples * 2
            for (s in 0 until frameSamples) {
                val i = base + s * 2
                val n = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 255)).toShort() / 32768.0
                sum += n * n
            }
            val rms = sqrt(sum / frameSamples)
            levels[f] = if (rms <= 0.0) SILENT_DBFS else maxOf(SILENT_DBFS, 20 * log10(rms))
        }
        val sorted = levels.sortedArray()
        val floor = sorted[((frames - 1) * FLOOR_PERCENTILE).toInt()]
        if (floor >= NOISY_FLOOR_DBFS) return true
        val threshold = maxOf(ABSOLUTE_DBFS, floor + ABOVE_FLOOR_DB)
        val active = levels.count { it >= threshold }
        return active * FRAME_MS >= MIN_ACTIVE_MS
    }
}
