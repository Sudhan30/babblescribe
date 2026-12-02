package dev.sudharsana.babbleflow

import android.os.Bundle
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/** What the `:speaker` process accepts from the app and what the app accepts back: the checks the security review rests on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeakerProtocolTest {
    private lateinit var root: File
    private lateinit var models: File

    @Before fun setUp() {
        root = Files.createTempDirectory("speaker-protocol").toFile()
        models = File(root, "files/models").apply { mkdirs() }
    }
    @After fun tearDown() { root.deleteRecursively() }

    /** A pack folder with every file at its pinned size (sparse, so no 28 MB is written). The contents are not checked by readRun. */
    private fun pack(parent: File, name: String = SpeakerPack.ARCHIVE): File = File(parent, name).apply {
        mkdirs()
        for (f in SpeakerPack.FILES) RandomAccessFile(File(this, f.name), "rw").use { it.setLength(f.bytes) }
    }
    private fun run(dir: String?, total: Long = 60_000, speakers: Int = 0, token: Int = 7) = Bundle().apply {
        if (dir != null) putString(SpeakerProtocol.MODEL_DIR, dir)
        putLong(SpeakerProtocol.TOTAL_MS, total); putInt(SpeakerProtocol.SPEAKERS, speakers); putInt(SpeakerProtocol.TOKEN, token)
    }
    private fun read(b: Bundle) = SpeakerProtocol.readRun(b, models)

    // ---- readRun: the only folder the process will open ----
    @Test fun `the pack folder inside models is accepted, with its count and token`() {
        val dir = pack(models)
        val r = read(run(dir.path, 3_600_000, speakers = 4, token = 99))!!
        assertEquals(dir.canonicalFile, r.modelDir); assertEquals(3_600_000L, r.totalMs); assertEquals(4, r.speakers); assertEquals(99, r.token)
        assertNull("0 means the user did not say", read(run(dir.path, speakers = 0))!!.speakers)
    }

    @Test fun `a path that climbs out of models to another complete pack is refused`() {
        pack(File(root, "files/elsewhere"))
        assertNull(read(run("${models.path}/../elsewhere/${SpeakerPack.ARCHIVE}")))
        assertNull(read(run("${models.path}/../../${SpeakerPack.ARCHIVE}")))
    }

    @Test fun `a dotted path that lands on the real pack folder is the real pack folder, nothing else`() {
        val dir = pack(models); File(models, "x").mkdirs()
        assertEquals(dir.canonicalFile, read(run("${models.path}/x/../${SpeakerPack.ARCHIVE}"))!!.modelDir)
    }

    @Test fun `a pack folder that is a symlink to somewhere else is refused`() {
        val elsewhere = pack(File(root, "files/elsewhere"))
        Files.createSymbolicLink(File(models, SpeakerPack.ARCHIVE).toPath(), elsewhere.toPath())
        assertNull("canonical parent is not models", read(run(File(models, SpeakerPack.ARCHIVE).path)))
        // a link that does point inside models but at a folder with another name
        val other = pack(models, "other-pack"); File(models, SpeakerPack.ARCHIVE).delete()
        Files.createSymbolicLink(File(models, SpeakerPack.ARCHIVE).toPath(), other.toPath())
        assertNull("canonical name is other-pack", read(run(File(models, SpeakerPack.ARCHIVE).path)))
    }

    @Test fun `a complete pack under another name is refused`() {
        assertNull(read(run(pack(models, "speech-model").path)))
        assertNull(read(run(pack(models, "${SpeakerPack.ARCHIVE}-copy").path)))
    }

    @Test fun `the models folder itself, a relative path, an empty path and a missing path are refused`() {
        pack(models)
        assertNull(read(run(models.path))); assertNull(read(run("")))
        assertNull(read(run(SpeakerPack.ARCHIVE)))
        assertNull(read(run(null)))
        assertNull(read(run(File(models, "nothing-here").path)))
    }

    @Test fun `an incomplete pack is refused, a missing file or a wrong size`() {
        val dir = pack(models)
        for (f in SpeakerPack.FILES) {
            val file = File(dir, f.name)
            RandomAccessFile(file, "rw").use { it.setLength(f.bytes - 1) }; assertNull("short ${f.name}", read(run(dir.path)))
            RandomAccessFile(file, "rw").use { it.setLength(f.bytes + 1) }; assertNull("long ${f.name}", read(run(dir.path)))
            file.delete(); assertNull("missing ${f.name}", read(run(dir.path)))
            RandomAccessFile(file, "rw").use { it.setLength(f.bytes) }; assertNotNull("restored ${f.name}", read(run(dir.path)))
        }
        File(dir, SpeakerPack.EMBEDDING).delete(); File(dir, SpeakerPack.EMBEDDING).mkdir()
        assertNull("a folder where a file belongs", read(run(dir.path)))
    }

    @Test fun `a length or a count out of range is refused`() {
        val dir = pack(models).path
        for (total in listOf(0L, 999L, -1L, Long.MIN_VALUE, SpeakerProtocol.MAX_TOTAL_MS + 1, Long.MAX_VALUE)) assertNull("total $total", read(run(dir, total)))
        for (speakers in listOf(-1, 33, 1000, Int.MIN_VALUE, Int.MAX_VALUE)) assertNull("speakers $speakers", read(run(dir, speakers = speakers)))
        assertNotNull(read(run(dir, 1_000))); assertNotNull(read(run(dir, SpeakerProtocol.MAX_TOTAL_MS))); assertNotNull(read(run(dir, speakers = 32)))
    }

    @Test fun `a bundle of the wrong types is refused, not thrown`() {
        pack(models)
        assertNull(read(Bundle().apply { putInt(SpeakerProtocol.MODEL_DIR, 5); putLong(SpeakerProtocol.TOTAL_MS, 60_000) }))
        assertNull(read(Bundle()))
    }

    // ---- readResult: what the app will believe from the process ----
    private fun answer(turns: List<SpeakerTurn> = listOf(SpeakerTurn("s0", 0, 1_000), SpeakerTurn("s1", 1_000, 2_500)), speakers: Int = 2) = SpeakerProtocol.resultBundle(turns, speakers, token = 7)
    private fun total(b: Bundle, ms: Long = 10_000) = SpeakerProtocol.readResult(b, ms)

    @Test fun `a well formed answer is read back`() {
        val a = total(answer())!!
        assertEquals(listOf(SpeakerTurn("s0", 0, 1_000), SpeakerTurn("s1", 1_000, 2_500)), a.turns); assertEquals(2, a.speakers)
        assertEquals("an empty answer is a valid answer", 0, total(answer(emptyList(), 0))!!.turns.size)
        assertNotNull("id 31 is the last", total(answer(listOf(SpeakerTurn("s31", 0, 10)), 32)))
    }

    @Test fun `arrays of different sizes are refused`() {
        for (key in listOf(SpeakerProtocol.STARTS, SpeakerProtocol.ENDS)) assertNull(key, total(answer().apply { putLongArray(key, longArrayOf(0)) }))
        assertNull(total(answer().apply { putIntArray(SpeakerProtocol.IDS, intArrayOf(0, 1, 2)) }))
        for (key in listOf(SpeakerProtocol.STARTS, SpeakerProtocol.ENDS, SpeakerProtocol.IDS)) assertNull("no $key", total(answer().apply { remove(key) }))
    }

    @Test fun `a time outside the meeting is refused`() {
        assertNull("end past the meeting", total(answer(listOf(SpeakerTurn("s0", 0, 10_001)))))
        assertNull("start past the meeting", total(answer(listOf(SpeakerTurn("s0", 10_000, 10_001)))))
        assertNull("negative start", total(answer().apply { putLongArray(SpeakerProtocol.STARTS, longArrayOf(-1, 1_000)) }))
        assertNull("empty turn", total(answer(listOf(SpeakerTurn("s0", 500, 500)))))
        assertNull("end before start", total(answer().apply { putLongArray(SpeakerProtocol.ENDS, longArrayOf(1_000, 900)) }))
        assertNotNull("exactly the end of the meeting is inside it", total(answer(listOf(SpeakerTurn("s0", 9_000, 10_000)))))
    }

    @Test fun `a speaker id of 32 or more, or below 0, or a count out of range, is refused`() {
        assertNull(total(answer().apply { putIntArray(SpeakerProtocol.IDS, intArrayOf(0, 32)) }))
        assertNull(total(answer().apply { putIntArray(SpeakerProtocol.IDS, intArrayOf(-1, 0)) }))
        assertNull(total(answer(speakers = 33))); assertNull(total(answer().apply { putInt(SpeakerProtocol.COUNT, -1) }))
    }

    @Test fun `more turns than the bound are refused, and the sender cuts at the bound`() {
        val many = (0 until SpeakerProtocol.MAX_TURNS + 5).map { SpeakerTurn("s0", it * 10L, it * 10L + 5) }
        val sent = SpeakerProtocol.resultBundle(many, 1, 7)
        assertEquals(SpeakerProtocol.MAX_TURNS, sent.getLongArray(SpeakerProtocol.STARTS)!!.size)
        assertNotNull(SpeakerProtocol.readResult(sent, 1_000_000))
        assertNull(SpeakerProtocol.readResult(sent.apply { val n = SpeakerProtocol.MAX_TURNS + 1; putLongArray(SpeakerProtocol.STARTS, LongArray(n) { it * 10L }); putLongArray(SpeakerProtocol.ENDS, LongArray(n) { it * 10L + 5 }); putIntArray(SpeakerProtocol.IDS, IntArray(n)) }, 1_000_000))
    }

    @Test fun `the token travels in every reply and a bundle without one reads as 0`() {
        assertEquals(7, SpeakerProtocol.tokenOf(answer())); assertEquals(5, SpeakerProtocol.tokenOf(SpeakerProtocol.replyData(5)))
        assertEquals(9, SpeakerProtocol.tokenOf(SpeakerProtocol.failedBundle("x", 9)))
        assertEquals(0, SpeakerProtocol.tokenOf(Bundle())); assertEquals(0, SpeakerProtocol.tokenOf(null))
    }
}
