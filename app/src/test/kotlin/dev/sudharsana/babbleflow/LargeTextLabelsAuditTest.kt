package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Two pieces of chrome at the narrowest window (320 dp) and the largest text (200 percent), in the languages with the longest words: the style rows of the
 * Polishing page (the name of the default style beside its "Default" label) and the bottom bar labels. A word broken inside, a clipped line, or a label
 * that touches the window edge fails. No expected text is written here: the words are read from resources, so a wording change cannot break the test.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LargeTextLabelsAuditTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    /** The pictures of this run, for a person to look at (artifacts is never committed). */
    private val directory = File("../artifacts/large-text").apply { mkdirs() }

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                BabbleFlowTheme(false) { Surface(color = MaterialTheme.colorScheme.background) { content() } }
            }
        }
        compose.waitForIdle()
    }

    private fun picture(name: String) {
        ScreenCapture.capture(compose, compose.activity.window.decorView, File(directory, "$name.png"))
    }

    private fun label(id: Int) = compose.activity.getString(id)

    /** The first text node showing exactly [words], in the unmerged tree. */
    private fun bounds(words: String) = compose.onAllNodes(
        SemanticsMatcher("shows $words") { n -> n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == words } == true }, useUnmergedTree = true,
    ).fetchSemanticsNodes().map { it.boundsInRoot }

    private fun stylesPage(name: String) {
        show {
            PolishStyleContent(PolishStyles.LIGHT, emptyList(), "", "", null, false, "", {}, {}, {}, {}, {})
        }
        picture("$name-polishing")
        val found = LayoutFindings.collect(compose)
        assertEquals("Polishing style rows: $found", emptyList<LayoutFinding>(), found)
        val tag = "polish-style-${PolishStyles.LIGHT}"
        assertTrue("the default style row is on screen", compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.TestTag), useUnmergedTree = true).fetchSemanticsNodes()
            .any { it.config.getOrNull(SemanticsProperties.TestTag) == tag })
    }

    private fun bottomBar(name: String) {
        show { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) { BottomBar(Routes.HOME, StudioState(), {}, { false }, {}, {}) } }
        picture("$name-bar")
        val found = LayoutFindings.collect(compose)
        assertEquals("Bottom bar: $found", emptyList<LayoutFinding>(), found)
        val window = compose.activity.window.decorView.width.toFloat()
        val margin = compose.activity.resources.displayMetrics.density * 4f // 4 dp of air between the last letter and the edge
        listOf(R.string.bar_home, R.string.bar_notes, R.string.bar_settings).forEach { id ->
            val words = label(id)
            val box = bounds(words).firstOrNull()
            assertTrue("the bar label \"$words\" is on screen", box != null)
            assertTrue("\"$words\" touches the left edge: ${box!!.left}", box.left >= margin)
            assertTrue("\"$words\" touches the right edge: ${box.right} of $window", box.right <= window - margin)
        }
    }

    @Config(sdk = [35], qualifiers = "w320dp-h640dp-xhdpi") @Test fun englishPolishingStyles() = stylesPage("en")
    @Config(sdk = [35], qualifiers = "w320dp-h640dp-xhdpi") @Test fun englishBottomBar() = bottomBar("en")
    @Config(sdk = [35], qualifiers = "tr-w320dp-h640dp-xhdpi") @Test fun turkishPolishingStyles() = stylesPage("tr")
    @Config(sdk = [35], qualifiers = "tr-w320dp-h640dp-xhdpi") @Test fun turkishBottomBar() = bottomBar("tr")
    @Config(sdk = [35], qualifiers = "fr-w320dp-h640dp-xhdpi") @Test fun frenchPolishingStyles() = stylesPage("fr")
    @Config(sdk = [35], qualifiers = "fr-w320dp-h640dp-xhdpi") @Test fun frenchBottomBar() = bottomBar("fr")
    @Config(sdk = [35], qualifiers = "ru-w320dp-h640dp-xhdpi") @Test fun russianPolishingStyles() = stylesPage("ru")
    @Config(sdk = [35], qualifiers = "ru-w320dp-h640dp-xhdpi") @Test fun russianBottomBar() = bottomBar("ru")
    @Config(sdk = [35], qualifiers = "pt-rBR-w320dp-h640dp-xhdpi") @Test fun portugueseBrazilPolishingStyles() = stylesPage("pt-BR")
    @Config(sdk = [35], qualifiers = "pt-rBR-w320dp-h640dp-xhdpi") @Test fun portugueseBrazilBottomBar() = bottomBar("pt-BR")
    @Config(sdk = [35], qualifiers = "ja-w320dp-h640dp-xhdpi") @Test fun japanesePolishingStyles() = stylesPage("ja")
    @Config(sdk = [35], qualifiers = "ja-w320dp-h640dp-xhdpi") @Test fun japaneseBottomBar() = bottomBar("ja")
}
