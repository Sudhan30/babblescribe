package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator

/** An Appearance change or a rotation recreates the activity; unsaved edits in the note editor must survive it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteEditorRecreateTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository

    @Before fun setup() {
        val c = compose.activity
        c.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "recreate-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        runBlocking { history.save(TranscriptEntry(id = "a", createdAt = System.currentTimeMillis() - 20, title = "Alpha plan", text = "alpha body words", languages = setOf("en")), history.policy()) }
    }

    private fun waitText(text: String) = compose.waitUntilIdling {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun `unsaved text and title survive a recreation`() {
        val tester = StateRestorationTester(compose)
        tester.setContent { BabbleFlowApp(compose.activity, "home", history) }
        waitText("Alpha plan")
        compose.onNodeWithText("Alpha plan").performClick()
        waitText("alpha body words")
        compose.onNodeWithTag("transcript-text").performTextReplacement("edited body words")
        compose.onNodeWithTag("transcript-title").performTextReplacement("Edited title")
        compose.waitForIdle()
        tester.emulateSavedInstanceStateRestore()
        waitText("edited body words")
        compose.onNodeWithTag("transcript-title").assertTextContains("Edited title")
        assertTrue(compose.onAllNodesWithText("alpha body words").fetchSemanticsNodes().isEmpty())
    }
}
