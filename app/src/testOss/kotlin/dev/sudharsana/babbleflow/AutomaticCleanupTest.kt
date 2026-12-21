package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.KeyGenerator

/** Deterministic protocol fixtures. Real English/Tamil model quality has a separate deployment gate. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class AutomaticCleanupTest {
    private val c get()=RuntimeEnvironment.getApplication()
    @Before fun setup() {c.appPrefs().edit().clear().commit()}
    private fun route(server:MockWebServer,protocol:String="chat"):DictationCleanupRoute {
        val p=ProviderProfile("cleanup","Polishing fixture","text",protocol,server.url("/v1").toString(),"fixture-model",allowHttp=true,allowNoKey=true)
        c.saveConnection(p,"")
        PolishFlows.choose(c,true,p.id,p.model)
        return CleanupRouting.capture(c)!!
    }
    /** A paired server at [url] with cleanup routed through it. */
    private fun pair(url:String) {
        c.saveConnection(ProviderProfile(PAIRED_SERVER_ID,"Paired","speech","transcription",url,"whisper-large-v3",allowHttp=true,allowNoKey=true),"")
        PolishFlows.choose(c,true,PAIRED_SERVER_ID,"")
    }
    private fun store():VoiceRecordingStore {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        return VoiceRecordingStore(File(c.cacheDir,"cleanup-${UUID.randomUUID()}"),AesHistoryCipher {key})
    }
    @Test fun faithfulContractAndMeaningfulQuotedFillers() {
        assertEquals("I would like a meeting at seven.",FaithfulCleanup.validate("um I would like a meeting at seven","I would like a meeting at seven."))
        assertEquals("",FaithfulCleanup.validate("um uh ah","EMPTY"))
        assertEquals("7",FaithfulCleanup.validate("seven","7"));assertEquals("Meet at 7:30.",FaithfulCleanup.validate("meet at seven thirty","Meet at 7:30."))
        // A bare opening "no," answers something, so dropping it is refused (the paired server's rule); "no wait" and "no no" openers still pass.
        assertThrows(IllegalArgumentException::class.java) {FaithfulCleanup.validate("no, I want it","I want it.")}
        assertEquals("Tuesday.",FaithfulCleanup.validate("no, I mean Tuesday","Tuesday."))
        for((raw,output)in listOf("\"um\"" to "EMPTY","um 7" to "EMPTY","வணக்கம்" to "Hello.","do not send it" to "Do send it.","meeting at three" to "Meeting at three AM.","seven" to "8","twenty four" to "25"))
            assertThrows(IllegalArgumentException::class.java) {FaithfulCleanup.validate(raw,output)}
    }
    @Test fun spokenCorrectionNoIsNotALostNegation() {
        for((raw,output)in listOf(
            "Hey, can we schedule a meeting in 20 minutes? No, no. 10 minutes." to "Hey, can we schedule a meeting in 10 minutes?",
            "hey can we schedule a meeting in 20 minutes no no 10 minutes" to "Hey, can we schedule a meeting in 10 minutes?",
            "let's meet in twenty minutes no ten minutes" to "Let's meet in 10 minutes.",
            "the meeting is with Sarah, no no, with Priya" to "The meeting is with Priya.",
            "It should arrive on Wednesday, no, Thursday. Please tell the customer." to "It should arrive on Thursday. Please tell the customer.",
            "Call me in 5 minutes, no wait, 15 minutes, because I am driving." to "Call me in 15 minutes, because I am driving.",
            "buy three, make that four apples" to "Buy four apples.","do not send it, sorry, send it" to "Send it."))
            assertEquals(raw,output,FaithfulCleanup.validate(raw,output))
    }
    @Test fun realNegationIsStillProtected() {
        for((raw,output)in listOf("there is no problem" to "There is a problem.","No, I don't want that" to "I want that.","I can't come" to "I can come.",
            "no meeting today" to "Meeting today.","there are 5 people and no one came" to "There are 5 people and one came.","don't wait for me" to "Wait for me.",
            "I actually don't like it" to "I actually like it.","I said no." to "I said.","Sorry, I can't make it" to "Sorry, I can make it."))
            assertThrows(raw,IllegalArgumentException::class.java) {FaithfulCleanup.validate(raw,output)}
    }
    private val ownerCorrections=listOf(
        "Can we have a meeting scheduled at nine AM? No, no, no, at ten AM." to "Can we have a meeting scheduled at ten AM?",
        "Can we have a meeting scheduled at nine AM? No, no, no. Not at nine AM, 10 AM." to "Can you schedule a meeting at 10 AM?",
        "Can we have a meeting scheduled at 9:00 AM? No, no, no, at 10:00 AM." to "Can you schedule a meeting at 10:00 AM?")
    /** The owner's decision, 2026-12-02: a cloud model is trusted on spoken corrections, so the negation check is skipped for its replies. Everything else still runs. */
    @Test fun cloudRepliesSkipOnlyTheNegationCheck() {
        for((raw,output)in ownerCorrections)assertEquals(raw,output,FaithfulCleanup.validate(raw,output,checkNegation=false))
        // Owner decision 2026-12-02: cloud models are trusted on negation, so even a dropped "no" passes for a cloud reply.
        assertEquals("There is a problem.",FaithfulCleanup.validate("There is no problem.","There is a problem.",checkNegation=false))
        // Every other check stays on for a cloud reply.
        assertThrows(IllegalArgumentException::class.java) {FaithfulCleanup.validate("meet at ten","Meet at 10:45.",checkNegation=false)}
        assertThrows(IllegalArgumentException::class.java) {FaithfulCleanup.validate("meet at ten","Sure! Here is a long reply about something else entirely, with many extra words.",checkNegation=false)}
        assertThrows(IllegalArgumentException::class.java) {FaithfulCleanup.validate("meeting at three","Meeting at three AM.",checkNegation=false)}
        assertThrows(IllegalArgumentException::class.java) {FaithfulCleanup.validate("வணக்கம்","Hello.",checkNegation=false)}
    }
    /** Pins today's behaviour for the phone model step, the paired server and a connection on the user's own network. */
    @Test fun negationCheckStaysOnByDefaultAndTheOwnerCasesStillFailThere() {
        for((raw,output)in ownerCorrections)assertThrows(raw,IllegalArgumentException::class.java) {FaithfulCleanup.validate(raw,output)}
        assertThrows(IllegalArgumentException::class.java) {FaithfulCleanup.validate("There is no problem.","There is a problem.")}
    }
    @Test fun onlyACloudConnectionSkipsTheNegationCheck() {
        val cloud=ProviderProfile("gemini-text","Google Gemini","text","gemini","https://generativelanguage.googleapis.com/v1beta","gemini-3.5-flash-lite")
        assertTrue(DictationCleanupRoute(profile=cloud).skipsNegationCheck())
        assertFalse(DictationCleanupRoute(profile=cloud.copy(id="home",protocol="chat",baseUrl="http://192.168.1.5:11434/v1",allowHttp=true)).skipsNegationCheck())
        assertFalse(DictationCleanupRoute(profile=cloud.copy(id=PAIRED_SERVER_ID)).skipsNegationCheck())
        assertFalse(DictationCleanupRoute(paired=ServerConfig("http://192.168.1.5:8000",allowHttp=true)).skipsNegationCheck())
        assertFalse(DictationCleanupRoute(profile=cloud,paired=ServerConfig("http://192.168.1.5:8000",allowHttp=true)).skipsNegationCheck())
        assertFalse(DictationCleanupRoute(onPhone=true).skipsNegationCheck())
        assertFalse(DictationCleanupRoute(phoneModel=true,phoneModelId="x").skipsNegationCheck())
        assertFalse(DictationCleanupRoute().skipsNegationCheck())
    }
    @Test fun aConnectionOnTheOwnNetworkStillRefusesAnOwnerCorrection()=runBlocking<Unit> {
        MockWebServer().use {server->
            val route=route(server);assertFalse(route.skipsNegationCheck())
            val (raw,output)=ownerCorrections[0]
            server.enqueue(MockResponse().setBody("""{"choices":[{"finish_reason":"stop","message":{"content":"$output"}}]}"""))
            val result=AndroidDictationCleaner(c).clean(CleanupDocument({sequenceOf(raw)}),route,"en",emptyList()) {}
            assertEquals("raw_fallback",result.outcome);assertEquals(raw,result.text)
        }
    }
    @Test fun longTamilAndTechnicalInputSectionsAreBoundedAndLosslessWithReadOnlyContext() {
        val parts=listOf("தமிழ் English code: x.y(foo) ".repeat(700),"tail 🤖 end")
        val sections=FaithfulCleanup.sections(parts.asSequence()).toList()
        assertEquals(parts.joinToString("\n"),sections.joinToString("") {it.target})
        assertTrue(sections.size>2)
        sections.forEach {assertTrue(it.target.length<=FaithfulCleanup.SECTION_CHARS);assertFalse(it.target.last().isHighSurrogate())}
        assertTrue(sections.first().before.isEmpty());assertTrue(sections.last().after.isEmpty())
        assertTrue(sections[1].before.isNotBlank());assertTrue(sections[0].after.isNotBlank())
    }
    @Test fun eachTextProtocolReceivesFaithfulJsonAndNotWritingInstructions()=runBlocking<Unit> {
        for(protocol in listOf("chat","anthropic","responses"))MockWebServer().use {server->
            val route=route(server,protocol)
            val json=when(protocol) {
                "anthropic"->"""{"content":[{"type":"text","text":"வணக்கம். Meeting at seven."}],"stop_reason":"end_turn"}"""
                "responses"->"""{"status":"completed","output":[{"content":[{"type":"output_text","text":"வணக்கம். Meeting at seven."}]}]}"""
                else->"""{"choices":[{"finish_reason":"stop","message":{"content":"வணக்கம். Meeting at seven."}}]}"""
            }
            server.enqueue(MockResponse().setBody(json))
            val result=AndroidDictationCleaner(c).clean(CleanupDocument({sequenceOf("வணக்கம் meeting at seven")}),route,"ta",listOf("BabbleScribe")) {}
            assertEquals("cleaned",result.outcome);assertEquals("வணக்கம். Meeting at seven.",result.text)
            val request=server.takeRequest(1,TimeUnit.SECONDS)!!;val body=request.body.readUtf8()
            assertTrue(body.contains("before_context"));assertTrue(body.contains("faithful cleanup"));assertTrue(body.contains("BabbleScribe"))
            assertTrue(request.path!!.endsWith(when(protocol) {"anthropic"->"/messages";"responses"->"/responses";else->"/chat/completions"}))
        }
    }
    @Test fun partialFailureKeepsOnlyThatSectionRawAndRetryRequestsOnlyTheFailedOne()=runBlocking<Unit> {
        MockWebServer().use {server->
            val route=route(server);val store=store();store.create("take",16000)
            val raw="um hello வணக்கம் meeting at seven ".repeat(1500)
            store.text("take",0,StudioText(raw))
            val doc=CleanupDocument({sequenceOf(store.text("take",0).original)},store,"take")
            val sections=largeParts(doc.parts()).also {assertTrue(it.size>2)}
            fun success(s:String)=MockResponse().setBody(JSONObject().put("choices",org.json.JSONArray().put(JSONObject().put("finish_reason","stop").put("message",JSONObject().put("content",s.trim())))).toString())
            server.enqueue(success(sections.first().first));server.enqueue(MockResponse().setResponseCode(503))
            for(s in sections.drop(2))server.enqueue(success(s.first))
            val first=AndroidDictationCleaner(c).clean(doc,route,"ta",emptyList()) {}
            val n=sections.size;val total=FaithfulCleanup.sections(doc.parts()).count();val lost=sections[1].second
            assertEquals("partial",first.outcome);assertEquals(total-lost,first.cleanedSections);assertEquals(total,first.totalSections)
            assertEquals("${total-lost} of $total polished · $lost kept as spoken",first.warning)
            assertTrue(first.text.replace(Regex("\\s"),"").contains(sections[1].first.replace(Regex("\\s"),"")))
            assertEquals("partial",store.get("take").cleanupOutcome);assertEquals(raw,store.text("take",0).original)
            assertEquals(first.text,doc.preview())
            val exported=ByteArrayOutputStream();store.exportText("take",exported);assertEquals(first.text,exported.toString("UTF-8"))
            server.enqueue(success(sections[1].first))
            val retry=AndroidDictationCleaner(c).clean(doc,route,"ta",emptyList()) {}
            assertEquals("cleaned",retry.outcome);assertEquals(n+1,server.requestCount)
            assertEquals(TranscriptWords.count(raw),store.get("take").originalWords)
            val file=File(store.root,"take/clean-${store.get("take").cleanupRevision}-0")
            assertFalse(file.readText(Charsets.ISO_8859_1).contains("hello"))
            store.root.deleteRecursively()
        }
    }
    /** The large parts a connection is sent for [raw]: each part's text and how many sections it covers. */
    private fun largeParts(raw:Sequence<String>):List<Pair<String,Int>> {
        val out=mutableListOf<Pair<String,Int>>();var tokens=0
        for(s in FaithfulCleanup.sections(raw)) {
            val cost=CloudPolishPlan.estimateTokens(s.target)
            if(out.isEmpty() || tokens+cost>CloudPolishPlan.PART_TOKENS) {out+=s.target to 1;tokens=cost}
            else {out[out.lastIndex]=out.last().first+s.target to out.last().second+1;tokens+=cost}
        }
        return out
    }
    @Test fun noSuccessfulSectionIsRawFallbackWithASpecificNotice()=runBlocking<Unit> {
        MockWebServer().use {server->
            val route=route(server);server.enqueue(MockResponse().setResponseCode(503))
            val r=AndroidDictationCleaner(c).clean(CleanupDocument({sequenceOf("hello there")}),route,"en",emptyList()) {}
            assertEquals("raw_fallback",r.outcome);assertEquals("hello there",r.text)
            // A connection step (not the paired server) that answers with a server error no longer reads as trouble with My GPU server.
            assertEquals("Polishing service unavailable · original words kept",r.warning)
        }
    }
    @Test fun budgetDerivesCallTimeoutsAndFallsBackForOlderServers() {
        val d=CleanupBudget.parse(null);assertEquals(45.0,d.startupS,0.0);assertEquals(8.0,d.baseS,0.0)
        assertEquals(22L,d.callSeconds(1500,false)) // 8+9+5
        assertEquals(67L,d.callSeconds(1500,true))
        assertEquals(35L,d.callSeconds(10_000,false)) // capped at 30 + 5
        val p=CleanupBudget.parse(JSONObject("""{"startup_seconds":20,"generation_seconds_max":12,"short_deadline_ms":10000}"""))
        assertEquals(17L,p.callSeconds(4000,false));assertEquals(37L,p.callSeconds(4000,true))
    }
    @Test fun pairedCapabilityNetworkErrorIsNotCachedButDefinitiveAnswersAre()=runBlocking<Unit> {
        MockWebServer().use {server->
            pair(server.url("/v1").toString())
            val route=CleanupRouting.capture(c)!!;val cleaner=AndroidDictationCleaner(c)
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
            assertEquals("raw_fallback",cleaner.clean(CleanupDocument({sequenceOf("hello")}),route,"en",emptyList()) {}.outcome)
            server.enqueue(MockResponse().setBody("""{"cleanup":{"enabled":false}}"""))
            val off=cleaner.clean(CleanupDocument({sequenceOf("hello")}),route,"en",emptyList()) {}
            assertEquals("Polishing isn't set up on your BabbleScribe server · original words kept",off.warning)
            val before=server.requestCount
            assertEquals("raw_fallback",cleaner.clean(CleanupDocument({sequenceOf("hello")}),route,"en",emptyList()) {}.outcome)
            assertEquals(before,server.requestCount)
        }
    }
    @Test fun pairedServerChecksCapabilityAndUnsupportedServerIsCachedWithoutRepeatedRequests()=runBlocking<Unit> {
        MockWebServer().use {server->
            pair(server.url("/v1").toString())
            val route=CleanupRouting.capture(c)!!
            server.enqueue(MockResponse().setBody("""{"cleanup":{"enabled":false}}"""))
            repeat(2) {assertEquals("raw_fallback",AndroidDictationCleaner(c).clean(CleanupDocument({sequenceOf("hello")}),route,"en",emptyList()) {}.outcome)}
            assertEquals(1,server.requestCount);assertEquals("/v1/capabilities",server.takeRequest().path)
        }
    }
    @Test fun redirectAndChangedSettingsCannotPublishModelText()=runBlocking<Unit> {
        MockWebServer().use {server->MockWebServer().use {destination->
            destination.start();val route=route(server)
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location",destination.url("/capture")))
            val doc=CleanupDocument({sequenceOf("hello")})
            assertEquals("raw_fallback",AndroidDictationCleaner(c).clean(doc,route,"en",emptyList()) {}.outcome)
            assertEquals(0,destination.requestCount)
            PolishFlows.save(c,PolishFlows.load(c).copy(enabled=false))
            assertEquals("raw_fallback",AndroidDictationCleaner(c).clean(doc,route,"en",emptyList()) {}.outcome)
            assertEquals(1,server.requestCount)
        }}
    }
    @Test fun cancellationStopsTransportWithoutReturningOrPersistingLateCleanup()=runBlocking<Unit> {
        MockWebServer().use {server->
            val route=route(server);server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            var returned=false
            val job=launch(Dispatchers.Default) {AndroidDictationCleaner(c).clean(CleanupDocument({sequenceOf("hello")}),route,"en",emptyList()) {};returned=true}
            withContext(Dispatchers.IO) {assertNotNull(server.takeRequest(3,TimeUnit.SECONDS))}
            job.cancelAndJoin();assertFalse(returned)
        }
    }
    @Test fun cleanupRouteAndWritingRouteSwitchIndependently() {
        MockWebServer().use {server->
            val cleanup=route(server)
            val writer=cleanup.profile!!.copy(id="writer",name="Writing")
            c.saveConnection(writer,"");c.selectWriting(writer)
            assertEquals(cleanup,CleanupRouting.capture(c))
            c.removeConnection(writer);assertEquals(cleanup,CleanupRouting.capture(c))
            c.removeConnection(cleanup.profile!!);assertNull(CleanupRouting.capture(c))
        }
    }
    @Test fun pairedEnabledCleanupUsesStatelessEndpointAndAcceptsFillerOnlyEmpty()=runBlocking<Unit> {
        MockWebServer().use {server->
            pair(server.url("/v1").toString())
            val route=CleanupRouting.capture(c)!!
            server.enqueue(MockResponse().setBody("""{"cleanup":{"enabled":true}}"""))
            server.enqueue(MockResponse().setBody("""{"text":"","outcome":"empty"}"""))
            val result=AndroidDictationCleaner(c).clean(CleanupDocument({sequenceOf("um ah")}),route,"en",emptyList()) {}
            assertEquals("empty",result.outcome);assertEquals("",result.text)
            assertEquals("/v1/capabilities",server.takeRequest().path)
            val request=server.takeRequest();assertEquals("/v1/text/cleanup",request.path)
            val data=JSONObject(request.body.readUtf8());assertEquals("um ah",data.getString("text"));assertEquals("en",data.getString("language"))
        }
    }
    @Test fun shortDeadlineFallsBackAndCancelsTheNetworkCall()=runBlocking<Unit> {
        MockWebServer().use {server->
            val route=route(server);server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            // Which deadline the call got is read from the client it was built with, not guessed from how long the run took: a wall clock window
            // above 10 s also fails on a runner that stalls, and proves nothing more than the client's own limit does.
            val limits=CopyOnWriteArrayList<Int>();TextCall.built={limits+=it.callTimeoutMillis}
            val started=System.nanoTime()
            val result=try {AndroidDictationCleaner(c).clean(CleanupDocument({sequenceOf("original thought")}),route,"en",emptyList()) {}} finally {TextCall.built=null}
            val elapsed=(System.nanoTime()-started)/1_000_000
            assertEquals("raw_fallback",result.outcome);assertEquals("original thought",result.text)
            assertEquals("the short section got the short deadline, not the long one",listOf(10_000),limits.toList())
            // Both timers read a monotonic clock, so the call cannot give up early; a stalled runner can only make this later.
            assertTrue("it waited out the deadline, elapsed $elapsed ms",elapsed>=9_000)
        }
    }
    @Test fun cleanedVoiceArchiveRestoresBothVersionsUnderADifferentDeviceKey() {
        val source=store();val target=store();source.create("take",16000)
        source.append("take",ByteArray(32000) {if(it%2==0)0 else 8})
        source.text("take",0,StudioText("um hello வணக்கம்"))
        val revision="a".repeat(64);source.clean("take",revision,0,"Hello. வணக்கம்.")
        source.update(source.get("take").copy(status="complete",cleanupRevision=revision,cleanupParts=1,cleanupOutcome="cleaned",cleanupModel="fixture"))
        val key=BackupRecoveryKey.generate();val archive=ByteArrayOutputStream()
        VoiceArchive.export(source,archive,key)
        assertEquals(1,VoiceArchive.restore(target,java.io.ByteArrayInputStream(archive.toByteArray()),key))
        assertEquals("um hello வணக்கம்",target.text("take",0).original)
        val final=ByteArrayOutputStream();target.exportText("take",final)
        assertEquals("Hello. வணக்கம்.",final.toString("UTF-8"));assertEquals(3,target.get("take").originalWords)
        source.root.deleteRecursively();target.root.deleteRecursively()
    }

    @Test fun pairedCleanupDestinationSurvivesSwitchingTheSpeechProvider() {
        val paired=ProviderProfile("configured-server","Private GPU","speech","transcription","https://gpu.example/v1","whisper-large-v3",allowNoKey=true)
        c.saveConnection(paired,"");c.activateSpeech(paired)
        PolishFlows.choose(c,true,PAIRED_SERVER_ID,"")
        val route=CleanupRouting.capture(c)!!
        val cloud=paired.copy(id="cloud",name="Cloud speech",baseUrl="https://cloud.example/v1")
        c.saveConnection(cloud,"");c.activateSpeech(cloud)
        assertEquals(route,CleanupRouting.capture(c));assertEquals("https://gpu.example/v1",CleanupRouting.capture(c)!!.paired!!.baseUrl)
        c.removeConnection(paired)
        assertNull(CleanupRouting.capture(c)) // its only step went with the connection, so cleanup is off, never redirected
        assertTrue(PolishFlows.load(c).steps.isEmpty())
    }

    @Test fun everyPolishingStyleRejectsChangedNegationAndKeepsTheRawWords() = runBlocking<Unit> {
        for (style in listOf(PolishStyles.LIGHT, PolishStyles.POLISHED, PolishStyles.CUSTOM)) {
            for ((raw, answer) in listOf("Do not take it" to "Take it", "Take it" to "Do not take it")) {
                MockWebServer().use { server ->
                    if (style == PolishStyles.CUSTOM) PolishStyles.saveCustom(c, "Keep the words in one short paragraph")
                    PolishStyles.save(c, style)
                    val r = route(server)
                    assertEquals(style, r.style.id)
                    repeat(3) { server.enqueue(MockResponse().setBody(JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject().put("content", answer)))).toString())) }
                    val result = AndroidDictationCleaner(c).clean(CleanupDocument({ sequenceOf(raw) }), r, "en", emptyList()) {}
                    assertEquals(raw, result.text)
                    assertTrue("The fixture must reach the connection", server.requestCount > 0)
                }
            }
        }
    }
}
