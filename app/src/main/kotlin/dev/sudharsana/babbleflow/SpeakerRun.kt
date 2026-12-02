package dev.sudharsana.babbleflow

import java.io.IOException
import java.io.InputStream
import kotlin.math.sqrt

/** One stretch of one speaker as the diarizer reports it: seconds from the start of what it was given, speaker numbered from 0 within that call. */
internal class RawTurn(val startSec: Float, val endSec: Float, val speaker: Int)

/** The part of sherpa-onnx the run needs, so everything around it can be tested without the native library. */
internal interface DiarizerBackend {
    /** The turns of [samples] (16 kHz mono floats). [numClusters] is the number of people when the user said, else null and [threshold] decides. */
    fun diarize(samples: FloatArray, numClusters: Int?, threshold: Float): List<RawTurn>
    /** The voice embedding of [samples], or null when there is too little speech. */
    fun embed(samples: FloatArray): FloatArray?
}

/**
 * The speaker pass over a whole meeting (ADR-011 section 3, path B, step 1). The whole meeting as floats is 230 MB an hour, so the audio is read in
 * windows with a short overlap; each window is diarized on its own, and the speakers of a window are linked to the speakers found so far by the
 * cosine similarity of their voice embeddings, so a person keeps one label for the whole meeting. Each window owns the audio up to the middle of its overlap with the next, so turns tile with no overlap and one cut by a window edge is joined again.
 * Pure apart from the [DiarizerBackend]; nothing here touches Android.
 */
internal object SpeakerRun {
    const val SAMPLE_RATE = 16_000
    const val BYTES_PER_MS = 32      // 16 kHz, 16 bit, mono
    /** A window is read whole as floats (4 bytes a sample): 15 minutes is about 58 MB, which the speaker process holds with room for the models. */
    const val WINDOW_MS = 15L * 60_000
    const val OVERLAP_MS = 5_000L
    /** Two voices at least this alike (cosine) are the same person. Provisional until device check DM7 tunes it on labelled recordings. */
    const val LINK_THRESHOLD = 0.5f
    /**
     * The clustering threshold when the user did not say how many people spoke. DM7 replica sweep (AMI, 7 meetings, no count, cap 8): 0.9 and 0.75 split one
     * voice into many speakers (23 to 32 found where 4 spoke), 1.0 gave mean DER 21.6% and 1.1 gave 25.0% with collapsed counts. Chosen from desktop replica data
     * only, with a phone confirmation owed (ADR-011 Device gates).
     */
    const val CLUSTER_THRESHOLD = 1.0f
    /** The most speakers a pass invents when the user gave no count; with a count the user's number is the cap. A sweep of caps 5 to 12 favoured 6 to 8. */
    const val NO_COUNT_CAP = 8
    private const val MAX_EMBED_MS = 20_000L
    private const val MIN_EMBED_MS = 1_000L

    class Window(val index: Int, val startMs: Long, val endMs: Long)
    class Result(val turns: List<SpeakerTurn>, val speakers: Int)

