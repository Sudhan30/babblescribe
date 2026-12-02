package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PhoneAndroid
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** Design review D-009, D-010, D-015 and D-018: wording and states that must match what the screen actually does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DesignReviewWordingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity

    @Before fun setup() { app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit() }

    // D-009

    @Test fun `the Polishing switch says Turn off only while it is on`() {
        PolishFlows.setEnabled(app, true)
        compose.setContent { BabbleFlowTheme(false) { PolishingSettingsScreen(app, app.appPrefs(), 0) {} } }
        compose.onNodeWithText("Turn off to keep your words as you said them").assertExists()
        compose.onNodeWithText("Off. Your words are kept as you said them.").assertDoesNotExist()
    }

    @Test fun `the Polishing switch describes the off state when it is off`() {
        PolishFlows.setEnabled(app, false)
        compose.setContent { BabbleFlowTheme(false) { PolishingSettingsScreen(app, app.appPrefs(), 0) {} } }
        compose.onNodeWithText("Off. Your words are kept as you said them.").assertExists()
        compose.onNodeWithText("Turn off to keep your words as you said them").assertDoesNotExist()
    }

    // D-010

    @Test fun `the step count matches the numbered list and the optional part is not numbered`() {
        val p = SetupProgress(microphone = false, notifications = false, notificationsNeeded = true, accessibility = false, model = false, modelName = "")
        compose.setContent { BabbleFlowTheme(false) { SetupContent(p) } }
        compose.onNodeWithText("0 of 3 steps done.").assertExists()
        listOf("1", "2", "3").forEach { compose.onNodeWithText(it).assertExists() }
        compose.onAllNodesWithText("4").assertCountEquals(0)
        compose.onNodeWithText("OPTIONAL").assertExists()
        compose.onNodeWithText("Dictate in other apps").performScrollTo().assertIsDisplayed()
    }

    // D-015

    @Test fun `the TextTools writing connection row opens the chooser, not the Connections list`() {
        compose.setContent { BabbleFlowTheme(false) { TextTools(app, "um hello there", {}, privateSession = false) } }
        compose.onNodeWithText("Choose a writing connection").performClick()
        compose.onNodeWithText(app.getString(R.string.l10n_su_w_title)).assertExists()
    }

    @Test fun `TextTools no longer starts the Connections activity`() {
        val dir = listOf("src/main/kotlin/dev/sudharsana/babbleflow", "app/src/main/kotlin/dev/sudharsana/babbleflow").map(::File).first { it.isDirectory }
        val source = File(dir, "TextTools.kt").readText()
        assertFalse(source.contains("ProviderSettingsActivity"))
        assertTrue(source.contains("WritingConnectionChooser("))
    }

    @Test fun `the backup copy mentions Google Drive only where Google Drive backup exists`() {
        val hasDrive = flavorCloudBackup(app) != null
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val history = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "wording-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val controller = BackupViewModel(app, history, object : BackupKeyStore { var v = ""; override fun read() = v; override fun write(key: String) { v = key } })
        compose.setContent { BabbleFlowTheme(false) { BackupScreen(app, controller) } }
        val intro = if (hasDrive) app.getString(R.string.l10n_bk_file_intro, BackupNames.BACKUP_EXTENSION) else app.getString(R.string.l10n_bk_file_intro_local)
        compose.onNodeWithText(intro).performScrollTo().assertExists()
        if (!hasDrive) {
            assertFalse(intro.contains("Google Drive"))
            assertFalse(app.getString(R.string.l10n_bk_file_learn_local).contains("Google Drive"))
            assertFalse(app.getString(R.string.l10n_bk_file_written_local).contains("Google Drive"))
            assertFalse(app.getString(R.string.settings_more_backup_none_local).contains("Google Drive"))
        }
    }

    // D-018

    @Test fun `a disabled First Run card carries its reason as its state and cannot be clicked`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                ChoiceCard(FirstRunChoice.PHONE, dev.sudharsana.babbleflow.ui.components.SectionTone.CAPTURE, Icons.Rounded.PhoneAndroid, "On my phone", "Not supported on this device", enabled = false) {}
            }
        }
        val card = compose.onNodeWithTag("first-run-card-phone")
        val clickable = compose.onNode(hasClickAction() and hasAnyDescendant(hasText("On my phone")), useUnmergedTree = true)
        clickable.assertIsNotEnabled()
        assertEquals("Not supported on this device", clickable.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        card.assertExists()
    }

    @Test fun `an enabled First Run card has no state description`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                ChoiceCard(FirstRunChoice.PHONE, dev.sudharsana.babbleflow.ui.components.SectionTone.CAPTURE, Icons.Rounded.PhoneAndroid, "On my phone", "Fast", enabled = true) {}
            }
        }
        val clickable = compose.onNode(hasClickAction() and hasAnyDescendant(hasText("On my phone")), useUnmergedTree = true)
        clickable.assertIsEnabled()
        assertNull(clickable.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
    }

    // D-012

    @Test fun `the language sheet title is a heading`() {
        compose.setContent { BabbleFlowTheme(false) { LanguageSheet({}, {}) } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-search").fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and hasText(app.getString(R.string.polish_add_language)), useUnmergedTree = true).assertExists()
    }
}
