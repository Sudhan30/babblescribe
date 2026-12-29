package dev.sudharsana.babbleflow

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A generated speech download that is cancelled or ends short leaves nothing behind. In the oss tests because the fake server is plain HTTP. */
@RunWith(RobolectricTestRunner::class)
class SpeechDownloadCancelTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val server = MockWebServer()
    private val asked = CountDownLatch(1)
    @Volatile private var audio: () -> MockResponse = { MockResponse() }

    @Before fun start() {
        PairedForgets.resetForTest()
        FakeAndroidKeyStore.install()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path!!.endsWith("/audio")) { asked.countDown(); audio() } else MockResponse().setBody("{\"status\":\"complete\"}")
        }
        server.start()
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        Connections.pairServer(c, "GPU", server.url("/").toString(), "token", true, "m", "auto", false)
    }

    @After fun stop() {
        server.shutdown(); File(c.noBackupFilesDir, "generated-speech").deleteRecursively(); FakeAndroidKeyStore.remove(); PairedForgets.resetForTest()
    }

    private fun generated() = VoiceRecordingStore(File(c.noBackupFilesDir, "generated-speech"), AesHistoryCipher.android())
    private fun wav(bytes: Int): okio.Buffer = okio.Buffer().writeUtf8("RIFF").writeIntLe(36 + bytes).writeUtf8("WAVEfmt ").writeIntLe(16)
        .writeShortLe(1).writeShortLe(1).writeIntLe(16000).writeIntLe(32000).writeShortLe(2).writeShortLe(16)
        .writeUtf8("data").writeIntLe(bytes).write(ByteArray(bytes) { 1 })

    @Test fun `a download cancelled before the audio arrives touches no record`() = runBlocking {
        generated().run { create("j1", 16000); append("j1", ByteArray(320)) }
        audio = { MockResponse().setBody(wav(3200)).setBodyDelay(2, TimeUnit.SECONDS) }
        val download = launch(Dispatchers.IO) { VoiceServerClient(c).downloadSpeech("j1") }
        assertTrue(asked.await(20, TimeUnit.SECONDS))
        download.cancelAndJoin()
        assertEquals("what was there is as it was", 160L, generated().get("j1").frames)
    }

    @Test fun `a download cancelled while the audio arrives leaves no record`() = runBlocking {
        audio = { MockResponse().setBody(wav(640_000)).throttleBody(170_000, 1, TimeUnit.SECONDS) }
        val download = launch(Dispatchers.IO) { VoiceServerClient(c).downloadSpeech("j1") }
        while (generated().ids().isEmpty()) { check(download.isActive); delay(20) }
        download.cancelAndJoin()
        assertEquals(emptyList<String>(), generated().ids())
    }

    @Test fun `a download that ends short leaves no record`() = runBlocking {
        audio = { MockResponse().setBody(wav(3200).let { whole -> okio.Buffer().apply { write(whole, whole.size - 1600) } }) }
        assertThrows(IllegalStateException::class.java) { runBlocking { VoiceServerClient(c).downloadSpeech("j1") } }
        assertEquals(emptyList<String>(), generated().ids())
    }
}
