package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.json.JSONObject
import java.util.UUID

/** Every engine call writes one usage row from [FlowExecutor.call]; a private take writes totals only (ADR-006 section 4). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class FlowExecutorUsageTest {
    private val pcm=ByteArray(32000) {if(it%2==0)0 else 8}          // one second
    private val req get()=SpeechRequest(pcm,setOf("en"),emptyList())
    private class FakeSink:UsageSink {
        val rows=mutableListOf<UsageCall>();val privates=mutableListOf<PrivateUsage>()
        override fun record(call:UsageCall) {rows+=call}
        override fun recordPrivate(usage:PrivateUsage) {privates+=usage}
    }
    private val prices=PriceTable.parse("""{"version":"v1","entries":[
        {"preset":"OpenAI","model":"whisper-1","unit":"audio_hour","amount_micros":360000,"min_billed_s":0},
        {"preset":"Groq","model":"whisper-large-v3","unit":"audio_hour","amount_micros":111000,"min_billed_s":10}]}""")
    private fun id(preset:String?="OpenAI",route:RouteType=RouteType.CLOUD,conn:String="conn-1")=UsageIdentity(conn,"openai_compatible",route,preset)
    private fun step(name:String,engine:SpeechEngine,usage:UsageIdentity?=id(conn=name),enabled:Boolean=true,languages:Set<String>?=null,model:String="whisper-1")=
        RouteStep(FlowStep(name,enabled,false,languages,addedAt=1),name,model,engine,usage=usage)
    private fun route(steps:List<RouteStep>,privateTake:Boolean=false)=
        StudioRoute(false,"m","p",steps=steps,run=FlowRun(),privateTake=privateTake,cloudAllowed=true,onEmpty=OnEmpty.STOP)
    private fun exec(route:StudioRoute,sink:UsageSink,table:PriceTable?=prices)=
        runBlocking {FlowExecutor(sink,{table}) {}.execute(route,route.steps,route.run!!,req,1)}
    @Before fun clock() {LabelGate.clock={1_000_000L}}
    @After fun release() {LabelGate.release();LabelGate.clock={System.nanoTime()/1_000_000}}

    @Test fun `one row per engine call including failures and each shares the take's run id`() {
        val sink=FakeSink()
        val a=FakeEngine {failed(FailureKind.OFFLINE,status=null)};val b=FakeEngine {SpeechOutcome.Text("ok",null)}
        val r=route(listOf(step("a",a),step("b",b)))
        assertTrue(exec(r,sink) is SpeechOutcome.Text)
        assertEquals(2,sink.rows.size);assertTrue(sink.privates.isEmpty())
        assertEquals(listOf("failed","ok"),sink.rows.map {it.status});assertEquals("OFFLINE",sink.rows[0].failure)
        assertEquals(setOf(r.run!!.id),sink.rows.map {it.runId}.toSet());assertEquals("speech",sink.rows[0].feature)
        assertEquals(listOf("a","b"),sink.rows.map {it.connectionId})
        assertNull("nothing was uploaded, so no audio and no cost",sink.rows[0].audioMs);assertEquals("none",sink.rows[0].costSource)
        assertEquals(1000L,sink.rows[1].audioMs)
    }
    @Test fun `a second take gets a new run id and a retry of the same take keeps it`() {
        val sink=FakeSink();val e=FakeEngine();val r1=route(listOf(step("a",e)));val r2=route(listOf(step("a",e)))
        exec(r1,sink);exec(r1,sink);exec(r2,sink)
        assertEquals(sink.rows[0].runId,sink.rows[1].runId);assertNotEquals(sink.rows[0].runId,sink.rows[2].runId)
        UUID.fromString(sink.rows[0].runId)
    }
    @Test fun `the first busy answer in the theme wait is a row and so is the upload after it`() {
        LabelGate.hold(20_000) {true}
        val sink=FakeSink()
        val paired=FakeEngine(EngineNetwork.PRIVATE) {if(it==0)failed(FailureKind.RATE_LIMITED,status=429) else SpeechOutcome.Text("late",null)}
        val r=route(listOf(step(PAIRED_SERVER_ID,paired,id(null,RouteType.PAIRED_SERVER,PAIRED_SERVER_ID))))
        assertTrue(exec(r,sink) is SpeechOutcome.Text)
        assertEquals(2,paired.calls);assertEquals(listOf("failed","ok"),sink.rows.map {it.status})
        assertEquals(429,sink.rows[0].httpStatus);assertEquals("RATE_LIMITED",sink.rows[0].failure)
    }
    @Test fun `a short rate limit retry is a second call and a second row`() {
        val sink=FakeSink()
        val a=FakeEngine {if(it==0)failed(FailureKind.RATE_LIMITED,1000,status=429) else SpeechOutcome.Text("late",null)}
        exec(route(listOf(step("a",a))),sink);assertEquals(2,sink.rows.size)
    }
    @Test fun `filtered steps and refused addresses write nothing`() {
        val sink=FakeSink()
        val off=FakeEngine();val lang=FakeEngine();val tooLong=FakeEngine(maxSeconds=0)
        val refused=FakeEngine(EngineNetwork.PRIVATE) {OpenAiTranscriptionEngine.addressRefused("host.example")}
        val ok=FakeEngine()
        val r=route(listOf(step("off",off,enabled=false),step("lang",lang,languages=setOf("ta")),step("long",tooLong),step("ref",refused),step("ok",ok)))
        assertTrue(exec(r,sink) is SpeechOutcome.Text)
        assertEquals(0,off.calls+lang.calls+tooLong.calls);assertEquals(1,refused.calls)
        assertEquals(listOf("ok"),sink.rows.map {it.connectionId})
    }
    @Test fun `a private take reports daily only and never a calls row`() {
        val sink=FakeSink()
        exec(route(listOf(step("a",FakeEngine {failed(FailureKind.OFFLINE)}),step("b",FakeEngine())),privateTake=true),sink)
        assertTrue("the gate sends private takes to recordPrivate",sink.rows.isEmpty());assertEquals(2,sink.privates.size)
    }
    @Test fun `a private take with the real log leaves zero calls rows and one daily total`() {
        val db=UsageDatabase(RuntimeEnvironment.getApplication(),"p-${UUID.randomUUID()}.db");val log=UsageLog(db)
        val sink=UsageLogSink(log,onThread={it.run()})
        fun calls()=db.readableDatabase.rawQuery("SELECT COUNT(*) FROM calls",null).use {it.moveToFirst();it.getInt(0)}
        exec(route(listOf(step("a",FakeEngine())),privateTake=true),sink)
        assertEquals("the raw table holds no row: removing the private gate would fail here",0,calls())
        assertEquals(1,log.totals(1).single().counters.privateCalls);assertEquals(1,log.totals(1).single().counters.calls)
        exec(route(listOf(step("a",FakeEngine()))),sink)          // control: the same call on a normal take does write a row
        assertEquals(1,calls());assertEquals(1,log.totals(1).single().counters.privateCalls)
    }
    @Test fun `a sink that throws changes nothing about the outcome`() {
        val boom=object:UsageSink {
            override fun record(call:UsageCall) {throw IllegalStateException("disk full")}
            override fun recordPrivate(usage:PrivateUsage) {throw IllegalStateException("disk full")}
        }
        val e=FakeEngine {SpeechOutcome.Text("hello",null)}
        assertEquals("hello",(exec(route(listOf(step("a",e))),boom) as SpeechOutcome.Text).text)
        assertEquals("hello",(exec(route(listOf(step("a",e)),privateTake=true),boom) as SpeechOutcome.Text).text)
        val failing=FakeEngine {failed(FailureKind.SERVER_ERROR,delivery=Delivery.MAYBE_PROCESSED)}
        assertEquals(FailureKind.SERVER_ERROR,(exec(route(listOf(step("a",failing))),boom) as SpeechOutcome.Failed).kind)
    }
    @Test fun `a price table that throws or a hand built route without a run still cannot hurt the call`() {
        val sink=FakeSink()
        val r=StudioRoute(false,"m","p",steps=listOf(step("a",FakeEngine())),run=null)
        val out=runBlocking {FlowExecutor(sink,{throw IllegalStateException("no table")}) {}.execute(r,r.steps,FlowRun(),req,1)}
        assertTrue(out is SpeechOutcome.Text);assertTrue(sink.rows.isEmpty())
    }
    @Test fun `the phone writes a row with time only`() {
        val sink=FakeSink()
        val phone=step(PHONE_TARGET,FakeEngine(EngineNetwork.NONE),UsageIdentity(PHONE_TARGET,"phone",RouteType.ON_DEVICE,null),model="ggml-small")
        exec(route(listOf(phone)),sink)
        val row=sink.rows.single()
        assertEquals("ON_DEVICE",row.route);assertEquals("phone",row.connectionId);assertEquals("none",row.costSource);assertNull(row.costMicros);assertNull(row.priceVersion)
        assertNull(row.audioMs);assertNull(row.billedMs);assertNull(row.inputTokens)
    }
    @Test fun `the paired server writes time only as well`() {
        val sink=FakeSink()
        val paired=FakeEngine(EngineNetwork.PRIVATE) {SpeechOutcome.Text("x",null,ReportedUsage(audioMs=1000,costMicros=5,inputTokens=3))}
        exec(route(listOf(step(PAIRED_SERVER_ID,paired,id("OpenAI",RouteType.PAIRED_SERVER,PAIRED_SERVER_ID)))),sink)
        val row=sink.rows.single();assertEquals("PAIRED_SERVER",row.route);assertEquals("none",row.costSource);assertNull(row.costMicros)
        assertNull(row.audioMs);assertNull(row.billedMs);assertNull(row.inputTokens);assertTrue(row.latencyMs>=0)
    }
    @Test fun `a provider audio length far beyond what was sent is replaced by the local length`() {
        val sink=FakeSink()
        exec(route(listOf(step("a",FakeEngine {SpeechOutcome.Text("x",null,ReportedUsage(audioMs=1_000_000_000_000_000L))}))),sink)
        val row=sink.rows.single();assertEquals(1000L,row.audioMs);assertEquals(1000L,row.billedMs);assertEquals(100L,row.costMicros)
        val ok=FakeSink();exec(route(listOf(step("a",FakeEngine {SpeechOutcome.Text("x",null,ReportedUsage(audioMs=61_000))}))),ok)
        assertEquals("within local + 60 s is believed",61_000L,ok.rows.single().audioMs)
    }
    @Test fun `cost maths cannot overflow`() {
        assertNull(prices.estimateAudio("OpenAI","whisper-1",Long.MAX_VALUE))
        assertNull(prices.estimateTokens("OpenAI","whisper-1",Long.MAX_VALUE,Long.MAX_VALUE))
        val big=PriceTable.parse("""{"version":"v","entries":[{"preset":"P","model":"m","unit":"audio_hour","amount_micros":9000000000000000000}]}""")
        assertNull(big.estimateAudio("P","m",1_000_000_000_000_000L))
        assertNull(TranscriberClient.parseUsage(JSONObject("""{"usage":{"cost":1e12}}""")))
        assertEquals(1_000_000_000_000_000L,TranscriberClient.parseUsage(JSONObject("""{"usage":{"seconds":1e12}}"""))!!.audioMs)
    }
    @Test fun `a model id with odd characters is stored as custom`() {
        val sink=FakeSink()
        exec(route(listOf(step("a",FakeEngine(),model="my secret model!"))),sink);exec(route(listOf(step("a",FakeEngine(),model="openai/whisper-large-v3:free"))),sink)
        assertEquals(listOf("custom","openai/whisper-large-v3:free"),sink.rows.map {it.model})
        assertEquals("custom",UsageSets.model("x".repeat(101)));assertEquals("custom",UsageSets.model(""))
    }
    @Test fun `the private sink value carries counters only`() {
        val sink=FakeSink()
        exec(route(listOf(step("a",FakeEngine {SpeechOutcome.Text("x",null,ReportedUsage(costMicros=9))})),privateTake=true),sink)
        val p=sink.privates.single();assertEquals("a",p.connectionId);assertEquals(9L,p.costMicros)
        assertTrue(PrivateUsage::class.java.declaredFields.none {it.name in setOf("runId","model","latencyMs","route")})
    }
    private fun logSink(db:UsageDatabase,clock:()->Long,pruned:LongArray,log:UsageLog=UsageLog(db,clock,java.time.ZoneOffset.UTC))=
        UsageLogSink(log,{it.run()},clock,{pruned[0]},{pruned[0]=it})
    private fun calls(db:UsageDatabase)=db.readableDatabase.rawQuery("SELECT COUNT(*) FROM calls",null).use {it.moveToFirst();it.getInt(0)}
    @Test fun `retention runs at most once a day through the sink and old rows go`() {
        var now=java.time.Instant.parse("2026-06-01T10:00:00Z").toEpochMilli()
        val db=UsageDatabase(RuntimeEnvironment.getApplication(),"r-${UUID.randomUUID()}.db");val log=UsageLog(db,{now},java.time.ZoneOffset.UTC)
        val pruned=LongArray(1);val sink=logSink(db,{now},pruned,log)
        val row=UsageCall("r1","speech","c1","k","CLOUD","m","ok",5)
        sink.record(row)
        assertEquals(1,calls(db));val first=pruned[0]
        now=java.time.Instant.parse("2026-10-30T10:00:00Z").toEpochMilli()
        sink.record(row)
        assertEquals("the June row passed 90 days",1,calls(db));assertTrue(pruned[0]>first)
        val stamp=pruned[0];now+=3_600_000;sink.record(row)
        assertEquals("not pruned again the same day",stamp,pruned[0]);assertEquals(2,calls(db))
    }
    @Test fun `clear history deletes the call rows through the sink and keeps the totals`() {
        val db=UsageDatabase(RuntimeEnvironment.getApplication(),"k-${UUID.randomUUID()}.db");val log=UsageLog(db)
        val sink=logSink(db,System::currentTimeMillis,LongArray(1){Long.MAX_VALUE/2},log)
        sink.record(UsageCall("r1","speech","c1","k","CLOUD","m","ok",5));sink.record(UsageCall("r1","speech","c1","k","CLOUD","m","ok",5))
        sink.clearCalls()
        assertEquals(0,calls(db));assertEquals(2,log.totals(1).single().counters.calls)
    }
    @Test fun `a hand built step without an identity is still named by the engine's network`() {
        val sink=FakeSink()
        exec(route(listOf(step("legacy",FakeEngine(EngineNetwork.PRIVATE),usage=null))),sink)
        assertEquals("OWN_NETWORK",sink.rows.single().route);assertEquals("legacy",sink.rows.single().connectionId);assertEquals("none",sink.rows.single().costSource)
    }
    @Test fun `a reported cost wins over an estimate and carries no price version`() {
        val sink=FakeSink()
        val e=FakeEngine {SpeechOutcome.Text("x",null,ReportedUsage(audioMs=2000,costMicros=777))}
        exec(route(listOf(step("a",e))),sink)
        val row=sink.rows.single();assertEquals("reported",row.costSource);assertEquals(777L,row.costMicros);assertNull(row.priceVersion);assertEquals(2000L,row.audioMs)
    }
    @Test fun `no reported cost estimates from the price table and names its version`() {
        val sink=FakeSink()
        exec(route(listOf(step("a",FakeEngine {SpeechOutcome.Text("x",null,ReportedUsage(audioMs=40_000))}))),sink)
        val row=sink.rows.single();assertEquals("estimated",row.costSource);assertEquals(4000L,row.costMicros);assertEquals("v1",row.priceVersion)
        val none=FakeSink();exec(route(listOf(step("a",FakeEngine(),model="unpriced-model"))),none)
        assertEquals("none",none.rows.single().costSource);assertNull(none.rows.single().costMicros)
    }
    @Test fun `billed audio honours the engine's minimum per request`() {
        val sink=FakeSink()
        val groq=object:SpeechEngine {
            override val caps=EngineCaps(null,null,true,true,null,EngineNetwork.CLOUD,minBilledSeconds=10)
            override suspend fun transcribe(req:SpeechRequest,deadline:StepDeadline):SpeechOutcome=SpeechOutcome.Text("x",null)
        }
        exec(route(listOf(step("g",groq,id("Groq"),model="whisper-large-v3"))),sink)
        val row=sink.rows.single();assertEquals(1000L,row.audioMs);assertEquals(10_000L,row.billedMs);assertEquals(308L,row.costMicros)
    }
    @Test fun `a failure that may have been billed gets an estimate for maybe paid and one that was not sent gets none`() {
        val sink=FakeSink()
        val maybe=FakeEngine {failed(FailureKind.DEADLINE_OR_BAD_RESPONSE,delivery=Delivery.MAYBE_PROCESSED)}
        exec(route(listOf(step("a",maybe))),sink)
        val row=sink.rows.single();assertTrue(row.maybePaid);assertEquals("failed",row.status);assertEquals(100L,row.costMicros);assertEquals("estimated",row.costSource)
        val clean=FakeSink();exec(route(listOf(step("a",FakeEngine {failed(FailureKind.KEY_REJECTED,status=401)}))),clean)
        val r2=clean.rows.single();assertFalse(r2.maybePaid);assertNull(r2.costMicros);assertEquals(401,r2.httpStatus);assertNull(r2.audioMs)
    }
    @Test fun `a cancelled outcome is a cancelled row`() {
        val sink=FakeSink()
        exec(route(listOf(step("a",FakeEngine {failed(FailureKind.CANCELLED)}))),sink)
        assertEquals("cancelled",sink.rows.single().status)
    }
    @Test fun `rows hold nothing but ids and names from the closed sets`() {
        val sink=FakeSink()
        exec(route(listOf(step("a",FakeEngine()))),sink)
        val row=sink.rows.single()
        val log=UsageLog(UsageDatabase(RuntimeEnvironment.getApplication(),"v-${UUID.randomUUID()}.db"));log.record(row)     // validate() accepts it
        assertEquals(1,log.recent().size)
    }
}
