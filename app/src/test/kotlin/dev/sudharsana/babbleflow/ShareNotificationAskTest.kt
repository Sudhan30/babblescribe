package dev.sudharsana.babbleflow

import android.Manifest
import android.net.Uri
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Random
import java.util.UUID
import javax.crypto.KeyGenerator

/** The notification permission is asked when a share starts, with no microphone grant, once, and a refusal is never asked again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShareNotificationAskTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private val good = Uri.parse("content://test.audio/voice")
    private val tmp = File(RuntimeEnvironment.getApplication().cacheDir, "share-ask-test-${UUID.randomUUID()}")

    @Before fun setUp() {
        ShareJobs.resetForTest(); ShareAudioActivity.intakeFactory = null
        app.appPrefs().edit().clear().commit()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        CountingAudioProvider.calls.set(0); CountingAudioProvider.opens.set(0)
        tmp.mkdirs()
        CountingAudioProvider.file = File(tmp, "voice.bin").also { it.writeBytes(ByteArray(4_000).also { b -> Random(3).nextBytes(b) }) }
        Robolectric.buildContentProvider(CountingAudioProvider::class.java).create("test.audio")
        ShareAudioActivity.factsFactory = { FakeShareFacts() }
        val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val hmac = KeyGenerator.getInstance("HmacSHA256").generateKey()
        val staging = ImportStaging(File(tmp, "stg"), AesHistoryCipher { aes }, { hmac }, { Long.MAX_VALUE / 2 })
        val jobs = ShareJobs.get(app)
        ShareAudioActivity.intakeFactory = { ShareIntake(staging, jobs, ImportDuplicates(File(tmp, "dup.json")), { app.contentResolver.openInputStream(it) }, { app.contentResolver.getType(it) }, { false }, { 3L }) }
    }

    @After fun tearDown() { ShareJobs.resetForTest(); ShareAudioActivity.intakeFactory = null; ShareAudioActivity.factsFactory = null; tmp.deleteRecursively() }

    private fun send() = android.content.Intent(android.content.Intent.ACTION_SEND).setType("audio/ogg").putExtra(android.content.Intent.EXTRA_STREAM, good)

    private fun startShare(): String? {
        var asked: String? = null
        ActivityScenario.launch<ShareAudioActivity>(send()).use { scenario ->
            compose.waitUntilIdling { compose.onAllNodesWithTag("share-start").fetchSemanticsNodes().isNotEmpty() }
            compose.mainClock.advanceTimeBy(1_000)
            compose.onNodeWithTag("share-start").performClick()
            compose.waitUntilIdling { ShareJobs.get(app).all().isNotEmpty() }
            scenario.onActivity { asked = shadowOf(it).lastRequestedPermission?.requestedPermissions?.singleOrNull() }
        }
        return asked
    }

    @Test fun `a share started with no microphone grant asks for notifications once`() {
        assertFalse(micGranted(app))
        assertEquals(Manifest.permission.POST_NOTIFICATIONS, startShare())
        assertTrue(app.appPrefs().getBoolean(NotificationAsk.KEY, false))
    }

    @Test fun `a refusal is not asked again by the next share`() {
        startShare() // asked and refused: the permission stays denied
        ShareJobs.resetForTest()
        assertFalse(NotificationAsk.needed(app))
        assertEquals("no second request", null, startShare())
    }

    @Test fun `a granted permission is never asked for`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(NotificationAsk.needed(app))
        assertFalse(NotificationAsk.consume(app))
    }

    @Test fun `consume answers true exactly once`() {
        assertTrue(NotificationAsk.consume(app))
        assertFalse(NotificationAsk.consume(app))
    }

    @Test fun `the screen does not finish before the permission answer when the ask was launched`() {
        ActivityScenario.launch<ShareAudioActivity>(send()).use { scenario ->
            compose.waitUntilIdling { compose.onAllNodesWithTag("share-start").fetchSemanticsNodes().isNotEmpty() }
            compose.mainClock.advanceTimeBy(1_000)
            compose.onNodeWithTag("share-start").performClick()
            compose.waitUntilIdling { ShareJobs.get(app).all().isNotEmpty() }
            // Staging is done and the confirmation toast is up: the system dialog is still open, so the screen stays.
            compose.waitUntilIdling { android.widget.Toast::class.java.let { org.robolectric.shadows.ShadowToast.getTextOfLatestToast() != null } }
            scenario.onActivity { assertFalse("finish waits for the permission answer", it.isFinishing) }
            scenario.onActivity { it.onNotificationAnswered() }
            scenario.onActivity { assertTrue("finish runs once the answer arrives", it.isFinishing) }
        }
    }

    @Test fun `the screen finishes at once when no ask was launched`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ActivityScenario.launch<ShareAudioActivity>(send()).use { scenario ->
            compose.waitUntilIdling { compose.onAllNodesWithTag("share-start").fetchSemanticsNodes().isNotEmpty() }
            compose.mainClock.advanceTimeBy(1_000)
            compose.onNodeWithTag("share-start").performClick()
            compose.waitUntilIdling { var f = false; scenario.onActivity { f = it.isFinishing }; f }
        }
    }
}
