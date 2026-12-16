package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.sudharsana.babbleflow.ui.components.AppTopBar
import dev.sudharsana.babbleflow.ui.components.DisclosureRow
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * What a screen reader gets from the shared components: page titles are headings, a tappable row is a button, a disclosure row says whether it is
 * open, and a top bar's back arrow always comes with a description in the phone's language.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedSemanticsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val isHeading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
    private val hasButtonRole = SemanticsMatcher("has the button role") { it.config.getOrNull(SemanticsProperties.Role) == Role.Button }
    private val hasNoRole = SemanticsMatcher.keyNotDefined(SemanticsProperties.Role)

    @Test fun `the top bar title is a heading`() {
        compose.setContent { BabbleFlowTheme(false) { AppTopBar("Page title") } }
        compose.onNodeWithText("Page title").assert(isHeading)
    }

    @Test fun `a back arrow without a description is refused`() {
        try {
            compose.setContent { BabbleFlowTheme(false) { AppTopBar("Page title", onBack = {}) } }
            compose.waitForIdle()
            fail("A top bar with a back arrow and no description must be refused")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("back arrow"))
        } catch (expected: RuntimeException) {
            // Compose may wrap the failure; look for the require message down the cause chain.
            var cause: Throwable? = expected
            while (cause != null && cause !is IllegalArgumentException) cause = cause.cause
            assertTrue("expected the require to fire, got $expected", cause?.message.orEmpty().contains("back arrow"))
        }
    }

    @Test fun `a back arrow with a description is announced by it`() {
        val c = compose.activity
        val label = c.getString(R.string.routes_back_to, c.getString(R.string.routes_back_settings))
        compose.setContent { BabbleFlowTheme(false) { AppTopBar("Page title", onBack = {}, backDescription = label) } }
        compose.onNodeWithContentDescriptionText(label)
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteractionsProvider.onNodeWithContentDescriptionText(label: String) =
        onNode(SemanticsMatcher("content description $label") {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }).assertIsDisplayed()

    @Test fun `a tappable row is a button and a plain row has no role`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                ListRow("Tappable", Modifier.testTag("tappable"), onClick = {})
                ListRow("Plain", Modifier.testTag("plain"))
            }
        }
        compose.onNodeWithTag("tappable").assert(hasButtonRole)
        compose.onNodeWithTag("plain").assert(hasNoRole)
    }

    @Test fun `a disclosure row says whether it is expanded and follows the toggle`() {
        val c = compose.activity
        val expandedText = c.getString(R.string.state_expanded)
        val collapsedText = c.getString(R.string.state_collapsed)
        compose.setContent {
            BabbleFlowTheme(false) {
                var open by remember { mutableStateOf(false) }
                DisclosureRow("Advanced", expanded = open, onToggle = { open = !open }, modifier = Modifier.testTag("disclosure"))
            }
        }
        val row = compose.onNodeWithTag("disclosure")
        row.assert(hasButtonRole)
        row.assert(SemanticsMatcher("collapsed") { it.config.getOrNull(SemanticsProperties.StateDescription) == collapsedText })
        row.performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("disclosure")
            .assert(SemanticsMatcher("expanded") { it.config.getOrNull(SemanticsProperties.StateDescription) == expandedText })
    }

    /** The page has no headline of its own: the top bar title is the page heading, and with no top bar the first section label is one. */
    @Test fun `the Insights page opens on a heading`() {
        val c = compose.activity
        c.appPrefs().edit().clear().commit()
        compose.setContent { BabbleFlowTheme(false) { InsightsScreen(c, c.appPrefs(), emptyList(), 0, false, "", {}) } }
        // The sections are worked out on another thread, so wait for the first one.
        val activity = c.getString(R.string.insx_activity).uppercase()
        compose.waitUntilIdling { compose.onAllNodesWithText(activity).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(activity).assert(isHeading)
    }

    @Test fun `the Backup headline is a heading`() {
        val c = compose.activity
        c.appPrefs().edit().clear().commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "shared-semantics-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val keys = object : BackupKeyStore {
            var value = ""
            override fun read() = value
            override fun write(key: String) { value = key }
        }
        val controller = BackupViewModel(c, history, keys)
        compose.setContent { BabbleFlowTheme(false) { BackupScreen(c, controller) } }
        compose.onNodeWithText(c.getString(R.string.l10n_bk_headline)).assert(isHeading)
        // The page's other text stays plain text.
        compose.onNodeWithText(c.getString(R.string.l10n_bk_intro)).assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Heading))
    }
}
