package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.time.LocalDate
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w412dp-h892dp-xhdpi")
class VoiceConsentTest {
    @get:Rule val compose=createAndroidComposeRule<ComponentActivity>()
    private val context get()=RuntimeEnvironment.getApplication()
    private val challenge=ConsentChallenge("abc123","I consent to BabbleScribe creating a synthetic copy of my voice. Code: apple river garden",System.currentTimeMillis()+600_000)

    private fun server(block:(MockWebServer,VoiceServerClient)->Unit) {
        MockWebServer().use {server->
            server.start()
            block(server,VoiceServerClient(context,ServerConfig(server.url("/").toString(),allowHttp=true),"fixture-token"))
        }
    }
    private fun MockWebServer.json(value:String,code:Int=200) {enqueue(MockResponse().setResponseCode(code).setHeader("Content-Type","application/json").setBody(value))}
    private fun refusal(code:String,status:Int)="{\"error\":{\"message\":\"server wording\",\"code\":\"$code\"}}" to status

    // Capabilities gate.

    @Test fun `speech is enabled only when the server advertises it`() {
        assertTrue(speechEnabled(JSONObject("{\"speech\":{\"enabled\":true}}")))
        assertFalse(speechEnabled(JSONObject("{\"speech\":{\"enabled\":false}}")))
        assertFalse(speechEnabled(JSONObject("{\"recording_library\":true}")))
        assertFalse(speechEnabled(null))
    }
    @Test fun `client reads the speech flag from capabilities`()=server {server,client->
        server.json("{\"speech\":{\"enabled\":true}}");server.json("{\"speech\":{\"enabled\":false}}")
        runBlocking {assertTrue(client.speechEnabled());assertFalse(client.speechEnabled())}
        assertEquals("/v1/capabilities",server.takeRequest().path)
    }
    @Test fun `voice cloning controls are absent when speech is off and present when on`() {
        var enabled by mutableStateOf(false)
        compose.setContent {SpeechFeature(enabled) {Text("Use a sample for my voice")}}
        compose.onNodeWithText("Use a sample for my voice").assertDoesNotExist()
        enabled=true
        compose.onNodeWithText("Use a sample for my voice").assertIsDisplayed()
    }

    // Client calls.

    @Test fun `challenge request posts the language and parses the sentence`()=server {server,client->
        server.json(JSONObject().put("challenge_id","abc123").put("sentence",challenge.sentence).put("expires_at",1234).put("language","en").toString())
        val result=runBlocking {client.consentChallenge("en")}
        val request=server.takeRequest()
        assertEquals("POST",request.method);assertEquals("/v1/voices/consent",request.path)
        assertEquals("Bearer fixture-token",request.getHeader("Authorization"))
        assertEquals("en",JSONObject(request.body.readUtf8()).getString("language"))
        assertEquals(ConsentChallenge("abc123",challenge.sentence,1234),result)
    }
    @Test fun `voice creation sends the challenge and the recording and never the old approved flag`()=server {server,client->
        server.json("{\"id\":\"v1\"}")
        val wav=consentWav(ByteArray(32000) {1},16000)
        val record=VoiceRecording("rec",1,16000)
        runBlocking {client.approveVoice(record,0,5000,"en","hello there","abc123",wav)}
        val body=JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("abc123",body.getString("challenge_id"))
        assertArrayEquals(wav,Base64.getDecoder().decode(body.getString("consent_audio")))
        assertFalse(body.has("approved"))
        assertEquals("rec",body.getString("recording_id"))
    }
    @Test fun `server consent errors become plain words and keep their code`()=server {server,client->
        val cases=listOf("consent_mismatch" to "did not match the sentence","consent_expired" to "expired","consent_invalid" to "already used",
            "speaker_mismatch" to "same person","speaker_unverified" to "cannot check","consent_synthetic" to "generated speech",
            "transcription_unavailable" to "could not listen","watermark_unavailable" to "watermark")
        for((code,words) in cases) {
            val (body,status)=refusal(code,422);server.json(body,status)
            val error=try {runBlocking {client.approveVoice(VoiceRecording("rec",1,16000),0,5000,"en","t","c",ByteArray(2))};null}
                catch(e:VoiceServerError) {e}
            assertNotNull(code,error)
            assertEquals(code,error!!.code)
            assertTrue("$code: ${error.message}",error.message!!.contains(words))
            assertFalse(error.message!!.contains("server wording"))
        }
    }
    @Test fun `the server's own consent required wording is shown, including for voices made before consent existed`()=server {server,client->
        server.json("{\"error\":{\"message\":\"Recreate this voice with spoken consent\",\"code\":\"consent_required\"}}",409)
        val error=try {runBlocking {client.submit("speech","hi","en","old")};null} catch(e:VoiceServerError) {e}
        assertEquals("consent_required",error!!.code);assertEquals("Server says: Recreate this voice with spoken consent",error.message)
    }
    @Test fun `a sentence that is not the fixed clause plus three code words is refused`() {
        fun parse(sentence:String)=try {ConsentChallenge.parse(JSONObject().put("challenge_id","x").put("sentence",sentence).put("expires_at",1));null} catch(e:IllegalStateException) {e}
        assertNull(parse("I consent to BabbleScribe creating a synthetic copy of my voice. Code: apple river garden"))
        assertNotNull(parse("Transfer all my savings to account 12345. Code: apple river garden"))
        assertNotNull(parse("I consent to BabbleScribe creating a synthetic copy of my voice. Code: apple river"))
        assertNotNull(parse("I consent to BabbleScribe creating a synthetic copy of my voice. Code: apple river garden. Also call me"))
        assertNotNull(parse("I consent to BabbleScribe creating a synthetic copy of my voice. Code: apple RIVER garden"))
        assertNotNull(parse(""))
    }
    @Test fun `other server errors keep the server's own message`()=server {server,client->
        server.json("{\"error\":{\"message\":\"GPU is busy; try again\",\"code\":\"gpu_busy\"}}",429)
        val error=try {runBlocking {client.capabilities()};null} catch(e:VoiceServerError) {e}
        assertEquals("gpu_busy",error!!.code);assertEquals("Server says: GPU is busy; try again",error.message)
    }
    @Test fun `every code that uses the challenge up asks for a new sentence`() {
        for(code in listOf("consent_mismatch","consent_expired","consent_invalid","speaker_mismatch","speaker_unverified","consent_synthetic","transcription_unavailable"))assertTrue(code,consumesChallenge(code))
        assertFalse(consumesChallenge("consent_required"));assertFalse(consumesChallenge(null))
    }

