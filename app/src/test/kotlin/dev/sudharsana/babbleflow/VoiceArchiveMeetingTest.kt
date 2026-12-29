package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CancellationException
import javax.crypto.KeyGenerator

/** A meeting restores whatever its number of parts, a restore respects Delete all, and an archive cut short is not left behind. */
@RunWith(RobolectricTestRunner::class)
class VoiceArchiveMeetingTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private fun store() = VoiceRecordingStore(File(RuntimeEnvironment.getApplication().cacheDir, "meeting-${UUID.randomUUID()}"), AesHistoryCipher { key })

    /** One audio segment and three turns, as a meeting stores them. */
    private fun meeting(): Pair<ByteArray, String> {
        val source = store()
        source.create("meet", 16000); source.append("meet", ByteArray(3200) { 1 }); source.modify("meet") { it.copy(status = "complete") }
        listOf("one", "two", "three").forEachIndexed { i, t -> source.text("meet", i, StudioText(t)) }
        val bytes = ByteArrayOutputStream(); val recovery = BackupRecoveryKey.generate()
        VoiceArchive.export(source, bytes, recovery)
        return bytes.toByteArray() to recovery
    }

    @Test fun `a meeting with more parts than audio segments restores`() {
        val archive = meeting(); val target = store()
        assertEquals(1, VoiceArchive.restore(target, ByteArrayInputStream(archive.first), archive.second))
        assertEquals(1, target.get("meet").chunks)
        assertEquals(listOf("one", "two", "three"), (0 until target.get("meet").transcriptChunks).map { target.text("meet", it).original })
    }

    /** Clears or deletes through [during] at the first read of the archive. */
    private fun during(archive: ByteArray, action: () -> Unit) = object : ByteArrayInputStream(archive) {
        var done = false
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (!done) { done = true; action() }
            return super.read(b, off, len)
        }
    }

    @Test fun `an archive restore under way adds nothing after Delete all, and names no count`() {
        val archive = meeting(); val target = store()
        val model = VoiceArchiveViewModel()
        model.perform {
            val count = VoiceArchive.restore(target, during(archive.first) { target.clearAll() }, archive.second)
            val said: (android.content.Context) -> String = { "Restored $count" }
            said
        }
        assertEquals(emptyList<String>(), target.ids())
        assertEquals("", model.message!!(RuntimeEnvironment.getApplication()))
    }

    @Test fun `a note deleted while an archive restore runs does not get its audio back`() {
        val archive = meeting(); val target = store()
        assertEquals(0, VoiceArchive.restore(target, during(archive.first) { target.noteDeleted("meet") }, archive.second))
        assertEquals(emptyList<String>(), target.ids())
    }

    @Test fun `an unfinished file is removed however the writing ends`() {
        listOf<Throwable>(IOException("full"), IllegalStateException("bad"), CancellationException("left"), OutOfMemoryError()).forEach { failure ->
            var removed = 0
            val thrown = runCatching { orRemove({ removed++ }) { throw failure } }.exceptionOrNull()
            assertSame(failure, thrown)
            assertEquals("$failure", 1, removed)
        }
        var removed = 0
        orRemove({ removed++ }) {}
        assertEquals("a finished file stays", 0, removed)
    }

    @Test fun `an export that ends short removes its file`() {
        val source = store()
        source.create("take", 16000); source.append("take", ByteArray(3200) { 1 }); source.modify("take") { it.copy(status = "complete") }
        val recovery = BackupRecoveryKey.generate()
        var removed = 0
        assertThrows(IOException::class.java) {
            exportArchive(source, recovery, { removed++ }) { object : java.io.OutputStream() { override fun write(b: Int) = throw IOException("full") } }
        }
        assertEquals(1, removed)
        exportArchive(source, recovery, { removed++ }) { ByteArrayOutputStream() }
        assertEquals("a finished file stays", 1, removed)
    }

    @Test fun `a long part is drawn in pieces that together are the whole of it`() {
        val text = "word ".repeat(3_000) + "x".repeat(12_000) + "\uD83D\uDE00".repeat(4_000)
        val pieces = drawnPieces(text)
        assertEquals(text, pieces.joinToString(""))
        assertTrue(pieces.all { it.length in 1..DRAWN_PIECE })
        assertTrue(pieces.none { it.first().isLowSurrogate() || it.last().isHighSurrogate() })
        assertEquals(listOf("short"), drawnPieces("short"))
        assertEquals(listOf(""), drawnPieces(""))
    }
}
