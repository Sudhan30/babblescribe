package dev.sudharsana.babbleflow

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Every request names the app in one way: the shared [USER_AGENT], with no app version (an exact version tells a provider which build a person runs).
 * This scans the sources, so a new request cannot bring its own text, and an old version string cannot come back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserAgentTest {
    // The gate reads the switch live, so a test must not inherit "on" from another test in the same process.
    @Before fun switchOff() {
        PhoneOnly.install(RuntimeEnvironment.getApplication())
        RuntimeEnvironment.getApplication().appPrefs().edit().putBoolean(PhoneOnly.KEY, false).commit()
    }

    private val roots = listOf("src", "app/src").map(::File).first { it.isDirectory }
        .let { src ->
            // Every source set that can ship, so a new one (debug, spike, a flavor) is covered without editing this test. Test sets are skipped.
            src.listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith("test") && !it.name.startsWith("androidTest") }
                .flatMap { setOf(File(it, "kotlin"), File(it, "java")) }.filter { it.isDirectory }
        }

    private val sharedHeader = Regex("""(?:header|addHeader)\("User-Agent",\s*USER_AGENT\)""")

    /** Lines that set a User-Agent in any way but the shared constant, or that spell an app version. */
    internal fun offenders(file: String, source: String): List<String> = source.lines().withIndex().flatMap { (index, line) ->
        val code = line.trimStart()
        val comment = code.startsWith("*") || code.startsWith("//") || code.startsWith("/*")
        buildList {
            if (!comment && line.contains("User-Agent", ignoreCase = true) && !sharedHeader.containsMatchIn(line)) add("$file:${index + 1} sets User-Agent to something else: ${line.trim()}")
            if (Regex("""BabbleScribe/\d""").containsMatchIn(line)) add("$file:${index + 1} has an app version in a User-Agent text: ${line.trim()}")
            if (!comment && file != "HttpIdentity.kt" && line.contains("\"BabbleScribe Android\"")) add("$file:${index + 1} repeats the User-Agent text instead of using USER_AGENT")
        }
    }

    @Test fun `the shared User-Agent names the app and the platform and no version`() = assertEquals("BabbleScribe Android", USER_AGENT)

    @Test fun `no source sets another User-Agent or spells an app version`() {
        val files = roots.flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        assertEquals("the sources are found", true, files.size > 100)
        assertEquals("a flavor source set is scanned too", true, roots.any { it.parentFile?.name == "oss" })
        val found = files.flatMap { offenders(it.name, it.readText()) }
        assertEquals("Use USER_AGENT from HttpIdentity.kt:\n" + found.joinToString("\n"), emptyList<String>(), found)
    }

    @Test fun `the scan itself catches a stale version, another literal and a copied text`() {
        assertEquals(1, offenders("A.kt", """.header("User-Agent", "BabbleScribe/0.1.1 Android")""").count { it.contains("sets User-Agent") })
        assertEquals(1, offenders("A.kt", """.header("User-Agent", "BabbleScribe/0.1.1 Android")""").count { it.contains("app version") })
        assertEquals(1, offenders("A.kt", """.header("User-Agent", "curl/8")""").size)
        assertEquals(1, offenders("A.kt", """.header("User-Agent", "BabbleScribe Android")""").count { it.contains("repeats") })
        assertEquals(emptyList<String>(), offenders("A.kt", """.header("User-Agent", USER_AGENT)"""))
        assertEquals(emptyList<String>(), offenders("A.kt", """val request = Request.Builder().url(u).get().header("User-Agent", USER_AGENT).apply {"""))
    }

    /** Every client the app builds, trusting only a local test certificate, so a request goes to a local server and nowhere else. */
    private fun clientsTrusting(tls: HandshakeCertificates): Map<String, OkHttpClient> = mapOf(
        "the shared gate" to OkHttpClient.Builder().privateHttpOnly(),
        "balance and key check" to BalanceClient.client().newBuilder(),
        "text calls (polishing, titles, labels, the voice server)" to TextCall.client(5).newBuilder(),
        "speech" to SpeechHttp.SHARED_CLIENT.newBuilder(),
        "model downloads" to ModelDownloader.sharedHttpClient().newBuilder(),
    ).mapValues { (_, builder) -> builder.sslSocketFactory(tls.sslSocketFactory(), tls.trustManager).build() }

    @Test fun `a request that sets no User-Agent arrives with exactly the shared one on every client`() {
        val held = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(held).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(held.certificate).build()
        MockWebServer().use { server ->
            server.useHttps(serverTls.sslSocketFactory(), false)
            server.start()
            for ((name, client) in clientsTrusting(clientTls)) {
                server.enqueue(MockResponse().setBody("{}"))
                client.newCall(Request.Builder().url(server.url("/")).build()).execute().close()
                assertEquals(name, USER_AGENT, server.takeRequest().getHeader("User-Agent"))
            }
        }
    }

    @Test fun `a request that sets its own User-Agent keeps it`() {
        val held = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(held).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(held.certificate).build()
        MockWebServer().use { server ->
            server.useHttps(serverTls.sslSocketFactory(), false)
            server.enqueue(MockResponse().setBody("{}")); server.start()
            clientsTrusting(clientTls).getValue("the shared gate").newCall(Request.Builder().url(server.url("/")).header("User-Agent", "custom/1").build()).execute().close()
            assertEquals("custom/1", server.takeRequest().getHeader("User-Agent"))
        }
    }
}
