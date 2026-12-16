package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class AdvancedSettingsScreenTest {
    @get:Rule val arm = ArmDeviceRule()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val navigated = mutableListOf<String>()

    @Before fun reset() {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        navigated.clear()
    }

    private fun show() {
        compose.setContent { BabbleFlowTheme(false) { AdvancedSettingsScreen(c, c.appPrefs(), 0) { navigated += it } } }
    }

    private fun speech(id: String, name: String, host: String = "$id.example.com") =
        ProviderProfile(id, name, "speech", "transcription", "https://$host/v1", "model-$id", allowNoKey = true)

    private fun st(target: String) = FlowStep(target, addedAt = 1, model = "model-$target")

    @Test fun `the writing connection notice names the place where the Writing row really is`() {
        val text = c.getString(R.string.command_choose_writing_connection)
        val path = listOf(R.string.routes_title_settings, R.string.settings_more_advanced_title, R.string.routes_title_writing).map { c.getString(it) }
        assertEquals(path, path.sortedBy { text.indexOf(it) })
        assertTrue(text, path.all { text.contains(it) })
        assertEquals(listOf(Routes.SETTINGS), Routes.destination(Routes.ADVANCED).parents)
        show()
        compose.onNodeWithText(c.getString(R.string.routes_title_writing)).performScrollTo().performClick()
        assertEquals(listOf(Routes.WRITING), navigated)
    }

    @Test fun `every row opens its route`() {
        show()
        val rows = listOf(
            "Speech flow" to Routes.FLOW,
            "Models on this phone" to Routes.MODELS,
            "Speaker labels" to Routes.SPEAKER_FLOW,
            "Polishing flow" to Routes.POLISH_FLOW,
            "Writing" to Routes.WRITING,
            "Connections" to Routes.PROVIDERS,
            "My GPU server" to Routes.SERVER,
            "Usage" to Routes.USAGE,
        )
        for ((title, route) in rows) {
            compose.onNodeWithText(title).performScrollTo().performClick()
            assertEquals(route, navigated.last())
        }
        assertEquals(rows.map { it.second }, navigated)
    }

    @Test fun `Personal voice row shows only in a build that has it`() {
        show()
        val nodes = compose.onAllNodesWithTag("settings-personal-voice").fetchSemanticsNodes()
        assertEquals(Distribution.personalVoice, nodes.isNotEmpty())
        if (Distribution.personalVoice) {
            compose.onNodeWithTag("settings-personal-voice").performScrollTo().performClick()
            assertEquals(listOf(Routes.PERSONAL_VOICE), navigated)
        }
    }

    @Test fun `speed up on phone switch writes preference`() {
        show()
        assertTrue(SpeedFlags.enabled(c.appPrefs()))
        compose.onNodeWithTag("settings-speed-on-phone").performScrollTo().performClick()
        assertFalse(SpeedFlags.enabled(c.appPrefs()))
        compose.onNodeWithTag("settings-speed-on-phone").performScrollTo().performClick()
        assertTrue(SpeedFlags.enabled(c.appPrefs()))
    }

    @Test fun `Phone and my server only switch stores both ways even when first cloud step has no key`() {
        FakeAndroidKeyStore.install()
        try {
            c.saveConnection(ProviderProfile("keyed", "Keyed", "speech", "transcription", "https://keyed.example.com/v1", "model-keyed"), "k")
            c.saveConnection(speech("alpha", "Alpha"), "")
            SpeechFlows.save(c, SpeechFlow(steps = listOf(st("keyed"), st("alpha"))))
            SecureKeyStorage.saveProfileApiKey(c, "keyed", "")
            show()
            compose.onNodeWithText("Phone and my server only").performScrollTo().performClick()
            assertFalse(SpeechFlows.load(c).cloudAllowed)
            compose.onNode(hasText("Phone and my server only") and isToggleable()).assertIsOn()
            compose.onNodeWithText("Phone and my server only").performScrollTo().performClick()
            assertTrue(SpeechFlows.load(c).cloudAllowed)
            assertEquals(listOf("keyed", "alpha"), SpeechFlows.load(c).steps.map { it.target })
        } finally { FakeAndroidKeyStore.remove() }
    }

    @Test fun `failed setter shows the line and leaves the switch where it was`() {
        SpeechFlows.load(c)
        val unreadable = "{\"version\":3,\"steps\":[],\"cloud_allowed\":true}"
        c.appPrefs().edit().putString(SpeechFlows.KEY, unreadable).commit()
        show()
        compose.onNodeWithText("Phone and my server only").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(unreadable, c.appPrefs().getString(SpeechFlows.KEY, null))
        compose.onNode(hasText("Phone and my server only") and isToggleable()).assertIsOff()
        compose.onNodeWithText("Could not save the change on this phone. Try again.").assertExists()
    }

    @Test fun `switch starts on when the flow already has it`() {
        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        show()
        compose.onNode(hasText("Phone and my server only") and isToggleable()).assertIsOn()
    }

    @Test fun `page holds no readable English literal in Kotlin`() {
        val dir = listOf("src/main/kotlin/dev/sudharsana/babbleflow", "app/src/main/kotlin/dev/sudharsana/babbleflow").map(::File).first { it.isDirectory }
        val phrase = Regex(""""[A-Z][^"$\\]*[a-z] [a-z][^"]*"""")
        val hits = File(dir, "AdvancedSettingsScreen.kt").readLines().withIndex()
            .filter { (_, line) -> !line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/**") } }
            .filter { (_, line) -> phrase.containsMatchIn(line.substringBefore(" // ")) }
            .map { (i, line) -> "AdvancedSettingsScreen.kt:${i + 1}: ${line.trim()}" }
        assertTrue("move these into values*/strings.xml:\n${hits.joinToString("\n")}", hits.isEmpty())
    }
}
