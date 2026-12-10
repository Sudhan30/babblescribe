package dev.sudharsana.babbleflow

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.ComposeTestRule
import org.junit.Assert.assertTrue

/**
 * The Text property of every node on screen: button labels, headings, messages, and for a field its label, placeholder and supporting or
 * error text. It never holds the value typed into a field.
 *
 * What protects a check from a typed or random value, such as the address of a mock server with its random port, is that this reads the Text
 * property and NOT EditableText. A field keeps what was typed in EditableText only, and `onAllNodesWithText("500", substring = true)` reads
 * EditableText too, so a port such as 35004 made "no node holds 500" fail about one run in 180. Nothing is filtered out: a filter on editable
 * nodes would also hide an error or supporting text shown under a field, and it is not what protects the port test (with it removed that test
 * still passes). Use this, and [assertNoMessageContains], for every check that some text is absent from a screen that also holds a typed or
 * random value. A field's own label is in the list, so search for a fixed word or code, never for a word a label can hold.
 */
fun ComposeTestRule.messageTexts(): List<String> =
    onAllNodes(SemanticsMatcher("has text") { it.config.getOrNull(SemanticsProperties.Text) != null })
        .fetchSemanticsNodes()
        .flatMap { it.config[SemanticsProperties.Text].map { t -> t.text } }

/** Fails when any text from [messageTexts] holds one of [forbidden] (a plain substring, case sensitive). The value typed into a field is not read, its label and supporting text are. */
fun ComposeTestRule.assertNoMessageContains(vararg forbidden: String) {
    val texts = messageTexts()
    for (word in forbidden) {
        val hits = texts.filter { it.contains(word) }
        assertTrue("a message on screen holds \"$word\": $hits", hits.isEmpty())
    }
}
