package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * Plain words and a next step for the error and status lines of screens the redesign does not rebuild. Japanese and Russian cannot be mistaken for the
 * English source, so a line that is still English there fails. The English cases pin the new sentences, the merged "could not finish" key and the
 * trace word that the simple by default design reuses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlainWordsErrorLinesTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private fun notEnglish(label: String, text: String) = assertTrue("$label is still English: $text", text.any { it.code > 0x2FF })
    private val stat = LatencyStat("g1", "speech", 10, 1200, 3400)
    private val errorLines = listOf(
        R.string.note_switch_failed, R.string.studio_head_error, R.string.l10n_fin_c_bk_something_wrong, R.string.empty_response,
        R.string.recordings_action_failed,
    )

    @Test fun `in English each error line says what happened and then what to do`() {
        errorLines.forEach { id ->
            val text = c.getString(id)
            assertTrue("$text has no next step", text.endsWith("Try again.") || text.endsWith("Try again below."))
        }
        assertEquals("The service sent back nothing. Try again.", c.getString(R.string.empty_response))
    }

    @Test fun `the plan failed line names the action that retries and both constants match it`() {
        val text = c.getString(R.string.tdy_plan_failed)
        assertEquals("Could not check where this goes. Open the note again.", text)
        assertEquals(text, TidyRun.PLAN_FAILED)
        assertEquals(text, RewriteRun.PLAN_FAILED)
        assertEquals(text, TidyRun.PLAN_FAILED.let { userText(c, it) })
    }

    @Test fun `in English the status lines use plain words`() {
        assertEquals("This phone cannot run this model", c.getString(R.string.phone_unavailable_abi))
        assertEquals("Invalid setup code. Copy the whole code again.", c.getString(R.string.l10n_srv_invalid_code))
        assertFalse(c.getString(R.string.l10n_srv_manage_learn).contains("endpoint"))
        assertEquals("My GPU server had a problem. Try again later.", c.getString(R.string.l10n_srv_vs_http))
        assertEquals("median 1.2 s · most within 3.4 s · 10 calls", UsageFormat(Locale.US).latency(c, stat))
    }

    @Test fun `the trace keeps the setup problem words the design reuses and the other words are plain`() {
        assertEquals("setup problem", failureLabel(c, "BAD_REQUEST"))
        assertEquals("took too long or sent nothing usable", failureLabel(c, "DEADLINE_OR_BAD_RESPONSE"))
        assertEquals("stopped for an unknown reason", failureLabel(c, "something else"))
        assertEquals("could not be used here", skipLabel(c, "something else"))
    }

    @Test fun `the three could not finish keys became one`() {
        listOf("na_action_failed", "lo_pit_failed").forEach { assertEquals("$it is gone", 0, c.resources.getIdentifier(it, "string", c.packageName)) }
        assertEquals("Could not finish this action. Try again.", RuntimeException("x").userProblem(c))
    }

    @Test @Config(qualifiers = "ja") fun `in Japanese the error and status lines are in Japanese`() {
        (errorLines + listOf(R.string.tdy_plan_failed, R.string.phone_unavailable_abi, R.string.l10n_srv_invalid_code, R.string.l10n_srv_manage_learn, R.string.l10n_srv_vs_http))
            .forEach { notEnglish("string $it", c.getString(it)) }
        listOf("BAD_REQUEST", "DEADLINE_OR_BAD_RESPONSE", "something else").forEach { notEnglish("the trace word $it", failureLabel(c, it)) }
        notEnglish("the skip word", skipLabel(c, "something else"))
        notEnglish("the stored plan failed line", userText(c, TidyRun.PLAN_FAILED))
        notEnglish("the fallback problem", RuntimeException("x").userProblem(c))
    }

    @Test @Config(qualifiers = "ja") fun `in Japanese the server line has no leftover placeholder and the latency line fills its numbers`() {
        assertFalse(c.getString(R.string.l10n_srv_vs_http).contains("%"))
        val line = UsageFormat(Locale.JAPAN).latency(c, stat)
        assertFalse(line, line.contains("p95") || line.contains("%"))
        assertTrue(line, line.contains("1.2 s") && line.contains("3.4 s") && line.contains("10"))
    }

    @Test @Config(qualifiers = "ru") fun `in Russian the latency line fills its numbers and says most, not p95`() {
        val line = UsageFormat(Locale("ru")).latency(c, stat)
        assertFalse(line, line.contains("p95") || line.contains("%"))
        assertTrue(line, line.contains("большинство") && line.contains("3,4 s"))
        assertFalse(c.getString(R.string.l10n_srv_vs_http).contains("%"))
    }
}
