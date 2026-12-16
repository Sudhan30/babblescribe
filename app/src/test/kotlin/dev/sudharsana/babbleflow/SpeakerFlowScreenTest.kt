package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Speaker labels screen and its consent sheet (ADR-011 section 2). Every change saves at once; nothing joins without the primary tap. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpeakerFlowScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val eleven = ProviderProfile("el", "ElevenLabs", "speech", "elevenlabs", "https://api.elevenlabs.io/v1", "scribe_v2")

    @Before fun seed() {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        Connections.all(c) // runs the routing migration first, which would otherwise replace the connection written below
        c.appPrefs().edit().putString(Connections.KEY, Connection.encode(listOf(eleven.toConnection()))).commit()
        SpeakerFlows.save(c, SpeakerFlow(1, listOf(phoneSpeakerStep(), FlowStep("el", addedAt = 3, id = "k-el", model = "scribe_v2"))))
    }

    private fun targets() = SpeakerFlows.load(c).steps.map { it.target }
    private val navigated = mutableListOf<String>()
    private fun installPack() {
        val dir = SpeakerPack.dir(c); dir.mkdirs()
        SpeakerPack.FILES.forEach { f -> java.io.RandomAccessFile(java.io.File(dir, f.name), "rw").use { it.setLength(f.bytes) } }
    }

    @Test fun `the steps show with plain status words`() {
        compose.setContent { SpeakerFlowScreen(c, 0) {} }
        compose.onNodeWithText("This phone").assertExists()
        compose.onNodeWithText("Audio never leaves your phone").assertExists()
        compose.onNodeWithText("Speaker pack not downloaded").assertExists()
        compose.onNodeWithText("ElevenLabs").assertExists()
        compose.onNodeWithText("Key missing").assertExists()
        compose.onNodeWithTag("speaker-gate-note").assertExists()
    }

    @Test fun `reordering and the switch save at once and touch only that step`() {
        val before = SpeakerFlows.load(c).steps
        compose.setContent { SpeakerFlowScreen(c, 0) {} }
        compose.onNodeWithContentDescription("More for ElevenLabs").performScrollTo().performClick()
        compose.onNodeWithText("Move up").performClick()
        assertEquals(listOf("el", PHONE_TARGET), targets())
        compose.onNodeWithContentDescription("ElevenLabs in flow").performScrollTo().performClick()
        assertEquals(listOf(false, true), SpeakerFlows.load(c).steps.map { it.enabled })
        assertEquals(before.toSet(), SpeakerFlows.load(c).steps.map { it.copy(enabled = true) }.toSet())
    }

    @Test fun `removing a step saves at once`() {
        compose.setContent { SpeakerFlowScreen(c, 0) {} }
        compose.onNodeWithContentDescription("More for ElevenLabs").performScrollTo().performClick()
        compose.onNodeWithText("Remove").performClick()
        assertEquals(listOf(PHONE_TARGET), targets())
    }

    @Test fun `the consent sheet adds the step only on the primary tap`() {
        SpeakerFlows.save(c, SpeakerFlow(1, listOf(phoneSpeakerStep())))
        compose.setContent { AddToSpeakerFlowDialog(c, eleven.toConnection(), "scribe_v2") {} }
        compose.onNodeWithText("ElevenLabs joins your speaker labels as step 2").assertExists()
        compose.onNodeWithText("the whole recording of your meeting goes to ElevenLabs", substring = true).assertExists()
        assertEquals("nothing joined before the tap", listOf(PHONE_TARGET), targets())
        compose.onNodeWithText("Add to speaker labels").performClick()
        assertEquals(listOf(PHONE_TARGET, "el"), targets())
        assertTrue(SpeakerFlows.load(c).steps.last().addedAt > 0)
    }

    @Test fun `Save without adding leaves the flow as it was`() {
        SpeakerFlows.save(c, SpeakerFlow(1, listOf(phoneSpeakerStep())))
        compose.setContent { AddToSpeakerFlowDialog(c, eleven.toConnection(), "scribe_v2") {} }
        compose.onNodeWithText("Save without adding").performClick()
        assertEquals(listOf(PHONE_TARGET), targets())
    }

    @Test fun `a dialog for a connection that was not just saved offers Not now, not Save without adding`() {
        compose.setContent { AddToSpeakerFlowDialog(c, eleven.toConnection(), "scribe_v2", savedNow = false) {} }
        compose.onNodeWithText("Not now").assertExists()
        compose.onNodeWithText("Save without adding").assertDoesNotExist()
    }

    @Test fun `with the pack installed and no stored phone step, This phone can be added and moved`() {
        installPack()
        SpeakerFlows.save(c, SpeakerFlow(1, listOf(FlowStep("el", addedAt = 3, id = "k-el", model = "scribe_v2"))))
        compose.setContent { SpeakerFlowScreen(c, 0) {} }
        compose.onNodeWithText("Last resort · never leaves your phone").performScrollTo().assertExists()
        compose.onNodeWithTag("add-phone-speaker-step").performScrollTo().performClick()
        assertEquals(listOf("el", PHONE_TARGET), targets())
        compose.onNodeWithTag("add-phone-speaker-step").assertDoesNotExist()
    }

    @Test fun `tapping the This phone step opens the Models screen`() {
        compose.setContent { SpeakerFlowScreen(c, 0) { navigated += it } }
        compose.onNodeWithText("This phone").performScrollTo().performClick()
        assertEquals(listOf(Routes.MODELS), navigated)
    }

    @Test fun `without the pack the screen names Models on this phone and offers a button there`() {
        SpeakerFlows.save(c, SpeakerFlow(1, listOf(FlowStep("el", addedAt = 3, id = "k-el", model = "scribe_v2"))))
        compose.setContent { SpeakerFlowScreen(c, 0) { navigated += it } }
        compose.onNodeWithText("Needs the speaker pack from Models on this phone", substring = true).assertExists()
        compose.onNodeWithText("Speech models", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("speaker-open-models").performScrollTo().performClick()
        assertEquals(listOf(Routes.MODELS), navigated)
    }

    @Test fun `with the pack installed the open Models button is gone`() {
        installPack()
        compose.setContent { SpeakerFlowScreen(c, 0) {} }
        compose.onNodeWithTag("speaker-open-models").assertDoesNotExist()
    }

    // Deepgram can label speakers on paper but this build has no engine for it, so it is not offered; a step saved earlier is left alone.

    private val deepgram = ProviderProfile("dg", "Deepgram", "speech", "deepgram", "https://api.deepgram.com/v1", "nova-3")
    private fun seedWithDeepgram(flow: SpeakerFlow) {
        c.appPrefs().edit().putString(Connections.KEY, Connection.encode(listOf(eleven.toConnection(), deepgram.toConnection()))).commit()
        SpeakerFlows.save(c, flow)
    }

    @Test fun `a saved Deepgram connection is not offered as a waiting row`() {
        seedWithDeepgram(SpeakerFlow(1, listOf(phoneSpeakerStep())))
        compose.setContent { SpeakerFlowScreen(c, 0) {} }
        compose.onNodeWithText("ElevenLabs").assertExists()
        compose.onNodeWithText("Deepgram").assertDoesNotExist()
    }

    @Test fun `the add sheet lists the working service and not Deepgram`() {
        seedWithDeepgram(SpeakerFlow(1, listOf(phoneSpeakerStep())))
        compose.setContent { AddSpeakerStep(c, {}, {}) }
        compose.onNodeWithText("ElevenLabs").assertExists()
        compose.onNodeWithText("Deepgram").assertDoesNotExist()
        compose.onNodeWithText("New connection…").performClick()
        compose.onNodeWithText("ElevenLabs").assertExists()
        compose.onNodeWithText("Deepgram").assertDoesNotExist()
    }

    @Test fun `with only a Deepgram connection saved the preset list still offers ElevenLabs and not Deepgram`() {
        c.appPrefs().edit().putString(Connections.KEY, Connection.encode(listOf(deepgram.toConnection()))).commit()
        compose.setContent { AddSpeakerStep(c, {}, {}) }
        compose.onNodeWithText("ElevenLabs").assertExists()
        compose.onNodeWithText("Deepgram").assertDoesNotExist()
    }

    @Test fun `a Deepgram speaker step saved earlier still reads Not available yet and can be removed`() {
        FakeAndroidKeyStore.install()
        try {
            SecureKeyStorage.saveProfileApiKey(c, "dg", "k")
            seedWithDeepgram(SpeakerFlow(1, listOf(phoneSpeakerStep(), FlowStep("dg", addedAt = 3, id = "k-dg", model = "nova-3"))))
            compose.setContent { SpeakerFlowScreen(c, 0) {} }
            compose.onNodeWithText("Deepgram").assertExists()
            compose.onNodeWithText("Not available yet").assertExists()
            compose.onNodeWithContentDescription("More for Deepgram").performScrollTo().performClick()
            compose.onNodeWithText("Remove").performClick()
            assertEquals(listOf(PHONE_TARGET), targets())
        } finally { FakeAndroidKeyStore.remove() }
    }

    @Test fun `a held speaker step that is switched off is switched on again by its consent tap`() {
        c.appPrefs().edit().putString(SpeakerFlows.KEY, SpeakerFlow(1, listOf(phoneSpeakerStep(), FlowStep("el", addedAt = 3, id = "k-el", model = "scribe_v2", held = true, enabled = false))).json().toString()).commit()
        SpeakerFlows.addToFlow(c, "el", "scribe_v2")
        val step = SpeakerFlows.load(c).steps.first { it.target == "el" }
        assertFalse(step.held); assertTrue(step.enabled)
    }

    @Test fun `an unstamped speaker step reads as held and the flow can still be saved`() {
        c.appPrefs().edit().putString(SpeakerFlows.KEY, SpeakerFlow(1, listOf(phoneSpeakerStep(), FlowStep("el", addedAt = 0, id = "k-el", model = "scribe_v2"))).json().toString()).commit()
        assertTrue(SpeakerFlows.load(c).steps.first { it.target == "el" }.held)
        SpeakerFlows.save(c, SpeakerFlows.load(c))
    }
}
