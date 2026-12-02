package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Facts for a sheet test: every answer is a field. */
internal class FakeShareFacts(
    var phoneOnly: Boolean = false, var cloudOff: Boolean = false, var server: Boolean = true, var phoneModels: Set<String> = setOf("", "ta", "en"),
    var languages: List<String> = emptyList(), var steps: List<String> = listOf("Groq", "OpenRouter", "this phone"), var micros: Long? = null, var flowRunnable: Boolean = true,
) : ShareFacts {
    val covered = mutableListOf<String>()
    override fun phoneOnly() = phoneOnly
    override fun phoneAndServerOnly() = cloudOff
    override fun hasPairedServer() = server
    override fun phoneCovers(language: String): Boolean { covered += language; return language in phoneModels }
    override fun languages() = languages
    override fun flowRunnable(language: String) = flowRunnable
    override fun flowSteps(language: String, phoneName: String) = steps
    override fun flowPriceMicros(language: String, totalMs: Long) = micros
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShareSheetTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val started = mutableListOf<Pair<ShareDestination, String>>()

    @Before fun clear() { compose.activity.appPrefs().edit().clear().commit() }

    private fun show(facts: FakeShareFacts, count: Int = 1, notFitting: Int = 0, totalMs: Long? = 120_000, busy: Boolean = false) {
        started.clear()
        compose.setContent { BabbleFlowTheme { ShareSheet(compose.activity, count, notFitting, totalMs, busy, { d, l -> started += d to l }, {}, facts) } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("share-start").fetchSemanticsNodes().isNotEmpty() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    private fun text(id: Int, vararg args: Any) = compose.activity.getString(id, *args)

    @Test fun `with nothing on, the no cloud row is selected and Start sends that choice`() {
        show(FakeShareFacts())
        compose.onNodeWithTag("share-dest-no-cloud").assertIsSelected()
        compose.onNodeWithTag("share-start").assertIsEnabled().performClick()
        assertEquals(listOf(ShareDestination.NO_CLOUD to ""), started)
    }

    @Test fun `the backup line says the backup settings still apply`() {
        show(FakeShareFacts())
        compose.onNodeWithTag("share-backup-note").assertTextContains(text(R.string.share_sheet_backup_note))
        assertEquals("Your backup settings still apply.", text(R.string.share_sheet_backup_note))
    }

    @Test fun `the backup line sits under both choices, not between them, and is not indented under one (W-024)`() {
        show(FakeShareFacts())
        val noCloud = compose.onNodeWithTag("share-dest-no-cloud").getUnclippedBoundsInRoot()
        val flow = compose.onNodeWithTag("share-dest-flow").getUnclippedBoundsInRoot()
        val note = compose.onNodeWithTag("share-backup-note").getUnclippedBoundsInRoot()
        assertTrue("the line is below the flow row", note.top >= flow.bottom)
        assertTrue("the line is below the no cloud row too", note.top >= noCloud.bottom)
        assertEquals("it lines up with the rows, not indented under one", noCloud.left, note.left)
    }

    @Test fun `the flow row lists the steps by name`() {
        show(FakeShareFacts())
        compose.onNodeWithTag("share-dest-flow").assertTextContains("Groq, then OpenRouter, then this phone", substring = true)
    }

    @Test fun `On this phone only greys the flow row with its reason and never offers it`() {
        show(FakeShareFacts(phoneOnly = true))
        compose.onNodeWithTag("share-dest-flow").assertTextContains(text(R.string.share_sheet_block_phone_only), substring = true)
        compose.onNodeWithTag("share-dest-flow").assertIsNotEnabled()
        compose.onNodeWithTag("share-dest-flow").performClick()
        compose.onNodeWithTag("share-dest-no-cloud").assertIsSelected()
        compose.onNodeWithTag("share-start").performClick()
        assertEquals(listOf(ShareDestination.NO_CLOUD to ""), started)
    }

    @Test fun `Phone and my server only greys the flow row with its reason`() {
        show(FakeShareFacts(cloudOff = true))
        compose.onNodeWithTag("share-dest-flow").assertTextContains(text(R.string.share_sheet_block_cloud_off), substring = true)
        compose.onNodeWithTag("share-dest-flow").assertIsNotEnabled()
    }

    @Test fun `a flow with no runnable step greys the flow row with a reason that points to Models or Connections`() {
        show(FakeShareFacts(flowRunnable = false))
        compose.onNodeWithTag("share-dest-flow").assertTextContains(text(R.string.share_sheet_block_no_runnable_step), substring = true)
        compose.onNodeWithTag("share-dest-flow").assertIsNotEnabled()
        compose.onNodeWithTag("share-dest-flow").performClick()
        compose.onNodeWithTag("share-dest-no-cloud").assertIsSelected()
    }

    @Test fun `no phone model and no server greys the no cloud row, names the language, and Start sends the flow`() {
        show(FakeShareFacts(server = false, phoneModels = emptySet(), languages = listOf("ta")))
        compose.onNodeWithTag("share-dest-no-cloud").assertIsNotEnabled()
        compose.onNodeWithTag("share-dest-no-cloud").assertTextContains("No model on this phone for", substring = true)
        compose.onNodeWithTag("share-start").performClick()
        assertEquals(listOf(ShareDestination.FLOW to "ta"), started)
    }

    @Test fun `with nothing usable Start is off`() {
        show(FakeShareFacts(phoneOnly = true, phoneModels = emptySet()))
        compose.onNodeWithTag("share-start").assertIsNotEnabled()
    }

    @Test fun `the last choice is preselected`() {
        compose.activity.appPrefs().edit().putString(ShareChoices.DESTINATION_KEY, ShareDestination.FLOW.wire).commit()
        show(FakeShareFacts())
        compose.onNodeWithTag("share-dest-flow").assertIsSelected()
    }

    @Test fun `the last choice is not preselected when a switch now blocks it`() {
        compose.activity.appPrefs().edit().putString(ShareChoices.DESTINATION_KEY, ShareDestination.FLOW.wire).commit()
        show(FakeShareFacts(phoneOnly = true))
        compose.onNodeWithTag("share-dest-no-cloud").assertIsSelected()
    }

    @Test fun `several languages are offered, the last one used is preselected, and changing it changes what the phone covers`() {
        compose.activity.appPrefs().edit().putString(ShareChoices.LANGUAGE_KEY, "ta").commit()
        val facts = FakeShareFacts(languages = listOf("en", "ta"), phoneModels = setOf("en"))
        show(facts)
        compose.onNodeWithTag("share-lang-ta").assertIsSelected()
        compose.onNodeWithTag("share-dest-no-cloud").assertTextContains(text(R.string.share_sheet_dest_server), substring = true)
        compose.onNodeWithTag("share-lang-en").performClick(); compose.waitForIdle()
        compose.onNodeWithTag("share-dest-no-cloud").assertTextContains(text(R.string.share_sheet_dest_both), substring = true)
        compose.onNodeWithTag("share-start").performClick()
        assertEquals(listOf(ShareDestination.NO_CLOUD to "en"), started)
        assertTrue("ta" in facts.covered && "en" in facts.covered)
    }

    @Test fun `one language is shown as a line, not a list`() {
        show(FakeShareFacts(languages = listOf("ta")))
        compose.onNodeWithTag("share-language-line").assertTextContains("Tamil", substring = true)
        assertEquals(0, compose.onAllNodesWithTag("share-lang-ta").fetchSemanticsNodes().size)
    }

    @Test fun `a length that the sender reports shows with a phone estimate`() {
        show(FakeShareFacts(server = false), totalMs = 10 * 60_000L)
        compose.onNodeWithTag("share-length").assertTextContains("10", substring = true)
        compose.onNodeWithTag("share-estimate").assertTextContains("5", substring = true)
    }

    @Test fun `an unknown length says it is checked after Start and shows no estimate`() {
        show(FakeShareFacts(server = false), totalMs = null)
        compose.onNodeWithTag("share-length").assertTextContains(text(R.string.share_sheet_length_unknown))
        assertEquals(0, compose.onAllNodesWithTag("share-estimate").fetchSemanticsNodes().size)
    }

    @Test fun `the flow row shows the price estimate when the first step is billed`() {
        compose.activity.appPrefs().edit().putString(ShareChoices.DESTINATION_KEY, ShareDestination.FLOW.wire).commit()
        show(FakeShareFacts(micros = 5_000L), totalMs = 600_000L)
        compose.onNodeWithTag("share-estimate").assertTextContains("\$0.005", substring = true)
    }

    @Test fun `no price shows when the first step is free or unpriced`() {
        compose.activity.appPrefs().edit().putString(ShareChoices.DESTINATION_KEY, ShareDestination.FLOW.wire).commit()
        show(FakeShareFacts(micros = null), totalMs = 600_000L)
        assertEquals(0, compose.onAllNodesWithTag("share-estimate").fetchSemanticsNodes().size)
    }

    @Test fun `several files are counted in the title and a queue limit is said`() {
        show(FakeShareFacts(), count = 3, notFitting = 2)
        compose.onNodeWithTag("share-queue-limit").assertTextContains("3", substring = true)
    }

    @Test fun `Start is off while the files are being copied`() {
        show(FakeShareFacts(), busy = true)
        compose.onNodeWithTag("share-start").assertIsNotEnabled()
    }

    @Test fun `Start is not armed until the double tap time has passed`() {
        compose.mainClock.autoAdvance = false
        compose.setContent { BabbleFlowTheme { ShareSheet(compose.activity, 1, 0, 60_000, false, { d, l -> started += d to l }, {}, FakeShareFacts()) } }
        compose.mainClock.advanceTimeByFrame(); compose.waitForIdle()
        compose.onNodeWithTag("share-start").assertIsNotEnabled()
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithTag("share-start").assertIsEnabled()
    }

    // ---- words ----

    private val strings = listOf("values", "values-es", "values-fr", "values-it", "values-ja", "values-pt-rBR", "values-ru", "values-tr", "values-zh-rCN")

    @Test fun `the word private is never used on the sheet or its messages`() {
        val shareKeys = Regex("""<string name="(share_sheet_\w+|share_refused_\w+|share_duplicate_\w+|share_confirm\w*|share_start_refused)">([^<]*)</string>""")
        val english = File("src/main/res/values/strings.xml").readText()
        val found = shareKeys.findAll(english).toList()
        assertTrue(found.size >= 30)
        for (m in found) assertFalse(m.groupValues[1], Regex("""(?i)private|privacy""").containsMatchIn(m.groupValues[2]))
    }

    @Test fun `the sheet strings exist in all nine locales`() {
        for (dir in strings) {
            val text = File("src/main/res/$dir/strings.xml").readText()
            for (key in listOf("share_sheet_start", "share_sheet_backup_note", "share_refused_link", "share_duplicate_open", "share_confirm", "share_sheet_block_no_model"))
                assertTrue("$dir $key", text.contains("name=\"$key\""))
            assertTrue("$dir plural", File("src/main/res/$dir/plurals.xml").readText().contains("name=\"share_sheet_title\""))
        }
    }
}
