package dev.sudharsana.babbleflow

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The On this phone only switch on Home and on the keyboard: one state, two surfaces. Also renders both, light and dark, off and on.
 * Screenshots go to the folder named by PHONE_ONLY_SHOTS (default ../artifacts/screenshots).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneOnlyUiTest {
    @get:org.junit.Rule val armDevice = ArmDeviceRule()
    @get:Rule val retrying = RetryOnComposeRace()
    private val compose get() = retrying.compose

    @Before fun setup() {
        compose.activity.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        PhoneOnly.install(compose.activity)
    }
    @After fun off() { PhoneOnly.reset(); bindPhoneOnlyOff() }

    private fun shotDir() = File(System.getenv("PHONE_ONLY_SHOTS") ?: "../artifacts/screenshots").apply { mkdirs() }

    private fun capture(name: String) {
        compose.waitForIdle()
        compose.runOnIdle {
            val view = WindowInspector.getGlobalWindowViews().lastOrNull { it.isShown && it.width > 0 } ?: compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File(shotDir(), "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(File(shotDir(), "$name.png").length() > 5_000)
    }

    private fun readyModel() {
        val c = compose.activity
        val model = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
        ModelDownloader.modelDir(c, model).apply {
            mkdirs()
            File(this, "base-tokens.txt").writeText("a 0"); File(this, "base-encoder.int8.onnx").writeText("encoder"); File(this, "base-decoder.int8.onnx").writeText("decoder")
        }
        c.appPrefs().edit().putBoolean("use_local", true).putString("model_name", model.archive)
            .putStringSet(TranscriptionLanguages.PREF_KEY, setOf("en")).commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
    }

    private val send = EnterAction(EnterAction.Kind.EDITOR_ACTION, android.view.inputmethod.EditorInfo.IME_ACTION_SEND)

    /** Both surfaces bound to the real state, the way the app and the keyboard service bind them. */
    private fun bothSurfaces(dark: Boolean = false) = compose.setContent {
        val on by PhoneOnly.state.collectAsState()
        BabbleFlowTheme(dark) {
            Column(Modifier.background(MaterialTheme.colorScheme.background)) {
                PhoneOnlyPill(on, { PhoneOnly.set(compose.activity, it) }, line = compose.activity.getString(R.string.po_off_line), tag = "phone-only-card")
                VoiceKeyboardPanel(PanelUi(enter = send), PanelActions(), phoneOnly = on, onPhoneOnly = { PhoneOnly.set(compose.activity, it) })
            }
        }
    }

    @Test fun `the Home card and the keyboard toggle flip the same state`() {
        bothSurfaces()
        compose.onNodeWithTag("phone-only-card").assertIsOff()
        compose.onNodeWithTag("vk-phone-only").assertIsOff()
        compose.onNodeWithTag("phone-only-card").performClick()
        assertTrue(PhoneOnly.isOn()); compose.waitForIdle()
        compose.onNodeWithTag("phone-only-card").assertIsOn()
        compose.onNodeWithTag("vk-phone-only").assertIsOn()
        compose.onNodeWithTag("vk-phone-only").performClick()
        assertFalse(PhoneOnly.isOn()); compose.waitForIdle()
        compose.onNodeWithTag("phone-only-card").assertIsOff()
        compose.onNodeWithTag("vk-phone-only").assertIsOff()
    }

    @Test fun `a change made anywhere else shows on both surfaces`() {
        bothSurfaces()
        compose.runOnIdle { PhoneOnly.set(compose.activity, true) }
        compose.onNodeWithTag("phone-only-card").assertIsOn(); compose.onNodeWithTag("vk-phone-only").assertIsOn()
    }

    @Test fun `both read as one switch with a state a screen reader can speak`() {
        bothSurfaces()
        fun state(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        assertEquals("Off", state("phone-only-card")); assertEquals("Off", state("vk-phone-only"))
        PhoneOnly.set(compose.activity, true); compose.waitForIdle()
        assertEquals("On. Your voice and words stay on this phone", state("phone-only-card"))
        assertEquals("On. Your voice and words stay on this phone", state("vk-phone-only"))
        for (tag in listOf("phone-only-card", "vk-phone-only")) {
            val node = compose.onNodeWithTag(tag)
            node.assertHasClickAction()
            assertNull("the merged text is the name, so a screen reader does not say it twice", node.fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentDescription))
            assertEquals(androidx.compose.ui.semantics.Role.Switch, node.fetchSemanticsNode().config[SemanticsProperties.Role])
            node.assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        }
        // The owner approved the slim pill: no 72dp floor any more, 48dp is the target size (asserted above for both surfaces).
        compose.onNodeWithTag("phone-only-card").assertHeightIsAtLeast(48.dp)
    }

    @Test fun `Home always shows the card at the top and says what it does`() {
        compose.setContent { BabbleFlowTheme(false) { HomeContent(HomeUiState(speech = "Whisper Base", language = "English")) } }
        compose.onNodeWithText(PhoneOnly.LABEL).assertIsDisplayed()
        compose.onNodeWithText("Turn on to keep your voice and words on this phone").assertIsDisplayed()
        compose.onNodeWithText("Polishing off").assertIsDisplayed()
        val card = compose.onNodeWithTag("phone-only-card").fetchSemanticsNode().boundsInRoot
        val headline = compose.onNodeWithText("Ready to listen.").fetchSemanticsNode().boundsInRoot
        assertTrue("the switch sits above everything else", card.top < headline.top)
    }

    @Test fun `while on the card says nothing leaves and polishing reads as paused`() {
        compose.setContent { BabbleFlowTheme(false) { HomeContent(HomeUiState(speech = "Whisper Base", polishing = true, phoneOnly = true)) } }
        compose.onNodeWithText(PhoneOnly.STAYS).assertIsDisplayed()
        compose.onNodeWithText("Polishing paused").assertIsDisplayed()
    }

    @Test fun `a phone polishing step that still runs keeps the chip on`() {
        compose.setContent { BabbleFlowTheme(false) { HomeContent(HomeUiState(speech = "Whisper Base", polishing = true, phoneOnly = true, phoneStepRuns = true)) } }
        compose.onNodeWithText("Polishing on").assertIsDisplayed()
        compose.onNodeWithText("Polishing paused").assertDoesNotExist()
    }

    @Test fun `with no model Home offers one button for the recommended download`() {
        var tapped: HomeStep? = null
        val ui = HomeUiState(step = HomeStep.PHONE_ONLY_MODEL, speech = "No speech model", phoneOnly = true)
        compose.setContent { BabbleFlowTheme(false) { HomeContent(ui, onStep = { tapped = it }) } }
        compose.onNodeWithText("Download a speech model to dictate on this phone.").assertIsDisplayed()
        compose.onNodeWithTag("home-cta").assertTextEquals(PhoneOnly.NO_MODEL_BUTTON).performClick()
        assertEquals(HomeStep.PHONE_ONLY_MODEL, tapped)
    }

    @Test fun `with a Google backup connected the card and Settings say it still runs`() {
        compose.setContent { BabbleFlowTheme(false) { HomeContent(HomeUiState(speech = "Whisper Base", phoneOnly = true, backupRuns = true)) } }
        compose.onNodeWithText("Your voice and words stay on this phone · your encrypted Google backup still runs").assertIsDisplayed()
    }

    @Test fun `the keyboard pill cannot turn privacy off on a locked phone but can turn it on`() {
        val changes = mutableListOf<Boolean>()
        var on by androidx.compose.runtime.mutableStateOf(true)
        var locked by androidx.compose.runtime.mutableStateOf(true)
        compose.setContent { BabbleFlowTheme(false) { PhoneOnlyPill(on, { changes += it; on = it }, locked = locked) } }
        compose.onNodeWithTag("vk-phone-only").assertIsNotEnabled().performClick()
        assertTrue("a locked phone cannot lift privacy", changes.isEmpty())
        on = false; compose.waitForIdle()
        compose.onNodeWithTag("vk-phone-only").assertIsEnabled().performClick()
        assertEquals(listOf(true), changes)
        locked = false; compose.waitForIdle()
        compose.onNodeWithTag("vk-phone-only").performClick()
        assertEquals(listOf(true, false), changes)
        assertTrue(PhoneOnly.mayChange(true, locked = true)); assertFalse(PhoneOnly.mayChange(false, locked = true)); assertTrue(PhoneOnly.mayChange(false, locked = false))
    }

    @Test fun `the panel passes the lock state from the keyboard session to the pill`() {
        val input = PanelInput(StudioState(), null, FieldPolicy(), micGranted = true, keyguardLocked = true)
        assertTrue(KeyboardPanel.map(input).keyguardLocked)
        assertFalse(KeyboardPanel.map(input.copy(keyguardLocked = false)).keyguardLocked)
    }

    @Test fun `Settings and the Speech flow screen explain how the two switches relate`() {
        assertTrue(PhoneOnly.RELATIONSHIP.contains("stricter") && PhoneOnly.RELATIONSHIP.contains("overrides"))
        val step = FlowStep("sp", addedAt = 1, model = "w")
        val p = ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true)
        assertEquals("Ready" to false, stepStatus(compose.activity, step, p, "", cloudAllowed = false, phoneReady = true))
        assertEquals("Skipped, on this phone only" to false, stepStatus(compose.activity, step, p, "", cloudAllowed = true, phoneReady = true, phoneOnly = true))
        assertEquals("Ready" to false, stepStatus(compose.activity, FlowStep(PHONE_TARGET, addedAt = 0), null, "", true, true, phoneOnly = true))
        assertTrue(compose.activity.getString(R.string.po_help).contains("Backups you turned on still go to your Google account, encrypted with your password"))
    }

    // Pictures for the eye

    private fun home(dark: Boolean, on: Boolean) {
        readyModel()
        compose.activity.appPrefs().edit().putString("appearance", if (dark) "Dark" else "Light").commit()
        PhoneOnly.set(compose.activity, on)
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val history = TranscriptRepository(compose.activity, TranscriptStore(TranscriptDatabase(compose.activity, "po-shot-${java.util.UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        compose.setContent { BabbleFlowApp(compose.activity, "home", history) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("phone-only-card").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("phone-only-card").assertIsDisplayed()
        if (on) compose.onNodeWithText(PhoneOnly.STAYS).assertIsDisplayed()
        capture("home-phone-only-${if (on) "on" else "off"}-${if (dark) "dark" else "light"}")
    }

    @Test fun homeOffLight() = home(false, false)
    @Test fun homeOnLight() = home(false, true)
    @Test fun homeOffDark() = home(true, false)
    @Test fun homeOnDark() = home(true, true)

    private fun keyboard(dark: Boolean, on: Boolean) {
        PhoneOnly.set(compose.activity, on)
        compose.setContent {
            BabbleFlowTheme(dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.BottomCenter) {
                    val live by PhoneOnly.state.collectAsState()
                    VoiceKeyboardPanel(
                        PanelUi(PanelMode.LISTENING, StatusId.HINT_TAP, mic = MicAction.STOP, timer = "0:08", level = .5f, showDiscard = true, enter = send),
                        PanelActions(), phoneOnly = live, onPhoneOnly = { PhoneOnly.set(compose.activity, it) },
                    )
                }
            }
        }
        compose.onNodeWithTag("vk-phone-only").assertIsDisplayed()
        capture("keyboard-phone-only-${if (on) "on" else "off"}-${if (dark) "dark" else "light"}")
    }

    @Test fun keyboardOffLight() = keyboard(false, false)
    @Test fun keyboardOnLight() = keyboard(false, true)
    @Test fun keyboardOffDark() = keyboard(true, false)
    @Test fun keyboardOnDark() = keyboard(true, true)
}
