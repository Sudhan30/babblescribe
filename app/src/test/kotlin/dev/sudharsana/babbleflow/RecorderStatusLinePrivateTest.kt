package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * The Recorder's status line follows the Private session switch, as the badge does (S3a follow up). Row 31b of the design's table is built in a real
 * app: a service that sits out private sessions, then this phone with a model. The line names the service until the switch goes on, then the model of
 * the phone, which is the step the badge says runs; and it names the service again when the switch goes off.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecorderStatusLinePrivateTest {
    @get:org.junit.Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel
    private val oldNative = SpeechFlows.nativeAvailable
    private val oldAbis = NativeEngine.deviceAbis

    @Before fun setup() {
        val c = compose.activity
        SpeechChoiceBuild.reset(c)
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        SpeechChoiceBuild.build(c, SpeechChoiceRows.all.single { it.number == "31b" })
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "status-private-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val route = StudioRoute(false, "", "Service")
        studio = StudioViewModel(c, history, { object : StudioAudioSource {
            override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) {}
            override fun stop() {}
            override fun cancel() {}
        } }, StudioSpeechProcessor { _, _ -> StudioText("Hello world.", language = "en") }, { route }, { true })
    }

    @After fun restore() {
        SpeechFlows.nativeAvailable = oldNative
        NativeEngine.deviceAbis = oldAbis
        PhoneOnly.set(compose.activity, false)
        ModelFixtures.clear(compose.activity)
    }

    @Test fun `row 31b the status line names the service, then the phone model while Private session is on, then the service again`() {
        val c = compose.activity
        val phoneName = SpeechFlows.choice(c, null, privateSession = true).runsName.substringBefore(" (")
        assertTrue("the phone model has a name", phoneName.isNotBlank() && phoneName != "Service")
        compose.setContent { BabbleFlowApp(c, startScreen = "studio", repository = history, studioController = studio) }
        compose.waitUntilIdling { compose.onAllNodesWithText("Service").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Private session").performScrollTo().performClick()
        compose.waitUntilIdling { studio.state.value.privateSession }
        compose.waitUntilIdling { compose.onAllNodesWithText(phoneName).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("the line no longer names the service that sits out private sessions", 0, compose.onAllNodesWithText("Service").fetchSemanticsNodes().size)
        compose.onNodeWithText("Private session").performScrollTo().performClick()
        compose.waitUntilIdling { !studio.state.value.privateSession }
        compose.waitUntilIdling { compose.onAllNodesWithText("Service").fetchSemanticsNodes().isNotEmpty() }
    }
}
