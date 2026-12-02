package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Real engines against MockWebServer, through the executor: what each provider's answer becomes in the usage row. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class SpeechUsageEngineTest {
    private val pcm=ByteArray(32000) {if(it%2==0)0 else 8}          // one second
    private val prices=PriceTable.parse("""{"version":"2026-10-30","entries":[
        {"preset":"OpenAI","model":"whisper-1","unit":"audio_hour","amount_micros":360000,"min_billed_s":0},
        {"preset":"ElevenLabs","model":"scribe_v2","unit":"audio_hour","amount_micros":220000,"min_billed_s":0},
        {"preset":"Groq","model":"whisper-large-v3","unit":"audio_hour","amount_micros":111000,"min_billed_s":10}]}""")
    private class Sink:UsageSink {
        val rows=mutableListOf<UsageCall>()
        override fun record(call:UsageCall) {rows+=call}
        override fun recordPrivate(usage:PrivateUsage) {}
    }

    private fun openAi(body:String,preset:String,model:String,minBilled:Int=0):Pair<SpeechOutcome,UsageCall> = MockWebServer().use {server->
        server.enqueue(MockResponse().setBody(body));server.start()
        val engine=OpenAiTranscriptionEngine(ServerConfig(server.url("/v1").toString(),model,"auto",true,true,true),"k",minBilledSeconds=minBilled)
        return through(RouteStep(FlowStep("c",addedAt=1),"c",model,engine,usage=UsageIdentity("c","openai_compatible",RouteType.CLOUD,preset)))
    }
    private fun through(step:RouteStep):Pair<SpeechOutcome,UsageCall> {
        val sink=Sink();val route=StudioRoute(false,"m","p",steps=listOf(step),run=FlowRun())
        val out=runBlocking {FlowExecutor(sink,{prices}) {}.execute(route,route.steps,route.run!!,SpeechRequest(pcm,setOf("en"),emptyList()),1)}
        return out to sink.rows.single()
    }

    @Test fun `OpenRouter usage cost is a reported cost in micro dollars`() {
        val (out,row)=openAi("""{"text":"hi","usage":{"cost":0.000123,"seconds":4.5,"prompt_tokens":10,"completion_tokens":3}}""","OpenRouter","openai/whisper-large-v3")
        assertEquals("hi",(out as SpeechOutcome.Text).text)
        assertEquals("reported",row.costSource);assertEquals(123L,row.costMicros);assertNull(row.priceVersion)
        assertEquals(4500L,row.audioMs);assertEquals(10L,row.inputTokens);assertEquals(3L,row.outputTokens)
    }
    @Test fun `OpenAI duration usage gives seconds and an estimate from the price table`() {
        val (_,row)=openAi("""{"text":"hi","usage":{"type":"duration","seconds":36}}""","OpenAI","whisper-1")
        assertEquals(36_000L,row.audioMs);assertEquals("estimated",row.costSource);assertEquals(3600L,row.costMicros);assertEquals("2026-10-30",row.priceVersion)
    }
    @Test fun `OpenAI token usage is recorded as tokens and the audio estimate uses the local audio`() {
        val (_,row)=openAi("""{"text":"hi","usage":{"type":"tokens","input_tokens":120,"output_tokens":45,"total_tokens":165}}""","OpenAI","whisper-1")
        assertEquals(120L,row.inputTokens);assertEquals(45L,row.outputTokens);assertEquals(1000L,row.audioMs);assertEquals("estimated",row.costSource);assertEquals(100L,row.costMicros)
    }
    @Test fun `ElevenLabs audio_duration_secs gives the audio and an estimate`() {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("""{"text":"hi","language_code":"eng","audio_duration_secs":30.0}"""));server.start()
            val engine=ElevenLabsSpeechEngine(ServerConfig(server.url("/v1").toString(),"scribe_v2","auto",true,true),"k")
            val (_,row)=through(RouteStep(FlowStep("e",addedAt=1),"e","scribe_v2",engine,usage=UsageIdentity("e","elevenlabs",RouteType.CLOUD,"ElevenLabs")))
            assertEquals(30_000L,row.audioMs);assertEquals("estimated",row.costSource);assertEquals(1833L,row.costMicros)
        }
    }
    @Test fun `Groq sends no usage so the local audio is billed with the 10 second minimum`() {
        val (out,row)=openAi("""{"text":"hi"}""","Groq","whisper-large-v3",minBilled=speechMinBilledSeconds("Groq"))
        assertNull((out as SpeechOutcome.Text).reported)
        assertEquals(1000L,row.audioMs);assertEquals(10_000L,row.billedMs);assertEquals("estimated",row.costSource);assertEquals(308L,row.costMicros)
        assertEquals(10,speechMinBilledSeconds("Groq"));assertEquals(0,speechMinBilledSeconds("OpenAI"));assertEquals(0,speechMinBilledSeconds(null))
    }
    @Test fun `malformed usage never changes the transcription`() {
        listOf("""{"text":"hi","usage":"oops"}""","""{"text":"hi","usage":[1,2]}""","""{"text":"hi","usage":null}""",
            """{"text":"hi","usage":{"cost":"abc","seconds":-1,"input_tokens":{"a":1},"output_tokens":1e99}}""",
            """{"text":"hi","usage":{"cost":null,"seconds":"36"}}""").forEach {body->
            val (out,row)=openAi(body,"OpenAI","whisper-1")
            assertEquals(body,"hi",(out as SpeechOutcome.Text).text)
            assertNull(body,row.inputTokens);assertEquals(body,1000L,row.audioMs)       // falls back to the local audio
        }
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("""{"text":"hi","language_code":"eng","audio_duration_secs":"soon"}"""));server.start()
            val engine=ElevenLabsSpeechEngine(ServerConfig(server.url("/v1").toString(),"scribe_v2","auto",true,true),"k")
            val out=runBlocking {engine.transcribe(SpeechRequest(pcm,emptySet(),emptyList()),StepDeadline.SINGLE_STEP)}
            assertEquals("hi",(out as SpeechOutcome.Text).text);assertNull(out.reported)
        }
    }
    @Test fun `parseUsage reads only plain non negative numbers`() {
        assertNull(TranscriberClient.parseUsage(JSONObject("""{"text":"x"}""")))
        assertNull(TranscriberClient.parseUsage(JSONObject("""{"usage":{}}""")))
        val u=TranscriberClient.parseUsage(JSONObject("""{"usage":{"cost":0.5,"seconds":1.5,"input_tokens":2,"output_tokens":3}}"""))!!
        assertEquals(ReportedUsage(1500,500_000,null,2,3),u)
    }
}
