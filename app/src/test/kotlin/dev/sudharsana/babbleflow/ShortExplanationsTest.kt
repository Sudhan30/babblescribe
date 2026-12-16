package dev.sudharsana.babbleflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShortExplanationsTest {
    private val keys = listOf(
        R.string.l10n_set_models_learn,
        R.string.l10n_bk_includes_body,
        R.string.l10n_bk_file_learn,
        R.string.l10n_bk_delete_body,
        R.string.l10n_bk_start_over_body,
        R.string.l10n_fin_c_bk_incomplete,
        R.string.l10n_fin_c_bk_key_files,
        R.string.l10n_fin_c_bk_superseded,
        R.string.snippets_privacy_note,
        R.string.insy_cl_note,
        R.string.insx_footer,
        R.string.insy_vocab_note,
    )

    @Test fun `shortened explanation strings stay at 25 words or fewer in English`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (id in keys) {
            val name = context.resources.getResourceEntryName(id)
            val text = context.getString(id)
            val words = text.trim().split(Regex("\\s+")).size
            assertTrue("$name has $words words (limit 25): $text", words <= 25)
        }
    }

    @Test @Config(qualifiers = "fr") fun `FinalText maps shortened backup sentences in French`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pairs = listOf(
            "Too many unexpected files sit in your Google Drive key folder. Nothing changed. An existing phone removes them, or use Start over." to R.string.l10n_fin_c_bk_key_files,
            "Password changed, but the old key remains in Google and may still open older backups. BabbleScribe will retry on the next backup." to R.string.l10n_fin_c_bk_incomplete,
            "Another phone changed the password at the same time, so its password is active. Your change was withdrawn." to R.string.l10n_fin_c_bk_superseded,
        )
        for ((english, resId) in pairs) {
            assertEquals(context.getString(resId), FinalText.show(context, english))
        }
    }
}
