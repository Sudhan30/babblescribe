package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The generated speech screen puts its button labels in the phone's language (Spanish here), never in English. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "es-w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpeechJobsLocaleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity

    @Test fun `a saved job offers the Spanish check button and no English one`() {
        val stored = JSONObject().put("id", "job1").put("text", "hola").put("language", "es").put("status", "queued").put("created_at", 1L)
            .put("voice_id", "v").put("server", "https://x.example")
        compose.setContent { SpeechJobs(c, speechOn = true, loadJobs = { listOf(stored) }) }
        compose.waitUntilIdling { compose.onAllNodesWithText("hola").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Comprobar o descargar").assertExists()
        compose.onAllNodesWithText("Check or download").assertCountEquals(0)
        compose.onAllNodesWithText("Download again").assertCountEquals(0)
    }

    @Test fun `the Generate speech button is Spanish`() {
        compose.setContent { SpeakButton(c, "hola") }
        compose.waitForIdle()
        compose.onNodeWithText("Generar voz").assertExists()
        compose.onAllNodesWithText("Generate speech").assertCountEquals(0)
    }

    @Test fun `the button labels follow their state`() {
        assertEquals("Poniendo la voz en cola…", c.getString(speakButtonLabel(true)))
        assertEquals("Generar voz", c.getString(speakButtonLabel(false)))
        assertEquals("Descargar de nuevo", c.getString(fetchButtonLabel(true)))
        assertEquals("Comprobar o descargar", c.getString(fetchButtonLabel(false)))
        assertEquals("Compartir la voz generada", c.getString(R.string.l10n_st_sj_share_chooser))
        assertNotEquals("Pair with this job’s original server", c.getString(R.string.l10n_st_sj_pair_original))
    }
}
