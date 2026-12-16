package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The dictation breakdown sheet puts its titles, summary, step lines, reason words and cost lines in the phone's language (Spanish here), never in English. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "es-w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DictationBreakdownLocaleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val run = "run-es-1"

    private val entry = TranscriptEntry(
        id = "note-1", createdAt = 1_762_309_920_000L, text = "x", original = "x", durationMs = 12_000, recognitionMs = 3200, textProcessingMs = 1100,
        stopToSpeechMs = 900, stopToPolishedMs = 1500,
        speechSteps = listOf(SpeechStepRow(1, 1, "ElevenLabs", "scribe_v1", SpeechStepRow.OK, null, null, 3200, 12_000, false)),
        polishSteps = listOf(PolishStepRow("Anthropic", "m", PolishStepRow.OK, null, 2, "an1")), usageRunId = run,
    )
    private val call = UsageCall(run, "speech", "el1", "elevenlabs", "CLOUD", "scribe_v1", "ok", 3000, audioMs = 12_000, costMicros = 420_000, costSource = "reported")

    private val english = listOf("Speech", "Polishing", "Calls and cost", "Recording length", "Total time", "Total cost", "Stop to text", "Stop to polished", "Loading")

    // The section headings are drawn in capitals and each summary row is one merged node whose texts are the label and the value.
    private fun heading(id: Int) = c.getString(id).uppercase(java.util.Locale.getDefault())

    @Test fun `section titles and summary labels are the Spanish resources and no English literal is shown`() {
        compose.setContent { DictationBreakdownSheet(c, entry, {}, {}, loadCalls = { listOf(call) }) }
        compose.waitUntilIdling { compose.onAllNodesWithText(c.getString(R.string.l10n_set_usage_loading), substring = true).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("breakdown-costs").assertExists()
        for (id in listOf(R.string.routes_title_speech, R.string.routes_title_polishing, R.string.l10n_st_bd_calls_cost)) {
            compose.onNodeWithText(heading(id)).assertExists()
        }
        for (id in listOf(R.string.l10n_st_bd_length, R.string.l10n_st_bd_total_time, R.string.l10n_st_bd_total_cost, R.string.l10n_st_bd_stop_text, R.string.l10n_st_bd_stop_polished)) {
            compose.onNodeWithText(c.getString(id)).assertExists()
        }
        assertEquals(
            listOf("VOZ", "PULIDO", "LLAMADAS Y COSTO"),
            listOf(R.string.routes_title_speech, R.string.routes_title_polishing, R.string.l10n_st_bd_calls_cost).map { heading(it) },
        )
        for (word in english) {
            compose.onAllNodesWithText(word).assertCountEquals(0)
            compose.onAllNodesWithText(word.uppercase(), substring = true).assertCountEquals(0)
        }
    }

    @Test fun `the total time and total cost values are Spanish`() {
        compose.setContent { DictationBreakdownSheet(c, entry, {}, {}, loadCalls = { listOf(call) }) }
        compose.waitUntilIdling { compose.onAllNodesWithText(c.getString(R.string.l10n_set_usage_loading), substring = true).fetchSemanticsNodes().isEmpty() }
        // Look only inside the summary card: the step lines have their own tests below.
        fun inSummary(text: String) = compose.onAllNodes(hasText(text, substring = true) and hasAnyAncestor(hasTestTag("breakdown-summary")))
        inSummary("(voz ").assertCountEquals(1)
        inSummary("pulido ").assertCountEquals(1)
        inSummary("informado por el servicio").assertCountEquals(1)
        for (word in listOf("speech ", "polishing ", "reported by the service")) inSummary(word).assertCountEquals(0)
    }

    @Test fun `a dictation with no recorded numbers and no link shows Spanish values and the Spanish cost note`() {
        val old = entry.copy(durationMs = 0, recognitionMs = null, textProcessingMs = null, usageRunId = null)
        compose.setContent { DictationBreakdownSheet(c, old, {}, {}, loadCalls = { emptyList() }) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("breakdown-cost-note").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText(c.getString(R.string.insx_fig_not_recorded)).assertCountEquals(2)
        compose.onAllNodesWithText(c.getString(R.string.l10n_st_bd_not_known)).assertCountEquals(1)
        compose.onNodeWithTag("breakdown-cost-note").assertTextEquals(c.getString(R.string.l10n_st_bd_no_link))
        assertEquals("Sin registrar", c.getString(R.string.insx_fig_not_recorded))
        assertEquals("No se conoce", c.getString(R.string.l10n_st_bd_not_known))
        for (word in listOf("Not recorded", "Not known")) compose.onAllNodesWithText(word).assertCountEquals(0)
        compose.onAllNodesWithText("This dictation was saved", substring = true).assertCountEquals(0)
    }

    @Test fun `a linked dictation with no stored call rows shows the Spanish no rows note`() {
        compose.setContent { DictationBreakdownSheet(c, entry, {}, {}, loadCalls = { emptyList() }) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("breakdown-cost-note").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("breakdown-cost-note").assertTextEquals(c.getString(R.string.l10n_st_bd_no_rows, c.getString(R.string.notes_delete_all), c.getString(R.string.l10n_set_usage_clear_button)))
        compose.onAllNodesWithText("No call record is stored", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("Not known").assertCountEquals(0)
    }

    @Test fun `while the calls load the total cost shows the Spanish loading word`() {
        compose.setContent { DictationBreakdownSheet(c, entry, {}, {}, loadCalls = { kotlinx.coroutines.awaitCancellation() }) }
        compose.waitForIdle()
        compose.onNodeWithText(c.getString(R.string.l10n_set_usage_loading)).assertExists()
        compose.onAllNodesWithText("Loading").assertCountEquals(0)
    }

    private val englishFragments = listOf(
        "Model:", "Result:", "Time taken", "Audio length", "Cost:", "Credits:", " call", "Skipped", "Failed", "Cancelled", "Rejected", "took over", "take over",
        "Polished", "Done", "may have been", "not known", "not recorded", "Part ", "Parts ", "reported by the service", "estimated", "Waited", "cooling",
    )

    private fun spanishCall(feature: String = "speech", conn: String = "el1", kind: String = "elevenlabs", status: String = "ok", failure: String? = null,
                            cost: Long? = null, source: String = "none", credits: Long? = null, maybePaid: Boolean = false, tokens: Boolean = false) =
        UsageCall(run, feature, conn, kind, "CLOUD", "scribe_v1", status, 3000, failure = failure, audioMs = 12_000, inputTokens = if (tokens) 10 else null,
            outputTokens = if (tokens) 20 else null, costMicros = cost, credits = credits, costSource = source, maybePaid = maybePaid)

    private fun step(from: Int, to: Int, profile: String, outcome: String, failure: String? = null, maybePaid: Boolean = false) =
        SpeechStepRow(from, to, profile, "m1", outcome, failure, null, 800, 12_000, maybePaid)

    @Test fun `the step lines and the cost lines are Spanish and no English line is built`() {
        val rich = entry.copy(
            speechSteps = listOf(
                step(1, 1, "OpenRouter", SpeechStepRow.FAILED, "RATE_LIMITED"), step(1, 1, "ElevenLabs", SpeechStepRow.OK),
                step(2, 3, "Deepgram", SpeechStepRow.FAILED, "KEY_REJECTED", maybePaid = true), step(4, 4, "Sarvam", SpeechStepRow.SKIPPED, "setup_phone"),
                step(5, 5, "Sarvam", SpeechStepRow.SKIPPED, "model_language"), step(6, 6, "Sarvam", SpeechStepRow.FAILED, "NO_LANGUAGE_MODEL"),
                step(7, 7, "Sarvam", SpeechStepRow.WAITED),
            ),
            polishSteps = listOf(
                PolishStepRow("Anthropic", "m", PolishStepRow.OK, null, 2, "an1"), PolishStepRow("Gemini", "m", PolishStepRow.SKIPPED, "cooling", 0, ""),
                PolishStepRow("OpenAI", "m", PolishStepRow.SKIPPED, "skipped_for_run", 0, ""),
            ),
        )
        val calls = listOf(
            spanishCall(cost = 420_000, source = "reported", tokens = true, credits = 120), spanishCall(cost = 420_000, source = "reported", tokens = true, credits = 120),
            spanishCall(conn = "gpu", kind = "paired"), spanishCall(status = "failed", failure = "KEY_REJECTED", conn = "or1", kind = "openai_compatible"),
            spanishCall(status = "cancelled", conn = "or2", kind = "openai_compatible"), spanishCall(status = "rejected", conn = "or3", kind = "openai_compatible"),
            spanishCall(conn = "an2", kind = "anthropic", cost = 50_000, source = "estimated"), spanishCall(conn = "an3", kind = "anthropic", maybePaid = true, cost = 10_000, source = "estimated"),
            spanishCall(conn = "an4", kind = "anthropic", maybePaid = true), spanishCall(conn = "an5", kind = "anthropic"),
        )
        val x = DictationBreakdown.build(c, rich, calls, mapOf("el1" to "ElevenLabs"), java.util.Locale("es"), java.util.TimeZone.getTimeZone("UTC"))
        val lines = (x.speech + x.polish + x.costs.orEmpty()).flatMap { it.lines }
        val titles = (x.speech + x.polish + x.costs.orEmpty()).map { it.title }
        for (want in listOf(
            "Modelo: m1", "Resultado: OpenRouter: ocupado, ElevenLabs tomó el relevo", "Resultado: Listo",
            "Resultado: Deepgram: clave rechazada, ningún otro paso pudo tomar el relevo, puede que se haya cobrado",
            "Resultado: Omitido, no hay un modelo listo, revisa Modelos", "Resultado: Omitido, el modelo no cubre este idioma",
            "Resultado: Sarvam: No hay modelo de voz para este idioma, ningún otro paso pudo tomar el relevo", "Resultado: Esperó, tu servidor estaba ocupado",
            "Resultado: Se pulieron 2 secciones", "Resultado: Omitido, en pausa tras haber estado ocupado", "Resultado: Omitido, excluido durante el resto de esta ejecución tras un problema",
            "Tiempo empleado: sin registrar", "2 llamadas", "1 llamada", "Tokens: 20 de entrada, 40 de salida", "Créditos: aprox. 240", "Falló, clave rechazada", "Cancelado", "Rechazado",
            "Costo: se ejecuta en tu propio equipo", "Costo: no se conoce", "Costo: puede que se haya cobrado",
        )) assertTrue("missing the Spanish line: $want", want in lines)
        assertTrue(lines.any { it.startsWith("Duración del audio: ") })
        assertTrue(lines.any { it.startsWith("Tiempo empleado: ") && !it.endsWith("sin registrar") })
        assertTrue(lines.any { it.startsWith("Costo: ") && it.endsWith(", informado por el servicio") })
        assertTrue(lines.any { it.startsWith("Costo: aprox. ") && it.endsWith(", estimado") })
        assertTrue(lines.any { it.startsWith("Costo: puede que se haya cobrado, aprox. ") })
        assertTrue("Parte 1, OpenRouter" in titles && "Partes 2 a 3, Deepgram" in titles && "Voz, ElevenLabs" in titles)
        for (text in lines + titles) for (word in englishFragments) assertFalse("English '$word' in '$text'", text.contains(word))
    }

    @Test fun `the sheet shows the Spanish step and cost lines and not the English ones`() {
        compose.setContent { DictationBreakdownSheet(c, entry, {}, {}, loadCalls = { listOf(call) }) }
        compose.waitUntilIdling { compose.onAllNodesWithText(c.getString(R.string.l10n_set_usage_loading), substring = true).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("breakdown-costs").assertExists()
        for (text in listOf("Modelo: scribe_v1", "Resultado: Listo", "Resultado: Se pulieron 2 secciones", "1 llamada", "Parte 1, ElevenLabs")) {
            assertTrue("not shown: $text", compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty())
        }
        for (text in listOf("Result: Done", "Time taken", "Audio length", "Cost:", "Part 1", "1 call", "Polished", "reported by the service")) {
            compose.onAllNodesWithText(text, substring = true).assertCountEquals(0)
        }
    }
}
