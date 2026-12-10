package dev.sudharsana.babbleflow

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.ComposeTestRule
import org.junit.Assert.assertTrue

/**
 * The texts the app SHOWS AS A MESSAGE: the Text of every node on screen except an editable field (a node with EditableText or a SetText action).
 *
 * A field holds what the person typed or what the test put there, such as the address of a mock server with its random port. That is not a
 * message, and `onAllNodesWithText("500", substring = true)` matches it too (EditableText is one of the properties it reads), so a port such as
 * 35004 made "no node holds 500" fail about one run in 180. Use this, and [assertNoMessageContains], for every check that some text is absent from
 * a screen that also holds a typed or random value.
 */
fun ComposeTestRule.messageTexts(): List<String> =
    onAllNodes(SemanticsMatcher("has text") { it.config.getOrNull(SemanticsProperties.Text) != null })
        .fetchSemanticsNodes()
        .filter { it.config.getOrNull(SemanticsProperties.EditableText) == null && !it.config.contains(SemanticsActions.SetText) }
        .flatMap { it.config[SemanticsProperties.Text].map { t -> t.text } }

/** Fails when any shown message holds one of [forbidden] (a plain substring, case sensitive). An editable field is not a message. */
fun ComposeTestRule.assertNoMessageContains(vararg forbidden: String) {
    val texts = messageTexts()
    for (word in forbidden) {
        val hits = texts.filter { it.contains(word) }
        assertTrue("a message on screen holds \"$word\": $hits", hits.isEmpty())
    }
}
