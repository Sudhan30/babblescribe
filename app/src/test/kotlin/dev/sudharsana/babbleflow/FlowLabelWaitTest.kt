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

/** A theme run holds the paired server's one GPU gate. A busy answer from it then means wait, never move on to a cloud step. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FlowLabelWaitTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val pcm=ByteArray(32000) {if(it%2==0)0 else 8}
    private val req get()=SpeechRequest(pcm,setOf("en"),emptyList())
    private var now=1_000_000L
    private fun step(name:String,engine:SpeechEngine)=RouteStep(FlowStep(name,true,false,null,addedAt=1),name,"model-$name",engine)
    private fun route(steps:List<RouteStep>)=StudioRoute(false,"m","p",steps=steps,run=FlowRun(),privateTake=false,cloudAllowed=true,onEmpty=OnEmpty.STOP)
    /** [elapse] is how much wall time each wait really takes. */
    private fun exec(route:StudioRoute,waits:MutableList<Long> = mutableListOf(),elapse:(Long)->Long={it})=
        runBlocking {FlowExecutor {waits+=it;now+=elapse(it)}.execute(route,route.steps,route.run!!,req,1)}
    private fun busy429(calls:Int=Int.MAX_VALUE,then:SpeechOutcome=SpeechOutcome.Text("on my server",null))=
        FakeEngine(EngineNetwork.PRIVATE) {if(it<calls)failed(FailureKind.RATE_LIMITED,status=429) else then}
    @Before fun clock() {LabelGate.clock={now}}
    @After fun release() {LabelGate.release();LabelGate.clock={System.nanoTime()/1_000_000}}

    @Test fun `a busy paired server is waited for by asking its health and the audio goes up once more`() {
        var polls=0;LabelGate.hold(20_000) {++polls>=4}
        val paired=busy429(1);val cloud=FakeEngine()
        val r=route(listOf(step(PAIRED_SERVER_ID,paired),step("cloud",cloud)));val waits=mutableListOf<Long>()
        assertEquals("on my server",(exec(r,waits) as SpeechOutcome.Text).text)
        assertEquals("audio uploaded twice at most",2,paired.calls);assertEquals(0,cloud.calls);assertEquals(4,polls);assertEquals(4,waits.size)
        val trace=r.run!!.trace()
        assertEquals(listOf(SpeechStepRow.WAITED,SpeechStepRow.OK),trace.map {it.outcome});assertEquals(4000,trace.first().ms)
    }
    @Test fun `a server that cannot say gets a short fixed wait and one more upload`() {
        LabelGate.hold(60_000) {null}                                  // a 302, 404 or error from /v1/health
        val paired=busy429(1);val cloud=FakeEngine()
        val r=route(listOf(step(PAIRED_SERVER_ID,paired),step("cloud",cloud)));val waits=mutableListOf<Long>()
        val started=now
        assertEquals("on my server",(exec(r,waits) as SpeechOutcome.Text).text)
        assertEquals(2,paired.calls);assertEquals(0,cloud.calls);assertEquals(5,waits.size);assertEquals(FlowExecutor.LABEL_FALLBACK_MS,now-started)
    }
    @Test fun `a server that cannot say and stays busy never stalls dictation or uploads a third time`() {
        LabelGate.hold(60_000) {null}
        val paired=busy429();val cloud=FakeEngine()
        val r=route(listOf(step(PAIRED_SERVER_ID,paired),step("cloud",cloud)));val waits=mutableListOf<Long>()
        val started=now
        assertTrue(exec(r,waits,elapse={it*3}) is SpeechOutcome.Text)        // slow sleeps: the clock still decides
        assertEquals(2,paired.calls);assertEquals(1,cloud.calls);assertTrue(now-started<=FlowExecutor.LABEL_FALLBACK_MS+3*FlowExecutor.LABEL_POLL_MS)
    }
    @Test fun `busy answers from health keep waiting past the fallback`() {
        var polls=0;LabelGate.hold(60_000) {if(++polls<9)false else true}
        val paired=busy429(1)
        val r=route(listOf(step(PAIRED_SERVER_ID,paired),step("cloud",FakeEngine())));val waits=mutableListOf<Long>()
        assertTrue(exec(r,waits) is SpeechOutcome.Text);assertEquals(9,waits.size);assertEquals(2,paired.calls)
    }
    @Test fun `a long wait uploads the audio once and respects wall time even when each wait runs long`() {
        LabelGate.hold(20_000) {false}                                 // the server never frees up
        val paired=busy429();val cloud=FakeEngine()
        val r=route(listOf(step(PAIRED_SERVER_ID,paired),step("cloud",cloud)));val waits=mutableListOf<Long>()
        val started=now
        assertTrue(exec(r,waits,elapse={it*5}) is SpeechOutcome.Text)         // every sleep takes five times as long as asked
        assertEquals("one upload for the whole wait",1,paired.calls);assertEquals(1,cloud.calls)
        assertEquals("stops by the clock, not by counting sleeps",5,waits.size);assertTrue(now-started in 22_000L..27_000L)
        assertEquals(listOf(SpeechStepRow.WAITED,SpeechStepRow.FAILED,SpeechStepRow.OK),r.run!!.trace().map {it.outcome})
    }
    @Test fun `the wait never passes the cap`() {
        LabelGate.hold(10 * 60_000L) {false}
        val paired=busy429();val r=route(listOf(step(PAIRED_SERVER_ID,paired),step("cloud",FakeEngine())));val waits=mutableListOf<Long>()
        val started=now;exec(r,waits)
        assertTrue(now-started<=FlowExecutor.LABEL_WAIT_MAX_MS+FlowExecutor.LABEL_POLL_MS);assertEquals(1,paired.calls)
    }
    @Test fun `a server that is free but answers busy again is asked only once more`() {
        LabelGate.hold(20_000) {true}
        val paired=busy429();val cloud=FakeEngine()
        val r=route(listOf(step(PAIRED_SERVER_ID,paired),step("cloud",cloud)))
        assertTrue(exec(r) is SpeechOutcome.Text);assertEquals(2,paired.calls);assertEquals(1,cloud.calls)
    }
    @Test fun `with no way to ask the server there is no wait`() {
        LabelGate.hold(20_000)
        val paired=busy429();val cloud=FakeEngine();val waits=mutableListOf<Long>()
        assertTrue(exec(route(listOf(step(PAIRED_SERVER_ID,paired),step("cloud",cloud))),waits) is SpeechOutcome.Text)
        assertEquals(1,paired.calls);assertTrue(waits.isEmpty())
    }
    @Test fun `without a label call in flight a busy answer moves on at once`() {
        val paired=busy429();val cloud=FakeEngine()
        val r=route(listOf(step(PAIRED_SERVER_ID,paired),step("cloud",cloud)));val waits=mutableListOf<Long>()
        assertTrue(exec(r,waits) is SpeechOutcome.Text);assertEquals(1,paired.calls);assertTrue(waits.isEmpty());assertEquals(1,cloud.calls)
        LabelGate.hold(10_000) {true};LabelGate.release()
        val again=route(listOf(step(PAIRED_SERVER_ID,busy429()),step("cloud",FakeEngine())))
        assertTrue(exec(again) is SpeechOutcome.Text)
    }
    @Test fun `an expired hold does not make the flow wait`() {
        LabelGate.hold(1_000) {true};now+=5_000
        val paired=busy429();val waits=mutableListOf<Long>()
        exec(route(listOf(step(PAIRED_SERVER_ID,paired),step("cloud",FakeEngine()))),waits);assertTrue(waits.isEmpty());assertEquals(1,paired.calls)
    }
    @Test fun `only the paired server step waits`() {
        LabelGate.hold(20_000) {true}
        val other=FakeEngine {failed(FailureKind.RATE_LIMITED,status=429)};val cloud=FakeEngine()
        val r=route(listOf(step("groq",other),step("cloud",cloud)));val waits=mutableListOf<Long>()
        assertTrue(exec(r,waits) is SpeechOutcome.Text);assertEquals(1,other.calls);assertTrue(waits.isEmpty())
        assertTrue(r.run!!.trace().none {it.outcome==SpeechStepRow.WAITED})
    }
    @Test fun `a wait line reads plainly in History`() {
        val row=SpeechStepRow(1,1,"My server","m",SpeechStepRow.WAITED,"label_run",429,3000,0,false)
        assertTrue(speechStepLine(c, row).contains("Waited 3.0 s, your server was busy"))
        assertEquals(row,SpeechStepRow.fromJson(row.json()).copy(maybePaid=false))
    }

    @Test fun `a shorter hold never cuts a longer one that is still running`() {
        LabelGate.hold(60_000); LabelGate.hold(5_000)
        assertEquals(60_000, LabelGate.remainingMs())
        now += 61_000; LabelGate.hold(5_000)
        assertEquals("an expired hold is replaced", 5_000, LabelGate.remainingMs())
    }
}
