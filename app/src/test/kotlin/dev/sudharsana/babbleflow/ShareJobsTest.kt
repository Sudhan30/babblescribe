package dev.sudharsana.babbleflow

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShareJobsTest {
    private val dir = File(System.getProperty("java.io.tmpdir"), "share-jobs-${UUID.randomUUID()}")
    private val file = File(dir, "share-jobs.json")
    @Before fun setUp() { dir.mkdirs() }
    @After fun tearDown() { dir.deleteRecursively() }

    private fun job(id: String, created: Long = 1, state: ShareState = ShareState.STAGED) = ShareJob(id, ShareDestination.NO_CLOUD, "ta", created, state)

    @Test fun `jobs survive a restart exactly and come back oldest first`() {
        val jobs = ShareJobs(file)
        jobs.add(job("b", 20)); jobs.add(job("a", 10, ShareState.QUEUED))
        jobs.update("a") { it.copy(piecesDone = 2, piecesTotal = 5, provider = "This phone", cutAt40 = true, phoneProduced = true, durationMs = 90_000, switchedFrom = "Groq") }
        val again = ShareJobs(file)
        assertEquals(listOf("a", "b"), again.all().map { it.id })
        assertEquals(jobs.get("a"), again.get("a")); assertEquals("Groq", again.get("a")!!.switchedFrom)
    }

    @Test fun `the file holds ids, choices and counts but no text, no name and no sender`() {
        val jobs = ShareJobs(file)
        jobs.add(job("a")); jobs.update("a") { it.copy(provider = "This phone", state = ShareState.RUNNING, piecesDone = 1) }
        val keys = JSONArray(file.readText()).getJSONObject(0).keys().asSequence().toSet()
        assertEquals(setOf("id", "destination", "language", "created_at", "state", "pieces_done", "pieces_total", "provider", "cut_at_40", "failure", "phone_produced", "duration_ms", "switched_from", "history_epoch"), keys)
    }

    @Test fun `ten open jobs fill the queue and a finished job frees its slot`() {
        val jobs = ShareJobs(file)
        repeat(10) { assertTrue(jobs.add(job("j$it", it.toLong()))) }
        assertFalse(jobs.add(job("extra", 99))); assertEquals(10, jobs.openCount())
        jobs.update("j0") { it.copy(state = ShareState.DONE) }; jobs.update("j1") { it.copy(state = ShareState.FAILED) }
        assertEquals(8, jobs.openCount()); assertTrue(jobs.add(job("fits", 100)))
        assertFalse("an id is used once", jobs.add(job("fits", 101)))
    }

    @Test fun `a damaged or hostile file reads as an empty list and bad entries are dropped`() {
        file.writeText("not json"); assertTrue(ShareJobs(file).all().isEmpty())
        val good = job("good").json()
        file.writeText(JSONArray().put(good).put(JSONObject(good.toString()).put("id", "../escape")).put(JSONObject(good.toString()).put("id", "x").put("destination", "cloud"))
            .put(JSONObject(good.toString()).put("id", "y").put("state", "EXPLODED")).toString())
        assertEquals(listOf("good"), ShareJobs(file).all().map { it.id })
        file.writeText(JSONArray().put(JSONObject(good.toString()).put("failure", "<script>")).toString())
        assertEquals("an unknown failure code is not kept", "", ShareJobs(file).all().single().failure)
    }

    @Test fun `a failed write leaves the earlier list readable`() {
        val jobs = ShareJobs(file)
        jobs.add(job("a"))
        assertFalse(File(dir, "share-jobs.json.tmp").exists())
        assertEquals(1, ShareJobs(file).all().size)
    }

    @Test fun `states say who holds them and what the runner may pick up`() {
        assertEquals(setOf(ShareState.DECODING, ShareState.RUNNING, ShareState.PAUSED_FOR_DICTATION, ShareState.WAITING_FOR_SERVER, ShareState.RETRYING), ShareState.entries.filter { it.heldByRunner }.toSet())
        assertFalse(ShareState.PAUSED_ASK.runnable); assertFalse(ShareState.DONE.runnable); assertFalse(ShareState.FAILED.runnable)
        assertTrue(ShareState.STAGED.runnable && ShareState.QUEUED.runnable)
    }

    @Test fun `the next job is the oldest one that may run`() {
        val jobs = ShareJobs(file)
        jobs.add(job("old", 1, ShareState.PAUSED_ASK)); jobs.add(job("mid", 2, ShareState.DONE)); jobs.add(job("new", 3, ShareState.QUEUED)); jobs.add(job("newer", 4))
        assertEquals("new", jobs.nextRunnable()!!.id)
    }
}
