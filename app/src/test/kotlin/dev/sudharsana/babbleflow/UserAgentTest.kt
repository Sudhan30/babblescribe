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
 * Two rules. A request to a service the person connects, or to their own server, names the app in one way: the shared [USER_AGENT], with no app version
 * (an exact version tells a provider which build a person runs). A model download uses no account, so it names no app at all: it carries [DOWNLOAD_USER_AGENT].
 * No client sends OkHttp's own default, which names the library and its version. The source scan stops a new request bringing its own text, and an old
 * version string coming back.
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
    private val downloadHeader = Regex("""header\("User-Agent",\s*DOWNLOAD_USER_AGENT\)""")

    /** Lines that set a User-Agent in any way but the shared constant, or that spell an app version. */
    internal fun offenders(file: String, source: String): List<String> = source.lines().withIndex().flatMap { (index, line) ->
        val code = line.trimStart()
        val comment = code.startsWith("*") || code.startsWith("//") || code.startsWith("/*")
        buildList {
            // The neutral download value is set in one place only, the interceptor in HttpIdentity.kt.
            val neutral = file == "HttpIdentity.kt" && downloadHeader.containsMatchIn(line)
            if (!comment && !neutral && line.contains("User-Agent", ignoreCase = true) && !sharedHeader.containsMatchIn(line)) add("$file:${index + 1} sets User-Agent to something else: ${line.trim()}")
            if (Regex("""BabbleScribe/\d""").containsMatchIn(line)) add("$file:${index + 1} has an app version in a User-Agent text: ${line.trim()}")
            if (!comment && file != "HttpIdentity.kt" && line.contains("DOWNLOAD_USER_AGENT")) add("$file:${index + 1} uses the download User-Agent outside HttpIdentity.kt: ${line.trim()}")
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
        // The neutral download value belongs to the interceptor in HttpIdentity.kt and nowhere else.
        assertEquals(emptyList<String>(), offenders("HttpIdentity.kt", """chain.request().newBuilder().header("User-Agent", DOWNLOAD_USER_AGENT).build()"""))
        assertEquals(1, offenders("A.kt", """.header("User-Agent", DOWNLOAD_USER_AGENT)""").count { it.contains("sets User-Agent") })
        assertEquals(1, offenders("A.kt", """val ua = DOWNLOAD_USER_AGENT""").count { it.contains("outside HttpIdentity.kt") })
        assertEquals(emptyList<String>(), offenders("A.kt", """val request = Request.Builder().url(u).get().header("User-Agent", USER_AGENT).apply {"""))
    }

    /** The clients of services the person connects with their own key and of their own server, which name the app. */
    private fun appClients(): Map<String, OkHttpClient.Builder> = mapOf(
        "the shared gate" to OkHttpClient.Builder().privateHttpOnly(),
        "balance and key check" to BalanceClient.client().newBuilder(),
        "text calls (polishing, titles, labels, the voice server)" to TextCall.client(5).newBuilder(),
        "speech" to SpeechHttp.SHARED_CLIENT.newBuilder(),
    )

    /** The client of model downloads, which name no app. */
    private fun downloadClient(): OkHttpClient.Builder = ModelDownloader.sharedHttpClient().newBuilder()

    private fun trusting(builder: OkHttpClient.Builder, tls: HandshakeCertificates): OkHttpClient = builder.sslSocketFactory(tls.sslSocketFactory(), tls.trustManager).build()

    /** Sends [request] through [builder] to a local HTTPS server and returns the User-Agent that arrived. */
    private fun arrivedWith(builder: OkHttpClient.Builder, request: (okhttp3.HttpUrl) -> Request): String? {
        val held = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(held).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(held.certificate).build()
        MockWebServer().use { server ->
            server.useHttps(serverTls.sslSocketFactory(), false)
            server.enqueue(MockResponse().setBody("{}")); server.start()
            trusting(builder, clientTls).newCall(request(server.url("/"))).execute().close()
            return server.takeRequest().getHeader("User-Agent")
        }
    }

    @Test fun `a request to a connected service or the person's own server that sets no User-Agent arrives with exactly the shared one`() {
        for ((name, builder) in appClients()) assertEquals(name, USER_AGENT, arrivedWith(builder) { Request.Builder().url(it).build() })
    }

    @Test fun `a model download arrives with the neutral value, which names no app`() {
        assertEquals(DOWNLOAD_USER_AGENT, arrivedWith(downloadClient()) { Request.Builder().url(it).header("Accept-Encoding", "identity").build() })
    }

    @Test fun `a model download replaces even the app value if a request carried it`() {
        assertEquals(DOWNLOAD_USER_AGENT, arrivedWith(downloadClient()) { Request.Builder().url(it).header("User-Agent", USER_AGENT).build() })
    }

    @Test fun `the neutral download value names no app, no library and no version of either`() {
        assertEquals("Mozilla/5.0", DOWNLOAD_USER_AGENT)
        assertEquals(false, DOWNLOAD_USER_AGENT.contains("babblescribe", ignoreCase = true))
        assertEquals(false, DOWNLOAD_USER_AGENT.contains("babbleflow", ignoreCase = true))
        assertEquals(false, DOWNLOAD_USER_AGENT.contains("android", ignoreCase = true))
        assertEquals(false, DOWNLOAD_USER_AGENT.contains("okhttp", ignoreCase = true))
        assertEquals(false, DOWNLOAD_USER_AGENT.contains(BuildConfig.VERSION_NAME))
        assertEquals(true, USER_AGENT != DOWNLOAD_USER_AGENT)
    }

    @Test fun `no client sends a library version`() {
        val all = appClients() + ("model downloads" to downloadClient())
        for ((name, builder) in all) {
            val seen = arrivedWith(builder) { Request.Builder().url(it).build() }.orEmpty()
            assertEquals("$name: $seen", false, seen.contains("okhttp", ignoreCase = true))
            assertEquals("$name: $seen", false, Regex("""\d+\.\d+\.\d+""").containsMatchIn(seen))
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
