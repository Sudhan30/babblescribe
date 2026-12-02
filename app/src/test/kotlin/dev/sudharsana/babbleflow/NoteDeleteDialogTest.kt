package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import org.junit.Assert.assertEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteDeleteDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show(offerServer: Boolean, refusal: DeleteRefusal? = null, shared: Boolean = false, ticked: Boolean = false, waits: Boolean = false, unchecked: Boolean = false) = compose.setContent {
        BabbleFlowTheme(false) { NoteDeleteDialog(offerServer, ticked, refusal, true, {}, {}, {}, sharedAudio = shared, serverWaits = waits, uncheckedAudio = unchecked) }
    }
    private fun text(id: Int) = compose.activity.getString(id)

    @Test fun `the server checkbox shows for a synced take and its warning with it`() {
        val synced = VoiceRecording("x", 1, 48000, serverUrl = "http://s", syncedChunks = 1)
        show(offerServer = NoteDeletion.offerServer(synced, "http://s", true))
        compose.onNodeWithText(text(R.string.delete_note_body)).assertIsDisplayed()
        compose.onNodeWithTag("delete-also-server").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.delete_note_also_server)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.delete_note_server_profiles)).assertIsDisplayed()
    }

    @Test fun `the server checkbox is absent for a take with no server copy`() {
        show(offerServer = NoteDeletion.offerServer(VoiceRecording("x", 1, 48000), null, true))
        compose.onNodeWithText(text(R.string.delete_note_body)).assertIsDisplayed()
        compose.onAllNodesWithTag("delete-also-server").assertCountEquals(0)
        compose.onAllNodesWithTag("delete-refusal").assertCountEquals(0)
    }

    @Test fun `a running take shows the stop first message`() {
        show(offerServer = false, refusal = DeleteRefusal.Busy)
        compose.onNodeWithText(text(R.string.delete_note_busy)).assertIsDisplayed()
    }

    @Test fun `an unpaired server shows the pair first message`() {
        show(offerServer = true, refusal = DeleteRefusal.ServerNotPaired)
        compose.onNodeWithText(text(R.string.delete_server_not_paired)).assertIsDisplayed()
    }

    @Test fun `shared audio hides the server checkbox and says the audio stays`() {
        show(offerServer = true, shared = true)
        compose.onAllNodesWithTag("delete-also-server").assertCountEquals(0)
        compose.onNodeWithText(text(R.string.delete_note_shared_audio)).assertIsDisplayed()
    }

    @Test fun `a ticked server delete says it waits under On this phone only`() {
        show(offerServer = true, ticked = true, waits = true)
        compose.onNodeWithText(text(R.string.delete_note_server_waits)).assertIsDisplayed()
    }

    @Test fun `the waiting line is absent when the switch is off or the box is not ticked`() {
        show(offerServer = true, ticked = true, waits = false)
        compose.onAllNodesWithTag("delete-server-waits").assertCountEquals(0)
    }

    @Test fun `audio kept only because a note could not be read says so and hides the server checkbox`() {
        show(offerServer = true, unchecked = true)
        compose.onAllNodesWithTag("delete-also-server").assertCountEquals(0)
        compose.onNodeWithText(text(R.string.delete_note_unchecked_audio)).assertIsDisplayed()
        compose.onAllNodesWithTag("delete-shared-audio").assertCountEquals(0)
    }

    private fun showState(enabled: Boolean, working: Boolean, onDismiss: () -> Unit = {}) = compose.setContent {
        BabbleFlowTheme(false) { NoteDeleteDialog(false, false, null, enabled, {}, {}, onDismiss, working = working) }
    }

    @Test fun `Delete stays off until the recording facts have loaded`() {
        showState(enabled = false, working = false)
        compose.onNodeWithText(text(R.string.delete)).assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.delete_note_keep)).assertIsEnabled()
    }

    @Test fun `Delete is on once the facts have loaded`() {
        showState(enabled = true, working = false)
        compose.onNodeWithText(text(R.string.delete)).assertIsEnabled()
    }

    @Test fun `while a delete runs Delete and Keep are off`() {
        showState(enabled = true, working = true)
        compose.onNodeWithText(text(R.string.delete)).assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.delete_note_keep)).assertIsNotEnabled()
    }

    @Test fun `while a delete runs system Back does not dismiss the dialog`() {
        var dismissed = 0
        showState(enabled = true, working = true) { dismissed++ }
        compose.runOnUiThread { org.robolectric.shadows.ShadowDialog.getLatestDialog().onBackPressed() }
        compose.waitForIdle()
        assertEquals(0, dismissed)
    }

    @Test fun `when idle system Back dismisses`() {
        var dismissed = 0
        showState(enabled = true, working = false) { dismissed++ }
        compose.runOnUiThread { org.robolectric.shadows.ShadowDialog.getLatestDialog().onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, dismissed)
    }
}
