package dev.sudharsana.babbleflow

import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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

/** Settings status lines tell the truth: the real service state, the real speech route, and On this phone only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsStatusAccuracyTest {
    @get:org.junit.Rule val arm = ArmDeviceRule()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        PhoneOnly.install(app)
        service(false)
    }
    @After fun off() { PhoneOnly.reset(); bindPhoneOnlyOff() }

    private fun service(on: Boolean) = Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        if (on) "${app.packageName}/dev.sudharsana.babbleflow.DictationOverlayService" else "")
    private fun cloudSpeechFirst() {
        app.saveConnection(ProviderProfile("sp", "Cloudy", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true), "")
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")), cloudAllowed = true))
    }
    private fun cloudPolishFirst() {
        app.saveConnection(ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true), "")
        PolishFlows.choose(app, true, "or", "m")
    }

    @Test fun `the Speech line follows the flow, not the old use_local mirror`() {
        app.appPrefs().edit().putBoolean("use_local", true).commit()
        cloudSpeechFirst()
        val s = settingsSummary(app, app.appPrefs())
        // A server on the user's own network first is the mixed state (table row 18): no card is marked and the line is the server's name.
        assertEquals("Cloudy · Detect automatically", s.speech)
        assertTrue(s.providers, s.providers.startsWith("Cloudy · "))
    }

    @Test fun `a service on a public address is My cloud key, whatever the old use_local mirror says`() {
        app.appPrefs().edit().putBoolean("use_local", true).commit()
        app.saveConnection(ProviderProfile("pub", "Cloudy", "speech", "transcription", "https://api.example.com/v1", "w", allowNoKey = true), "")
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep("pub", addedAt = 1, model = "w")), cloudAllowed = true))
        val s = settingsSummary(app, app.appPrefs())
        assertEquals("My cloud key · Cloudy · Detect automatically", s.speech)
        assertTrue(s.providers, s.providers.startsWith("Cloudy · "))
    }

    @Test fun `under On this phone only polishing reads paused when no phone step is left`() {
        cloudPolishFirst()
        assertEquals("Polishing on", settingsSummary(app, app.appPrefs()).providers.substringAfter(" · "))
        PhoneOnly.set(app, true)
        val s = settingsSummary(app, app.appPrefs())
        assertEquals("Paused while On this phone only is on", s.polishing)
        assertEquals("Polishing paused", s.providers.substringAfter(" · "))
    }

    @Test fun `the Polishing flow screen shows the override note and skips cloud steps under On this phone only`() {
        cloudPolishFirst()
        PhoneOnly.set(app, true)
        compose.setContent { BabbleFlowTheme(false) { PolishFlowScreen(app, 0, emptyList()) {} } }
        compose.onNodeWithTag("polish-phone-only-note").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Skipped, on this phone only", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test fun `the Polishing flow screen has no override note and runs cloud steps when the switch is off`() {
        cloudPolishFirst()
        compose.setContent { BabbleFlowTheme(false) { PolishFlowScreen(app, 0, emptyList()) {} } }
        compose.onNodeWithTag("polish-phone-only-note").assertDoesNotExist()
        compose.onNodeWithText("Skipped, on this phone only", substring = true).assertDoesNotExist()
    }

    @Test fun `Typing says the floating mic is off and its action opens the disclosure, never Android settings`() {
        compose.setContent { BabbleFlowTheme(false) { TypingSettingsScreen(app, app.appPrefs(), 0) {} } }
        compose.onNodeWithText("Off · turn on in Android settings").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Floating mic").performScrollTo().performClick()
        compose.onNodeWithText(compose.activity.getString(AccessibilityDisclosure.TITLE)).assertIsDisplayed()
        assertNull("nothing opens before the user agrees", shadowOf(app).nextStartedActivity)
    }

    @Test fun `Typing shows the pause switch only while the service is on`() {
        service(true)
        compose.setContent { BabbleFlowTheme(false) { TypingSettingsScreen(app, app.appPrefs(), 0) {} } }
        compose.onNodeWithText("On · appears while a keyboard is open").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Off · turn on in Android settings").assertDoesNotExist()
    }
}
