package dev.sudharsana.babbleflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Three readers of the Speech choice, each on rows of the design's table built in a real app (S3a follow up):
 * the Advanced row "Models on this phone" when nothing runs (rows 16, 19b, 21a, 21b, 22),
 * the Recorder status line while the Private session switch is on (rows 31a and 31b), and the question the test helper asks before it waits for the badge.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechChoiceReadersFollowUpTest {
    private val c: Context = ApplicationProvider.getApplicationContext()
    private val oldNative = SpeechFlows.nativeAvailable
    private val oldAbis = NativeEngine.deviceAbis

    @Before fun setUp() { SpeechChoiceBuild.reset(c) }

    @After fun tearDown() {
        SpeechFlows.nativeAvailable = oldNative
        NativeEngine.deviceAbis = oldAbis
        PhoneOnly.set(c, false)
        ModelFixtures.clear(c)
    }

    private fun build(number: String) = SpeechChoiceBuild.build(c, SpeechChoiceRows.all.single { it.number == number })

    private fun modelsRow(number: String): String {
        build(number)
        // The row on the Advanced page is the summary's own line, and the function's answer gives the same line.
        val line = settingsSummary(c, c.appPrefs()).speechModels
        assertEquals("row $number: the summary and the line of the answer agree", speechModelsLine(c, SpeechFlows.choice(c, null)), line)
        return line
    }

    // Models on this phone, when the effective list is empty: the words of the Speech choice, never a service that handles speech.

    @Test fun `row 16 Phone and my server only with a cloud only flow reads Not set up`() = assertEquals("Not set up", modelsRow("16"))
    @Test fun `row 19b a missing connection alone reads Not set up`() = assertEquals("Not set up", modelsRow("19b"))
    @Test fun `row 21a every step held reads Needs your OK`() = assertEquals("Needs your OK", modelsRow("21a"))
    @Test fun `row 21b every step switched off reads Not set up`() = assertEquals("Not set up", modelsRow("21b"))
    @Test fun `row 22 an empty flow reads Not set up`() = assertEquals("Not set up", modelsRow("22"))

    @Test fun `a flow with a service that does run still reads Not in use for the phone`() {
        build("6")
        assertEquals("Not in use · Service handles speech", modelsRow("6"))
    }

    // The Recorder status line follows the Private session switch, as the badge does.

    @Test fun `row 31b the status line names the phone for a private session and the service for an ordinary one`() {
        build("31b")
        val ordinary = recorderStatusRoute(c, null, privateSession = false)
        assertEquals("Service" to false, ordinary)
        val private = recorderStatusRoute(c, null, privateSession = true)
        // The badge reads the same flag and says On phone: the name is the model the phone runs, and the route is local.
        assertEquals(PreviewRoute.PHONE, SpeechPreview.read(c, null, true)?.route)
        assertEquals(SpeechFlows.choice(c, null, true).runsName, private?.first)
        assertEquals(true, private?.second)
        assertTrue(private?.first.orEmpty().isNotBlank())
        assertFalse("Service" == private?.first)
    }

    @Test fun `row 31a no step takes a private session so the badge draws none and the line names no step that runs`() {
        build("31a")
        assertEquals("Service" to false, recorderStatusRoute(c, null, privateSession = false))
        assertNull(SpeechPreview.read(c, null, true))
        val private = recorderStatusRoute(c, null, privateSession = true)
        // Nothing runs for a private session, so the line names the first step of the flow, which is not the phone.
        assertEquals(null, SpeechFlows.choice(c, null, true).runs)
        assertEquals("Service" to false, private)
    }

    @Test fun `with the switch off the status line is the ordinary read for every row`() {
        for (row in SpeechChoiceRows.all) {
            setUp(); SpeechChoiceBuild.build(c, row)
            val ordinary = SpeechFlows.choice(c, null)
            val expected = ordinary.let { out -> (out.runsName.ifBlank { out.firstName }) to ((out.runs ?: out.first)?.isPhone == true) }
            assertEquals("row ${row.number}", expected, recorderStatusRoute(c, null, privateSession = false))
        }
    }

    // The test helper asks the screen's question before it waits for the badge.

    @Test fun `row 31a the helper waits for no badge in a private session and for one in an ordinary session`() {
        build("31a")
        assertFalse(recorderBadgeShows(c, StudioState(privateSession = true)))
        assertTrue(recorderBadgeShows(c, StudioState(privateSession = false)))
    }

    @Test fun `row 31b the helper waits for a badge either way`() {
        build("31b")
        assertTrue(recorderBadgeShows(c, StudioState(privateSession = true)))
        assertTrue(recorderBadgeShows(c, StudioState(privateSession = false)))
        assertNotNull(SpeechPreview.read(c, null, true))
    }
}
