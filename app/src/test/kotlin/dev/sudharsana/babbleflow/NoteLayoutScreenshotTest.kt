@file:Suppress("ViewModelConstructorInComposable")

package dev.sudharsana.babbleflow

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * The owner review set for the note page (finished look PR 8): top, bottom with the dock, the Tools sheet and the More options menu, in English
 * light and dark and in Russian light, each at a real font scale of 1.15. Each image draws the activity and then every window opened over it, so
 * the sheet and the menu render over the page. Written to ../artifacts/screenshots/note/ (the committed set is copied from there).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi", fontScale = 1.15f)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteLayoutScreenshotTest {
    @get:org.junit.Rule val nightModeReset = NightModeReset()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesHistoryCipher { key }
    private lateinit var repo: TranscriptRepository
    private lateinit var store: VoiceRecordingStore
    private lateinit var controller: StudioController
    private val storeField get() = VoiceRecordingStore::class.java.getDeclaredField("instance").apply { isAccessible = true }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "nls-h-${UUID.randomUUID()}.db"), cipher), null,
            NoteVersions(NoteVersionDatabase(app, "nls-v-${UUID.randomUUID()}.db"), cipher))
        store = VoiceRecordingStore(File(app.cacheDir, "nls-${UUID.randomUUID()}"), cipher); storeField.set(null, store)
        controller = StudioController(app, repo, { error("no mic") }, StudioSpeechProcessor { _, _ -> StudioText("x") }, { error("unused") }, { true })
    }
    @After fun cleanup() { controller.close(); storeField.set(null, null); store.root.deleteRecursively() }

    private fun show(dark: Boolean) {
        val id = UUID.randomUUID().toString(); store.create(id, 16000); store.append(id, TestPcm.speech1s()); store.update(store.get(id).copy(status = "complete"))
        val note = TranscriptEntry(
            id = id, title = "Q3 roadmap", recordingId = id, createdAt = 1_700_000_000_000L, durationMs = 84_000,
            text = "Draft the Q3 roadmap note. Three themes, an owner for each, and what we are dropping this quarter.\n\n" +
                "Keep the tone direct and send it to the leads before Friday. Ask Priya for the budget line and Tom for the hiring plan.\n\n" +
                "Open questions: do we merge the two onboarding projects, who owns the pricing review, and can the mobile launch move to the second month? " +
                "Book thirty minutes with each lead next week and bring the draft.\n\n" +
                "Last, thank the team for the last quarter. The numbers are good and the notes from the customer calls are worth reading before the planning meeting.",
            original = "draft the q3 roadmap note three themes an owner for each and what we are dropping this quarter",
            provider = "My GPU", model = "whisper-large-v3",
        )
        runBlocking { repo.save(note, repo.policy()) }
        compose.setContent {
            BabbleFlowTheme(dark) {
                Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars)) {
                    NotePage(app, repo, listOf(note), note.id, {}, {}, controller = StudioViewModel(controller, false))
                }
            }
        }
        compose.waitUntilIdling { compose.onAllNodesWithTag("transcribe-again").fetchSemanticsNodes().isNotEmpty() }
    }

    /** Draws the activity window and every window opened over it, each at its own place. */
    private fun capture(name: String) {
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.runOnIdle {
            val views = WindowInspector.getGlobalWindowViews().filter { it.isShown && it.width > 0 }
            val base = views.first()
            val bitmap = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val origin = IntArray(2).also { base.getLocationOnScreen(it) }
            views.forEach { v ->
                val at = IntArray(2).also { v.getLocationOnScreen(it) }
                canvas.save(); canvas.translate((at[0] - origin[0]).toFloat(), (at[1] - origin[1]).toFloat()); v.draw(canvas); canvas.restore()
            }
            val file = File("../artifacts/screenshots/note/$name.png")
            file.parentFile!!.mkdirs()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            assertTrue(file.length() > 5_000)
        }
    }

    private fun scrollPageToEnd() {
        val page = compose.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag("transcript-title")))
        repeat(4) { page.performTouchInput { swipeUp() } }
        compose.waitForIdle()
    }

    private fun set(tag: String, dark: Boolean) {
        show(dark)
        capture("$tag-top")
        scrollPageToEnd()
        capture("$tag-bottom-dock")
        compose.onNodeWithTag("dock-tools").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-tools-sheet").fetchSemanticsNodes().isNotEmpty() }
        capture("$tag-tools-sheet")
        // Back inside the sheet's own window, as the contract test does.
        val root = compose.onNodeWithTag("note-tools-sheet").fetchSemanticsNode().root as android.view.View
        compose.runOnUiThread { root.findViewTreeOnBackPressedDispatcherOwner()!!.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-tools-sheet").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("note-more").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("menu-delete").fetchSemanticsNodes().isNotEmpty() }
        capture("$tag-more-options")
    }

    @Test fun `english light`() = set("en-light", false)
    @Test fun `english dark`() = set("en-dark", true)
    @Config(qualifiers = "ru-w412dp-h892dp-xhdpi", fontScale = 1.15f)
    @Test fun `russian light`() = set("ru-light", false)
}
