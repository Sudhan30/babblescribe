package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class StudioTransportTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val audio=CapturedAudio(ByteArray(32000) {if(it%2==0)0 else 8})
    @Before fun reset() {app.appPrefs().edit().clear().commit()}
    @Test fun `in-app pipeline sends bounded WAV to the chosen server and preserves Tamil and detected language`()=runBlocking {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("""{"text":"Hello வணக்கம்","language":"ta"}"""));server.start()
            val config=ServerConfig(server.url("/v1").toString(),"whisper-large-v3","auto",true,true,true)
            val result=RoutedSpeech(app).transcribe(audio,StudioRoute(false,"whisper-large-v3","My GPU",config))
            assertEquals("Hello வணக்கம்",result.text);assertEquals("ta",result.language)
            assertNotNull(result.recognitionMs);assertTrue(result.recognitionMs!!>=0);assertNull(result.textProcessingMs)
            val request=server.takeRequest();assertEquals("/v1/audio/transcriptions",request.path)
            val body=request.body.readUtf8();assertTrue(body.contains("audio.wav"));assertTrue(body.contains("RIFF"));assertTrue(body.contains("whisper-large-v3"))
            assertNull(request.getHeader("Authorization"));assertNull(DictationOverlayService.instance)
        }
    }
    @Test fun `interrupted speech response fails promptly instead of leaving processing stuck`()=runBlocking {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("x".repeat(20000)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));server.start()
            val config=ServerConfig(server.url("/v1").toString(),"whisper-large-v3","auto",true,true,true)
            val outcome=runCatching {withTimeout(5000) {RoutedSpeech(app).transcribe(audio,StudioRoute(false,"whisper-large-v3","My GPU",config))}}
            assertTrue(outcome.isFailure);assertFalse(outcome.exceptionOrNull() is TimeoutCancellationException)
            assertTrue(outcome.exceptionOrNull()!!.message!!.contains("interrupted"))
        }
    }
    @Test fun `paired profile capture does not depend on accessibility`() {
        val profile=ProviderProfile("gpu-fixture","My GPU","speech","transcription","https://speech.example/v1","whisper-large-v3",allowNoKey=true)
        app.saveConnection(profile,"");app.activateSpeech(profile)
        assertNull(DictationOverlayService.instance)
        val route=StudioRoute.capture(app);assertFalse(route.local);assertEquals("My GPU",route.provider)
    }
    @Test fun `microphone lease excludes concurrent studio and overlay owners without unlocking another owner`() {
        assertTrue(RecordingLease.acquire("studio-test"))
        try {assertFalse(RecordingLease.acquire("overlay-test"));RecordingLease.release("other");assertFalse(RecordingLease.acquire("overlay-test"))}
        finally {RecordingLease.release("studio-test")}
        assertTrue(RecordingLease.acquire("overlay-test"));RecordingLease.release("overlay-test")
    }
}
