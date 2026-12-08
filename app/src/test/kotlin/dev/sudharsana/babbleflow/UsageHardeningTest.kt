package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

/** Lows from the U2 re-audit: rows must not outlive Clear history, a failing prune must not drop a row, and models never hold an address. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class UsageHardeningTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private lateinit var db:UsageDatabase
    private lateinit var log:UsageLog
    @get:org.junit.Rule val cleanUsage = CleanUsageSinkRule()
    @Before fun setup() {db=UsageDatabase(app,"h-${UUID.randomUUID()}.db");log=UsageLog(db);app.appPrefs().edit().clear().commit()}
    @After fun reset() {UsageSinks.resetForTest();TranscriptRepository.resetForTest()}
    private fun call(epoch:Long?=null)=UsageCall("run1","speech","c1","openai_compatible","CLOUD","whisper-1","ok",100,costSource="none",epoch=epoch)
    private fun rows()=db.readableDatabase.rawQuery("SELECT COUNT(*) FROM calls",null).use {it.moveToFirst();it.getInt(0)}
    private fun dailyCalls()=log.totals(1).sumOf {it.counters.calls}

    @Test fun `a call that began before Clear history keeps its total and loses its row`() {
        var epoch=1L
        val sink=UsageLogSink(log,onThread={it.run()},epoch={epoch})
        sink.record(call(epoch=1))
        assertEquals(1,rows());assertEquals(1,dailyCalls())
        epoch=2
        sink.record(call(epoch=1))             // the take began in epoch 1; history was cleared since
        assertEquals("no new row",1,rows());assertEquals("total still counted",2,dailyCalls())
        sink.record(call(epoch=2));sink.record(call(epoch=null))
        assertEquals(3,rows())
    }

    @Test fun `clear history marks itself pending before the task runs and unmarks after`() {
        var pending=0L;val queue=mutableListOf<Runnable>()
        val sink=UsageLogSink(log,onThread={queue+=it},epoch={3},pendingClear={pending},markClear={pending=it},clearIfPending={if(pending==it)pending=0})
        log.record(call())
        sink.clearCalls()
        assertEquals("written synchronously, before the queued delete, as the epoch of the clear",3L,pending);assertEquals(1,rows())
        queue.forEach {it.run()}
        assertEquals(0L,pending);assertEquals(0,rows());assertEquals("totals stay",1,dailyCalls())
    }

    @Test fun `a second clear is not unmarked by the first one finishing, so a crash still finishes it`() {
        var pending=0L;var epoch=1L;val queue=mutableListOf<Runnable>()
        val sink=UsageLogSink(log,onThread={queue+=it},epoch={epoch},pendingClear={pending},markClear={pending=it},clearIfPending={if(pending==it)pending=0})
        sink.clearCalls();epoch=2;sink.clearCalls()
        queue[0].run()
        assertEquals("the first delete must not clear the second clear's mark",2L,pending)
        // process death here: the next sink finishes the second clear
        log.record(call())
        UsageLogSink(log,onThread={it.run()},pendingClear={pending},markClear={pending=it},clearIfPending={if(pending==it)pending=0}).maintain()
        assertEquals(0,rows());assertEquals(0L,pending)
    }

    @Test fun `a clear that was interrupted finishes when the sink is created again`() {
        var pending=4L
        log.record(call())
        UsageLogSink(log,onThread={it.run()},pendingClear={pending},markClear={pending=it},clearIfPending={if(pending==it)pending=0}).maintain()
        assertEquals(0,rows());assertEquals(0L,pending);assertEquals(1,dailyCalls())
    }

    @Test fun `a failing prune never drops the row`() {
        val sink=UsageLogSink(log,onThread={it.run()},lastPruned={throw IllegalStateException("prefs gone")})
        sink.record(call())
        assertEquals(1,rows())
        sink.recordPrivate(PrivateUsage("c1","speech"))
        assertEquals(1,log.totals(1).sumOf {it.counters.privateCalls}.toInt())
    }

    @Test fun `a clock that moved backwards prunes again`() {
        var last=10_000_000_000_000L;var pruned=0L
        val sink=UsageLogSink(log,onThread={it.run()},clock={5_000L},lastPruned={last},setLastPruned={pruned=it})
        sink.maintain()
        assertEquals(5_000L,pruned)
        pruned=0;last=5_000L;sink.maintain()
        assertEquals("pruned within the day: skipped",0L,pruned)
    }

    @Test fun `a model that holds an address is stored as custom`() {
        assertEquals("custom",UsageSets.model("https://api.example.com/v1"))
        assertEquals("custom",UsageSets.model("x://y"))
        assertEquals("openai/gpt-4o-mini",UsageSets.model("openai/gpt-4o-mini"))
        assertEquals("gemma:2b",UsageSets.model("gemma:2b"))
    }

    @Test fun `a model field that holds a key, an address or an email is stored as custom`() {
        for (bad in listOf("me@example.com","a:b/c","x:y@z","localhost:11434","192.168.1.5","model-10.0.0.1","sk-abc123","gsk_abc","AIzaSyABC","xai-abc","or-v1-abc","SK-ABC","0123456789abcdef0123456789abcdef","QWxhZGRpbjpvcGVuIHNlc2FtZQ12345678"))
            assertEquals(bad,"custom",UsageSets.model(bad))
        for (good in listOf("gpt-4o","meta-llama/llama-3.3-70b-instruct","gemma:2b","llama3.1:8b-instruct-q4","google/gemma-4-E4B-it-qat-q4_0-gguf","hf.co/org/model","openai/gpt-oss-120b","whisper-large-v3","gpt-4o-mini-transcribe","scribe_v2","claude-sonnet-5-5","gpt4o_mini_transcribe_x"))   // 22 chars: under the long-run rule
            assertEquals(good,good,UsageSets.model(good))
        assertEquals("custom",UsageSets.model("abcdefghijklmnopqrstuvwx"))      // 24 chars with no separator
        assertEquals("abcdefghijklmnopqrstuvw",UsageSets.model("abcdefghijklmnopqrstuvw"))
    }

    @Test fun `a text call carries the take's epoch into its row`() {
        val spec=TextUsageSpec("polish",UsageIdentity("c1","openai_compatible",RouteType.CLOUD,null),"m","run1",false,null,UsageSink.NONE,{null},epoch=4)
        assertEquals(4L,TextUsageRows.build(spec,TextOutcome("ok",null),10,null)!!.epoch)
    }

    @Test fun `the speech run carries the epoch into its row`() {
        assertEquals(7L,FlowRun(7).epoch);assertNull(FlowRun().epoch)
    }

    @Test fun `clearing the real history repository deletes calls rows and keeps totals`() = kotlinx.coroutines.runBlocking {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        UsageSinks.resetForTest();TranscriptRepository.resetForTest()
        TranscriptRepository.createForTest(app,AesHistoryCipher {key})
        val shared=UsageSinks.log(app)
        shared.record(call());shared.record(call())
        // Read through the sink's own log: a second UsageDatabase handle can collide with the sink's delete (SQLiteException).
        fun sharedRows()=shared.recent(100).size
        assertEquals(2,sharedRows())
        TranscriptRepository.get(app).clear()      // get() returns the repository built by createForTest and its usage hook
        // The sink runs its delete on its own thread, then clears the pending mark in a later step of the same task. Wait on the mark, which is a
        // prefs read and safe from this thread. Polling the rows instead reads the same SQLite handle while the sink deletes on another thread,
        // and under load that collided (SQLiteException). Read the rows only once the delete is done.
        fun pending()=app.appPrefs().getLong("usage_calls_clear_pending",0L)
        val end=System.nanoTime()+60_000_000_000L
        while(pending()!=0L && System.nanoTime()<end)Thread.sleep(20)
        assertEquals(0,sharedRows());assertEquals(2,shared.totals(1).sumOf {it.counters.calls}.toInt())
        assertEquals("pending mark is cleared after the delete",0L,pending())
    }
}
