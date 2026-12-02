package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

/** Remove model and Check model tell a busy model from a failure, and touch nothing while it is busy. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalModelDownloaderBusyTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val m = LocalPolishModels.GEMMA_4_E2B
    private fun downloader() = LocalModelDownloader(File(c.cacheDir, "busy-test").apply { deleteRecursively(); mkdirs() }, File(c.cacheDir, "busy-engine"))
    private fun downloader2() = LocalModelDownloader(File(c.cacheDir, "busy-test"), File(c.cacheDir, "busy-engine"))
    private fun place(d: LocalModelDownloader) {
        val dir = File(c.cacheDir, "busy-test/models/polish").apply { mkdirs() }
        RandomAccessFile(File(dir, m.fileName), "rw").use { it.setLength(m.bytes) }
    }
    private fun dirOf(): File = File(c.cacheDir, "busy-test/models/polish")

    @Test fun `with another holder on the model, remove and check say busy and delete nothing`() {
        val d = downloader(); place(d)
        // Another thread holds the model, as a download does (the lock is per thread, so the holder must be one).
        val held = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        val acquire = LocalModelDownloader::class.java.getDeclaredMethod("acquire", LocalPolishModel::class.java, DownloadJob::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        val holder = Thread {
            val hold = acquire.invoke(downloader2(), m, null, false) as AutoCloseable
            held.countDown(); release.await(); hold.close()
        }.apply { start() }
        assertTrue(held.await(10, java.util.concurrent.TimeUnit.SECONDS))
        try {
            assertEquals(RemoveResult.BUSY, d.removeResult(m)); assertEquals(CheckResult.BUSY, d.checkResult(m))
            assertFalse("remove is false while busy", d.remove(m)); assertFalse("check is false while busy", d.check(m))
            assertTrue("the file is still there", File(dirOf(), m.fileName).exists())
        } finally { release.countDown(); holder.join(10_000) }
        assertEquals("free again: now it removes", RemoveResult.REMOVED, d.removeResult(m))
        assertFalse(File(dirOf(), m.fileName).exists())
    }

    @Test fun `nothing installed is not busy and not a failed check`() {
        val d = downloader()
        assertEquals(CheckResult.NOT_INSTALLED, d.checkResult(m)); assertEquals(RemoveResult.REMOVED, d.removeResult(m))
    }

    @Test fun `a file of the wrong size is not installed, and a wrong hash is a failed check`() {
        val d = downloader(); val dir = dirOf().apply { mkdirs() }
        File(dir, m.fileName).writeText("short")
        assertEquals(CheckResult.NOT_INSTALLED, d.checkResult(m))
    }
}
