package dev.sudharsana.babbleflow

import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * Nothing in the app may reach the network except through the On this phone only gate. This scan reads every production source file
 * (main, oss, play), ignoring comments, and fails on any way around [privateHttpOnly]. The few exemptions are named by full path.
 */
class NetworkSurfaceScanTest {
    companion object {
        /** Full paths (under app/src) of the files allowed to build their own client, each with the reason. */
        val EXEMPT = mapOf(
            "main/kotlin/dev/sudharsana/babbleflow/ModelDownloader.kt" to "fetches a public model file and sends none of the user's words or audio",
            "play/kotlin/dev/sudharsana/babbleflow/GoogleTokenRevoker.kt" to "Google backup: encrypted with the user's password, kept running by owner decision",
            "play/kotlin/dev/sudharsana/babbleflow/DriveAppData.kt" to "Google backup: encrypted with the user's password, kept running by owner decision",
        )
        /**
         * `.newBuilder()` on a client keeps its interceptors, so it is only allowed on a receiver that is itself gated: SpeechHttp's
         * `client` parameter (always SHARED_CLIENT or a gated copy) and VoiceServerClient's `textClient` (made by TextCall.client).
         */
        val NEW_BUILDER_OK = mapOf(
            "main/kotlin/dev/sudharsana/babbleflow/SpeechHttp.kt" to setOf("client"),
            "main/kotlin/dev/sudharsana/babbleflow/VoiceServerClient.kt" to setOf("textClient"),
        )
        /** The one accessor that hands out the ungated download client, and the only files that may name it. */
        const val SHARED_CLIENT_ACCESSOR = "sharedHttpClient"
        val SHARED_CLIENT_FILES = setOf(
            "main/kotlin/dev/sudharsana/babbleflow/ModelDownloader.kt",
            "main/kotlin/dev/sudharsana/babbleflow/LocalModelDownloader.kt",
        )
        private val BANNED = listOf("openConnection", "openStream", "HttpURLConnection", "newWebSocket", "import okhttp3.OkHttpClient.Builder", "java.net.http", "URLConnection")

        /** Source with comments blanked out, string literals kept (a `//` inside a URL string is not a comment). */
        fun stripComments(src: String): String {
            val out = StringBuilder(); var i = 0
            while (i < src.length) {
                val c = src[i]
                when {
                    src.startsWith("\"\"\"", i) -> { val end = src.indexOf("\"\"\"", i + 3).let { if (it < 0) src.length - 3 else it }; out.append(src, i, end + 3); i = end + 3 }
                    c == '"' -> { var j = i + 1; while (j < src.length && src[j] != '"') { if (src[j] == '\\') j++; j++ }; out.append(src, i, minOf(j + 1, src.length)); i = j + 1 }
                    c == '\'' -> { var j = i + 1; while (j < src.length && src[j] != '\'') { if (src[j] == '\\') j++; j++ }; out.append(src, i, minOf(j + 1, src.length)); i = j + 1 }
                    src.startsWith("//", i) -> { while (i < src.length && src[i] != '\n') i++ }
                    src.startsWith("/*", i) -> { val end = src.indexOf("*/", i + 2).let { if (it < 0) src.length - 2 else it }; out.append(" "); i = end + 2 }
                    else -> { out.append(c); i++ }
                }
            }
            return out.toString()
        }

        /** What is wrong with [source] (a file at [path] under app/src), as one line each. */
        fun problems(path: String, source: String): List<String> {
            val text = stripComments(source)
            val found = mutableListOf<String>()
            if (SHARED_CLIENT_ACCESSOR in text && path !in SHARED_CLIENT_FILES) found += "$path reaches the ungated download client through $SHARED_CLIENT_ACCESSOR()"
            if (path in EXEMPT) return found
            for (word in BANNED) if (text.contains(word)) found += "$path uses $word"
            if (Regex("""typealias\s+\w+\s*=\s*[\w.]*OkHttpClient""").containsMatchIn(text)) found += "$path aliases OkHttpClient"
            // Every client builder statement runs to its .build() and must go through privateHttpOnly().
            for (m in Regex("""OkHttpClient\s*\.\s*Builder\s*\(\s*\)|OkHttpClient\s*\(\s*\)""").findAll(text)) {
                val rest = text.substring(m.range.last + 1)
                val statement = rest.substring(0, rest.indexOf(".build()").let { if (it < 0) minOf(rest.length, 600) else it })
                if (!Regex("""\.\s*privateHttpOnly\s*\(\s*\)""").containsMatchIn(statement)) found += "$path builds a client without privateHttpOnly()"
            }
            for (m in Regex("""(\w*[cC]lient\w*)\s*\.\s*newBuilder\s*\(\s*\)""").findAll(text)) {
                if (m.groupValues[1] !in (NEW_BUILDER_OK[path] ?: emptySet())) found += "$path copies a client (${m.groupValues[1]}) with newBuilder()"
            }
            return found
        }
    }

    private fun sources(): List<Pair<String, String>> {
        val root = File("src")
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .map { it.relativeTo(root).path to it }.filter { (p, _) -> p.substringBefore('/') in setOf("main", "oss", "play") }
            .map { (p, f) -> p to f.readText() }.toList()
    }

