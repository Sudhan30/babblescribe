package dev.sudharsana.babbleflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The sherpa-onnx AAR bundles ONNX Runtime (libonnxruntime.so). Microsoft publishes the notices of the open source code inside it as
 * ThirdPartyNotices.txt at each release tag, and those licences ask for the notices to travel with the binary, so the app ships the file byte for byte.
 *
 * Why these checks: the pin catches a hand edit of the asset; the version checks catch a sherpa-onnx bump that changed the ONNX Runtime inside it
 * without a refresh. Gradle passes the AAR it resolved (`sherpa.aar`), so this fails on CI, not only on a developer's machine.
 *
 * To refresh after a bump: read the version string out of libonnxruntime.so in the new AAR, download ThirdPartyNotices.txt at that tag of
 * github.com/microsoft/onnxruntime over licenses/onnxruntime-THIRD_PARTY_NOTICE.txt, then set the pins here.
 */
@RunWith(RobolectricTestRunner::class)
class OnnxRuntimeNoticeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun shippedBytes() = context.assets.open(ONNXRUNTIME_NOTICE_ASSET).use { it.readBytes() }

    @Test fun `the shipped notice is the pinned file`() {
        val bytes = shippedBytes()
        assertEquals("size", PINNED_SIZE, bytes.size)
        assertEquals("sha256", PINNED_SHA256, sha256(bytes))
    }

    @Test fun `the pin names the sherpa-onnx version the build file names`() {
        val gradle = File(listOf(File("build.gradle.kts"), File("app/build.gradle.kts")).first { it.isFile }.path).readText()
        assertTrue("the notice is pinned for sherpa-onnx $PINNED_SHERPA_VERSION but build.gradle.kts names another version: refresh the notice",
            gradle.contains("\"com.k2fsa:sherpa-onnx:$PINNED_SHERPA_VERSION@aar\""))
    }

    @Test fun `every ONNX Runtime library inside the resolved sherpa-onnx AAR carries the pinned version`() {
        val path = System.getProperty("sherpa.aar").orEmpty()
        assertTrue("Gradle did not pass sherpa.aar", path.isNotEmpty())
        val needle = "\u0000$PINNED_ONNXRUNTIME_VERSION\u0000".toByteArray(Charsets.ISO_8859_1)
        ZipFile(path).use { zip ->
            val libs = zip.entries().asSequence().filter { it.name.startsWith("jni/") && it.name.endsWith("/libonnxruntime.so") }.toList()
            assertTrue("no libonnxruntime.so in the AAR", libs.isNotEmpty())
            for (lib in libs) {
                val bytes = zip.getInputStream(lib).use { it.readBytes() }
                assertTrue("${lib.name} does not carry ONNX Runtime $PINNED_ONNXRUNTIME_VERSION: refresh the notice", indexOf(bytes, needle) >= 0)
            }
        }
    }

    @Test fun `the shipped notice names ONNX Runtime and the Licences screen has its paged row`() {
        assertTrue(shippedBytes().decodeToString().startsWith("THIRD PARTY SOFTWARE NOTICES AND INFORMATION"))
        assertTrue(LEGAL_DOCUMENTS.any { it.paged && it.asset == ONNXRUNTIME_NOTICE_ASSET })
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private companion object {
        const val PINNED_SHERPA_VERSION = "1.13.8"
        // Read from the version string inside libonnxruntime.so of that AAR (all four ABIs agree). Source: microsoft/onnxruntime tag v1.28.2.
        const val PINNED_ONNXRUNTIME_VERSION = "1.28.2"
        const val PINNED_SIZE = 325054
        const val PINNED_SHA256 = "0e07b95f3a8d6230037707c5c4a2b554d12c4cb67369669ac255635528ffcee2"
    }
}
