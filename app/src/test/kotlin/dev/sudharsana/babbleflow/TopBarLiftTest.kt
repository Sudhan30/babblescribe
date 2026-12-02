package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.components.AppTopBar
import dev.sudharsana.babbleflow.ui.components.LocalTopBarLift
import dev.sudharsana.babbleflow.ui.components.TopBarLiftState
import dev.sudharsana.babbleflow.ui.components.TopBarLiftedKey
import dev.sudharsana.babbleflow.ui.components.topBarLift
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The top bar draws a hairline once the page under it has scrolled, and starts flat on every new page (finished look design, Part 3).
 * The bar reads [LocalTopBarLift]; a scrolling page writes it with `Modifier.topBarLift`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h400dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TopBarLiftTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun barLifted(): Boolean = compose.onNode(SemanticsMatcher.keyIsDefined(TopBarLiftedKey), useUnmergedTree = true)
        .fetchSemanticsNode().config[TopBarLiftedKey]

    @Test fun `the bar is flat at the top, lifted after the page scrolls, and flat again at the top`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                val lift = remember { TopBarLiftState() }
                CompositionLocalProvider(LocalTopBarLift provides lift) {
                    Column(Modifier.fillMaxSize()) {
                        AppTopBar("Page", Modifier.testTag("bar"))
                        val scroll = rememberScrollState()
                        Column(Modifier.topBarLift(scroll).verticalScroll(scroll).testTag("page")) { repeat(40) { Text("Row $it", Modifier.testTag("row-$it")) } }
                    }
                }
            }
        }
        compose.waitForIdle()
        assertFalse("flat before any scroll", barLifted())
        compose.onNodeWithTag("row-39").performScrollTo()
        compose.waitForIdle()
        assertTrue("lifted once the page has scrolled", barLifted())
        compose.onNodeWithTag("row-0").performScrollTo()
        compose.waitForIdle()
        assertFalse("flat again at the top", barLifted())
    }

    @Test fun `a lifted bar draws the outline variant hairline on its bottom edge and a flat bar draws none`() {
        val hairline = androidx.compose.runtime.mutableStateOf(0)
        val lift = TopBarLiftState()
        compose.setContent {
            BabbleFlowTheme(false) {
                hairline.value = MaterialTheme.colorScheme.outlineVariant.toArgb()
                CompositionLocalProvider(LocalTopBarLift provides lift) { AppTopBar("Page", Modifier.testTag("bar")) }
            }
        }
        compose.waitForIdle()
        fun bottomRowHasHairline(): Boolean {
            val image = compose.onNodeWithTag("bar").captureToImage()
            val y = image.height - 1
            return (0 until image.width).any { image.toPixelMap()[it, y].toArgb() == hairline.value }
        }
        assertFalse("a flat bar draws no hairline", bottomRowHasHairline())
        compose.runOnIdle { lift.set("test", true) }
        compose.waitForIdle()
        assertTrue("a lifted bar draws the hairline in outlineVariant", bottomRowHasHairline())
    }

    @Test fun `with no provider the bar never lifts`() {
        compose.setContent { BabbleFlowTheme(false) { AppTopBar("Page") } }
        compose.waitForIdle()
        assertFalse(barLifted())
    }

    @Test fun `a page that leaves releases its lift without clearing the page that arrives`() {
        val lift = TopBarLiftState()
        lift.set("old page", true)
        lift.set("new page", false)
        assertTrue(lift.lifted)
        lift.release("old page")
        assertFalse("the leaving page's lift is gone", lift.lifted)
        lift.set("new page", true)
        lift.release("old page")
        assertTrue("releasing a page that is not there changes nothing", lift.lifted)
        lift.reset()
        assertFalse(lift.lifted)
    }

    @Test fun `the app shell clears the lift on a route change`() {
        val requests = MutableSharedFlow<String>(extraBufferCapacity = 1)
        compose.activity.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        compose.setContent { BabbleFlowApp(compose.activity, Routes.SPEECH, screenRequests = requests) }
        compose.waitUntilIdling { compose.onAllNodes(SemanticsMatcher.keyIsDefined(TopBarLiftedKey), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertFalse("a new page starts flat", barLifted())
        compose.onNode(hasScrollAction()).performTouchInput { swipeUp() }
        compose.waitUntilIdling { barLifted() }
        assertTrue("scrolling the Speech page lifts the bar", barLifted())
        compose.runOnIdle { requests.tryEmit(Routes.WRITING) }
        compose.waitUntilIdling { compose.onAllNodesWithText(Routes.title(compose.activity, Routes.WRITING)).fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntilIdling { !barLifted() }
        assertFalse("the next page starts with a flat bar", barLifted())
    }

    @Test fun `a lift that no page owns is cleared by the shell when the route changes`() {
        val requests = MutableSharedFlow<String>(extraBufferCapacity = 1)
        val lift = TopBarLiftState()
        compose.activity.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        compose.setContent { BabbleFlowApp(compose.activity, Routes.SPEECH, screenRequests = requests, topBarLift = lift) }
        compose.waitUntilIdling { compose.onAllNodes(SemanticsMatcher.keyIsDefined(TopBarLiftedKey), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        // The start up navigation resets the lift as it settles, so plant the stuck lift only once the Speech page is the settled one.
        compose.waitUntilIdling { compose.onAllNodesWithText(Routes.title(compose.activity, Routes.SPEECH)).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.runOnIdle { lift.set("stuck", true) }
        compose.waitUntilIdling { barLifted() }
        compose.runOnIdle { requests.tryEmit(Routes.WRITING) }
        compose.waitUntilIdling { compose.onAllNodesWithText(Routes.title(compose.activity, Routes.WRITING)).fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntilIdling { !barLifted() }
        assertFalse("the shell's reset must clear a lift left behind by a page", lift.lifted)
    }

    /** Source scan: the Notes list is a lazy list, and the finished look asks every scrolling page to report its scroll to the bar. */
    @Test fun `the Notes list reports its scroll to the top bar`() {
        val src = java.io.File("src/main/kotlin/dev/sudharsana/babbleflow/HistoryScreen.kt").readText()
        assertTrue("HistoryScreen must apply .topBarLift(listState) to its LazyColumn", src.contains(".topBarLift(listState)"))
    }
}
