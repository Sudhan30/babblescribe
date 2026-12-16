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

    private fun checkStrings(strings: List<String>) {
        for (raw in strings) {
            val bad = GuidedWords.firstBannedWord(raw)
            assertTrue("Guided string '$raw' contains banned word '$bad'", bad == null)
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
            // Plain key form (S7): fixed list of lines, buttons, and the eight preset notes.
            app.getString(R.string.prv_api_key),
            app.getString(R.string.get_key_from, "OpenRouter"),
            app.getString(R.string.paste_key),
            app.getString(R.string.sign_in_with_openrouter),
            app.getString(R.string.paste_key_pasted, "sk-or-…a1f3"),
            app.getString(R.string.paste_key_check_anyway),
            app.getString(R.string.paste_key_empty),
            app.getString(R.string.key_shape_looks_like, "Groq"),
            app.getString(R.string.key_shape_mismatch, "OpenRouter"),
            app.getString(R.string.paste_key_nothing_sent),
            app.getString(R.string.paste_key_other_address, "Deepgram"),
            app.getString(R.string.prv_connecting),
            app.getString(R.string.key_check_works),
            app.getString(R.string.key_check_rejected),
            app.getString(R.string.key_check_could_not),
            app.getString(R.string.key_check_phone_only),
            app.getString(R.string.paste_key_again),
            app.getString(R.string.sign_in_again),
            app.getString(R.string.sign_in_failed),
            app.getString(R.string.l10n_su_g_continue),
        ) + guidedSpeechPresets().map { PresetNotes.text(app, it) }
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
