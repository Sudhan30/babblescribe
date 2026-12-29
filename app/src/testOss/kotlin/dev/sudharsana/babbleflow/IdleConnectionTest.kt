package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** A server that closes a quiet connection early must not make the next request fail: a request that is sent once cannot be sent again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IdleConnectionTest {
    private val listener = ServerSocket(0)
    private val requests = AtomicInteger()

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = try { listener.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) { runCatching { serve(socket) } }
            }
        }
    }

    @After fun stop() = listener.close()

    /** Answers requests on [socket] and closes it after [IDLE_MS] without one, as many servers do. */
    private fun serve(socket: Socket) = socket.use {
        it.soTimeout = IDLE_MS
        val input = it.getInputStream().buffered()
        while (true) {
            var length = 0
            var line = StringBuilder()
            var lines = 0
            while (true) {
                val b = input.read()
                if (b < 0) return
                if (b == '\n'.code) {
                    val header = line.toString().trim()
                    if (header.isEmpty() && lines > 0) break
                    if (header.startsWith("content-length:", true)) length = header.substringAfter(':').trim().toInt()
                    lines++
                    line = StringBuilder()
                } else line.append(b.toChar())
            }
            repeat(length) { if (input.read() < 0) return }
            requests.incrementAndGet()
            val body = """{"text":"ok"}"""
            it.getOutputStream().apply {
                write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
                flush()
            }
        }
    }

    private val url get() = "http://127.0.0.1:${listener.localPort}/"

    private fun post(client: OkHttpClient) =
        client.newCall(Request.Builder().url(url).post("words".toRequestBody()).build()).execute().use { assertEquals(200, it.code) }

    @Test fun `a failed server job is told apart from other failures`() {
        okhttp3.mockwebserver.MockWebServer().use { server ->
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("""{"status":"failed","error":"private words"}"""))
            server.start()
            val client = VoiceServerClient(RuntimeEnvironment.getApplication(), ServerConfig(server.url("/").toString(), allowHttp = true), "fixture-token")
            val e = assertThrows(JobNotDone::class.java) { runBlocking { client.waitForJob("job") } }
            assertFalse(e.timedOut)
        }
    }

    @Test fun `a request after the server closed a quiet connection still arrives`() {
        val c = RuntimeEnvironment.getApplication()
        c.appPrefs().edit().clear().commit()
        TextCall.resetForTest()
        val paired = VoiceServerClient(c, ServerConfig(url, allowHttp = true), "fixture-token")
        fun askPaired() = runCatching { runBlocking { paired.rewrite("words", "clean", "note", "", false) } }
        val clients = listOf(
            "text" to TextCall.client(10), "own network" to TextCall.client(10, ownNetworkOnly = true), "speech" to SpeechHttp.SHARED_CLIENT,
        )
        clients.forEach { post(it.second) }
        askPaired()
        var expected = requests.get()
        Thread.sleep(IDLE_MS * 2L)
        for ((name, client) in clients) {
            val result = runCatching { post(client) }
            assertTrue("$name: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(name, ++expected, requests.get())
        }
        askPaired()
        assertEquals("paired server", ++expected, requests.get())
    }

    private companion object {
        const val IDLE_MS = 2_500
    }
}
