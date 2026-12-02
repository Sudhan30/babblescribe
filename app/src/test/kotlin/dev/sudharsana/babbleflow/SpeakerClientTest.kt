package dev.sudharsana.babbleflow

import android.os.Bundle
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/** The app side of a speaker pass: its clocks, its kill, its cancel and its token, against a connector that does what the test says. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeakerClientTest {
    private lateinit var root: File
    private lateinit var pack: File

    @Before fun setUp() {
        root = Files.createTempDirectory("speaker-client").toFile()
        pack = File(root, SpeakerPack.ARCHIVE).apply { mkdirs() }
        for (f in SpeakerPack.FILES) RandomAccessFile(File(pack, f.name), "rw").use { it.setLength(f.bytes) }
    }
    @After fun tearDown() { root.deleteRecursively() }

    private class FakeSession(val log: Calls) : SpeakerSession {
        override fun kill() { log.kills.incrementAndGet() }
        override fun close() { log.closes.incrementAndGet() }
    }
    private class Calls { val kills = AtomicInteger(); val closes = AtomicInteger(); val opens = AtomicInteger() }

    /** Opens, records, and calls [onOpen] with the run's listener so a test can answer, or never. */
    private class FakeConnector(val calls: Calls = Calls(), val onOpen: (SpeakerProtocol.Request, SpeakerListener) -> Unit = { _, _ -> }, val failOpen: Boolean = false) : SpeakerConnector {
        val tokens = mutableListOf<Int>()
        override fun open(request: SpeakerProtocol.Request, pcm: ParcelFileDescriptor, listener: SpeakerListener): SpeakerSession {
            calls.opens.incrementAndGet(); tokens += request.token
            if (failOpen) throw IllegalStateException("no process")
            onOpen(request, listener)
            return FakeSession(calls)
        }
    }

    private fun fakePipe(): Pair<ParcelFileDescriptor, OutputStream> {
        val f = File.createTempFile("pipe", ".bin", root)
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY) to ByteArrayOutputStream()
    }
    private fun request(totalMs: Long = 60_000, speakers: Int? = null) = SpeakerProtocol.Request(pack, totalMs, speakers)
    private fun client(c: SpeakerConnector, deadline: Long = 60_000, noProgress: Long = 60_000, poll: Long = 20) =
        SpeakerClient(c, ::fakePipe, { deadline }, noProgress, poll)
    private fun answer(token: Int = 1) = SpeakerProtocol.resultBundle(listOf(SpeakerTurn("s0", 0, 1_000)), 1, token)

    // ---- the clocks ----
    @Test fun `a connector that never answers ends at the deadline, the process is killed and the session closed`() {
        val c = FakeConnector()
        val started = System.nanoTime()
        val out = runBlocking { client(c, deadline = 300).run(request(), { }) }
        assertEquals(SpeakerFailure.TIMEOUT, (out as SpeakerRunOutcome.Failed).reason)
        assertTrue("it waited for the deadline", (System.nanoTime() - started) / 1_000_000 >= 250)
        assertEquals(1, c.calls.kills.get()); assertEquals(1, c.calls.closes.get())
    }

    @Test fun `a cancel kills the process, closes the session and rethrows`() {
        val c = FakeConnector()
        val thrown = runBlocking {
            val job = async(Dispatchers.Default) { client(c).run(request(), { }) }
            delay(150); job.cancel()
            try { job.await(); null } catch (e: CancellationException) { e }
        }
        assertNotNull("the cancellation reached the caller", thrown)
        assertEquals(1, c.calls.kills.get()); assertEquals(1, c.calls.closes.get())
    }

    @Test fun `a pass that sends nothing for too long is killed, though the deadline is far away`() {
        val c = FakeConnector()
        val out = runBlocking { client(c, deadline = 60_000, noProgress = 200, poll = 20).run(request(), { }) }
        assertEquals(SpeakerFailure.TIMEOUT, (out as SpeakerRunOutcome.Failed).reason)
        assertEquals(1, c.calls.kills.get())
    }

    @Test fun `progress keeps a slow pass alive past the no progress limit`() {
        val c = FakeConnector(onOpen = { req, l ->
            Thread {
                l.started(1234)
                repeat(8) { Thread.sleep(50); l.progress((it + 1) * 10) }   // 400 ms in total, over the 250 ms limit
                l.result(SpeakerProtocol.resultBundle(listOf(SpeakerTurn("s0", 0, 1_000)), 1, req.token))
            }.start()
        })
        val seen = mutableListOf<Int>()
        val out = runBlocking { client(c, noProgress = 250, poll = 20).run(request(), { }, { seen += it }) }
        assertTrue(out is SpeakerRunOutcome.Done); assertEquals(0, c.calls.kills.get())
        assertEquals((1..8).map { it * 10 }, seen)
    }

    @Test fun `the deadline is 3 times the audio plus 10 seconds and never more than 4 hours`() {
        assertEquals(190_000L, SpeakerClient.defaultDeadlineMs(60_000))
        assertEquals(4L * 3_600_000, SpeakerClient.defaultDeadlineMs(SpeakerProtocol.MAX_TOTAL_MS))
        assertEquals(4L * 3_600_000, SpeakerClient.defaultDeadlineMs(4L * 3_600_000))
        assertEquals(SpeakerClient.MAX_DEADLINE_MS, SpeakerClient.defaultDeadlineMs(Long.MAX_VALUE / 8))
        assertEquals(10_000L, SpeakerClient.defaultDeadlineMs(0))
    }

    // ---- the outcomes ----
    @Test fun `a good answer is Done, and the process is left alone`() {
        val c = FakeConnector(onOpen = { r, l -> l.result(answer(r.token)) })
        val out = runBlocking { client(c).run(request(), { }) } as SpeakerRunOutcome.Done
        assertEquals(listOf(SpeakerTurn("s0", 0, 1_000)), out.turns); assertEquals(0, c.calls.kills.get()); assertEquals(1, c.calls.closes.get())
    }
    @Test fun `an answer outside the meeting is a bad answer`() {
        val c = FakeConnector(onOpen = { _, l -> l.result(SpeakerProtocol.resultBundle(listOf(SpeakerTurn("s0", 0, 999_000)), 1, 1)) })
        assertEquals(SpeakerFailure.BAD_ANSWER, (runBlocking { client(c).run(request(), { }) } as SpeakerRunOutcome.Failed).reason)
    }
    @Test fun `the process failing, or dying, is a failure with its own sentence`() {
        assertEquals(SpeakerFailure.PROCESS_ERROR, (runBlocking { client(FakeConnector(onOpen = { _, l -> l.failed() })).run(request(), { }) } as SpeakerRunOutcome.Failed).reason)
        assertEquals(SpeakerFailure.CRASHED, (runBlocking { client(FakeConnector(onOpen = { _, l -> l.died() })).run(request(), { }) } as SpeakerRunOutcome.Failed).reason)
    }
    @Test fun `a connector that cannot start is a refusal, and a missing pack never opens a process`() {
        val refused = FakeConnector(failOpen = true)
        assertEquals(SpeakerFailure.REFUSED, (runBlocking { client(refused).run(request(), { }) } as SpeakerRunOutcome.Failed).reason)
        val none = FakeConnector()
        val missing = SpeakerProtocol.Request(File(root, "no-pack"), 60_000, null)
        assertEquals(SpeakerFailure.MISSING_PACK, (runBlocking { client(none).run(missing, { }) } as SpeakerRunOutcome.Failed).reason)
        assertEquals(0, none.calls.opens.get())
    }

    // ---- the token ----
    @Test fun `every run gets its own nonzero token`() {
        val c = FakeConnector(onOpen = { r, l -> l.result(answer(r.token)) })
        repeat(3) { runBlocking { client(c).run(request(), { }) } }
        assertEquals(3, c.tokens.toSet().size); assertTrue(c.tokens.none { it == 0 })
    }

    @Test fun `replies for another run are ignored and cannot make this run kill anything`() {
        val seen = mutableListOf<String>()
        val listener = object : SpeakerListener {
            override fun started(pid: Int) { seen += "started $pid" }; override fun progress(percent: Int) { seen += "progress $percent" }
            override fun result(data: Bundle) { seen += "result" }; override fun failed() { seen += "failed" }; override fun died() { seen += "died" }
        }
        val replies = SpeakerReplies(token = 5, listener = listener)
        val killed = mutableListOf<Int>()
        replies.killOwn { killed += it }
        assertTrue("nothing started, nothing to end", killed.isEmpty())
        replies.onMessage(SpeakerProtocol.MSG_STARTED, 4242, SpeakerProtocol.replyData(6))   // another session's process
        replies.onMessage(SpeakerProtocol.MSG_STARTED, 4243, null)                           // no token at all
        replies.onMessage(SpeakerProtocol.MSG_PROGRESS, 50, SpeakerProtocol.replyData(0))
        replies.onMessage(SpeakerProtocol.MSG_FAILED, 0, SpeakerProtocol.failedBundle("x", 6))
        replies.onMessage(SpeakerProtocol.MSG_RESULT, 0, answer(token = 4))
        assertTrue(seen.isEmpty()); replies.killOwn { killed += it }; assertTrue("still nothing to end: $killed", killed.isEmpty()); assertEquals(0, replies.pid)
        replies.onMessage(SpeakerProtocol.MSG_STARTED, 777, SpeakerProtocol.replyData(5))
        replies.onMessage(SpeakerProtocol.MSG_PROGRESS, 30, SpeakerProtocol.replyData(5))
        replies.onMessage(SpeakerProtocol.MSG_RESULT, 0, answer(token = 5))
        assertEquals(listOf("started 777", "progress 30", "result"), seen)
        replies.killOwn { killed += it }; assertEquals(listOf(777), killed)
    }

    @Test fun `a run with no token ignores every reply`() {
        val seen = mutableListOf<String>()
        val replies = SpeakerReplies(0, object : SpeakerListener {
            override fun started(pid: Int) { seen += "s" }; override fun progress(percent: Int) { seen += "p" }; override fun result(data: Bundle) { seen += "r" }
            override fun failed() { seen += "f" }; override fun died() { seen += "d" }
        })
        replies.onMessage(SpeakerProtocol.MSG_STARTED, 9, SpeakerProtocol.replyData(0)); assertTrue(seen.isEmpty()); assertEquals(0, replies.pid)
    }

    // ---- the pipe is handed over once ----
    private fun pfd() = ParcelFileDescriptor.open(File.createTempFile("pcm", ".bin", root), ParcelFileDescriptor.MODE_READ_ONLY)
    private fun isClosed(p: ParcelFileDescriptor) = runCatching { p.fileDescriptor.valid() }.getOrDefault(false).not()

    @Test fun `the pipe is sent once and closed, and a second connection sends nothing`() {
        val p = pfd(); val handoff = PcmHandoff(p); val sent = AtomicInteger()
        assertTrue(handoff.handOver { assertSame(p, it); sent.incrementAndGet() })
        assertTrue("closed after sending", isClosed(p))
        assertFalse("a restarted service connecting again", handoff.handOver { sent.incrementAndGet() })
        assertEquals(1, sent.get())
    }

    @Test fun `a send that throws still closes the pipe, and the exception reaches the caller to report`() {
        val p = pfd(); val handoff = PcmHandoff(p)
        try { handoff.handOver { throw IllegalStateException("closed pipe in a parcel") }; fail("expected the exception") } catch (e: IllegalStateException) { assertEquals("closed pipe in a parcel", e.message) }
        assertTrue(isClosed(p)); assertFalse(handoff.handOver { fail("never again") })
    }

    @Test fun `a session closed before it connected closes the pipe itself, and a late connection sends nothing`() {
        val p = pfd(); val handoff = PcmHandoff(p)
        handoff.giveUp(); assertTrue(isClosed(p))
        assertFalse(handoff.handOver { fail("the pipe was given up") })
        handoff.giveUp()   // twice is fine
    }
}
