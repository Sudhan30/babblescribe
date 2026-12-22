package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A Gemini answer that stopped at its output limit is refused by the other callers of the shared parser too, never kept as a whole answer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CutOffAnswerCallersHttpTest {
    private val c get() = RuntimeEnvironment.getApplication()

    @Before fun setup() { c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit() }

    private fun gemini(text: String, finish: String) = MockResponse()
        .setBody("""{"candidates":[{"finishReason":"$finish","content":{"parts":[{"text":"$text"}]}}]}""")

    private fun profile(server: MockWebServer) = ProviderProfile("g", "Gemini fixture", "text", "gemini", server.url("/v1beta").toString(), "m", allowHttp = true, allowNoKey = true)

    @Test fun `a cut off title is no title`() {
        MockWebServer().use { server ->
            c.saveConnection(profile(server), ""); PolishFlows.choose(c, true, "g", "m")
            val route = CleanupRouting.capture(c)!!.copy(report = null)
            val note = "We paid the rent and then talked about the repairs the landlord still owes us for the kitchen. ".repeat(4)
            fun suggest() = runBlocking { TitleSuggester(c).suggest(route, note, "en") }
            server.enqueue(gemini("Rent and repairs", "STOP"))
            assertEquals("Rent and repairs", suggest())
            server.enqueue(gemini("Rent and", "MAX_TOKENS"))
            assertNull(suggest())
        }
    }

    @Test fun `a cut off rewrite is refused`() {
        MockWebServer().use { server ->
            val p = profile(server); c.saveConnection(p, ""); c.activateText(p, false)
            fun rewrite() = runBlocking { TranscriptRewrite.rewrite(c, "hello ravi can we meet", "formal", false, privateTake = false) }
            server.enqueue(gemini("Hello Ravi, can we meet?", "STOP"))
            assertEquals("Hello Ravi, can we meet?", rewrite())
            server.enqueue(gemini("Hello Ravi, can we", "MAX_TOKENS"))
            assertThrows(IllegalStateException::class.java) { rewrite() }
        }
    }

    @Test fun `a cut off voice command answer is refused`() {
        MockWebServer().use { server ->
            fun run(): CommandProcessor.Result {
                val latch = CountDownLatch(1)
                var result: CommandProcessor.Result? = null
                CommandProcessor.process("milk and eggs", "make this a list", "", profile(server).cleanupConfig(), null, false) { result = it; latch.countDown() }
                check(latch.await(10, TimeUnit.SECONDS))
                return result!!
            }
            server.enqueue(gemini("milk, eggs", "STOP"))
            assertEquals("milk, eggs", run().text)
            server.enqueue(gemini("milk", "MAX_TOKENS"))
            assertNull(run().text)
        }
    }
}
