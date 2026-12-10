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

    @Test fun `a saved job shows its state in Spanish and a state the app does not know as unknown`() {
        fun job(status: String) = JSONObject().put("id", "job-$status").put("text", "hola").put("language", "es").put("status", status).put("created_at", 1L)
            .put("voice_id", "v").put("server", "https://x.example")
        val jobs = listOf(job("queued"), job("complete"), job("surprise"), job("pending"))
        compose.setContent { SpeechJobs(c, speechOn = true, loadJobs = { jobs }) }
        compose.waitUntilIdling { compose.onAllNodesWithText("hola").fetchSemanticsNodes().size == 4 }
        compose.onNodeWithText("Sintética · es · en cola").assertExists()
        compose.onNodeWithText("Sintética · es · completada").assertExists()
        compose.onNodeWithText("Sintética · es · desconocida").assertExists()
        compose.onNodeWithText("Sintética · es · pendiente").assertExists()
        for (english in listOf("queued", "complete", "surprise", "pending", "unknown")) compose.onAllNodesWithText(english, substring = true).assertCountEquals(0)
    }

    @Test fun `every state the app knows has its own Spanish word`() {
        val words = (KNOWN_JOB_STATUSES + "pending").map { c.getString(jobStatusLabel(it)) }
        assertEquals(words.toSet().size, words.size)
        assertEquals(c.getString(R.string.l10n_st_sj_status_unknown), c.getString(jobStatusLabel("")))
        for (state in KNOWN_JOB_STATUSES + "pending") assertNotEquals(state, c.getString(jobStatusLabel(state)))
    }

    @Test fun `the Generate speech button is Spanish`() {
        compose.setContent { SpeakButton(c, "hola") }
        compose.waitForIdle()
        compose.onNodeWithText("Generar voz").assertExists()
        compose.onAllNodesWithText("Generate speech").assertCountEquals(0)
    }

    @Test fun `the speech screen shows a refused request in Spanish while On this phone only is on`() {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        Connections.pairServer(c, "My GPU", "https://gpu.example.com", "", false, "whisper-large-v3", "auto", allowNoKey = true)
        PhoneOnly.set(c, true)
        try {
            compose.setContent { SpeakButton(c, "hola") }
            compose.waitUntilIdling { compose.onAllNodesWithText(c.getString(R.string.phone_only_refused)).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithText(PhoneOnly.REFUSED).assertCountEquals(0)
            assertNotEquals(PhoneOnly.REFUSED, c.getString(R.string.phone_only_refused))
        } finally { PhoneOnly.set(c, false) }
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
