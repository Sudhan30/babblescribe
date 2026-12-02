package dev.sudharsana.babbleflow

import java.util.Random
import kotlin.math.PI
import kotlin.math.sin

/** Synthetic 16 kHz 16-bit little-endian mono PCM for speech presence tests. */
object TestPcm {
    const val RATE = 16000
    fun dbToAmp(db: Double) = Math.pow(10.0, db / 20.0)
    private fun put(out: ByteArray, i: Int, v: Double) {
        val s = (v * 32767).coerceIn(-32768.0, 32767.0).toInt().toShort().toInt()
        out[2 * i] = (s and 255).toByte();out[2 * i + 1] = ((s shr 8) and 255).toByte()
    }
    fun silence(ms: Int) = ByteArray(RATE * ms / 1000 * 2)
    /** White noise whose RMS is about [db] dBFS. */
    fun noise(ms: Int, db: Double, seed: Long = 1): ByteArray {
        val n = RATE * ms / 1000;val out = ByteArray(n * 2);val r = Random(seed)
        // A uniform value in [-a, a] has RMS a / sqrt(3).
        val a = dbToAmp(db) * Math.sqrt(3.0)
        for (i in 0 until n) put(out, i, (r.nextDouble() * 2 - 1) * a)
        return out
    }
    /** A steady 50 Hz hum with RMS about [db] dBFS. */
    fun hum(ms: Int, db: Double): ByteArray {
        val n = RATE * ms / 1000;val out = ByteArray(n * 2);val a = dbToAmp(db) * Math.sqrt(2.0)
        for (i in 0 until n) put(out, i, a * sin(2 * PI * 50 * i / RATE))
        return out
    }
    /**
     * [totalMs] of noise at [noiseDb] with tone bursts of [burstMs] each, [bursts] times, evenly spaced. The tone is 200 Hz with harmonics and
     * has RMS about [toneDb] dBFS.
     */
    fun speechLike(totalMs: Int, noiseDb: Double, toneDb: Double, burstMs: Int, bursts: Int): ByteArray {
        val out = noise(totalMs, noiseDb)
        // sin(1) + 0.5 sin(2) + 0.25 sin(3) has RMS sqrt((1 + .25 + .0625) / 2).
        val a = dbToAmp(toneDb) / Math.sqrt((1 + .25 + .0625) / 2)
        val gap = totalMs / bursts
        for (b in 0 until bursts) {
            val start = (b * gap + gap / 4) * RATE / 1000
            val len = burstMs * RATE / 1000
            for (k in 0 until len) {
                val i = start + k;if (i >= out.size / 2) break
                val t = i.toDouble() / RATE
                val v = a * (sin(2 * PI * 200 * t) + .5 * sin(2 * PI * 400 * t) + .25 * sin(2 * PI * 600 * t))
                val old = ((out[2 * i + 1].toInt() shl 8) or (out[2 * i].toInt() and 255)).toShort() / 32768.0
                put(out, i, old + v)
            }
        }
        return out
    }
    /** One second (32000 bytes) with half a second of speech like tone: stands in for a short real take in controller tests. */
    fun speech1s() = speechLike(1000, -60.0, -25.0, 250, 2)
    /** Same as [speech1s] but [ms] long (more noise, same two bursts). */
    fun speechMs(ms: Int) = speechLike(ms, -60.0, -25.0, 250, 2)
    /** A 30 s piece that clearly contains speech, for controller tests. */
    fun speech30s() = speechLike(30_000, -60.0, -25.0, 250, 4)
}
