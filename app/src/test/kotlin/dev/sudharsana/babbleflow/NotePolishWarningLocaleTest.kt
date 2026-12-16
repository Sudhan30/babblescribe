package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * The note page shows the polishing notice a take stored. The row holds the frozen English key (ADR 0018, rule 5); the page reads it in the phone's
 * language, so a phone set to Japanese never shows the English sentence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotePolishWarningLocaleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private val app get() = compose.activity
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesHistoryCipher { key }
    private lateinit var repo: TranscriptRepository

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "npw-${UUID.randomUUID()}.db"), cipher), null,
            NoteVersions(NoteVersionDatabase(app, "npv-${UUID.randomUUID()}.db"), cipher))
    }

    private fun show(warning: String) {
        val entry = TranscriptEntry(id = "note-w", text = "um hello there", original = "um hello there", title = "W", cleanupOutcome = "raw_fallback", cleanupWarning = warning)
        runBlocking { assertTrue(repo.save(entry, repo.policy())) }
        compose.setContent { BabbleFlowTheme(false) { NotePage(app, repo, listOf(entry), entry.id, {}, {}) } }
        compose.awaitNotePageSettled()
    }
    private fun onPage(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Test fun `in English the stored key reads as the plain message`() {
        show(PolishNotices.BUSY)
        val plain = "Polishing did not get an answer in time. Try again in a moment. Your words are kept as they were."
        assertEquals(plain, app.getString(R.string.tdy_polish_no_answer))
        compose.waitUntilIdling { onPage(plain) }
        assertTrue(!onPage(PolishNotices.BUSY))
    }

    @Test @Config(qualifiers = "ja-w412dp-h892dp-xhdpi") fun `in Japanese the same stored English key reads in Japanese`() {
        show(PolishNotices.BUSY)
        val ja = app.getString(R.string.tdy_polish_no_answer)
        assertTrue(ja, ja.any { it.code > 0x2FF })
        compose.waitUntilIdling { onPage(ja) }
        assertTrue(!onPage(PolishNotices.BUSY))
    }
}
