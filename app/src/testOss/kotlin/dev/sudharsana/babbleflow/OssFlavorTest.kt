package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

/** The oss flavor (the GitHub APK) keeps the plain HTTP opt in and personal voice. Runs only under `testOssDebugUnitTest`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OssFlavorTest {
    @Test fun `the gates read the oss values`() {
        assertTrue(BuildConfig.ALLOW_PLAIN_HTTP)
        assertTrue(BuildConfig.PERSONAL_VOICE)
        assertTrue(Distribution.allowPlainHttp)
        assertTrue(Distribution.personalVoice)
        Distribution.requirePersonalVoice()
    }

    @Test fun `the private network http opt in still works`() {
        assertEquals("http://192.168.1.20:8000/v1/audio/transcriptions", ServerConfig("http://192.168.1.20:8000", allowHttp = true).endpoint())
    }

    @Test fun `http without the opt in is still refused with the old message`() {
        val e = runCatching { ServerConfig("http://192.168.1.20:8000").endpoint() }.exceptionOrNull()
        assertEquals("Use HTTPS, or enable private-network HTTP", e?.message)
    }

    @Test fun `a saved http connection is not marked as needing https`() {
        val connection = Connection("c1", "Home", ConnectionKind.OPENAI_COMPATIBLE, "http://192.168.1.20:8000/v1", allowHttp = true)
        assertFalse(connectionSummary(RuntimeEnvironment.getApplication(), connection, emptyList()).contains("Needs HTTPS"))
        assertTrue(offeredPresets.any { it.baseUrl.startsWith("http://") })
    }

    @Test fun `the merged network security config keeps cleartext for private networks`() {
        val parser = RuntimeEnvironment.getApplication().resources.getXml(R.xml.network_security_config)
        var base: Boolean? = null
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "base-config") {
                base = parser.getAttributeValue(null, "cleartextTrafficPermitted").toBoolean()
            }
        }
        assertEquals(true, base)
    }
}
