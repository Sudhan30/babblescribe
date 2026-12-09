package dev.sudharsana.babbleflow

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** The Russian Usage screen names a call to a connection with one noun, in the intro, the empty line and the counted plural. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ru")
class RussianUsageCallNounTest {
    private val res get() = RuntimeEnvironment.getApplication().resources
    private val stem = "вызов"
    private val oldStem = "обращени"

    @Test fun `the intro, the empty line and the plural for 1, 2 and 5 calls share one noun`() {
        val texts = listOf(
            res.getString(R.string.l10n_fin_b_intro), res.getString(R.string.l10n_fin_b_no_calls),
            res.getQuantityString(R.plurals.l10n_fin_b_calls, 1, "1"), res.getQuantityString(R.plurals.l10n_fin_b_calls, 2, "2"),
            res.getQuantityString(R.plurals.l10n_fin_b_calls, 5, "5"),
        )
        texts.forEach { assertTrue("expected the noun $stem in: $it", it.lowercase().contains(stem)) }
        texts.forEach { assertFalse("the old noun is back in: $it", it.lowercase().contains(oldStem)) }
    }

    @Test fun `the old noun is gone from the Russian strings and plurals`() {
        listOf("strings.xml", "plurals.xml").forEach { name ->
            val file = listOf("src/main/res/values-ru/$name", "app/src/main/res/values-ru/$name").map(::File).first { it.isFile }
            assertFalse("$name still has the old noun", file.readText().lowercase().contains(oldStem))
        }
    }
}
