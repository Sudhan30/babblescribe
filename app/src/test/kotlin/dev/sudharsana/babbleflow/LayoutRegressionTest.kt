package dev.sudharsana.babbleflow

import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.sudharsana.babbleflow.ui.components.*
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LayoutRegressionTest {
    @get:Rule val retrying = RetryOnComposeRace()
    private val compose get() = retrying.compose

    private fun content(body: @Composable () -> Unit) {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                BabbleFlowTheme(false) { Surface(color = MaterialTheme.colorScheme.background) { body() } }
            }
        }
    }

    private fun noGlyphClipping(node: SemanticsNodeInteraction): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val result = layouts.single()
        assertFalse("No text may disappear behind a line limit", result.multiParagraph.didExceedMaxLines)
        assertTrue("Glyphs must fit their height: ${result.layoutInput.text.text} ${result.multiParagraph.height}/${result.size.height}", result.multiParagraph.height <= result.size.height + 1)
        repeat(result.lineCount) { line ->
            assertTrue("Glyphs must fit their width: ${result.layoutInput.text.text} ${result.getLineRight(line)}/${result.size.width}", result.getLineRight(line) <= result.size.width + 1)
            assertTrue(result.getLineLeft(line) >= -1)
        }
        return result
    }

    @Test fun settingsLabelsWrapInsteadOfDisappearingBehindEllipses() {
        val title = "Return to my keyboard after inserting"
        content { Column(Modifier.fillMaxWidth().padding(24.dp)) { Card { NavRow(title, "Your words remain editable on this phone", {}) } } }
        val result = noGlyphClipping(compose.onNodeWithText(title, useUnmergedTree = true))
        assertTrue(result.lineCount > 1)
    }

    @Test fun choiceTabsWrapAndEveryChoiceRemainsClickable() {
        var picked = ""
        content { ChoiceTabs(listOf("all" to "All notes", "saved" to "Saved recordings"), "all", { picked = it }, Modifier.padding(24.dp), trailing = { Text("9999") }) }
        for (label in listOf("All notes", "Saved recordings", "9999")) {
            val node = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            noGlyphClipping(node)
            val bounds = node.getUnclippedBoundsInRoot()
            assertTrue(bounds.left >= 0.dp && bounds.right <= 320.dp)
        }
        compose.onNodeWithText("Saved recordings").performClick()
        assertEquals("saved", picked)
    }

    @Test fun insightValuesLeaveRoomForTheirLabels() {
        content { Column(Modifier.fillMaxWidth().padding(24.dp)) { Card { ValueRow("Typical speech processing wait", "Not recorded", "Includes model loading and remote request time", "wait-value") } } }
        noGlyphClipping(compose.onNodeWithText("Typical speech processing wait", useUnmergedTree = true))
        noGlyphClipping(compose.onNodeWithTag("wait-value", useUnmergedTree = true))
    }

    @Test fun modelFiltersCannotCollapseTheLastChoiceToZeroWidth() {
        content { ModelsScreen(compose.activity, compose.activity.appPrefs(), 0, {}) }
        // The "used by models" figure is read on an IO thread and joins the status line above the chips when it lands. The scroll leaves this chip flush with the
        // bottom edge of the window, so a line that grows above it afterwards pushes it out of view. Wait for the figure first, then scroll and measure.
        compose.waitUntilIdling { compose.onAllNodesWithText("used by models", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        val fits = compose.onNodeWithText("Fits my languages").performScrollTo().assertIsDisplayed()
        val bounds = fits.getUnclippedBoundsInRoot()
        assertTrue(bounds.right - bounds.left >= 30.dp)
        fits.performClick()
    }

    @Test fun bottomNavigationFitsAtLargeTextSize() {
        var destination = ""
        content {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                BottomBar(Routes.HOME, StudioState(), { destination = it }, { false }, {}, {})
            }
        }
        for (label in listOf("Home", "Notes", "Settings")) {
            val node = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            noGlyphClipping(node)
            val bounds = node.getUnclippedBoundsInRoot()
            assertTrue("$label bounds: $bounds", bounds.bottom <= 640.dp && bounds.left >= 0.dp && bounds.right <= 320.dp)
        }
        compose.onNodeWithTag("quick-record-button").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        compose.onNodeWithText("Settings").performClick()
        assertEquals(Routes.SETTINGS, destination)
    }

    @Config(qualifiers = "w320dp-h360dp-xhdpi")
    @Test fun dialogActionsStayVisibleWhileLongContentScrollsAndScreenshotsRemainAllowed() {
        var confirmed = false
        content {
            AdaptiveAlertDialog(
                onDismissRequest = {}, title = { Text("Review this long connection name") },
                text = { Column { repeat(50) { Text("Paragraph $it stays readable without hiding the actions.") }; Text("Final paragraph") } },
                confirmButton = { androidx.compose.material3.TextButton({ confirmed = true }) { Text("Save changes") } },
                dismissButton = { androidx.compose.material3.TextButton({}) { Text("Keep editing") } },
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            )
        }
        val confirm = compose.onNodeWithText("Save changes").assertIsDisplayed()
        val bounds = confirm.getUnclippedBoundsInRoot()
        assertTrue(bounds.top >= 0.dp && bounds.bottom <= 360.dp)
        val touch = compose.onAllNodes(hasText("Save changes") and hasClickAction()).onFirst().fetchSemanticsNode().touchBoundsInRoot
        assertTrue("Dialog actions need a 48 dp touch target", touch.height >= 48 * compose.activity.resources.displayMetrics.density)
        compose.onNodeWithText("Final paragraph").performScrollTo().assertIsDisplayed()
        confirm.assertIsDisplayed().performClick(); assertTrue(confirmed)
        compose.runOnIdle {
            val window = WindowInspector.getGlobalWindowViews().last { it.isShown && it.layoutParams is WindowManager.LayoutParams }
            assertEquals(0, (window.layoutParams as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    @Test fun keyboardActionsWrapAndRemainReachableInAShortViewport() {
        var undo = 0
        val ui = PanelUi(PanelMode.RESULT, StatusId.INSERTED, icon = PillKind.DONE, privateBadge = true, undo = true)
        content { Box(Modifier.fillMaxWidth().height(180.dp)) { VoiceKeyboardPanel(ui, PanelActions(undo = { undo++ })) } }
        compose.onNodeWithTag("vk-undo").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, undo)
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.vk_cd_space)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("vk-mic").performScrollTo().assertIsDisplayed()
    }

    @Test fun meetingScreenHidesTheSecondPanelAndOtherScreensSayEndMeeting() {
        val meeting = StudioState(phase = StudioPhase.RECORDING, locked = true, source = "meeting", durationMs = 5500)
        var screen by mutableStateOf(Routes.MEETING)
        content { Box(Modifier.fillMaxWidth().height(300.dp), contentAlignment = Alignment.BottomCenter) { BottomBar(screen, meeting, {}, { false }, {}, {}) } }
        compose.onNodeWithTag("bar-panel-cue").assertDoesNotExist()
        compose.onNodeWithTag("quick-record-button").assertIsDisplayed()
        compose.runOnIdle { screen = Routes.HOME }
        compose.onNodeWithText("End meeting").assertIsDisplayed()
        compose.onNodeWithText("Stop & Copy").assertDoesNotExist()
    }

    @Test fun compactPanelLabelsFollowWhatTheStopDoes() {
        val rec = StudioState(phase = StudioPhase.RECORDING)
        assertEquals(R.string.bar_panel_stop_copy, compactStopLabel(rec.copy(quickCapture = true)))
        assertEquals(R.string.bar_panel_stop, compactStopLabel(rec))
        // Floating mic and keyboard takes insert into the field, so they never promise a copy.
        assertEquals(R.string.bar_panel_stop, compactStopLabel(rec.copy(quickCapture = true, source = "overlay")))
        assertEquals(R.string.bar_panel_stop, compactStopLabel(rec.copy(quickCapture = true, source = "keyboard")))
        assertEquals(R.string.bar_panel_end_meeting, compactStopLabel(rec.copy(source = "meeting", quickCapture = true)))
    }

    @Test fun pauseAndDiscardInTheCompactPanelAre48dpTargets() {
        content { Box(Modifier.fillMaxWidth().height(300.dp), contentAlignment = Alignment.BottomCenter) { BottomBar(Routes.HOME, StudioState(phase = StudioPhase.RECORDING, locked = true), {}, { false }, {}, {}) } }
        compose.onNodeWithTag("bar-discard").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        compose.onNodeWithContentDescription("Pause").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
    }

    @Test fun recordingControlsScrollAboveTheNavigationInAShortWindow() {
        var pauses = 0; var stops = 0
        content {
            Box(Modifier.fillMaxWidth().height(240.dp), contentAlignment = Alignment.BottomCenter) {
                BottomBar(Routes.HOME, StudioState(phase = StudioPhase.RECORDING, locked = true, durationMs = 5500), {}, { false }, { stops++ }, {}, pause = { pauses++ })
            }
        }
        compose.onNodeWithContentDescription("Pause").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, pauses)
        compose.onNodeWithText("Stop").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, stops)
        compose.onNodeWithTag("quick-record-button").assertIsDisplayed()
        compose.onNodeWithText("Settings", useUnmergedTree = true).assertIsDisplayed()
    }

    @Config(qualifiers = "w320dp-h360dp-xhdpi")
    @Test fun longDestinationConsentLabelsRemainReadableAndReachable() {
        val label = "Send to An exceptionally long connection name for audio dictation on a private connection and A similarly long text polishing connection chosen for this recording only"
        var confirmed = false
        content {
            AdaptiveAlertDialog(onDismissRequest = {}, title = { Text("Transcribe again") },
                text = { Text("Your audio and your words go to the named connections for this run only. ".repeat(10)) },
                confirmButton = { androidx.compose.material3.TextButton({ confirmed = true }) { Text(label) } },
                dismissButton = { androidx.compose.material3.TextButton({}) { Text("Cancel") } })
        }
        noGlyphClipping(compose.onNodeWithText(label, useUnmergedTree = true))
        compose.onNodeWithText(label).performScrollTo().assertIsDisplayed().performClick()
        assertTrue(confirmed)
    }

    @Test fun flowControlsLeaveRoomForLongConnectionNames() {
        val c = compose.activity
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        val name = "A longer speech connection"
        val profile = ProviderProfile("layout", name, "speech", "transcription", "https://layout.example/v1", "long-speech-model-name", allowNoKey = true)
        c.saveConnection(profile, "")
        SpeechFlows.save(c, SpeechFlow(steps = listOf(FlowStep(PHONE_TARGET, addedAt = 0), FlowStep(profile.id, addedAt = 1, model = profile.model))))
        content { FlowScreen(c, 0, emptyList(), {}) }
        val label = compose.onNodeWithText(name, useUnmergedTree = true).performScrollTo()
        noGlyphClipping(label)
        val bounds = label.getUnclippedBoundsInRoot()
        assertTrue(bounds.right - bounds.left >= 100.dp)
        compose.onNodeWithContentDescription("More for $name").performScrollTo().performClick()
        compose.onNodeWithText("Remove").performClick()
        assertTrue(SpeechFlows.load(c).steps.none { it.target == profile.id })
    }

    @Test fun chartsHandleLargeCountsWithoutInvalidLabelBounds() {
        content {
            Column(Modifier.fillMaxWidth().padding(24.dp)) {
                InsightsChart(listOf(ChartBar(Long.MAX_VALUE, "Today"), ChartBar(1, "Yesterday")), 0, {}, "Large count chart")
                InsightsLine(listOf(LinePoint(1e23, "Today"), LinePoint(1.0, "Yesterday")), 0, {}, "Large pace chart")
            }
        }
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bitmap)); bitmap.recycle()
        }
        compose.onNodeWithContentDescription("Large count chart").assertIsDisplayed()
    }

    @Test fun keyboardHoldDeliversReleaseAfterTheRecordingStateRecomposes() {
        val events = mutableListOf<String>()
        var ui by mutableStateOf(PanelUi())
        content {
            Box(Modifier.fillMaxWidth().height(180.dp)) {
                VoiceKeyboardPanel(ui, PanelActions(
                    micDown = { events += "down"; ui = PanelUi(PanelMode.LISTENING, StatusId.HINT_HOLD, mic = MicAction.STOP) },
                    micUp = { events += "up" }, micCancel = { events += "cancel" },
                ))
            }
        }
        val mic = compose.onNodeWithTag("vk-mic").performScrollTo()
        mic.performTouchInput { down(7, center) }
        compose.waitForIdle()
        mic.performTouchInput { up(7) }
        assertEquals(listOf("down", "up"), events)
    }

    @Test fun settingsDialogsAllowScreenshotsWithoutChangingTheActivityWindow() {
        content { QuietDialog("Personal dictionary", {}, "Save", {}) { Text("A private name") } }
        compose.runOnIdle {
            assertEquals(0, compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            val window = WindowInspector.getGlobalWindowViews().last { it.isShown && it.layoutParams is WindowManager.LayoutParams }
            assertEquals(0, (window.layoutParams as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    @Test fun keyboardHoldSurvivesFingerMovementInsideAScrollingPanel() {
        val events = mutableListOf<String>()
        var ui by mutableStateOf(PanelUi())
        content {
            Box(Modifier.fillMaxWidth().height(180.dp)) {
                VoiceKeyboardPanel(ui, PanelActions(
                    micDown = { events += "down"; ui = PanelUi(PanelMode.LISTENING, StatusId.HINT_HOLD, mic = MicAction.STOP) },
                    micUp = { events += "up" }, micCancel = { events += "cancel" },
                ))
            }
        }
        val mic = compose.onNodeWithTag("vk-mic").performScrollTo()
        mic.performTouchInput { down(center) }; compose.waitForIdle()
        mic.performTouchInput { advanceEventTime(800); moveBy(androidx.compose.ui.geometry.Offset(0f, -30f)); up() }
        assertEquals(listOf("down", "up"), events)
    }

    @Test fun keyboardDeliversTheEndOfAnOwnedGestureEvenAfterTheMicBecomesDisabled() {
        val events = mutableListOf<String>()
        var ui by mutableStateOf(PanelUi())
        content {
            VoiceKeyboardPanel(ui, PanelActions(
                micDown = { events += "down"; ui = PanelUi(PanelMode.WORKING, StatusId.TRANSCRIBING, mic = MicAction.DISABLED) },
                micUp = { events += "up" }, micCancel = { events += "cancel" },
            ))
        }
        val mic = compose.onNodeWithTag("vk-mic")
        mic.performTouchInput { down(center) }; compose.waitForIdle()
        mic.performTouchInput { up() }
        assertEquals(listOf("down", "up"), events)
    }

    @Test fun keyboardCancellationAfterAStatusChangeIsDeliveredOnce() {
        val events = mutableListOf<String>()
        var ui by mutableStateOf(PanelUi())
        content {
            VoiceKeyboardPanel(ui, PanelActions(
                micDown = { events += "down"; ui = PanelUi(PanelMode.LISTENING, StatusId.HINT_HOLD, mic = MicAction.STOP) },
                micUp = { events += "up" }, micCancel = { events += "cancel" },
            ))
        }
        val mic = compose.onNodeWithTag("vk-mic")
        mic.performTouchInput { down(center) }; compose.waitForIdle()
        mic.performTouchInput { cancel() }
        assertEquals(listOf("down", "cancel"), events)
    }

    @Test fun keyboardHoldEndsWhenTheInitiatingFingerLifts() {
        val events = mutableListOf<String>()
        var ui by mutableStateOf(PanelUi())
        content { VoiceKeyboardPanel(ui, PanelActions(
            micDown = { events += "down"; ui = PanelUi(PanelMode.LISTENING, StatusId.HINT_HOLD, mic = MicAction.STOP) },
            micUp = { events += "up" }, micCancel = { events += "cancel" },
        )) }
        val mic = compose.onNodeWithTag("vk-mic")
        mic.performTouchInput { down(0, center) }; compose.waitForIdle()
        mic.performTouchInput { down(1, center) }
        assertEquals(listOf("down"), events)
        mic.performTouchInput { advanceEventTime(800); up(0) }
        assertEquals(listOf("down", "up"), events)
        mic.performTouchInput { up(1) }
        assertEquals(listOf("down", "up"), events)
    }

    @Test fun liftingAnotherFingerCannotEndTheOwnedMicHold() {
        val events = mutableListOf<String>()
        var ui by mutableStateOf(PanelUi())
        content { VoiceKeyboardPanel(ui, PanelActions(
            micDown = { events += "down"; ui = PanelUi(PanelMode.LISTENING, StatusId.HINT_HOLD, mic = MicAction.STOP) },
            micUp = { events += "up" }, micCancel = { events += "cancel" },
        )) }
        val mic = compose.onNodeWithTag("vk-mic")
        mic.performTouchInput { down(0, center) }; compose.waitForIdle()
        mic.performTouchInput { down(1, center); up(1) }
        assertEquals(listOf("down"), events)
        mic.performTouchInput { advanceEventTime(800); up(0) }
        assertEquals(listOf("down", "up"), events)
    }
}