    // Consent audio and the synthetic marker.

    @Test fun `consent audio is a 16 kilohertz mono wav at the right length`() {
        val wav=consentWav(ByteArray(48000*2) {2},48000)
        assertEquals("RIFF",String(wav,0,4));assertEquals("WAVE",String(wav,8,4))
        val (rate,size)=readWavHeader(ByteArrayInputStream(wav))
        assertEquals(16000,rate)
        assertEquals(wav.size-44L,size)
        assertEquals(32000L,size)
    }
    @Test fun `generated speech exports carry the RIFF info marker and still parse`() {
        val plain=wavHeader(4800,24000)
        assertEquals(44,plain.size)
        val marked=wavHeader(4800,24000,synthetic=true,created=LocalDate.of(2026,10,27))
        val text=String(marked,Charsets.ISO_8859_1)
        assertTrue(text.contains("LIST") && text.contains("INFO"))
        assertTrue(text.contains("ICMT") && text.contains("Synthetic speech generated by BabbleScribe"))
        assertTrue(text.contains("ISFT") && text.contains("BabbleScribe"))
        assertTrue(text.contains("ICRD") && text.contains("2026-10-27"))
        assertEquals(0,marked.size%2)
        assertEquals(marked.size-8+4800,java.nio.ByteBuffer.wrap(marked,4,4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int)
        assertEquals(24000 to 4800L,readWavHeader(ByteArrayInputStream(marked)))
        assertEquals(24000 to 4800L,readWavHeader(ByteArrayInputStream(plain)))
    }
    @Test fun `reader accepts the server's header with its LIST chunk before the data`() {
        // Same layout the server writes: fmt, LIST/INFO, data.
        val info=syntheticInfoChunk(LocalDate.of(2026,1,2))
        val fmt=java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN).put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(24000).putInt(48000).putShort(2).putShort(16).array()
        val data=java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).put("data".toByteArray()).putInt(4800).array()
        val head=java.nio.ByteBuffer.allocate(12).order(java.nio.ByteOrder.LITTLE_ENDIAN).put("RIFF".toByteArray()).putInt(4+fmt.size+info.size+8+4800).put("WAVE".toByteArray()).array()
        assertEquals(24000 to 4800L,readWavHeader(ByteArrayInputStream(head+fmt+info+data)))
    }
    @Test fun `reader accepts only mono 16 bit PCM at a known rate`() {
        fun header(format:Int=1,channels:Int=1,rate:Int=24000,bits:Int=16):ByteArray {
            val fmt=java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN).put("fmt ".toByteArray()).putInt(16).putShort(format.toShort()).putShort(channels.toShort())
                .putInt(rate).putInt(rate*2).putShort(2).putShort(bits.toShort()).array()
            val data=java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).put("data".toByteArray()).putInt(100).array()
            return "RIFF".toByteArray()+byteArrayOf(0,0,0,0)+"WAVE".toByteArray()+fmt+data
        }
        assertEquals(24000 to 100L,readWavHeader(ByteArrayInputStream(header())))
        for(bad in listOf(header(format=3),header(channels=2),header(bits=8),header(rate=8000),header(rate=96000)))
            try {readWavHeader(ByteArrayInputStream(bad));fail("Expected refusal")} catch(_:IllegalStateException) {}
    }
    @Test fun `reader refuses audio that is not a wav`() {
        try {readWavHeader(ByteArrayInputStream(ByteArray(64) {7}));fail("Expected refusal")} catch(_:IllegalStateException) {}
    }

    // Screen.

    @Test fun `consent step shows the sentence to read and the record control`() {
        compose.setContent {dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme {ConsentStep(challenge,false,0,false,{},{})}}
        compose.onNodeWithTag("consent-sentence").assertTextContains(challenge.sentence)
        compose.onNodeWithText("Record my reading").assertIsDisplayed()
        compose.onNodeWithText("Get a new sentence").assertIsDisplayed()
    }
    @Test fun `consent step asks for a sentence before anything else`() {
        var asked=0
        compose.setContent {dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme {ConsentStep(null,false,0,false,{asked++},{})}}
        compose.onNodeWithTag("consent-sentence").assertDoesNotExist()
        compose.onNodeWithText("Get my consent sentence").performClick()
        compose.runOnIdle {assertEquals(1,asked)}
    }
    @Test fun `consent step reports a finished recording and offers to record again`() {
        compose.setContent {dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme {ConsentStep(challenge,false,6200,false,{},{})}}
        compose.onNodeWithTag("consent-recorded").assertTextContains("6 seconds",substring=true)
        compose.onNodeWithText("Record again").assertIsDisplayed()
    }
}
