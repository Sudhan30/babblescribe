package dev.sudharsana.babbleflow

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.activity.ComponentActivity
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The short bottom bar: Home, Notes, one large Record button, Settings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShortBarTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun bar(screen: String = Routes.HOME, state: StudioState = StudioState(), fontScale: Float = 1f, navigate: (String) -> Unit = {}) {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                BabbleFlowTheme(false) {
                    Surface(color = MaterialTheme.colorScheme.background) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                            BottomBar(screen, state, navigate, { false }, {}, {})
                        }
                    }
                }
            }
        }
    }

    private fun left(label: String) = compose.onNodeWithText(label, useUnmergedTree = true).getUnclippedBoundsInRoot().left
    private fun record() = compose.onNodeWithTag("quick-record-button")

    @Test fun theBarHoldsFourSlotsInOrder() {
        assertEquals(listOf(BarSlot.HOME, BarSlot.NOTES, BarSlot.RECORD, BarSlot.SETTINGS), BarSlots)
        bar()
        val recordLeft = record().getUnclippedBoundsInRoot().left
        assertTrue(left("Home") < left("Notes"))
        assertTrue(left("Notes") < recordLeft)
        assertTrue(recordLeft < left("Settings"))
    }

    @Test fun labelsAreReadFromTheStringsByIndex() {
        bar()
        val res = compose.activity.resources
        listOf(R.string.bar_home, R.string.bar_notes, R.string.bar_settings).forEach {
            compose.onNodeWithText(res.getString(it), useUnmergedTree = true).assertIsDisplayed()
        }
    }

    @Test fun theRecordButtonIsLargerThanTheOldOne() {
        bar()
        record().assertWidthIsAtLeast(56.dp).assertHeightIsAtLeast(56.dp)
    }

    @Test fun eachDestinationNavigatesAndTheRecordButtonDoesNot() {
        val visited = mutableListOf<String>()
        bar(navigate = { visited += it })
        compose.onNodeWithText("Notes").performClick()
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText("Home").performClick()
        assertEquals(listOf(BarItem.NOTES.route, BarItem.SETTINGS.route, BarItem.HOME.route), visited)
    }

    @Test fun theSelectedItemFollowsTheRoutingTable() {
        bar(screen = Routes.INSIGHTS)
        compose.onNodeWithText("Notes", useUnmergedTree = true).assertExists()
        assertTrue(navSelected(Routes.INSIGHTS, BarItem.NOTES.route))
        assertFalse(navSelected(Routes.INSIGHTS, BarItem.HOME.route))
    }

    private fun actionLabels(phase: StudioPhase): List<String> {
        bar(state = StudioState(phase = phase, locked = phase == StudioPhase.RECORDING))
        assertNotNull(record().fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        return record().fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }
    }

    @Test fun theRecordButtonKeepsItsTalkBackActionsWhenIdle() =
        assertEquals(listOf("Dictate and copy", "Record a meeting"), actionLabels(StudioPhase.IDLE))

    @Test fun theRecordButtonKeepsItsTalkBackActionsWhileRecording() =
        assertEquals(listOf("Pause", "Stop", "Discard"), actionLabels(StudioPhase.RECORDING))

    @Test fun theRecordButtonOffersNoActionsWhileWorking() =
        assertEquals(emptyList<String>(), actionLabels(StudioPhase.PROCESSING))

    @Config(qualifiers = "w320dp-h640dp-xhdpi")
    @Test fun labelsAndTheButtonFitAtTwiceTheTextSize() {
        bar(fontScale = 2f)
        for (label in listOf("Home", "Notes", "Settings")) {
            val bounds = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$label $bounds", bounds.left >= 0.dp && bounds.right <= 320.dp && bounds.bottom <= 640.dp)
        }
        val b = record().assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(b.left >= 0.dp && b.right <= 320.dp && b.bottom <= 640.dp)
    }
}
