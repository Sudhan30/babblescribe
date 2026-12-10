package dev.sudharsana.babbleflow

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.ComposeTestRule
import org.junit.Assert.assertTrue

/**
 * The Text property of every node on screen, without the label of an editable field (a node with EditableText or a SetText action).
 *
 * What protects a check from a typed or random value, such as the address of a mock server with its random port, is that this reads the Text
 * property and NOT EditableText. A field keeps what was typed in EditableText only, and `onAllNodesWithText("500", substring = true)` reads
 * EditableText too, so a port such as 35004 made "no node holds 500" fail about one run in 180. The filter on editable nodes is NOT what
 * protects the port test: with the filter removed that test still passes. The filter only drops the field's own label (for example "Address"),
 * which is a label and not a message, so the list holds the messages and nothing else. Use this, and [assertNoMessageContains], for every check
 * that some text is absent from a screen that also holds a typed or random value.
 */
fun ComposeTestRule.messageTexts(): List<String> =
    onAllNodes(SemanticsMatcher("has text") { it.config.getOrNull(SemanticsProperties.Text) != null })
        .fetchSemanticsNodes()
        .filter { it.config.getOrNull(SemanticsProperties.EditableText) == null && !it.config.contains(SemanticsActions.SetText) }
        .flatMap { it.config[SemanticsProperties.Text].map { t -> t.text } }

/** Fails when any text from [messageTexts] holds one of [forbidden] (a plain substring, case sensitive). The value typed into a field is not read. */
fun ComposeTestRule.assertNoMessageContains(vararg forbidden: String) {
    val texts = messageTexts()
    for (word in forbidden) {
        val hits = texts.filter { it.contains(word) }
        assertTrue("a message on screen holds \"$word\": $hits", hits.isEmpty())
    }
}
