package dev.sudharsana.babbleflow

import java.io.InputStream

/** Synthetic stand ins shared by the speaker tests: the "voice" of a stretch of audio is a constant sample level. Fixture audio only, no real speech. */
// ---- a stand in for sherpa: the "voice" of a stretch of audio is a constant sample level ----
internal val FIXTURE_LEVEL = 0.05f
internal fun fixtureSample(voice: Int): Short = if (voice < 0) 0 else ((voice + 1) * FIXTURE_LEVEL * 32768).toInt().toShort()

/** Generates s16le audio on the fly: second `t` carries voice `schedule(t)` (-1 is silence). Nothing big is held in memory. */
internal class FixturePcm(private val seconds: Int, private val schedule: (Int) -> Int, private val sampleOf: (Int) -> Short) : InputStream() {
    private var pos = 0L; private val total = seconds * 32_000L
    override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 255 }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (pos >= total) return -1
        val n = minOf(len.toLong(), total - pos).toInt()
        for (i in 0 until n) {
            val p = pos + i; val second = (p / 32_000).toInt(); val v = sampleOf(schedule(second)).toInt()
            b[off + i] = if (p % 2 == 0L) v.toByte() else (v shr 8).toByte()
        }
        pos += n; return n
    }
}
internal fun fixturePcm(seconds: Int, schedule: (Int) -> Int) = FixturePcm(seconds, schedule, ::fixtureSample)

/** Runs of equal level become turns, numbered by first appearance in the call (so numbering changes between windows), like a real clusterer. */
internal class FixtureBackend(val calls: MutableList<Pair<Int, Int?>> = mutableListOf(), val noEmbedding: Set<Int> = emptySet()) : DiarizerBackend {
    private fun voiceOf(avg: Float): Int = if (kotlin.math.abs(avg) < 0.01f) -1 else Math.round(avg / 0.05f) - 1
    override fun diarize(samples: FloatArray, numClusters: Int?, threshold: Float): List<RawTurn> {
        calls += samples.size to numClusters
        val block = 1_600; val out = ArrayList<RawTurn>(); val local = LinkedHashMap<Int, Int>()
        var runVoice = -2; var runStart = 0
        fun close(endBlock: Int) { if (runVoice >= 0) out += RawTurn(runStart * block / 16_000f, endBlock * block / 16_000f, local.getOrPut(runVoice) { local.size }) }
        val blocks = samples.size / block
        for (b in 0 until blocks) {
            var sum = 0f; for (i in 0 until block) sum += samples[b * block + i]
            val v = voiceOf(sum / block)
            if (v != runVoice) { close(b); runVoice = v; runStart = b }
        }
        close(blocks)
        return out
    }
    override fun embed(samples: FloatArray): FloatArray? {
        var sum = 0f; for (x in samples) sum += x
        val voice = voiceOf(sum / samples.size)
        if (voice < 0 || voice in noEmbedding) return null
        return FloatArray(8).also { it[voice % 8] = 1f }
    }
}

internal fun labelsByVoice(result: SpeakerRun.Result, schedule: (Int) -> Int): Map<Int, Set<String>> {
    val m = HashMap<Int, MutableSet<String>>()
    for (t in result.turns) for (sec in listOf(t.startMs / 1000, (t.startMs + t.endMs) / 2000, (t.endMs - 1) / 1000)) m.getOrPut(schedule(sec.toInt())) { mutableSetOf() } += t.speaker
    return m
}
