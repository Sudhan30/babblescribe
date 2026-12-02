package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Appearance setting shows its three choices in the phone's language but stores them as the fixed words "System", "Light" and
 * "Dark" in every language. The app shell reads the stored word, so a stored label such as "Светлое" would silently fall back to
 * System after a language change or a backup restore.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class AppearanceStoredValueTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity

    @Before fun reset() {
        c.appPrefs().edit().clear().commit()
    }

    /** Clicks each chip by its on-screen label and checks what reached the preferences. */
    private fun pickEachAndCheckStored(system: String, light: String, dark: String) {
        compose.setContent { BabbleFlowTheme(false) { AppearanceChooser(c, c.appPrefs()) } }
        for ((label, stored) in listOf(light to "Light", dark to "Dark", system to "System")) {
            compose.onNodeWithText(label).performClick()
            compose.waitForIdle()
            assertEquals("choosing \"$label\" must store the fixed word", stored, c.appPrefs().getString("appearance", null))
        }
    }

    @Test fun `the stored values are exactly System, Light and Dark`() {
        assertEquals(listOf("System", "Light", "Dark"), AppearanceChoice.STORED)
        assertEquals("appearance", AppearanceChoice.PREF)
    }

    @Test fun `the chips are tagged and report the stored value, not the label`() {
        compose.setContent { BabbleFlowTheme(false) { AppearanceChooser(c, c.appPrefs()) } }
        compose.onNodeWithTag("settings-appearance").assertIsDisplayed()
        compose.onNodeWithText("Dark").performClick()
        assertEquals("Dark", c.appPrefs().getString("appearance", null))
    }

    @Test fun english() = pickEachAndCheckStored("System", "Light", "Dark")
    @Config(qualifiers = "es-w412dp-h892dp-xhdpi") @Test fun spanish() = pickEachAndCheckStored("Sistema", "Claro", "Oscuro")
    @Config(qualifiers = "fr-w412dp-h892dp-xhdpi") @Test fun french() = pickEachAndCheckStored("Système", "Clair", "Sombre")
    @Config(qualifiers = "it-w412dp-h892dp-xhdpi") @Test fun italian() = pickEachAndCheckStored("Sistema", "Chiaro", "Scuro")
    @Config(qualifiers = "ja-w412dp-h892dp-xhdpi") @Test fun japanese() = pickEachAndCheckStored("システム", "ライト", "ダーク")
    @Config(qualifiers = "pt-rBR-w412dp-h892dp-xhdpi") @Test fun portuguese() = pickEachAndCheckStored("Sistema", "Claro", "Escuro")
    @Config(qualifiers = "ru-w412dp-h892dp-xhdpi") @Test fun russian() = pickEachAndCheckStored("Системное", "Светлое", "Тёмное")
    @Config(qualifiers = "tr-w412dp-h892dp-xhdpi") @Test fun turkish() = pickEachAndCheckStored("Sistem", "Açık", "Koyu")
    @Config(qualifiers = "zh-rCN-w412dp-h892dp-xhdpi") @Test fun chinese() = pickEachAndCheckStored("跟随系统", "浅色", "深色")
}
