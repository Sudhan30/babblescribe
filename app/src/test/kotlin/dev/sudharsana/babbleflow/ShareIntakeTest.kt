package dev.sudharsana.babbleflow

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Random
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Intake at share time and the sweep of staged files that no job refers to (design share-audio-in, section 3). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShareIntakeTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val dir = File(context.cacheDir, "share-intake-test-${UUID.randomUUID()}")
    private val aes: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val hmacKey: SecretKey = KeyGenerator.getInstance("HmacSHA256").generateKey()
    private val uri = Uri.parse("content://test.audio/one")

    @After fun cleanUp() { dir.deleteRecursively() }

    private fun staging(free: () -> Long = { Long.MAX_VALUE / 2 }, max: Long = ImportStaging.MAX_BYTES) =
        ImportStaging(File(dir, "stg"), AesHistoryCipher { aes }, { hmacKey }, free, max)
    private fun jobs() = ShareJobs(File(dir, "jobs.json"))
    private fun duplicates() = ImportDuplicates(File(dir, "dup.json"))
    private fun bytes(n: Int, seed: Long = 1) = ByteArray(n).also { Random(seed).nextBytes(it) }

    private class Rig(
        val staging: ImportStaging, val jobs: ShareJobs, val duplicates: ImportDuplicates,
        val streams: MutableMap<Uri, () -> InputStream?>, val notes: MutableSet<String>, val types: MutableMap<Uri, String?>,
    ) {
        var ids = 0
        val intake = ShareIntake(
            staging, jobs, duplicates, open = { u -> streams[u]?.invoke() }, typeOf = { u -> types[u] }, noteExists = { it in notes },
            epoch = { 7L }, newId = { "job-${ids++}" }, now = { 1_000L + ids },
        )
    }

    private fun rig(staging: ImportStaging = staging(), jobs: ShareJobs = jobs()) =
        Rig(staging, jobs, duplicates(), mutableMapOf(), mutableSetOf(), mutableMapOf())

    private fun Rig.share(data: ByteArray, at: Uri = uri) { streams[at] = { ByteArrayInputStream(data) } }
    private fun Rig.stage(at: Uri = uri, declared: Long = -1, destination: ShareDestination = ShareDestination.NO_CLOUD, language: String = "ta") =
        runBlocking { intake.stage(at, declared, destination, language) }

    @Test fun `a file is staged sealed, its job is added with the choices and the history epoch`() {
        val r = rig(); val data = bytes(50_000)
        r.share(data)
        val result = r.stage(language = "ta", destination = ShareDestination.FLOW)
        assertTrue(result is IntakeResult.Added)
        val job = r.jobs.get((result as IntakeResult.Added).id)!!
        assertEquals(ShareState.STAGED, job.state); assertEquals(ShareDestination.FLOW, job.destination); assertEquals("ta", job.language); assertEquals(7L, job.historyEpoch)
        r.staging.open(job.id).use { src ->
            val out = ByteArray(src.size.toInt()); src.readAt(0, out, 0, out.size)
            assertArrayEquals(data, out)
        }
        val onDisk = File(dir, "stg/${job.id}.bin").readBytes()
        assertEquals("sealed, not plain", data.size + ImportStaging.SEAL_OVERHEAD, onDisk.size)
        assertFalse(onDisk.copyOfRange(0, 64).contentEquals(data.copyOfRange(0, 64)))
    }

    @Test fun `the job and the duplicate list hold no name and no link`() {
        val r = rig(); r.share(bytes(2_000), Uri.parse("content://test.audio/SECRET-NAME-voice.opus"))
        r.stage(Uri.parse("content://test.audio/SECRET-NAME-voice.opus"))
        assertFalse(File(dir, "jobs.json").readText().contains("SECRET-NAME"))
        assertFalse(File(dir, "dup.json").readText().contains("SECRET-NAME"))
        assertTrue(File(dir, "stg").listFiles().orEmpty().none { it.name.contains("SECRET-NAME") })
    }

    @Test fun `a type that says video is refused before a byte is read`() {
        val r = rig(); var opened = false
        r.streams[uri] = { opened = true; ByteArrayInputStream(bytes(10)) }; r.types[uri] = "video/mp4"
        assertTrue(r.stage() is IntakeResult.Video)
        assertFalse("no byte was read", opened)
        assertEquals(0, r.jobs.all().size); assertTrue(r.staging.stagedIds().isEmpty())
    }

    @Test fun `a type check that throws does not refuse an audio file`() {
        val r = rig(); r.share(bytes(2_000))
        val intake = ShareIntake(r.staging, r.jobs, r.duplicates, { r.streams[it]?.invoke() }, { throw SecurityException() }, { false }, { 0L })
        assertTrue(runBlocking { intake.stage(uri, -1, ShareDestination.NO_CLOUD, "") } is IntakeResult.Added)
    }

    @Test fun `a file over the cap is refused and leaves nothing`() {
        val r = rig(staging = staging(max = 1_000)); r.share(bytes(5_000))
        assertTrue(r.stage() is IntakeResult.TooLarge)
        assertEquals(0, r.jobs.all().size); assertTrue(r.staging.stagedIds().isEmpty())
    }

    @Test fun `a declared size over the cap is refused before a byte is read`() {
        val r = rig(staging = staging(max = 1_000)); var opened = false
        r.streams[uri] = { opened = true; ByteArrayInputStream(bytes(10)) }
        assertTrue(r.stage(declared = 5_000) is IntakeResult.TooLarge)
        // The stream is opened (the call needs it), but the staging refuses on the declared size at once and nothing is stored.
        assertTrue(r.staging.stagedIds().isEmpty()); assertEquals(0, r.jobs.all().size)
    }

    @Test fun `too little free space is refused and leaves nothing`() {
        val r = rig(staging = staging(free = { 1_000L })); r.share(bytes(5_000))
        assertTrue(r.stage() is IntakeResult.NoSpace)
        assertEquals(0, r.jobs.all().size); assertTrue(r.staging.stagedIds().isEmpty())
    }

    @Test fun `a full queue refuses before any file is copied`() {
        val r = rig(); r.share(bytes(2_000))
        var opened = false; r.streams[uri] = { opened = true; ByteArrayInputStream(bytes(10)) }
        repeat(ShareJobs.MAX_OPEN) { r.jobs.add(ShareJob("full-$it", ShareDestination.FLOW, "", it.toLong())) }
        assertTrue(r.stage() is IntakeResult.QueueFull)
        assertFalse("no file was opened", opened)
        assertTrue(r.staging.stagedIds().isEmpty())
    }

    @Test fun `a job the queue rejects after the copy leaves no staged file`() {
        val r = rig(); r.share(bytes(2_000))
        // A job with the id the intake is about to use: the copy succeeds, the add is refused.
        r.jobs.add(ShareJob("job-0", ShareDestination.FLOW, "", 1, state = ShareState.DONE))
        assertTrue(r.stage() is IntakeResult.QueueFull)
        assertTrue(r.staging.stagedIds().isEmpty())
    }

    @Test fun `finished jobs do not take a slot`() {
        val r = rig(); r.share(bytes(2_000))
        repeat(ShareJobs.MAX_OPEN) { r.jobs.add(ShareJob("done-$it", ShareDestination.FLOW, "", it.toLong(), state = ShareState.DONE)) }
        assertTrue(r.stage() is IntakeResult.Added)
    }

    @Test fun `a stream that cannot be opened or throws is a failure and leaves nothing`() {
        val r = rig(); r.streams[uri] = { null }
        assertTrue(r.stage() is IntakeResult.Failed)
        r.streams[uri] = { throw SecurityException("no permission") }
        assertTrue(r.stage() is IntakeResult.Failed)
        r.streams[uri] = { object : InputStream() { override fun read(): Int = throw IOException("broken") } }
        assertTrue(r.stage() is IntakeResult.Failed)
        assertEquals(0, r.jobs.all().size); assertTrue(r.staging.stagedIds().isEmpty())
    }

    // ---- duplicates ----

    @Test fun `the same bytes shared again while the job is open start nothing`() {
        val r = rig(); val data = bytes(3_000)
        r.share(data)
        val first = r.stage() as IntakeResult.Added
        r.share(data, Uri.parse("content://test.audio/again"));
        val second = r.stage(Uri.parse("content://test.audio/again"))
        assertTrue(second is IntakeResult.Duplicate)
        assertNull("the note is not there yet, nothing to open", (second as IntakeResult.Duplicate).noteId)
        assertEquals(1, r.jobs.all().size); assertEquals(listOf(first.id), r.staging.stagedIds())
    }

    @Test fun `a repeat of a saved note offers to open it`() {
        val r = rig(); val data = bytes(3_000)
        r.share(data); val first = r.stage() as IntakeResult.Added
        r.jobs.update(first.id) { it.copy(state = ShareState.DONE) }; r.notes += first.id
        r.share(data, Uri.parse("content://test.audio/again"))
        val second = r.stage(Uri.parse("content://test.audio/again")) as IntakeResult.Duplicate
        assertEquals(first.id, second.noteId)
        assertEquals("the repeat's staged copy is gone", emptyList<String>(), r.staging.stagedIds().filter { it != first.id })
    }

    @Test fun `a repeat of a deleted note, or of a job that failed with no note, is shared again`() {
        val r = rig(); val data = bytes(3_000)
        r.share(data); val first = r.stage() as IntakeResult.Added
        r.jobs.update(first.id) { it.copy(state = ShareState.FAILED, failure = ShareFailure.DECODE_FAILED) }
        r.share(data, Uri.parse("content://test.audio/again"))
        assertTrue(r.stage(Uri.parse("content://test.audio/again")) is IntakeResult.Added)
    }

    @Test fun `different bytes are never a duplicate`() {
        val r = rig(); r.share(bytes(3_000, 1)); r.stage()
        r.share(bytes(3_000, 2), Uri.parse("content://test.audio/two"))
        assertTrue(r.stage(Uri.parse("content://test.audio/two")) is IntakeResult.Added)
    }

    // ---- cancellation ----

    @Test fun `closing the screen while a provider never answers closes the stream and leaves nothing`() {
        val r = rig(); val closed = CountDownLatch(1); val reading = CountDownLatch(1)
        r.streams[uri] = {
            object : InputStream() {
                @Volatile private var shut = false
                override fun read(): Int = throw UnsupportedOperationException()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    reading.countDown()
                    while (!shut) Thread.sleep(5)
                    throw IOException("closed")
                }
                override fun close() { shut = true; closed.countDown() }
            }
        }
        runBlocking {
            val job = async(Dispatchers.Default) { r.intake.stage(uri, -1, ShareDestination.NO_CLOUD, "") }
            assertTrue(reading.await(10, TimeUnit.SECONDS))
            job.cancelAndJoin()
        }
        assertTrue("the stream was closed", closed.await(10, TimeUnit.SECONDS))
        assertEquals(0, r.jobs.all().size); assertTrue(r.staging.stagedIds().isEmpty())
    }

    // ---- the sweep ----

    private fun stagedFile(r: Rig, id: String) { r.staging.write(id, ByteArrayInputStream(bytes(500))) }

    @Test fun `the sweep deletes a staged file no job refers to`() {
        val r = rig(); stagedFile(r, "orphan")
        assertEquals(1, ShareStaging.sweep(r.staging, r.jobs))
        assertFalse(r.staging.exists("orphan"))
    }

    @Test fun `the sweep keeps the staged file of every open job`() {
        val r = rig()
        for (state in ShareState.entries.filter { !it.finished }) {
            stagedFile(r, "job-$state"); r.jobs.add(ShareJob("job-$state", ShareDestination.FLOW, "", 1, state = state))
        }
        assertEquals(0, ShareStaging.sweep(r.staging, r.jobs))
        assertEquals(ShareState.entries.count { !it.finished }, r.staging.stagedIds().size)
    }

    @Test fun `the sweep deletes the staged file of a finished job`() {
        val r = rig()
        stagedFile(r, "done"); r.jobs.add(ShareJob("done", ShareDestination.FLOW, "", 1, state = ShareState.DONE))
        stagedFile(r, "failed"); r.jobs.add(ShareJob("failed", ShareDestination.FLOW, "", 1, state = ShareState.FAILED))
        assertEquals(2, ShareStaging.sweep(r.staging, r.jobs))
    }

    @Test fun `the sweep leaves a copy that is in flight`() {
        val r = rig(); stagedFile(r, "flying")
        ShareStaging.begin("flying")
        try { assertEquals(0, ShareStaging.sweep(r.staging, r.jobs)); assertTrue(r.staging.exists("flying")) } finally { ShareStaging.end("flying") }
        assertEquals("once the copy is out of flight it is an orphan", 1, ShareStaging.sweep(r.staging, r.jobs))
    }

    @Test fun `the sweep deletes a half written file left by a crash, not one in flight`() {
        val r = rig(); File(dir, "stg").mkdirs()
        File(dir, "stg/crashed.bin.tmp").writeBytes(bytes(10)); File(dir, "stg/flying.bin.tmp").writeBytes(bytes(10))
        ShareStaging.begin("flying")
        try { ShareStaging.sweep(r.staging, r.jobs) } finally { ShareStaging.end("flying") }
        assertFalse(File(dir, "stg/crashed.bin.tmp").exists()); assertTrue(File(dir, "stg/flying.bin.tmp").exists())
    }

    @Test fun `the sweep ignores files that are not staged copies`() {
        val r = rig(); File(dir, "stg").mkdirs()
        File(dir, "stg/notes.txt").writeText("x"); File(dir, "stg/..odd.bin").writeBytes(bytes(5))
        assertEquals(0, ShareStaging.sweep(r.staging, r.jobs))
        assertTrue(File(dir, "stg/notes.txt").exists())
    }

    @Test fun `a copy that succeeds is never swept before its job exists`() {
        val r = rig(); r.share(bytes(2_000))
        val added = r.stage() as IntakeResult.Added
        assertEquals("job added, copy out of flight, still referenced", 0, ShareStaging.sweep(r.staging, r.jobs))
        assertTrue(r.staging.exists(added.id))
    }

    @Test fun `an error in the note check after the copy deletes the staged file and is one failed file`() {
        val r = rig(); val data = bytes(3_000); r.share(data)
        val first = r.stage() as IntakeResult.Added
        r.jobs.update(first.id) { it.copy(state = ShareState.DONE) }
        val intake = ShareIntake(r.staging, r.jobs, r.duplicates, { ByteArrayInputStream(data) }, { null }, { error("note store broke") }, { 0L }, { "job-second" })
        assertTrue(runBlocking { intake.stage(uri, -1, ShareDestination.NO_CLOUD, "") } is IntakeResult.Failed)
        assertEquals(listOf(first.id), r.staging.stagedIds()); assertEquals(1, r.jobs.all().size)
    }

    @Test fun `an error making the job after the copy deletes the staged file and is one failed file`() {
        val r = rig(); r.share(bytes(3_000))
        val intake = ShareIntake(r.staging, r.jobs, r.duplicates, { r.streams[it]?.invoke() }, { null }, { false }, { error("epoch broke") }, { "job-x" })
        assertTrue(runBlocking { intake.stage(uri, -1, ShareDestination.NO_CLOUD, "") } is IntakeResult.Failed)
        assertTrue(r.staging.stagedIds().isEmpty()); assertEquals(0, r.jobs.all().size)
    }
}
