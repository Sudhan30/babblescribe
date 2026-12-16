package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.SetupStep
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The notification, dictionary and component literals come from resources, in the phone's language, with stored values unchanged. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "es-w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocalisedLiteralsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity

    @Test fun `download messages follow the language and the stored value stays English`() {
        val cancelled = DownloadState.Error(DownloadMessages.CANCELLED, DownloadFailure.CANCELLED)
        assertEquals("Download cancelled", cancelled.message)
        assertEquals(c.getString(R.string.download_cancelled), DownloadMessages.text(c, cancelled))
        assertNotEquals("Download cancelled", DownloadMessages.text(c, cancelled))
        assertEquals(c.getString(R.string.download_failed), DownloadMessages.text(c, DownloadState.Error(DownloadMessages.FAILED)))
        // A message the table does not know is never shown as written (ADR-018 rule 7): the failure kind says what to tell the person.
        assertEquals(c.getString(R.string.download_failed), DownloadMessages.text(c, DownloadState.Error("HTTP 404")))
    }

    @Test fun `the meeting space line is in the phone's language`() {
        val reserve = Problems.MIN_FREE_BYTES
        val line = MeetingSpace.line(c, reserve + (3 * 3600 + 40 * 60 + 59) * MeetingSpace.BYTES_PER_SECOND)
        assertEquals(c.getString(R.string.meeting_space_hm, 3, 40), line)
        assertFalse(line.startsWith("About"))
        assertEquals(c.getString(R.string.meeting_space_full), MeetingSpace.line(c, Long.MAX_VALUE))
    }

    @Test fun `the model download notification is localised`() {
        val n = ModelDownloadHost.ongoing(c)
        assertEquals(c.getString(R.string.model_download_finishing), n.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
        assertNotEquals("Finishing up", n.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
    }

    @Test fun `the dictionary helper documents the word bar aliases syntax`() {
        assertTrue(c.getString(R.string.dictionary_editor_helper).contains("|"))
        compose.setContent { BabbleFlowTheme(false) { DictionaryEditorDialog(emptyList(), {}, {}) } }
        compose.onNodeWithText(c.getString(R.string.dictionary_editor_title)).assertExists()
        compose.onNodeWithText(c.getString(R.string.dictionary_editor_helper)).assertExists()
    }

    @Test fun `the secret field icon says Show then Hide for any secret`() {
        compose.setContent { BabbleFlowTheme(false) { FormField("Password", "x", {}, secret = true) } }
        compose.onNodeWithContentDescription(c.getString(R.string.secret_show)).performClick()
        compose.onNodeWithContentDescription(c.getString(R.string.secret_hide)).assertExists()
        assertNotEquals("Show key", c.getString(R.string.secret_show))
    }

    @Test fun `Learn more and its state are localised`() {
        compose.setContent { BabbleFlowTheme(false) { LearnMoreSettings("detail") } }
        val node = compose.onNodeWithText(c.getString(R.string.learn_more))
        assertEquals(c.getString(R.string.state_collapsed), node.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        node.performClick()
        assertEquals(c.getString(R.string.state_expanded), node.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        compose.onNodeWithText("detail").assertExists()
    }

    @Test fun `a setup step says Done or Not done in the phone's language`() {
        compose.setContent { BabbleFlowTheme(false) { SetupStep(1, "Microphone", "s", done = true) } }
        assertEquals(c.getString(R.string.step_state_done), compose.onNodeWithText("Microphone").fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
    }
}
