package dev.sudharsana.babbleflow

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Latin script words may be in any language, so Your words and Vocabulary name the script and never a language. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class InsightsScriptLabelUiTest {
    @get:Rule val retrying = RetryOnComposeRace()
    private val compose get() = retrying.compose

    @Test fun `spanish words are labelled Latin script and not English`() {
        val spanish = (1..320).joinToString(" ") { "palabra${it % 40}" }
        val lists = InsightWordCounter.build(listOf("$spanish привет привет"), null)
        compose.setContent {
            BabbleFlowTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    WordsSection(lists, 0, {}, {})
                    VocabularySection(lists)
                }
            }
        }
        compose.onNodeWithTag("insight-words-tab-en").assertTextEquals("Latin script")
        compose.onNodeWithTag("insight-vocabulary-summary").assertTextContains("In Latin script you used", substring = true)
        compose.onAllNodesWithText("English", substring = true).assertCountEquals(0)
    }
}
