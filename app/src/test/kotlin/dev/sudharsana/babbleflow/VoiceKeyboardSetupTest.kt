package dev.sudharsana.babbleflow

import android.Manifest
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.provider.Settings
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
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
import java.util.UUID
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceKeyboardSetupTest {
    @get:org.junit.Rule val arm = ArmDeviceRule()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private val ours = ComponentName("dev.sudharsana.babbleflow", "dev.sudharsana.babbleflow.VoiceKeyboardService")

    @Before fun setup() {
        val c = compose.activity
        c.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        File(c.filesDir, "models").deleteRecursively()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "vk-setup-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
    }

    private fun installModel() {
        val c = compose.activity
        val model = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
        ModelDownloader.modelDir(c, model).apply {
            mkdirs()
            File(this, "base-tokens.txt").writeText("a 0"); File(this, "base-encoder.int8.onnx").writeText("encoder"); File(this, "base-decoder.int8.onnx").writeText("decoder")
        }
        c.appPrefs().edit().putBoolean("use_local", true).putString("model_name", model.archive).commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun capture(name: String, dark: Boolean) {
        compose.waitForIdle()
        val file = File("../artifacts/screenshots", "$name-${if (dark) "dark" else "light"}.png")
        compose.runOnIdle {
            val view = WindowInspector.getGlobalWindowViews().lastOrNull { it.isShown && it.width > 0 } ?: compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            file.parentFile!!.mkdirs()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(file.length() > 5_000)
    }

    // Status ------------------------------------------------------------------------------------------------

    @Test fun `status is off until enabled, then current only when it is the default keyboard`() {
        assertEquals(ImeStatus.OFF, ImeStatus.of(false, ours.flattenToShortString(), ours))
        assertEquals(ImeStatus.ENABLED, ImeStatus.of(true, null, ours))
        assertEquals(ImeStatus.ENABLED, ImeStatus.of(true, "com.other.keyboard/.Ime", ours))
        assertEquals(ImeStatus.CURRENT, ImeStatus.of(true, ours.flattenToShortString(), ours))
        assertEquals(ImeStatus.CURRENT, ImeStatus.of(true, ours.flattenToString(), ours))
    }

    @Test fun `a fresh install reports the keyboard off and the settings summary says how to turn it on`() {
        assertEquals(ImeStatus.OFF, ImeSetup.status(compose.activity))
        assertEquals("Off · turn it on in Android settings", voiceKeyboardSummary(compose.activity, ImeStatus.OFF))
        assertEquals("On · switch with the keyboard button", voiceKeyboardSummary(compose.activity, ImeStatus.ENABLED))
        assertEquals("Your current keyboard", voiceKeyboardSummary(compose.activity, ImeStatus.CURRENT))
        // Gboard and Samsung Keyboard do not open this keyboard from their mic key (ADR 0001), so no status line promises it.
        assertEquals("On. Switch to it with the keyboard button.", compose.activity.getString(R.string.l10n_su_kbd_on))
        assertEquals("Off · turn it on in Android settings", settingsSummary(compose.activity, compose.activity.appPrefs()).voiceKeyboard)
    }

    @Test fun `the optional other apps step is neither counted as done nor in the total`() {
        val none = SetupProgress(true, true, true, false, true, "Whisper Base")
        assertEquals(3, none.done); assertEquals(3, none.total)
        assertEquals(3, none.copy(voiceKeyboard = true).done)
        assertEquals(3, none.copy(accessibility = true, voiceKeyboard = true).done)
        assertFalse(none.otherApps); assertTrue(none.copy(voiceKeyboard = true).otherApps); assertTrue(none.copy(accessibility = true).otherApps)
        val old = SetupProgress(true, true, false, false, true, "x")
        assertEquals(2, old.total); assertEquals(2, old.done)
        assertEquals(0, SetupProgress(false, false, true, false, false, "").done)
        assertEquals(2, SetupProgress(true, false, true, true, true, "x", voiceKeyboard = true).done)
    }

    // The card and the Setup line show while the keyboard is still off, so they describe it: it has space, delete, enter and switch keys, but no letters.
    @Test fun `the off state describes a keyboard with no letter keys`() {
        assertEquals("A voice keyboard: tap the mic and speak. No letter keys.", compose.activity.getString(R.string.home_other_keyboard_note))
        assertEquals("Off. A voice keyboard: tap the mic and speak. No letter keys, no Accessibility needed.", compose.activity.getString(R.string.l10n_su_kbd_off))
    }

    // Screens -----------------------------------------------------------------------------------------------

    @Test fun `the Typing step has a voice keyboard section that opens Android keyboard settings and an auto return switch`() {
        compose.setContent { BabbleFlowApp(compose.activity, "typing", history) }
        compose.onNodeWithText("Off · turn it on in Android settings").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Return to my keyboard after inserting").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Floating mic").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Voice keyboard", useUnmergedTree = true).performScrollTo().performClick()
        assertEquals(Settings.ACTION_INPUT_METHOD_SETTINGS, shadowOf(compose.activity).nextStartedActivity.action)
        assertTrue(compose.activity.appPrefs().getBoolean("voice_keyboard_auto_return", true))
        compose.onNodeWithText("Return to my keyboard after inserting").performScrollTo().performClick()
        assertFalse(compose.activity.appPrefs().getBoolean("voice_keyboard_auto_return", true))
    }

    @Test fun `setup offers both ways to dictate in other apps, each with its own button`() {
        shadowOf(compose.activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        compose.setContent { BabbleFlowApp(compose.activity, "setup", history) }
        compose.onNodeWithText("2 of 3 steps done.").assertIsDisplayed()
        compose.onNodeWithText("Dictate in other apps").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Floating mic (Accessibility)").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Open Accessibility settings").assertIsDisplayed()
        compose.onNodeWithText("Turn on voice keyboard").performScrollTo().performClick()
        assertEquals(Settings.ACTION_INPUT_METHOD_SETTINGS, shadowOf(compose.activity).nextStartedActivity.action)
        capture("setup-other-apps", false)
    }

    @Test fun `home offers other apps dictation once, only when setup is complete and both are off`() {
        val c = compose.activity
        val none = StudioState()
        val score = WeeklyScorecard.calculate(emptyList())
        assertFalse(homeState(c, c.appPrefs(), score, none, "", emptyList(), microphone = true).otherApps)
        installModel()
        assertTrue(homeState(c, c.appPrefs(), score, none, "", emptyList(), microphone = true).otherApps)
        assertFalse(homeState(c, c.appPrefs(), score, none, "", emptyList(), microphone = false).otherApps)
        c.appPrefs().edit().putBoolean("other_apps_offer_dismissed", true).commit()
        assertFalse(homeState(c, c.appPrefs(), score, none, "", emptyList(), microphone = true).otherApps)
    }

    @Test fun `home card leads to setup and not now dismisses it`() {
        installModel()
        compose.setContent { BabbleFlowApp(compose.activity, "home", history) }
        compose.onNodeWithText("DICTATE IN OTHER APPS").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("A voice keyboard: tap the mic and speak. No letter keys.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Uses Accessibility").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Not now").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(compose.activity.appPrefs().getBoolean("other_apps_offer_dismissed", false))
        compose.onNodeWithText("DICTATE IN OTHER APPS").assertDoesNotExist()
    }

    private fun homeCard(dark: Boolean) {
        compose.setContent {
            BabbleFlowTheme(dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    HomeContent(HomeUiState(step = null, speech = "Whisper Base", language = "English", otherApps = true))
                }
            }
        }
        compose.onNodeWithText("DICTATE IN OTHER APPS").assertIsDisplayed()
        capture("home-other-apps", dark)
    }

    @Test fun homeCardLight() = homeCard(false)
    @Test fun homeCardDark() = homeCard(true)

    @Test fun `the keyboard settings activity ignores every extra`() {
        runCatching { androidx.work.WorkManager.initialize(compose.activity, androidx.work.Configuration.Builder().build()) }
        val hostile = android.content.Intent(compose.activity, VoiceKeyboardSettingsActivity::class.java)
            .putExtra("screen", "providers").putExtra("tab", 2)
        val controller = org.robolectric.Robolectric.buildActivity(VoiceKeyboardSettingsActivity::class.java, hostile).create()
        val activity = controller.get()
        assertTrue(activity.intent.extras == null || activity.intent.extras!!.isEmpty)
        controller.newIntent(android.content.Intent().putExtra("screen", "server"))
        assertTrue(activity.intent.extras == null || activity.intent.extras!!.isEmpty)
        assertEquals("typing", requestedScreen("typing", activity.intent))
        controller.pause().stop().destroy()
    }
}