    @Test fun `no production file reaches the network around the gate`() {
        val all = sources()
        assertTrue("found the sources", all.size > 100)
        assertTrue("the exemptions still exist", EXEMPT.keys.all { k -> all.any { it.first == k } })
        assertEquals(emptyList<String>(), all.flatMap { (p, s) -> problems(p, s) })
    }

    @Test fun `the gate is really on every client privateHttpOnly builds`() {
        val client = OkHttpClient.Builder().privateHttpOnly().build()
        assertTrue("application interceptor", client.interceptors.contains(PhoneOnly.interceptor))
        assertTrue("network interceptor", client.networkInterceptors.contains(PhoneOnly.interceptor))
        assertSame("shared dispatcher, so switching on can cancel running calls", PhoneOnly.dispatcher, client.dispatcher)
        assertSame(PhoneOnly.dispatcher, client.newBuilder().build().dispatcher)
        assertTrue("the text client the paired server uses is built by the same function", java.io.File("src/main/kotlin/dev/sudharsana/babbleflow/VoiceServerClient.kt").readText().contains("textClient by lazy {TextCall.client("))
    }

    // The scan can fail: each trick below must be caught.

    private fun caught(path: String, code: String) = problems(path, code).isNotEmpty()
    private val here = "main/kotlin/dev/sudharsana/babbleflow/Sneaky.kt"

    @Test fun `a bare builder is caught and a gated one is not`() {
        assertTrue(caught(here, "val c = OkHttpClient.Builder().callTimeout(5, SECONDS).build()"))
        assertTrue(caught(here, "val c = OkHttpClient()"))
        assertTrue(caught(here, "val c = OkHttpClient . Builder ( )\n    .build()"))
        assertFalse(caught(here, "val c = OkHttpClient.Builder().privateHttpOnly().build()"))
        assertFalse(caught(here, "val c = OkHttpClient.Builder()\n    .callTimeout(5, SECONDS)\n    .privateHttpOnly().build()"))
    }
    @Test fun `privateHttpOnly in a comment or after the build does not count`() {
        assertTrue(caught(here, "val c = OkHttpClient.Builder() // privateHttpOnly()\n    .build()"))
        assertTrue(caught(here, "val c = OkHttpClient.Builder() /* .privateHttpOnly() */ .build()"))
        assertTrue(caught(here, "val c = OkHttpClient.Builder().build()\nval d = x.privateHttpOnly()"))
    }
    @Test fun `a double slash inside a url string does not hide code after it`() {
        assertTrue(caught(here, "val u = \"https://x\"; val c = OkHttpClient.Builder().build()"))
    }
    @Test fun `other ways onto the network are caught`() {
        assertTrue(caught(here, "val c = URL(u).openConnection()"))
        assertTrue(caught(here, "URL(u).openStream()"))
        assertTrue(caught(here, "val c: HttpURLConnection = x"))
        assertTrue(caught(here, "client.newWebSocket(request, listener)"))
        assertTrue(caught(here, "import okhttp3.OkHttpClient.Builder\nval b = Builder()"))
        assertTrue(caught(here, "typealias Http = okhttp3.OkHttpClient\nval c = Http()"))
        assertTrue(caught(here, "val b = someClient.newBuilder().build()"))
        assertTrue("an allowed receiver in the wrong file", caught(here, "val b = client.newBuilder().build()"))
        assertTrue("another receiver in an allowed file", caught("main/kotlin/dev/sudharsana/babbleflow/SpeechHttp.kt", "val b = otherClient.newBuilder().build()"))
        assertFalse(caught("main/kotlin/dev/sudharsana/babbleflow/SpeechHttp.kt", "val b = client.newBuilder().build()"))
    }
    @Test fun `the ungated download client accessor is allowed only in the two downloader files`() {
        val call = "val c = ModelDownloader.sharedHttpClient()"
        assertTrue(caught(here, call))
        assertTrue(caught("main/kotlin/dev/sudharsana/babbleflow/SpeechHttp.kt", call))
        assertTrue("same file name elsewhere", caught("main/kotlin/other/LocalModelDownloader.kt", call))
        assertTrue("an alias still names it", caught(here, "val f = ModelDownloader::sharedHttpClient"))
        assertFalse(caught("main/kotlin/dev/sudharsana/babbleflow/LocalModelDownloader.kt", call))
        assertFalse(caught("main/kotlin/dev/sudharsana/babbleflow/ModelDownloader.kt", "internal fun sharedHttpClient(): OkHttpClient = client"))
        assertFalse("a comment does not count", caught(here, "// ModelDownloader.sharedHttpClient() is for the downloaders"))
        assertTrue("the real files still name it, so the allowance is not dead", SHARED_CLIENT_FILES.all { f -> sources().any { it.first == f && SHARED_CLIENT_ACCESSOR in it.second } })
    }
    @Test fun `a banned word only in a comment is fine, and exemption is by full path`() {
        assertFalse(caught(here, "// we never call openConnection here\n/* HttpURLConnection */ val x = 1"))
        assertFalse(problems("main/kotlin/dev/sudharsana/babbleflow/ModelDownloader.kt", "val c = OkHttpClient.Builder().build()").isNotEmpty())
        assertTrue("same file name elsewhere is not exempt", caught("main/kotlin/other/ModelDownloader.kt", "val c = OkHttpClient.Builder().build()"))
    }
}
