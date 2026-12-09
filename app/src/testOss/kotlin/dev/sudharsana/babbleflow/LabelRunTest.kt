package dev.sudharsana.babbleflow

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class LabelRunTest {
    private companion object {
        /**
         * Separates "cancelled at once" from "awaited". The answer never comes, so a call that is not cancelled runs until OkHttp's default 10 s read
         * timeout ends it (the client sets only a call timeout, which is longer: 13 s at least). A cancelled run takes well under a second; 8 s sits
         * between the two, with 7 s of room for a starved runner and 2 s below the uncancelled floor.
         */
        const val CALL_NOT_AWAITED_MS=8_000L
    }
    private val app get()=RuntimeEnvironment.getApplication()
    private val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
    private val server=MockWebServer()
    private lateinit var repo:TranscriptRepository
    private lateinit var labels:NoteLabels
    private lateinit var route:LabelRoute
    private val requests=CopyOnWriteArrayList<JSONObject>()
    private val sleeps=CopyOnWriteArrayList<Long>()
    private val states=CopyOnWriteArrayList<LabelRunState>()
    private var foreground=true
    private var busy={false}
    private var current:()->LabelRoute?={route}
    private var capsBody="""{"labels":{"enabled":true,"prompt_version":"themes-tone-v1","max_notes":8,"max_chars":6000}}"""
    /** Decides each labels request; the default labels every note "sprint planning". */
    private var respond:(Int,JSONObject)->MockResponse={_,body->ok(body)}
    private var onSleep:suspend (Long)->Unit={}
    private var health={"available"}
    private var count=0       // makes saved notes unique
    private var served=0      // labels requests answered so far

    @Before fun setup() {
        app.appPrefs().edit().clear().commit();LabelsClient.clearCache();LabelGate.release();LabelGate.clock={System.nanoTime()/1_000_000}
        val cipher=AesHistoryCipher {key};labels=NoteLabels(NoteLabelDatabase(app,"run-l-${UUID.randomUUID()}.db"),cipher)
        repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"run-h-${UUID.randomUUID()}.db"),cipher),labels)
        server.dispatcher=object:Dispatcher() {
            override fun dispatch(request:RecordedRequest):MockResponse = when {
                request.path!!.endsWith("/capabilities")->MockResponse().setBody(capsBody)
                request.path!!.endsWith("/v1/health")->MockResponse().setBody("""{"status":"${health()}"}""")
                else->{val body=JSONObject(request.body.readUtf8());requests+=body;respond(served++,body)}
            }
        }
        server.start();route=LabelRoute(server.url("/v1").toString().trimEnd('/'),"k-123")
    }
    /** Holds the first answer of the mid call dictation test until the test lets it go. Counted down in [stop] so shutdown never waits for it. */
    private val firstAnswerGate=CountDownLatch(1)
    @After fun stop() {firstAnswerGate.countDown();server.shutdown()}

    /**
     * A request the server reads and never answers: the socket stays open until the phone closes it. A slow answer (a body delay) would race the clock,
     * because a starved runner could let it arrive before the cancel under test; this one cannot arrive, so only a cancel ends the call.
     */
    private fun neverAnswers()=MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
    private fun ok(body:JSONObject,skip:Set<Int> = emptySet(),invalid:Set<Int> = emptySet())=MockResponse().setBody(okBody(body,skip,invalid))
    private fun okBody(body:JSONObject,skip:Set<Int> = emptySet(),invalid:Set<Int> = emptySet()):String {
        val arr=org.json.JSONArray()
        val notes=body.getJSONArray("notes")
        for(i in 0 until notes.length()) {
            val n=notes.getJSONObject(i).getInt("n")
            if(n in skip)continue
            arr.put(if(n in invalid)JSONObject().put("n",n).put("error","invalid")
                else JSONObject().put("n",n).put("themes",org.json.JSONArray().put(JSONObject().put("area","work").put("topic","sprint planning"))).put("tone","calm").put("register","casual"))
        }
        return JSONObject().put("notes",arr).put("model","gemma-test").put("prompt_version","themes-tone-v1").toString()
    }
    private fun words(n:Int,seed:String="word")=(1..n).joinToString(" ") {"$seed$it"}
    private suspend fun save(text:String=words(20),at:Long=System.currentTimeMillis()):TranscriptEntry {
        val e=TranscriptEntry(text=text,createdAt=at+count++);assertTrue(repo.save(e,repo.policy()));return e
    }
    private suspend fun notes(n:Int)=(1..n).map {save(words(20,"n$it"),at=1_000L*it)}
    private fun runner()=LabelRun(repo,route,LabelsClient(route),{current()},{foreground},{busy()},{sleeps+=it;onSleep(it)},{42L},{states+=it})
    private fun rows()=labels.all()
    private suspend fun runBlockingRun()=runner().run(repo.entries())

    @Test fun `a run reads eligible notes in packed requests and skips short ones`()=runBlocking {
        val long=notes(10);save("too short to count")
        val result=runner().run(repo.entries())
        assertEquals(RunPhase.DONE,result.phase);assertEquals(10,result.done)
        assertEquals(2,requests.size)               // 8 + 2
        assertEquals(listOf(8,2),requests.map {it.getJSONArray("notes").length()})
        assertEquals(10,rows().size);assertTrue(rows().all {it.label!!.ok && it.label!!.route=="server" && it.label!!.model=="gemma-test" && it.label!!.labelledAt==42L})
        assertTrue(long.all {e->rows().any {it.noteId==e.id}})
        assertTrue(requests.all {r->r.getJSONArray("notes").let {a->(0 until a.length()).none {a.getJSONObject(it).getString("text").startsWith("too short")}}})
    }
    @Test fun `request bodies hold no ids dates titles or keys`()=runBlocking {
        val e=TranscriptEntry(text=words(20),title="PRIVATE-TITLE",createdAt=1_700_000_000_123L);repo.save(e,repo.policy())
        runner().run(repo.entries())
        val raw=requests.single().toString()
        assertFalse(raw.contains(e.id));assertFalse(raw.contains("PRIVATE-TITLE"));assertFalse(raw.contains("1700000000123"));assertFalse(raw.contains("k-123"))
        val note=requests.single().getJSONArray("notes").getJSONObject(0);assertEquals(1,note.getInt("n"))
    }
    @Test fun `a second run reads only new notes`()=runBlocking {
        notes(3);runner().run(repo.entries());assertEquals(1,requests.size)
        save(words(20,"fresh"));runner().run(repo.entries());assertEquals(2,requests.size)
        assertEquals(1,requests.last().getJSONArray("notes").length())
        assertEquals(RunPhase.DONE,runner().run(repo.entries()).phase);assertEquals(2,requests.size)    // nothing left: no request
    }
    @Test fun `a server without the labels block stops the run before any note is sent`()=runBlocking {
        capsBody="""{"cleanup":{"enabled":true}}""";notes(2)
        val r=runner().run(repo.entries())
        assertEquals(RunPhase.STOPPED,r.phase);assertEquals("Your server needs an update to find themes",r.message);assertTrue(requests.isEmpty())
    }
    @Test fun `fenced and partial answers are retried alone and then stored`()=runBlocking {
        notes(3)
        respond={i,body->when(i) {
            0->MockResponse().setBody("```json\n"+okBody(body,skip=setOf(2))+"\n```")     // note 2 missing
            else->ok(body)
        }}
        val r=runner().run(repo.entries())
        assertEquals(RunPhase.DONE,r.phase);assertEquals(3,r.done);assertEquals(0,r.failed)
        assertEquals(listOf(3,1),requests.map {it.getJSONArray("notes").length()})
    }
    @Test fun `a note that stays invalid becomes a failed row and is not read again`()=runBlocking {
        val all=notes(2)
        respond={_,body->ok(body,invalid=setOf(1))}
        val r=runner().run(repo.entries())
        assertEquals(1,r.done);assertEquals(1,r.failed);assertEquals(RunPhase.DONE,r.phase)
        assertEquals(1,rows().count {it.label!!.ok.not()})
        assertEquals(listOf(2,1),requests.map {it.getJSONArray("notes").length()})
        requests.clear();respond={_,b->ok(b)}
        runner().run(repo.entries());assertTrue("failed notes are not retried by a plain run",requests.isEmpty())
        repo.clearFailedLabels();runner().run(repo.entries())
        assertEquals(1,requests.size);assertEquals(0,rows().count {!it.label!!.ok});assertEquals(2,rows().size);assertNotNull(all)
    }
    @Test fun `unusable answers resend once then split then give up per note`()=runBlocking {
        notes(3)
        respond={_,_->MockResponse().setBody("this is not json")}
        val r=runner().run(repo.entries())
        assertEquals(3,r.failed);assertEquals(0,r.done);assertEquals(RunPhase.DONE,r.phase)
        assertEquals(listOf(3,3,1,1,1),requests.map {it.getJSONArray("notes").length()})
    }
    @Test fun `422 splits a batch at once instead of resending it`()=runBlocking {
        notes(2)
        respond={i,b->if(i==0)MockResponse().setResponseCode(422) else ok(b)}
        val r=runBlockingRun();assertEquals(2,r.done);assertEquals(0,r.failed)
        assertEquals(listOf(2,1,1),requests.map {it.getJSONArray("notes").length()})
    }
    @Test fun `a single note the server refuses is given up without a retry`()=runBlocking {
        notes(1);respond={_,_->MockResponse().setResponseCode(422)}
        val r=runBlockingRun();assertEquals(1,r.failed);assertEquals(1,requests.size)
    }
    @Test fun `invisible format characters are not sent but joiners are, and the label still matches the note`()=runBlocking {
        val text=words(18,"w")+" a\u200Bb\u202Ec \u0B95\u200D\u0BCD \u0B95\u200C\u0BCD \uFEFFend"
        val e=save(text);runBlockingRun()
        val sent=requests.single().getJSONArray("notes").getJSONObject(0).getString("text")
        assertFalse(sent.contains('\u200B') || sent.contains('\u202E') || sent.contains('\uFEFF'))
        assertTrue(sent.contains('\u200D') && sent.contains('\u200C'))
        assertEquals(NoteLabels.hash(text),rows().single().label!!.textSha256);assertEquals(e.id,rows().single().noteId)
    }
    @Test fun `busy server backs off 2 4 8 seconds then pauses with nothing lost`()=runBlocking {
        notes(2)
        respond={_,_->MockResponse().setResponseCode(429)}
        val r=runner().run(repo.entries())
        assertEquals(RunPhase.PAUSED,r.phase);assertEquals("Your server is busy",r.message)
        assertEquals(listOf(2000L,4000L,8000L),sleeps.toList());assertEquals(4,requests.size);assertTrue(rows().isEmpty())
        // Continue later: the server is free, and the same notes are read.
        respond={_,b->ok(b)};requests.clear()
        assertEquals(RunPhase.DONE,runner().run(repo.entries()).phase);assertEquals(2,rows().size)
    }
    @Test fun `a busy answer that clears after one wait carries on`()=runBlocking {
        notes(2);respond={i,b->if(i==0)MockResponse().setResponseCode(429) else ok(b)}
        val r=runner().run(repo.entries());assertEquals(RunPhase.DONE,r.phase);assertEquals(listOf(2000L),sleeps.toList())
    }
    @Test fun `rejected key pauses and unconfigured server stops`()=runBlocking {
        notes(1);respond={_,_->MockResponse().setResponseCode(401)}
        assertEquals("Key rejected · fix in Connections",runner().run(repo.entries()).message)
        respond={_,_->MockResponse().setResponseCode(503).setBody("""{"error":{"message":{"outcome":"unconfigured","reason":"x"}}}""")};val r=runner().run(repo.entries())
        assertEquals(RunPhase.STOPPED,r.phase);assertEquals("Your server needs an update to find themes",r.message);assertTrue(rows().isEmpty())
        respond={_,_->MockResponse().setResponseCode(503).setBody("""{"error":{"message":{"outcome":"unavailable","reason":"warming"}}}""")}
        val down=runner().run(repo.entries());assertEquals(RunPhase.STOPPED,down.phase);assertEquals("Your server is unavailable right now",down.message)
        respond={_,_->MockResponse().setResponseCode(503)};assertEquals("Your server is unavailable right now",runner().run(repo.entries()).message)
    }
    @Test fun `three failures in a row pause with the host named`()=runBlocking {
        notes(2);respond={_,_->MockResponse().setResponseCode(502)}
        val r=runner().run(repo.entries())
        assertEquals(RunPhase.PAUSED,r.phase);assertEquals("Can't reach ${route.host}",r.message);assertEquals(3,requests.size)
    }
    @Test fun `a changed connection stops the run and keeps what was saved`()=runBlocking {
        notes(10)
        respond={i,b->if(i==0) {current={LabelRoute(route.base,"another-key")};ok(b)} else ok(b)}
        val r=runner().run(repo.entries())
        assertEquals(RunPhase.STOPPED,r.phase);assertEquals("Connection changed · run again to confirm",r.message)
        assertEquals(1,requests.size);assertEquals(8,rows().size)
    }
    @Test fun `leaving the app cancels the request in flight and pauses at once with nothing lost`()=runBlocking {
        notes(10)
        respond={i,b->if(i==0) {foreground=false;neverAnswers()} else ok(b)}
        val began=System.nanoTime()
        val r=runner().run(repo.entries())
        assertTrue("paused without waiting for the call to run out its own deadline",(System.nanoTime()-began)/1_000_000<CALL_NOT_AWAITED_MS)
        assertEquals(RunPhase.PAUSED,r.phase);assertEquals(1,requests.size);assertTrue(rows().isEmpty());assertEquals(10,r.left)
        foreground=true;respond={_,b->ok(b)};requests.clear()
        assertEquals(RunPhase.DONE,runner().run(repo.entries()).phase);assertEquals(10,rows().size);assertEquals(2,requests.size)
    }
    @Test fun `a dictation that starts during a request cancels it, waits, then sends the same batch again`()=runBlocking {
        notes(3);var dictating=false;var checks=0
        busy={if(dictating){if(++checks>=4)dictating=false;true} else false}
        respond={i,b->if(i==0) {dictating=true;neverAnswers()} else ok(b)}
        val began=System.nanoTime()
        val r=runner().run(repo.entries())
        assertTrue("the cancelled call was not awaited",(System.nanoTime()-began)/1_000_000<CALL_NOT_AWAITED_MS)
        assertEquals(RunPhase.DONE,r.phase);assertEquals(3,rows().size);assertEquals(2,requests.size)
        assertEquals(requests[0].getJSONArray("notes").toString(),requests[1].getJSONArray("notes").toString())
        assertTrue(sleeps.contains(500L));assertFalse("the gate is released once the server answers",LabelGate.holding())
    }
    @Test fun `a dictation that starts mid call stays on the paired server`()=runBlocking {
        notes(3);var dictating=false
        busy={dictating}
        val inFlight=CompletableDeferred<Unit>()
        respond={i,b->if(i==0) {inFlight.complete(Unit);firstAnswerGate.await(WAIT_MILLIS,TimeUnit.MILLISECONDS);ok(b)} else ok(b)}   // the answer cannot come before the gate assertions
        val run=async(Dispatchers.Default) {runner().run(repo.entries())}
        withTimeout(20_000) {inFlight.await()}
        assertTrue("the server is held while the call is out",LabelGate.holding())
        dictating=true                                     // the owner starts a dictation anywhere
        // The server has not noticed the cancelled call yet, so it still answers busy for a moment.
        var polls=0;health={if(++polls>=3)"available" else "busy"}           // the server frees its gate a moment after the cancel
        val paired=FakeEngine(EngineNetwork.PRIVATE) {if(it<1)failed(FailureKind.RATE_LIMITED,status=429) else SpeechOutcome.Text("dictated",null)}
        val cloud=FakeEngine()
        val flow=StudioRoute(false,"m","p",steps=listOf(
            RouteStep(FlowStep(PAIRED_SERVER_ID,true,false,null,addedAt=1),PAIRED_SERVER_ID,"m",paired),RouteStep(FlowStep("cloud",true,false,null,addedAt=1),"cloud","m",cloud)),
            run=FlowRun(),privateTake=false,cloudAllowed=true,onEmpty=OnEmpty.STOP)
        val pcm=ByteArray(32000) {if(it%2==0)0 else 8}
        val outcome=FlowExecutor {}.execute(flow,flow.steps,flow.run!!,SpeechRequest(pcm,setOf("en"),emptyList()),1)
        assertEquals("dictated",(outcome as SpeechOutcome.Text).text);assertEquals(0,cloud.calls);assertEquals("the audio went up twice at most",2,paired.calls);assertEquals(3,polls)
        assertEquals(listOf(SpeechStepRow.WAITED,SpeechStepRow.OK),flow.run!!.trace().map {it.outcome})
        dictating=false;firstAnswerGate.countDown()      // now the answer may arrive
        assertEquals(RunPhase.DONE,withTimeout(20_000) {run.await()}.phase)       // the run carries on after the dictation
    }
    @Test fun `not visible at the start sends nothing`()=runBlocking {
        notes(2);foreground=false
        assertEquals(RunPhase.PAUSED,runner().run(repo.entries()).phase);assertTrue(requests.isEmpty())
    }
    @Test fun `a dictation in progress blocks sends until it ends`()=runBlocking {
        notes(2);var checks=0;busy={++checks<=3}
        val r=runner().run(repo.entries())
        assertEquals(RunPhase.DONE,r.phase);assertEquals(listOf(500L,500L,500L),sleeps.toList())
        assertTrue(states.any {it.message=="Waiting for your dictation to finish"})
        assertEquals(1,requests.size)
    }
    @Test fun `cancel keeps the batches already saved and stops sending`()=runBlocking {
        notes(10)
        val release=CompletableDeferred<Unit>();val inFlight=CompletableDeferred<Unit>()
        respond={i,b->if(i==1) {inFlight.complete(Unit);neverAnswers()} else ok(b)}
        val job=async(Dispatchers.Default) {runner().run(repo.entries())}
        withTimeout(20_000) {inFlight.await()}
        job.cancelAndJoin()
        assertEquals(8,rows().size);assertEquals(2,requests.size);assertTrue(job.isCancelled);assertNotNull(release)
    }
    @Test fun `a note deleted during the run leaves no label behind`()=runBlocking {
        val all=notes(3)
        respond={_,b->runBlocking {repo.delete(all[1].id)};ok(b)}
        val r=runner().run(repo.entries())
        assertEquals(RunPhase.DONE,r.phase)
        assertEquals(setOf(all[0].id,all[2].id),rows().map {it.noteId}.toSet())
    }
    @Test fun `a note edited during the run is not labelled with stale words`()=runBlocking {
        val all=notes(2)
        respond={_,b->runBlocking {repo.update(all[0].id,words(25,"edited"),"",false)};ok(b)}
        runner().run(repo.entries())
        assertEquals(setOf(all[1].id),rows().map {it.noteId}.toSet())
    }
    @Test fun `history cleared during the run sends nothing more`()=runBlocking {
        notes(10);respond={_,b->runBlocking {repo.clear()};ok(b)}
        val r=runner().run(repo.entries())
        assertEquals(1,requests.size);assertEquals(RunPhase.STOPPED,r.phase);assertTrue(rows().isEmpty())
    }
    private fun marked(n:Int)=(1..n).map {words(20,"zz${it}zz")}
    private suspend fun markedNotes(n:Int)=marked(n).mapIndexed {i,t->save(t,at=1_000L*(i+1))}
    private fun sentTexts()=requests.flatMap {r->r.getJSONArray("notes").let {a->(0 until a.length()).map {a.getJSONObject(it).getString("text")}}}
    @Test fun `a note deleted mid run is never sent in a later request`()=runBlocking {
        val all=markedNotes(10)
        respond={i,b->if(i==0)runBlocking {repo.delete(all[9].id)};ok(b)}
        runner().run(repo.entries())
        assertEquals(2,requests.size);assertTrue(sentTexts().none {it.contains("zz10zz")});assertEquals(8+1,sentTexts().size)
        assertEquals(9,rows().size)
    }
    @Test fun `a note edited mid run is not sent with either version`()=runBlocking {
        val all=markedNotes(10)
        respond={i,b->if(i==0)runBlocking {repo.update(all[9].id,words(20,"edited"),"",false)};ok(b)}
        runner().run(repo.entries())
        assertTrue(sentTexts().none {it.contains("zz10zz") || it.contains("edited")})
    }
    @Test fun `continuing with a stale list never sends a deleted note or old text`()=runBlocking {
        val all=markedNotes(3);val stale=repo.entries()
        respond={_,_->MockResponse().setResponseCode(429)}
        assertEquals(RunPhase.PAUSED,runner().run(stale).phase)
        repo.delete(all[0].id);repo.update(all[1].id,words(20,"fresh"),"",false)
        requests.clear();respond={_,b->ok(b)}
        val r=runner().run(stale)           // the old list, as a stale Continue would pass it
        assertEquals(RunPhase.DONE,r.phase)
        assertTrue(sentTexts().none {it.contains("zz1zz") || it.contains("zz2zz")});assertEquals(listOf(all[2].id),rows().map {it.noteId})
    }
    @Test fun `a note deleted while the run backs off is not sent on the retry`()=runBlocking {
        val all=markedNotes(10)
        respond={i,b->if(i==0)MockResponse().setResponseCode(429) else ok(b)}
        onSleep={if(it==2000L)repo.delete(all[9].id)}
        runner().run(repo.entries())
        assertTrue(sentTexts().drop(8).none {it.contains("zz10zz")});assertEquals(9,rows().size)
    }
    @Test fun `a note edited while the run waits after a network error is not sent`()=runBlocking {
        val all=markedNotes(3)
        respond={i,b->if(i==0)MockResponse().setResponseCode(502) else ok(b)}
        onSleep={if(it==1000L)repo.update(all[2].id,words(20,"edited"),"",false)}
        runner().run(repo.entries())
        assertTrue(sentTexts().drop(3).none {it.contains("zz3zz") || it.contains("edited")})
    }
    @Test fun `the server is not left marked busy once the run ends`()=runBlocking {
        notes(2);runner().run(repo.entries());assertFalse(LabelGate.holding())               // done
        respond={_,_->MockResponse().setResponseCode(429)};runner().run(repo.entries());assertFalse(LabelGate.holding())    // paused: the server answered
        respond={_,b->runBlocking {repo.clear()};ok(b)};notes(2);runner().run(repo.entries());assertFalse(LabelGate.holding())      // history cleared
        respond={_,_->MockResponse().setResponseCode(401)};notes(1);runner().run(repo.entries());assertFalse(LabelGate.holding())    // stopped
    }
    @Test fun `a dropped connection holds the gate only for the grace period once the server is warm`()=runBlocking {
        notes(10)
        respond={i,b->if(i==0)ok(b) else MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)}
        val r=runner().run(repo.entries())
        assertEquals(RunPhase.PAUSED,r.phase);assertTrue(r.message,r.message.startsWith("Can't reach"))
        assertTrue(LabelGate.remainingMs()<=LabelGate.GRACE_MS)
    }
    @Test fun `cancelling a warm call leaves only the grace period`()=runBlocking {
        notes(10);val inFlight=CompletableDeferred<Unit>()
        respond={i,b->if(i==1) {inFlight.complete(Unit);neverAnswers()} else ok(b)}
        val job=async(Dispatchers.Default) {runner().run(repo.entries())}
        withTimeout(20_000) {inFlight.await()};assertTrue(LabelGate.holding())
        job.cancelAndJoin();assertTrue(LabelGate.remainingMs()<=LabelGate.GRACE_MS)
    }
    @Test fun `a cold start our call began keeps the gate no longer than its startup budget`()=runBlocking {
        notes(2);val inFlight=CompletableDeferred<Unit>()
        respond={_,_->inFlight.complete(Unit);neverAnswers()}
        val job=async(Dispatchers.Default) {runner().run(repo.entries())}
        withTimeout(20_000) {inFlight.await()};job.cancelAndJoin()
        assertTrue(LabelGate.remainingMs() in (LabelGate.GRACE_MS+1)..45_000L)
    }
    @Test fun `each run is bounded to 400 notes and says how many are waiting`()=runBlocking {
        (1..405).forEach {save(words(15,"b$it"),at=it.toLong())}
        respond={_,b->ok(b)}
        val first=async(Dispatchers.Default) {runner().run(repo.entries())}
        val r=withTimeout(120_000) {first.await()}
        assertEquals(400,r.done);assertEquals(5,r.more);assertEquals(400,rows().size)
        // The newest 400 were read; the oldest five wait.
        assertEquals(5,repo.entries().count {e->rows().none {it.noteId==e.id}})
    }
}
