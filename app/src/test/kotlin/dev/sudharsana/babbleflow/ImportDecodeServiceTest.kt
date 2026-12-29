package dev.sudharsana.babbleflow

import android.content.pm.PackageManager
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.KeyGenerator

/** The `:import` service and the app side client, inside Robolectric (no second process, no platform codecs). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ImportDecodeServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val root = File(app.cacheDir, "import-service-test-${UUID.randomUUID()}")
    private val aes = KeyGenerator.getInstance("AES").generateKey()
    private val mac = KeyGenerator.getInstance("HmacSHA256").generateKey()
    private val replies = mutableListOf<Message>()
    private val sink = Messenger(object : Handler(Looper.getMainLooper()) { override fun handleMessage(msg: Message) { replies += Message.obtain(msg) } })
    private lateinit var staging: ImportStaging

    @Before fun setUp() {
        staging = ImportStaging(File(root, "import-staging"), AesHistoryCipher { aes }, { mac }, { Long.MAX_VALUE / 2 })
        ImportDecodeHooks.staging = { staging }
    }
    @After fun tearDown() { ImportDecodeHooks.reset(); root.deleteRecursively() }

    /**
     * Waits for the service's answer, which its worker thread posts to the paused main looper. Wait for it BEFORE [drain]: Robolectric's pipe is a
     * file, so a read returns at the end of what is written so far and never waits for the writer. The worker closes its end before it sends the
     * answer, so once the answer is here every byte is in the file.
     */
    private fun awaitResult() = awaitIdling("the import service's MSG_RESULT", seen = { "replies ${replies.map { it.what }}" }) { replies.any { it.what == ImportDecodeProtocol.MSG_RESULT } }
    private fun pcm(n: Int) = ByteArray(n) { (it % 100).toByte() }
    private fun fakeDecoder(result: DecodeResult, write: ByteArray = ByteArray(0)) = object : AudioImportDecoder {
        override fun decode(staged: StagedSource, sink: PcmSink, limits: DecodeLimits): DecodeResult { if (write.isNotEmpty()) sink.write(write, write.size); return result }
    }
    private fun decoderOf(d: AudioImportDecoder) { ImportDecodeHooks.decoder = { d } }

    // ---- the service ---------------------------------------------------------------------------------------------------------------------------

    private fun send(service: ImportDecodeService, id: String, token: Int, binder: android.os.IBinder = service.onBind(Intent())!!): ParcelFileDescriptor {
        val pipe = ParcelFileDescriptor.createPipe()
        val message = Message.obtain(null, ImportDecodeProtocol.MSG_DECODE).apply { data = ImportDecodeProtocol.requestBundle(id, token, pipe[1]); replyTo = sink }
        Messenger(binder).send(message)
        return pipe[0]
    }
    private fun drain(read: ParcelFileDescriptor): ByteArray = ParcelFileDescriptor.AutoCloseInputStream(read).use { it.readBytes() }

    @Test fun `a staged file is decoded into the pipe and the answer carries the run's token`() {
        staging.write("job1", ByteArrayInputStream(ByteArray(10)))
        decoderOf(fakeDecoder(DecodeResult.Ok(1234, true), pcm(5000)))
        val service = Robolectric.buildService(ImportDecodeService::class.java).create().get()
        val read = send(service, "job1", 77)
        awaitResult(); val audio = drain(read)
        assertArrayEquals(pcm(5000), audio)
        assertEquals(ImportDecodeProtocol.MSG_STARTED, replies.first().what)
        assertTrue("every reply has the token", replies.all { ImportDecodeProtocol.tokenOf(it.data) == 77 })
        val answer = ImportDecodeProtocol.readResult(replies.last().data) as DecodeResult.Ok
        assertEquals(1234L, answer.durationMs); assertTrue(answer.cutAt40)
    }

    @Test fun `every decode result crosses the process border as itself`() {
        staging.write("job2", ByteArrayInputStream(ByteArray(10)))
        for (result in listOf(DecodeResult.NoAudio, DecodeResult.HasVideo, DecodeResult.Failed, DecodeResult.Stalled)) {
            replies.clear(); decoderOf(fakeDecoder(result))
            val service = Robolectric.buildService(ImportDecodeService::class.java).create().get()
            val r2 = send(service, "job2", 5); awaitResult(); drain(r2)
            assertSame(result, ImportDecodeProtocol.readResult(replies.last().data))
        }
    }

    @Test fun `a missing staged file, a path as an id, a throwing decoder and a missing token are all failures`() {
        staging.write("job3", ByteArrayInputStream(ByteArray(10)))
        class Case(val id: String, val token: Int, val decoder: AudioImportDecoder)
        val boom = object : AudioImportDecoder { override fun decode(staged: StagedSource, sink: PcmSink, limits: DecodeLimits): DecodeResult = throw IllegalStateException("native crash") }
        for ((i, c) in listOf(Case("nope", 5, fakeDecoder(DecodeResult.Ok(1, false), pcm(10))), Case("../job3", 5, fakeDecoder(DecodeResult.Ok(1, false), pcm(10))),
            Case("job3", 5, boom), Case("job3", 0, fakeDecoder(DecodeResult.Ok(1, false), pcm(10)))).withIndex()) {
            replies.clear(); decoderOf(c.decoder)
            val service = Robolectric.buildService(ImportDecodeService::class.java).create().get()
            val r3 = send(service, c.id, c.token); awaitResult(); drain(r3)
            val last = replies.lastOrNull { it.what == ImportDecodeProtocol.MSG_RESULT }
            assertNotNull("case $i answered", last)
            assertSame("case $i", DecodeResult.Failed, ImportDecodeProtocol.readResult(last!!.data))
        }
    }

    @Test fun `a request that arrives after the app unbound decodes nothing`() {
        staging.write("job4", ByteArrayInputStream(ByteArray(10)))
        var decoded = false
        decoderOf(object : AudioImportDecoder { override fun decode(staged: StagedSource, sink: PcmSink, limits: DecodeLimits): DecodeResult { decoded = true; return DecodeResult.Failed } })
        val service = Robolectric.buildService(ImportDecodeService::class.java).create().get()
        val binder = service.onBind(Intent())!!; service.onUnbind(Intent())
        val r4 = send(service, "job4", 9, binder); awaitResult(); drain(r4)
        assertFalse(decoded); assertSame(DecodeResult.Failed, ImportDecodeProtocol.readResult(replies.last().data))
    }

    @Test fun `the service is private and runs in the import process`() {
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SERVICES).services!!.single { it.name == ImportDecodeService::class.java.name }
        assertFalse("not exported", info.exported)
        assertTrue("own process: ${info.processName}", info.processName.endsWith(":import"))
        assertNull("no permission is needed because nobody else can bind it", info.permission)
        assertEquals("no foreground type", 0, info.foregroundServiceType)
    }

    @Test fun `malformed results from the other process are failures`() {
        assertSame(DecodeResult.Failed, ImportDecodeProtocol.readResult(Bundle()))
        assertSame(DecodeResult.Failed, ImportDecodeProtocol.readResult(Bundle().apply { putInt("code", 99) }))
        assertSame("a length past 40 minutes", DecodeResult.Failed, ImportDecodeProtocol.readResult(Bundle().apply { putInt("code", 0); putLong("duration_ms", DecodeLimits.MAX_DECODED_MS + 1) }))
        assertSame("a negative length", DecodeResult.Failed, ImportDecodeProtocol.readResult(Bundle().apply { putInt("code", 0); putLong("duration_ms", -1) }))
        assertTrue(ImportDecodeProtocol.readResult(Bundle().apply { putInt("code", 0); putLong("duration_ms", DecodeLimits.MAX_DECODED_MS) }) is DecodeResult.Ok)
    }

    // ---- the client ----------------------------------------------------------------------------------------------------------------------------

    private fun library(): VoiceRecordingStore = VoiceRecordingStore(File(root, "voice-library"), AesHistoryCipher { aes })

    /**
     * A connector with no process. [script] runs with the pipe's write end, as the service would: inline by default (Robolectric's pipe is backed by
     * a file, so the data must be there before the reader starts), on its own thread when [threaded].
     */
    private class FakeConnector(
        val openFails: Boolean = false, val threaded: Boolean = false, val diesWhenKilled: Boolean = true, val started: Boolean = true, val sent: Boolean = true,
        /** How long the death of a killed process takes to be heard. 0 is at once. */
        val deathAfterMs: Long = 0, val script: (ParcelFileDescriptor, ImportDecodeListener) -> Unit,
    ) : ImportDecodeConnector {
        var killed = false; var closed = false
        /** A process dies once, however often it is told to: the watchdog and the run may both kill it before the death is heard. */
        private val dying = java.util.concurrent.atomic.AtomicBoolean()
        val order: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf<String>())
        override fun open(stagedId: String, token: Int, pcm: ParcelFileDescriptor, listener: ImportDecodeListener): ImportDecodeSession {
            if (openFails) throw IllegalStateException("no process")
            if (started) listener.started(4242)
            // A request that was sent but whose start is not yet heard: MSG_STARTED arrives a moment later.
            else if (sent) Thread { Thread.sleep(600); order.add("started"); listener.started(4242) }.apply { isDaemon = true; start() }
            val run = { try { script(pcm, listener) } catch (e: Throwable) { System.err.println("SCRIPTFAIL " + e) } }
            if (threaded) Thread { run() }.apply { isDaemon = true; start() } else run()
            return object : ImportDecodeSession {
                override fun kill() {
                    killed = true; order.add("kill")
                    if (!diesWhenKilled || !dying.compareAndSet(false, true)) return
                    val die = { order.add("died"); listener.died() }
                    if (deathAfterMs == 0L) die() else Thread { Thread.sleep(deathAfterMs); die() }.start()
                }
                override fun handedOver() = sent
                override fun close() { closed = true; order.add("close"); runCatching { pcm.close() } }   // ending the process closes the service's end of the pipe
            }
        }
    }
    /** A pipe whose read end blocks until closed, to stand for a process that says nothing. */
    private fun blockingPipe(): () -> PcmPipe = {
        val input = object : java.io.InputStream() {
            @Volatile var closed = false
            val started = System.nanoTime()
            override fun read(): Int {
                while (!closed) { Thread.sleep(10); if (System.nanoTime() - started > 20_000_000_000L) throw AssertionError("the blocked reader was never woken") }
                throw IOException("closed")
            }
            override fun close() { closed = true }
        }
        PcmPipe(input, ParcelFileDescriptor.open(File.createTempFile("dummy", ".bin", app.cacheDir), ParcelFileDescriptor.MODE_READ_ONLY))
    }
    private fun write(fd: ParcelFileDescriptor, bytes: ByteArray) = ParcelFileDescriptor.AutoCloseOutputStream(fd).use { it.write(bytes) }
    private fun ok(ms: Long = 1000, cut: Boolean = false) = ImportDecodeProtocol.resultBundle(DecodeResult.Ok(ms, cut), 0)
    private fun answer(listener: ImportDecodeListener, token: Int, result: DecodeResult) = listener.result(ImportDecodeProtocol.resultBundle(result, token))

    private fun clientRun(connector: ImportDecodeConnector, client: ImportDecodeClient = ImportDecodeClient(connector, graceMs = 0), cancelled: () -> Boolean = { false }, check: (DecodeResult, ImportRecordingStaging, VoiceRecordingStore) -> Unit) {
        val store = library()
        ImportRecordingStaging(store, "imp-1").use { target -> check(client.decode("job", target, cancelled), target, store) }
    }

    @Test fun `decoded audio arrives in five second segments and the result carries the real length`() {
        val seconds = 12
        val connector = FakeConnector(script = { fd, l -> write(fd, pcm(seconds * 32000)); l.result(ok(12_000)) })
        clientRun(connector) { result, target, _ ->
            assertTrue("$result", result is DecodeResult.Ok)
            assertEquals("the length is what arrived, not what the process said", 12_000L, (result as DecodeResult.Ok).durationMs)
            assertEquals(seconds * 16000L, target.frames)
        }
    }

    @Test fun `a length that does not match what arrived is a failure`() {
        for (claim in listOf(99_999L, 1L)) {
            val connector = FakeConnector(script = { fd, l -> write(fd, pcm(12 * 32000)); l.result(ok(claim)) })
            clientRun(connector) { result, _, _ -> assertSame("claim $claim", DecodeResult.Failed, result) }
        }
        val close = FakeConnector(script = { fd, l -> write(fd, pcm(12 * 32000)); l.result(ok(12_900)) })
        clientRun(close) { result, _, _ -> assertTrue("within a second is fine", result is DecodeResult.Ok) }
    }

    @Test fun `a decode that keeps producing but runs past the deadline is stopped as a stall`() {
        assertEquals(10L * 60 * 1000, ImportDecodeClient.DEADLINE_MS)
        val ticks = AtomicLong()
        val connector = FakeConnector(threaded = true) { _, _ -> }
        // The clock moves 1 s per look and progress is never recorded late, so only the overall deadline can end it.
        val client = ImportDecodeClient(connector, graceMs = 0, clock = { ticks.addAndGet(1_000) }, deadlineMs = 3_000, newPipe = blockingPipe())
        clientRun(connector, client = client) { result, _, _ -> assertSame(DecodeResult.Stalled, result); assertTrue(connector.killed); assertTrue("ended by the deadline, not the 10 s stall: ${ticks.get()}", ticks.get() < 9_000) }
    }

    @Test fun `a cut flag from the process is kept`() {
        val connector = FakeConnector(script = { fd, l -> write(fd, pcm(64000)); l.result(ok(2000, cut = true)) })
        clientRun(connector) { result, _, _ -> assertTrue((result as DecodeResult.Ok).cutAt40) }
    }

    @Test fun `a dead binder is a failure, and it is known at once rather than after the wait`() {
        // The process dies: its end of the pipe closes and the connector reports it. The answer wait is long, so only died() can end it early.
        for (script in listOf<(ParcelFileDescriptor, ImportDecodeListener) -> Unit>({ fd, l -> write(fd, pcm(6400)); l.died() }, { fd, l -> fd.close(); l.died() })) {
            val connector = FakeConnector(script = script)
            val started = System.nanoTime()
            clientRun(connector, client = ImportDecodeClient(connector, graceMs = 0, answerWaitMs = 30_000)) { result, _, _ -> assertSame(DecodeResult.Failed, result) }
            assertTrue("took ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 10_000_000_000L)
        }
    }

    @Test fun `a process that could not be started is a failure`() {
        clientRun(FakeConnector(openFails = true) { _, _ -> }) { result, _, _ -> assertSame(DecodeResult.Failed, result) }
    }

    @Test fun `a process that goes silent is ended and is a stall`() {
        val ticks = AtomicLong()
        val connector = FakeConnector(threaded = true) { _, _ -> }   // says nothing and never closes the pipe
        val client = ImportDecodeClient(connector, graceMs = 5_000, clock = { ticks.addAndGet(4_000) }, newPipe = blockingPipe())
        clientRun(connector, client = client) { result, _, _ ->
            assertSame(DecodeResult.Stalled, result); assertTrue("process was ended", connector.killed); assertTrue(connector.closed)
        }
    }

    @Test fun `more audio than the limit is refused and the process is ended`() {
        val connector = FakeConnector(script = { fd, l -> write(fd, pcm(1_000_000)); l.result(ok()) })
        val client = ImportDecodeClient(connector, graceMs = 0, maxPcmBytes = 400_000)
        clientRun(connector, client = client) { result, _, _ -> assertSame(DecodeResult.Failed, result); assertTrue(connector.killed) }
        assertEquals("40 minutes of 16 kHz mono 16 bit", 76_800_000L, ImportDecodeClient.MAX_PCM_BYTES)
    }

    @Test fun `exactly the limit is accepted`() {
        val connector = FakeConnector(script = { fd, l -> write(fd, pcm(320_000)); l.result(ok(10_000)) })
        val client = ImportDecodeClient(connector, graceMs = 0, maxPcmBytes = 320_000)
        clientRun(connector, client = client) { result, _, _ -> assertTrue("$result", result is DecodeResult.Ok) }
    }

    @Test fun `an answer that is not ok, or an ok with no audio, is passed on or refused`() {
        for (r in listOf(DecodeResult.NoAudio, DecodeResult.HasVideo, DecodeResult.Failed, DecodeResult.Stalled)) {
            val connector = FakeConnector(script = { fd, l -> fd.close(); answer(l, 0, r) })
            clientRun(connector) { result, _, _ -> assertSame(r, result) }
        }
        val liar = FakeConnector(script = { fd, l -> fd.close(); l.result(ok(5000)) })
        clientRun(liar) { result, _, _ -> assertSame("ok but nothing arrived", DecodeResult.NoAudio, result) }
    }

    @Test fun `a missing answer after the pipe ends is a failure`() {
        val connector = FakeConnector(script = { fd, _ -> write(fd, pcm(6400)) })
        clientRun(connector, client = ImportDecodeClient(connector, graceMs = 0)) { result, _, _ -> assertSame(DecodeResult.Failed, result) }
    }

    @Test fun `a cancel while decoding ends the run`() {
        val connector = FakeConnector(threaded = true) { _, _ -> }
        val client = ImportDecodeClient(connector, graceMs = 0, newPipe = blockingPipe())
        clientRun(connector, client = client, cancelled = { true }) { result, _, _ -> assertSame(DecodeResult.Failed, result); assertTrue(connector.killed) }
    }

    @Test fun `an odd trailing byte is dropped, never stored`() {
        val connector = FakeConnector(script = { fd, l -> write(fd, pcm(6401)); l.result(ok(200)) })
        clientRun(connector) { result, target, _ -> assertTrue(result is DecodeResult.Ok); assertEquals(3200L, target.frames) }
    }

    // ---- one process per decode ----------------------------------------------------------------------------------------------------------------

    private fun failed(l: ImportDecodeListener) = l.result(ImportDecodeProtocol.resultBundle(DecodeResult.Failed, 0))

    @Test fun `the answered process is ended and seen to end before the run lets it go`() {
        val connector = FakeConnector(deathAfterMs = 200) { fd, l -> write(fd, pcm(64000)); l.result(ok(2000)) }
        clientRun(connector, client = ImportDecodeClient(connector, graceMs = 0, exitWaitMs = 20_000)) { result, _, _ -> assertTrue("$result", result is DecodeResult.Ok) }
        assertEquals(listOf("kill", "died", "close"), connector.order)
    }

    @Test fun `a stalled process is seen to end before the run lets it go`() {
        val ticks = AtomicLong()
        val connector = FakeConnector(threaded = true, deathAfterMs = 200) { _, _ -> }
        val client = ImportDecodeClient(connector, graceMs = 0, clock = { ticks.addAndGet(20_000) }, exitWaitMs = 20_000, newPipe = blockingPipe())
        clientRun(connector, client = client) { result, _, _ -> assertSame(DecodeResult.Stalled, result) }
        assertEquals("close comes after the death", "close", connector.order.last()); assertTrue(connector.order.indexOf("died") in 0 until connector.order.indexOf("close"))
    }

    @Test fun `a stall or a cancel before the start is heard still waits for the process and ends it`() {
        for (stall in listOf(true, false)) {
            val ticks = AtomicLong()
            val connector = FakeConnector(threaded = true, started = false) { _, _ -> }
            val client = ImportDecodeClient(connector, graceMs = 0, clock = { ticks.addAndGet(if (stall) 20_000 else 1) }, exitWaitMs = 20_000, newPipe = blockingPipe())
            clientRun(connector, client = client, cancelled = { !stall }) { result, _, _ -> assertSame(if (stall) DecodeResult.Stalled else DecodeResult.Failed, result) }
            val order = connector.order.toList()
            assertEquals("stall $stall: $order", listOf("started", "kill", "died"), order.take(3))
            assertTrue("stall $stall: $order", order.drop(3).isNotEmpty() && order.drop(3).all { it == "close" })
        }
    }

    @Test fun `a request that never left is not waited for and no process is killed`() {
        val connector = FakeConnector(started = false, sent = false) { fd, l -> fd.close(); failed(l) }
        val began = System.nanoTime()
        clientRun(connector, client = ImportDecodeClient(connector, graceMs = 0, exitWaitMs = 60_000)) { result, _, _ -> assertSame(DecodeResult.Failed, result) }
        assertTrue(System.nanoTime() - began < 30_000_000_000L)
        assertEquals(listOf("close"), connector.order)
    }

    @Test fun `a process already known to be gone is not killed`() {
        val connector = FakeConnector { fd, l -> fd.close(); l.died() }
        clientRun(connector, client = ImportDecodeClient(connector, graceMs = 0)) { result, _, _ -> assertSame(DecodeResult.Failed, result) }
        assertEquals(listOf("close"), connector.order)
    }

    @Test fun `a death that is never heard holds the run only for its bound`() {
        val connector = FakeConnector(diesWhenKilled = false) { fd, l -> fd.close(); failed(l) }
        val began = System.nanoTime()
        clientRun(connector, client = ImportDecodeClient(connector, graceMs = 0, exitWaitMs = 100)) { result, _, _ -> assertSame(DecodeResult.Failed, result) }
        assertTrue(System.nanoTime() - began < 30_000_000_000L)
        assertEquals(listOf("kill", "close"), connector.order)
    }

    @Test fun `a bad file does not fail the one decoded right after it`() {
        // The service ends its own process a moment after it answers. A second run that reaches the same process dies with it.
        var endingItself = false
        var run = 0
        val connector = object : ImportDecodeConnector {
            override fun open(stagedId: String, token: Int, pcm: ParcelFileDescriptor, listener: ImportDecodeListener): ImportDecodeSession {
                listener.started(4242)
                val doomed = endingItself
                endingItself = true
                if (doomed) { pcm.close(); listener.died() }
                else if (run++ == 0) { pcm.close(); listener.result(ImportDecodeProtocol.resultBundle(DecodeResult.Failed, token)) }
                else { write(pcm, pcm(64000)); listener.result(ok(2000)) }
                return object : ImportDecodeSession {
                    override fun kill() { endingItself = false; listener.died() }
                    override fun handedOver() = true
                    override fun close() {}
                }
            }
        }
        val client = ImportDecodeClient(connector, graceMs = 0)
        clientRun(connector, client = client) { result, _, _ -> assertSame(DecodeResult.Failed, result) }
        clientRun(connector, client = client) { result, _, _ -> assertTrue("$result", result is DecodeResult.Ok) }
    }

    @Test fun `the 40 minute cut is written to the job before the recording exists`() {
        staging.write("job9", ByteArrayInputStream(ByteArray(10)))
        val store = library(); store.root.mkdirs()
        val jobs = ShareJobs(File(root, "share-jobs.json"))
        val job = ShareJob("job9", ShareDestination.FLOW, "en", 1); assertTrue(jobs.add(job))
        val connector = FakeConnector(script = { fd, l -> write(fd, pcm(64000)); l.result(ok(2000, cut = true)) })
        assertTrue(RealShareDecoder(jobs, store, staging, ImportDecodeClient(connector, graceMs = 0)).decode(job) { false } is DecodeResult.Ok)
        assertTrue(jobs.get("job9")!!.cutAt40); assertEquals(2000L, jobs.get("job9")!!.durationMs); assertTrue(store.exists("job9"))
    }

    // ---- committing a decoded import -----------------------------------------------------------------------------------------------------------

    @Test fun `half a file is never visible, and the commit brings the whole recording in at once`() {
        val store = library(); store.root.mkdirs()
        ImportRecordingStaging(store, "imp-2").use { target ->
            repeat(3) { target.append(pcm(160_000)) }
            assertFalse("not in the library while it is being written", store.exists("imp-2"))
            assertTrue(store.ids().isEmpty()); assertTrue(store.entries().isEmpty())
            val record = target.commit(status = "saved", message = "from a shared file")
            assertEquals(3 * 80_000L, record.frames); assertEquals(3, record.chunks); assertEquals(16000, record.sampleRate); assertEquals("saved", record.status)
            assertTrue(store.exists("imp-2")); assertEquals(listOf("imp-2"), store.ids())
            assertEquals("saved", store.get("imp-2").status)
            assertArrayEquals(pcm(160_000), store.read("imp-2", "audio-2"))
        }
        assertEquals("the staging folder is gone", emptyList<String>(), (store.root.parentFile!!.list() ?: emptyArray()).filter { it.startsWith(ImportRecordingStaging.PREFIX) })
    }

    @Test fun `a decode that fails leaves nothing in the library`() {
        val store = library(); store.root.mkdirs()
        ImportRecordingStaging(store, "imp-3").use { it.append(pcm(32_000)) }   // closed without commit
        assertFalse(store.exists("imp-3")); assertTrue(store.ids().isEmpty())
        assertTrue((store.root.parentFile!!.list() ?: emptyArray()).none { it.startsWith(ImportRecordingStaging.PREFIX) })
    }

    @Test fun `committing nothing, committing twice, or onto an existing recording is refused and changes nothing`() {
        val store = library(); store.root.mkdirs()
        ImportRecordingStaging(store, "imp-4").use { assertThrows(IllegalArgumentException::class.java) { it.commit() } }
        assertFalse(store.exists("imp-4"))
        store.create("imp-5", 16000); store.append("imp-5", pcm(1000))
        ImportRecordingStaging(store, "imp-5").use { t -> t.append(pcm(2000)); assertThrows(IllegalStateException::class.java) { t.commit() } }
        assertEquals("the existing recording is untouched", 500L, store.get("imp-5").frames)
        ImportRecordingStaging(store, "imp-6").use { t ->
            t.append(pcm(2000)); t.commit()
            assertThrows(IllegalStateException::class.java) { t.commit() }
            assertThrows(IllegalStateException::class.java) { t.append(pcm(2)) }
        }
    }

    @Test fun `a staged recording with a missing or damaged segment is not committed`() {
        for (damage in listOf<(File) -> Unit>({ it.resolve("audio-1").delete() }, { it.resolve("audio-1").writeBytes(ByteArray(40)) })) {
            val store = library(); store.root.mkdirs()
            ImportRecordingStaging(store, "imp-7").use { t ->
                t.append(pcm(2000)); t.append(pcm(2000)); t.append(pcm(2000))
                val folder = store.root.parentFile!!.listFiles()!!.single { it.name.startsWith(ImportRecordingStaging.PREFIX) }.resolve("imp-7")
                damage(folder)
                assertThrows(Exception::class.java) { t.commit() }
                assertFalse("nothing reached the library", store.exists("imp-7"))
            }
        }
    }

    @Test fun `a bad id cannot become a folder name`() {
        val store = library(); store.root.mkdirs()
        assertThrows(IllegalArgumentException::class.java) { ImportRecordingStaging(store, "../escape") }
    }

    @Test fun `leftover import folders are removed when the library opens`() {
        val base = File(root, "nobackup").apply { mkdirs() }
        val stale = File(base, "${ImportRecordingStaging.PREFIX}old").apply { mkdirs(); File(this, "x").writeText("y") }
        val keep = File(base, "voice-library").apply { mkdirs() }
        VoiceRecordingStore.deleteLeftoverStaging(base)
        assertFalse(stale.exists()); assertTrue(keep.exists())
    }
}
