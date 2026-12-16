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
 * The litertlm-android AAR carries THIRD_PARTY_NOTICE.txt, the notices of the open source code inside it (MIT, BSD, MPL 2.0 and others). Those
 * licences ask for the notices to travel with the binary, so the app ships the file byte for byte as an asset.
 *
 * Why these checks: the pin below catches a hand edit of the asset; the comparison with the resolved AAR catches a library bump that did not refresh
 * the asset. Gradle passes the AAR it resolved (`litertlm.aar`), so this fails on CI, not only on a developer's machine.
 *
 * To refresh after a bump: unzip THIRD_PARTY_NOTICE.txt from the new AAR over licenses/litertlm-THIRD_PARTY_NOTICE.txt, then set the two pins here.
 */
@RunWith(RobolectricTestRunner::class)
class ThirdPartyNoticeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun shippedBytes() = context.assets.open(LITERTLM_NOTICE_ASSET).use { it.readBytes() }

    @Test fun `the shipped notice is the pinned file`() {
        val bytes = shippedBytes()
        assertEquals("size", PINNED_SIZE, bytes.size)
        assertEquals("sha256", PINNED_SHA256, sha256(bytes))
    }

    @Test fun `the pin names the library version the build file names`() {
        val gradle = File(listOf(File("build.gradle.kts"), File("app/build.gradle.kts")).first { it.isFile }.path).readText()
        assertTrue("the notice is pinned for $PINNED_VERSION but build.gradle.kts names another litertlmVersion: refresh the notice", gradle.contains("""val litertlmVersion = "$PINNED_VERSION""""))
        assertEquals(PINNED_VERSION, BuildConfig.LITERTLM_VERSION)
    }

    @Test fun `the shipped notice equals THIRD_PARTY_NOTICE txt inside the resolved AAR`() {
        val path = System.getProperty("litertlm.aar").orEmpty()
        assertTrue("Gradle did not pass litertlm.aar", path.isNotEmpty())
        val inAar = ZipFile(path).use { zip -> zip.getInputStream(zip.getEntry("THIRD_PARTY_NOTICE.txt")).use { it.readBytes() } }
        assertTrue("the shipped notice differs from the AAR's: refresh licenses/litertlm-THIRD_PARTY_NOTICE.txt", inAar.contentEquals(shippedBytes()))
    }

    @Test fun `the Licences screen has one paged row for it and the asset is the one it opens`() {
        val paged = LEGAL_DOCUMENTS.filter { it.paged }
        assertEquals(listOf(ONNXRUNTIME_NOTICE_ASSET, LITERTLM_NOTICE_ASSET), paged.map { it.asset })
    }

    private companion object {
        const val PINNED_VERSION = "0.19.1"
        const val PINNED_SIZE = 2250200
        const val PINNED_SHA256 = "06d9b46be2ba89a39650012cd3be07e3654c98fafb108868219c198b3a72b7c7"
    }
}
