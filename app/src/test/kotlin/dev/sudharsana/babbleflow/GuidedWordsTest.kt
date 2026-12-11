package dev.sudharsana.babbleflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * S5: no sentence shown on the guided speech screens (service list, confirm, server code dialog) may use a word that stays behind Advanced,
 * except "connection" as the noun for a saved service and "Advanced, Speech flow" as the path name.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GuidedWordsTest {
    private val app: Context get() = ApplicationProvider.getApplicationContext()

    private val bannedWords = listOf("flow", "step", "provider", "model id", "endpoint", "fallback")

    private fun checkStrings(strings: List<String>) {
        val allowedPhrases = listOf("Advanced, Speech flow")
        for (raw in strings) {
            var cleaned = raw
            for (phrase in allowedPhrases) {
                cleaned = cleaned.replace(phrase, "", ignoreCase = true)
            }
            for (word in bannedWords) {
                val pattern = Regex("""\b${Regex.escape(word)}\b""", RegexOption.IGNORE_CASE)
                assertTrue("Guided string '$raw' contains banned word '$word'", !pattern.containsMatchIn(cleaned))
            }
        }
    }

    @Test fun `guided speech screens use no word that stays behind Advanced`() {
        val strings = listOf(
            app.getString(R.string.settings_speech_choice_cloud),
            app.getString(R.string.speech_other_service),
            app.getString(R.string.speech_use_title, "OpenRouter"),
            app.getString(R.string.speech_use_confirm),
            app.getString(R.string.flowscr_join_dismiss_not_now),
            app.getString(R.string.flowscr_join_body_first, "Groq", "api.groq.com"),
            app.getString(R.string.flowscr_join_body_first_private, "My GPU server", "gpu.example.org"),
            app.getString(R.string.flowscr_join_body_first_gemini, "Google Gemini", "generativelanguage.googleapis.com"),
            app.getString(R.string.use_chip_passes_on, "OpenRouter"),
            app.getString(R.string.speech_use_private_skip),
            app.getString(R.string.speech_use_private_use),
            app.getString(R.string.speech_use_switches_off, "Groq"),
            app.getString(R.string.share_sheet_block_phone_only),
            app.getString(R.string.speech_cloud_off_line),
            app.getString(R.string.flowscr_err_add),
            app.getString(R.string.flow_reason_setup, "Groq"),
            app.getString(R.string.l10n_srv_paste_title),
            app.getString(R.string.l10n_srv_paste_hidden),
            app.getString(R.string.l10n_srv_paste_field),
            app.getString(R.string.l10n_srv_import_code),
            app.getString(R.string.l10n_srv_invalid_code),
            app.getString(R.string.server_code_https_only),
            app.getString(R.string.server_code_by_hand),
        )
        checkStrings(strings)
    }

    @Test fun `the guard catches a banned word outside the allowed path name`() {
        var caught = false
        try {
            checkStrings(listOf("Your speech flow has one step."))
        } catch (_: AssertionError) {
            caught = true
        }
        assertTrue("Expected GuidedWordsTest guard to reject banned words", caught)
    }
}
