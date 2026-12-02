package dev.sudharsana.babbleflow

import android.content.Context
import android.content.Intent
import android.content.IntentSender
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

/** Delete all notes can delete the Google backups too, and what happens is always shown (G9 audit L2). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class HistoryGoogleDeleteTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private class Cloud(var outcome: String? = null) : CloudBackup {
        var deletes = 0
        override val ui: StateFlow<CloudBackupUi> = MutableStateFlow(CloudBackupUi(CloudBackupMode.ON, "me@example.com"))
        override fun refresh() {}
        override fun connect(scope: CoroutineScope, launchResolution: (IntentSender, Long) -> Unit) {}
        override fun resolutionResult(scope: CoroutineScope, data: Intent?, flow: Long) {}
        override fun disconnect(scope: CoroutineScope) {}
        override suspend fun deleteBackupsAndWait(): String? { deletes++; return outcome }
    }

    private fun show(cloud: CloudBackup?) {
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "hist-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        compose.setContent {
            androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                HistorySettingsScreen(app, app.appPrefs(), repo, emptyList(), googleBackup = cloud)
            }
        }
    }
    private fun open() { compose.onAllNodes(hasText("Delete all notes")).onFirst().performScrollTo().performClick() }
    private fun confirm() { compose.onAllNodes(hasText("Delete all notes")).onLast().performClick(); compose.waitForIdle() }
    /** The clear runs on an IO thread and its message reaches the paused main looper only when the test idles it, so wait for the message instead of asserting at once. */
    private fun shown(text: String) {
        compose.waitUntilIdling { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text).performScrollTo().assertIsDisplayed()
    }

    @Test fun `without the Google backup there is no extra question`() {
        show(null); open()
        compose.onNodeWithText("Also delete my Google backups").assertDoesNotExistCompat()
    }

    @Test fun `ticking the box deletes the Google backups too and says so`() {
        val cloud = Cloud(); show(cloud); open()
        compose.onNodeWithText("Your Google backups still hold these notes until 3 more backups run. Delete them from Google now too?").assertIsDisplayed()
        compose.onNodeWithText("Also delete my Google backups").performClick()
        confirm()
        shown("Notes cleared. Your Google backups were deleted.")
        assertEquals(1, cloud.deletes)
    }

    @Test fun `without the box the Google backups are left alone`() {
        val cloud = Cloud(); show(cloud); open(); confirm()
        shown("Notes cleared")
        assertEquals(0, cloud.deletes)
    }

    @Test fun `a refusal or an error is shown on this screen, never skipped silently`() {
        val cloud = Cloud("A backup or another change is running. Wait for it to finish, then delete the backups in Settings, Backup and restore.")
        show(cloud); open()
        compose.onNodeWithText("Also delete my Google backups").performClick()
        confirm()
        shown("Notes cleared. A backup or another change is running. Wait for it to finish, then delete the backups in Settings, Backup and restore.")
        assertEquals(1, cloud.deletes)
    }

    @Test fun `the Google backups box is a full 48dp row`() {
        show(Cloud()); open()
        val checkbox = androidx.compose.ui.test.SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Checkbox)
        val node = compose.onAllNodes(checkbox).onFirst().fetchSemanticsNode()
        val heightDp = node.size.height / compose.activity.resources.displayMetrics.density
        assertTrue("the row is at least 48dp tall: $heightDp", heightDp >= 47.5f)
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteraction.assertDoesNotExistCompat() = this.assertDoesNotExist()
}
