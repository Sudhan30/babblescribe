package dev.sudharsana.babbleflow

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Two workarounds for limits of sherpa-onnx's Whisper decoder (1.13.8), pure and free of native code (the decode is a lambda, so both are tested with fakes).
 *
 * 1. The window: a Whisper decode keeps only the first 29.5 s of audio (`offline-recognizer-whisper-impl.h`: from 2950 feature frames on it "processes
 *    only the first 30 seconds and discards the remaining data", and it cuts at 2950 frames). The end of a longer piece is silently lost, so every
 *    piece is split before any decode until each part fits ([WINDOW_SAMPLES]). This applies to every Whisper model.
 * 2. The token cap: a decode stops at `min(int(frames / 100.0 * 6), 224)` tokens, where frames is the sample count over 160 at 16 kHz. A script that
 *    needs several byte tokens per letter reaches that cap on an ordinary sentence and the end of the take is lost. When the cap stopped a decode, the
 *    same audio is decoded again with silence added (the cap grows with the length), and if that is still capped the audio is split at its quietest
 *    point and each part is decoded the same way. Used only for multilingual Whisper (`capRetry`).
 */
internal object WhisperCap {
    const val RATE = 16_000
    /**
     * What one Whisper decode can hold: 29.5 s, in samples. Sherpa cuts at 2950 feature frames, and a piece of n samples has `1 + (n - 400) / 160` frames,
     * so anything from 472,240 samples on loses its end. A piece longer than this is split before it is decoded.
     */
    const val WINDOW_SAMPLES = 472_000
    /**
     * What one Omnilingual decode may hold: 30 s. The model attends over the whole piece, so memory and time grow with the square of the length and
     * the text falls apart past about 40 s (measured with sherpa-onnx 1.13.8: 13 s 0.7 GB, 43 s 1.4 GB, 67 s 3.1 GB and 72% word errors, 124 s 7.3 GB
     * and 63%). A longer piece is split at its quietest point before it is decoded, the same way as a long Whisper piece.
     */
    const val CHUNK_SECONDS = 30
    const val CHUNK_SAMPLES = CHUNK_SECONDS * RATE
    /** Padding never takes a piece past this length. */
    const val MAX_PADDED_SAMPLES = 29 * RATE
    const val PAD_FACTOR = 4
    /** A piece shorter than this is not split any further. */
    const val MIN_SPLIT_SAMPLES = 2 * RATE
    const val MAX_DEPTH = 4
    private const val WINDOW_MS_SAMPLES = 300 * RATE / 1000
    private const val STEP_SAMPLES = 10 * RATE / 1000

    /**
     * What a model needs: nothing (Parakeet, Moonshine, IndicConformer), the 29.5 s window (English only Whisper), the window and the token cap retry
     * (multilingual Whisper), or the 30 s chunk limit ([CHUNK], Omnilingual: split long pieces, no retry).
     */
    enum class Use { NONE, WINDOW, WINDOW_AND_CAP, CHUNK }

    fun use(architecture: ModelArchitecture, model: Model?): Use = when {
        architecture == ModelArchitecture.OMNILINGUAL_CTC -> Use.CHUNK
        architecture != ModelArchitecture.WHISPER -> Use.NONE
        LocalTranscriber.multilingualWhisper(architecture, model) -> Use.WINDOW_AND_CAP
        else -> Use.WINDOW
    }

    /** One native decode: what it wrote, how many text tokens it produced, and the recognition to hand back when no retry was needed. */
    class Pass(val text: String, val tokenCount: Int, val language: String?, val recognition: LocalTranscriber.Recognition)

    /** The token cap sherpa applies to [samples] samples at 16 kHz. */
    fun cap(samples: Int): Int = min(((samples / 160) / 100.0 * 6).toInt(), 224)

    /**
     * Whether a decode of [samples] samples that wrote [tokens] tokens was stopped by the cap. The measured value is exactly the cap; one less is
     * kept as margin. Every decode gets at most [WINDOW_SAMPLES], so the cap is never judged for audio sherpa would cut.
     */
    fun hit(tokens: Int, samples: Int): Boolean = tokens >= cap(samples) - 1

    /** The length a capped piece is padded to: four times its length, at most 29 s, never shorter than it is. */
    fun paddedLength(samples: Int): Int = max(samples, min(MAX_PADDED_SAMPLES.toLong(), PAD_FACTOR.toLong() * samples).toInt())

    /**
     * The sample index to cut at: the centre of the quietest 300 ms window (RMS, 10 ms steps) that lies between 40% and 60% of [audio]. The first of
     * equally quiet windows wins. Needs audio of at least 1 s.
     */
    fun quietestCut(audio: FloatArray): Int {
        val n = audio.size
        val lo = (n * 0.4).toInt()
        val hi = (n * 0.6).toInt() - WINDOW_MS_SAMPLES
        if (hi < lo) return n / 2
        val sums = DoubleArray(n + 1)
        for (i in 0 until n) sums[i + 1] = sums[i] + audio[i].toDouble() * audio[i]
        var best = lo
        var bestRms = Double.MAX_VALUE
        var start = lo
        while (start <= hi) {
            val rms = sqrt((sums[start + WINDOW_MS_SAMPLES] - sums[start]) / WINDOW_MS_SAMPLES)
            if (rms < bestRms) { bestRms = rms; best = start }
            start += STEP_SAMPLES
        }
        return best + WINDOW_MS_SAMPLES / 2
    }

    /**
     * Decodes [audio] with [native] so that no decode gets more than [WINDOW_SAMPLES]. A longer piece is split at its quietest point, again and again
     * until every part fits, and the texts are joined. With [capRetry] (multilingual Whisper), a decode the cap stopped is repeated padded, and split
     * if that is capped too. A piece that fits and was not capped is returned as it is, with its times if it had any, after exactly one call. Anything
     * that was split or padded comes back as plain text and language: no token times, because they would not line up with the original audio.
     * The splits made only to fit the window are not depth limited (each half is shorter, so they end); the splits after a capped retry are.
     * A model that needs [Use.NONE] is decoded once, whole, whatever its length. [Use.CHUNK] splits at [CHUNK_SECONDS] seconds of [rate] instead of [WINDOW_SAMPLES] (Whisper's window is only valid at 16 kHz).
     */
    fun decode(audio: FloatArray, use: Use, maxDepth: Int = MAX_DEPTH, rate: Int = RATE, native: (FloatArray) -> Pass): LocalTranscriber.Recognition {
        if (use == Use.NONE) return native(audio).recognition
        val capRetry = use == Use.WINDOW_AND_CAP
        val window = if (use == Use.CHUNK) CHUNK_SECONDS * rate else WINDOW_SAMPLES
        if (audio.size <= window) {
            val first = native(audio)
            if (!capRetry || !hit(first.tokenCount, audio.size)) return first.recognition
            val retry = retryOrSplit(audio, first, 0, maxDepth, native)
            return LocalTranscriber.Recognition(retry.first, retry.second)
        }
        val parts = fit(audio, window, capRetry, maxDepth, native)
        return LocalTranscriber.Recognition(parts.first, parts.second)
    }

    private fun fit(audio: FloatArray, window: Int, capRetry: Boolean, maxDepth: Int, native: (FloatArray) -> Pass): Pair<String, String?> {
        if (audio.size > window) {
            val cut = quietestCut(audio)
            val left = fit(audio.copyOfRange(0, cut), window, capRetry, maxDepth, native)
            val right = fit(audio.copyOfRange(cut, audio.size), window, capRetry, maxDepth, native)
            return join(left.first, right.first) to (left.second ?: right.second)
        }
        return if (capRetry) piece(audio, 0, maxDepth, native) else native(audio).let { it.text to it.language }
    }

    private fun retryOrSplit(audio: FloatArray, first: Pass, depth: Int, maxDepth: Int, native: (FloatArray) -> Pass): Pair<String, String?> {
        val padded = paddedLength(audio.size)
        val second = if (padded > audio.size) audio.copyOf(padded).let { p -> native(p).also { if (!hit(it.tokenCount, p.size)) return it.text to it.language } } else first
        if (audio.size < MIN_SPLIT_SAMPLES || depth >= maxDepth) return second.text to second.language
        val cut = quietestCut(audio)
        val left = piece(audio.copyOfRange(0, cut), depth + 1, maxDepth, native)
        val right = piece(audio.copyOfRange(cut, audio.size), depth + 1, maxDepth, native)
        return join(left.first, right.first) to (left.second ?: right.second)
    }

    private fun piece(audio: FloatArray, depth: Int, maxDepth: Int, native: (FloatArray) -> Pass): Pair<String, String?> {
        val first = native(audio)
        if (!hit(first.tokenCount, audio.size)) return first.text to first.language
        return retryOrSplit(audio, first, depth, maxDepth, native)
    }

    /** The two texts joined by one space, each trimmed; an empty side leaves just the other. */
    fun join(left: String, right: String): String = listOf(left.trim(), right.trim()).filter { it.isNotEmpty() }.joinToString(" ")
}