    /** Windows over `[0, totalMs]`, each starting [overlapMs] before the one before ends; a tail too short to be a window is absorbed by the last one. */
    fun plan(totalMs: Long, windowMs: Long = WINDOW_MS, overlapMs: Long = OVERLAP_MS): List<Window> {
        require(windowMs > 4 * overlapMs && overlapMs >= 0) { "Window and overlap" }
        if (totalMs <= 0) return emptyList()
        val out = ArrayList<Window>(); var start = 0L
        while (true) {
            var end = start + windowMs
            if (totalMs - end < 2 * overlapMs) end = totalMs
            out += Window(out.size, start, end)
            if (end >= totalMs) return out
            start = end - overlapMs
        }
    }

    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0.0; var na = 0.0; var nb = 0.0
        for (i in a.indices) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
        return if (na <= 0.0 || nb <= 0.0) 0f else (dot / (sqrt(na) * sqrt(nb))).toFloat()
    }

    /**
     * Gives each local speaker of a window a global id. The most alike pairs of local speaker and known speaker (at least [LINK_THRESHOLD], one to
     * one) are linked first; a local speaker left over is a new person, unless [maxSpeakers] people are already known, when it goes to the most
     * alike one. A local speaker with no usable voice (null) is a new person or, at the cap, speaker 0.
     */
    internal class Linker(private val maxSpeakers: Int?, private val threshold: Float = LINK_THRESHOLD) {
        private val sums = ArrayList<FloatArray>()
        val count get() = sums.size
        private fun cap() = maxSpeakers ?: NO_COUNT_CAP

        fun assign(local: List<FloatArray?>): IntArray {
            val ids = IntArray(local.size) { -1 }
            val pairs = ArrayList<Triple<Float, Int, Int>>()
            for (i in local.indices) { val e = local[i] ?: continue; for (j in sums.indices) pairs += Triple(cosine(e, sums[j]), i, j) }
            val taken = HashSet<Int>()
            for ((sim, i, j) in pairs.sortedByDescending { it.first }) {
                if (sim < threshold) break
                if (ids[i] != -1 || j in taken) continue
                ids[i] = j; taken += j
            }
            for (i in local.indices) {
                if (ids[i] != -1) continue
                val e = local[i]
                ids[i] = when {
                    sums.size < cap() -> { sums += (e?.copyOf() ?: FloatArray(0)); sums.lastIndex }
                    e == null || sums.isEmpty() -> 0
                    else -> sums.indices.maxByOrNull { cosine(e, sums[it]) } ?: 0
                }
            }
            // The known voices learn from this window.
            for (i in local.indices) {
                val e = local[i] ?: continue; val s = sums[ids[i]]
                if (s.isEmpty()) sums[ids[i]] = e.copyOf() else if (s.size == e.size) for (k in s.indices) s[k] += e[k]
            }
            return ids
        }
    }

    /**
     * Runs the whole pass over [pcm] (16 kHz 16 bit little endian mono, [totalMs] long). [numSpeakers] is what the user said, or null. [cancelled] is
     * asked between windows, [progress] gets 0 to 100. A short read at the end of [pcm] shortens the last window; no audio at all is no turns.
     */
    fun run(
        pcm: InputStream, totalMs: Long, numSpeakers: Int?, backend: DiarizerBackend,
        windowMs: Long = WINDOW_MS, overlapMs: Long = OVERLAP_MS, cancelled: () -> Boolean = { false }, progress: (Int) -> Unit = {},
    ): Result {
        require(numSpeakers == null || numSpeakers in 1..SpeakerSegments.MAX_SPEAKERS) { "Speaker count" }
        val windows = plan(totalMs, windowMs, overlapMs)
        val linker = Linker(numSpeakers)
        val turns = ArrayList<SpeakerTurn>()
        var carry = ByteArray(0)
        for (w in windows) {
            if (cancelled()) throw java.util.concurrent.CancellationException("Speaker pass cancelled")
            val want = ((w.endMs - w.startMs) * BYTES_PER_MS).toInt()
            val fresh = readUpTo(pcm, want - carry.size)
            val bytes = carry + fresh
            if (bytes.size < BYTES_PER_MS * 1_000) break                     // under a second of audio left: nothing to label
            val samples = floats(bytes)
            val last = w.index == windows.lastIndex || fresh.size < want - carry.size
            carry = if (last) ByteArray(0) else bytes.copyOfRange(bytes.size - (overlapMs * BYTES_PER_MS).toInt(), bytes.size)
            val raw = backend.diarize(samples, numSpeakers, CLUSTER_THRESHOLD).filter { it.endSec > it.startSec && it.startSec >= 0f }
            val localIds = raw.map { it.speaker }.distinct().sorted()
            val embeddings = localIds.map { id -> speakerAudio(samples, raw.filter { it.speaker == id }).takeIf { it.isNotEmpty() }?.let(backend::embed) }
            val globals = linker.assign(embeddings)
            val globalOf = localIds.zip(globals.toList()).toMap()
            val from = if (w.index == 0) 0L else w.startMs + overlapMs / 2
            val to = if (last) Long.MAX_VALUE else w.endMs - overlapMs / 2
            for (t in raw) {
                // Clipped to what this window owns, so neighbouring windows tile with no overlap and no gap.
                val s = maxOf(from, (w.startMs + Math.round(t.startSec * 1000.0)).coerceIn(0L, totalMs)); val e = minOf(to, (w.startMs + Math.round(t.endSec * 1000.0)).coerceIn(0L, totalMs))
                if (e > s) turns += SpeakerTurn("s${globalOf.getValue(t.speaker)}", s, e)
            }
            progress(((w.index + 1) * 100) / windows.size)
            if (last) break
        }
        progress(100)
        turns.sortWith(compareBy({ it.startMs }, { it.endMs }))
        // A turn cut by a window edge is one turn again.
        val joined = ArrayList<SpeakerTurn>(turns.size)
        for (t in turns) {
            val last = joined.lastOrNull()
            if (last != null && last.speaker == t.speaker && t.startMs <= last.endMs) joined[joined.lastIndex] = last.copy(endMs = maxOf(last.endMs, t.endMs)) else joined += t
        }
        return Result(joined, linker.count)
    }

    /** Up to [MAX_EMBED_MS] of one speaker's audio, in order; null when there is less than [MIN_EMBED_MS]. */
    private fun speakerAudio(samples: FloatArray, turns: List<RawTurn>): FloatArray {
        val out = ArrayList<FloatArray>(); var total = 0L
        for (t in turns.sortedBy { it.startSec }) {
            if (total >= MAX_EMBED_MS * SAMPLE_RATE / 1000) break
            val a = (t.startSec * SAMPLE_RATE).toInt().coerceIn(0, samples.size); val b = (t.endSec * SAMPLE_RATE).toInt().coerceIn(a, samples.size)
            val piece = samples.copyOfRange(a, minOf(b, a + (MAX_EMBED_MS * SAMPLE_RATE / 1000 - total).toInt())); out += piece; total += piece.size
        }
        val all = FloatArray(total.toInt()); var at = 0
        for (p in out) { System.arraycopy(p, 0, all, at, p.size); at += p.size }
        return if (all.size < MIN_EMBED_MS * SAMPLE_RATE / 1000) FloatArray(0) else all
    }

    private fun floats(bytes: ByteArray): FloatArray = FloatArray(bytes.size / 2) { i -> ((bytes[2 * i + 1].toInt() shl 8) or (bytes[2 * i].toInt() and 255)).toShort() / 32768f }

    private fun readUpTo(input: InputStream, n: Int): ByteArray {
        if (n <= 0) return ByteArray(0)
        val out = ByteArray(n); var got = 0
        while (got < n) {
            val r = try { input.read(out, got, n - got) } catch (e: IOException) { throw e }
            if (r < 0) break
            got += r
        }
        return if (got == n) out else out.copyOf(got - got % 2)
    }
}
