package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.json.JSONObject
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
 * Every control on every screen and pop-up must be at least 48dp wide and 48dp tall to touch (design finished look, G4). The sweep walks the same
 * screens as the layout audit, takes every node a finger can click, toggle or select, and measures the size it is laid out at, which includes the
 * minimum interactive size a Material control adds around a small icon.
 *
 * It measures the unclipped size of the control's whole layout node (`layoutInfo`), which includes the padding a Material control adds up to its minimum
 * interactive size (a 40dp icon button is a 48dp node), and not `touchBoundsInRoot`: Compose widens the touch area of every clickable to 48dp by itself, so the
 * touch bounds of a 40dp custom box read 48dp and the sweep could never fail on it. A control that is only partly on screen (the end of a scroll area) is
 * measured whole, not as the clipped part. (`TouchTargetSweepGuardTest` pins all three.)
 *
 * The allow list ([TouchTargetAllowList]) holds today's controls that are smaller, each with a reason. It may only shrink.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TouchTargetSweepTest {
    @get:org.junit.Rule val nightModeReset = NightModeReset()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun sweep(scale: Float) {
        val app = AuditApp(compose, dark = false, scale = scale, populated = true)
        try {
            app.start()
            val density = compose.activity.resources.displayMetrics.density
            val allowed = TouchTargetAllowList.load()
            val record = RECORD
            val found = linkedMapOf<String, String>()
            val visited = mutableSetOf<String>()
            app.walk { surface, _, root -> visited += surface; TouchTargets.small(compose, density, root).forEach { (label, size) -> found.putIfAbsent("$surface|$label", size) } }
            assertTrue("The walk never reached ${AuditApp.newScreens(true) - visited}", visited.containsAll(AuditApp.newScreens(true)))
            if (record) {
                val file = File("../artifacts/ui-audit/touch-findings.jsonl").apply { parentFile.mkdirs() }
                found.forEach { (key, size) -> file.appendText(JSONObject().put("key", key).put("size", size).toString() + "\n") }
                return
            }
            val unexpected = found.filterKeys { it !in allowed.keys }
            assertTrue(
                "Touch target sweep found ${unexpected.size} control(s) under 48dp that are not in touch-target-allowlist.json. Make them 48dp; do not add entries.\n" +
                    unexpected.entries.joinToString("\n") { "${it.key} (${it.value})" },
                unexpected.isEmpty(),
            )
        } finally {
            app.restore()
        }
    }

    @Config(fontScale = 1f)
    @Test fun everyControlIsAtLeast48dpAtNormalText() = sweep(1f)

    @Config(fontScale = 1.15f)
    @Test fun everyControlIsAtLeast48dpAtTheOwnerFontScale() = sweep(1.15f)

    /**
     * The voice keyboard is its own surface, not a screen of the app, so [AuditApp] never reaches it. It is rendered the way [VoiceKeyboardScreenshotTest] does,
     * in every panel mode that has something to tap (idle, recording, working, inserted with Undo, error, blocked and busy), and measured with the same check. Findings are keyed "keyboard-<state>|<label>" in the same allow list.
     */
    private fun keyboardSweep(scale: Float) {
        assertEquals("The test must set @Config(fontScale = $scale)", scale, compose.activity.resources.configuration.fontScale)
        val send = EnterAction(EnterAction.Kind.EDITOR_ACTION, android.view.inputmethod.EditorInfo.IME_ACTION_SEND)
        val states = linkedMapOf(
            "keyboard-idle" to PanelUi(enter = send),
            "keyboard-recording" to PanelUi(PanelMode.LISTENING, StatusId.HINT_TAP, mic = MicAction.STOP, timer = "0:42", level = .6f, showDiscard = true, enter = send),
            "keyboard-inserted" to PanelUi(PanelMode.RESULT, StatusId.INSERTED, icon = PillKind.DONE, enter = send),
            // The status words are tappable only while the keyboard is working (a tap arms the cancel), so they need their own state.
            "keyboard-working" to PanelUi(PanelMode.WORKING, StatusId.TRANSCRIBING_PROGRESS, index = 3, total = 12, mic = MicAction.DISABLED, spinner = true, enter = send),
            // The other modes that carry a tappable control: Undo, Open app, the allow microphone orb and the busy meeting orb.
            "keyboard-undo" to PanelUi(PanelMode.RESULT, StatusId.INSERTED, icon = PillKind.DONE, undo = true, enter = send),
            "keyboard-error" to PanelUi(PanelMode.RESULT, StatusId.LITERAL, literal = "Could not reach your speech connection", icon = PillKind.ERROR, openApp = "studio", audioKept = true, enter = send),
            "keyboard-blocked" to PanelUi(PanelMode.BLOCKED, StatusId.MIC_NEEDED, mic = MicAction.ALLOW, enter = send),
            "keyboard-busy" to PanelUi(PanelMode.BUSY, StatusId.BUSY_MEETING, mic = MicAction.OPEN_MEETING, timer = "0:42", level = .6f, openApp = Routes.MEETING, enter = send),
        )
        var current by androidx.compose.runtime.mutableStateOf(states.getValue("keyboard-idle"))
        compose.setContent {
            BabbleFlowTheme(false) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.BottomCenter) {
                    VoiceKeyboardPanel(current, PanelActions(), SpeechPreview("en", true))
                }
            }
        }
        val density = compose.activity.resources.displayMetrics.density
        val allowed = TouchTargetAllowList.load()
        val found = linkedMapOf<String, String>()
        states.forEach { (surface, ui) ->
            current = ui
            compose.waitForIdle()
            TouchTargets.small(compose, density).forEach { (label, size) -> found.putIfAbsent("$surface|$label", size) }
        }
        val unexpected = found.filterKeys { it !in allowed.keys }
        assertTrue(
            "Touch target sweep found ${unexpected.size} voice keyboard control(s) under 48dp that are not in touch-target-allowlist.json. Make them 48dp; do not add entries.\n" +
                unexpected.entries.joinToString("\n") { "${it.key} (${it.value})" },
            unexpected.isEmpty(),
        )
    }

    @Config(fontScale = 1f)
    @Test fun keyboardIsAtLeast48dpAtNormalText() = keyboardSweep(1f)

    @Config(fontScale = 1.15f)
    @Test fun keyboardIsAtLeast48dpAtTheOwnerFontScale() = keyboardSweep(1.15f)

    /** The discard control is named on its own, so the failure says what it is and a loosened allow list cannot hide it. */
    @Config(fontScale = 1.15f)
    @Test fun keyboardDiscardIs48dpWideAndTall() {
        compose.setContent {
            BabbleFlowTheme(false) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    VoiceKeyboardPanel(PanelUi(PanelMode.LISTENING, StatusId.HINT_TAP, mic = MicAction.STOP, timer = "0:42", level = .6f, showDiscard = true), PanelActions(), SpeechPreview("en", true))
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("vk-discard").assertIsDisplayed().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
    }

    /** The keyboard must not change height when recording starts or stops: a taller panel moves its top edge and shifts the app behind it. */
    @Config(fontScale = 1f)
    @Test fun keyboardKeepsOneHeightInIdleRecordingWorkingAndInserted() {
        val send = EnterAction(EnterAction.Kind.EDITOR_ACTION, android.view.inputmethod.EditorInfo.IME_ACTION_SEND)
        val states = linkedMapOf(
            "idle" to PanelUi(enter = send),
            "recording" to PanelUi(PanelMode.LISTENING, StatusId.HINT_TAP, mic = MicAction.STOP, timer = "0:42", level = .6f, showDiscard = true, enter = send),
            "inserted" to PanelUi(PanelMode.RESULT, StatusId.INSERTED, icon = PillKind.DONE, enter = send),
            "working" to PanelUi(PanelMode.WORKING, StatusId.TRANSCRIBING_PROGRESS, index = 3, total = 12, mic = MicAction.DISABLED, spinner = true, enter = send),
        )
        var current by androidx.compose.runtime.mutableStateOf(states.getValue("idle"))
        compose.setContent {
            BabbleFlowTheme(false) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    VoiceKeyboardPanel(current, PanelActions(), SpeechPreview("en", true))
                }
            }
        }
        val heights = linkedMapOf<String, androidx.compose.ui.unit.Dp>()
        states.forEach { (name, ui) ->
            current = ui
            compose.waitForIdle()
            val bounds = compose.onNodeWithTag("voice-keyboard").getUnclippedBoundsInRoot()
            heights[name] = bounds.bottom - bounds.top
        }
        assertEquals("The keyboard height must be the same in every state: $heights", 1, heights.values.distinct().size)
    }

    /** The bigger discard control sits left of the status words: at the narrowest width and the largest text size neither overlaps the other nor leaves the screen. */
    @Config(qualifiers = "w320dp-h640dp-xhdpi", fontScale = 2f)
    @Test fun keyboardDiscardFitsBesideTheStatusAtTheNarrowestWidthAndLargestText() {
        compose.setContent {
            BabbleFlowTheme(false) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    VoiceKeyboardPanel(PanelUi(PanelMode.LISTENING, StatusId.HINT_TAP, mic = MicAction.STOP, timer = "0:42", level = .6f, showDiscard = true), PanelActions(), SpeechPreview("en", true))
                }
            }
        }
        compose.waitForIdle()
        val discard = compose.onNodeWithTag("vk-discard").assertIsDisplayed().getUnclippedBoundsInRoot()
        val status = compose.onNodeWithTag("vk-status").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("discard $discard must not overlap status $status", discard.right <= status.left)
        assertTrue("discard $discard must stay on the 320dp wide screen", discard.left >= 0.dp && discard.right <= 320.dp)
        assertTrue("status $status must stay on the 320dp wide screen", status.left >= 0.dp && status.right <= 320.dp)
    }

    /** The status words are a button while the keyboard is working, so they are named on their own: one line of text still gets a 48dp tall target. */
    @Config(fontScale = 1f)
    @Test fun keyboardWorkingStatusIs48dpTall() {
        compose.setContent {
            BabbleFlowTheme(false) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    VoiceKeyboardPanel(PanelUi(PanelMode.WORKING, StatusId.TRANSCRIBING_PROGRESS, index = 3, total = 12, mic = MicAction.DISABLED, spinner = true), PanelActions(), SpeechPreview("en", true))
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("vk-status").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
    }

    /**
     * The taller target must not push anything off the panel at the narrowest width and the largest text: the working panel is exactly as tall as the recording
     * panel, the status stays on the 320dp screen and inside the panel, and it is still 48dp tall.
     */
    @Config(qualifiers = "w320dp-h640dp-xhdpi", fontScale = 2f)
    @Test fun keyboardWorkingStatusDoesNotGrowThePanelAtTheNarrowestWidthAndLargestText() {
        val recording = PanelUi(PanelMode.LISTENING, StatusId.HINT_TAP, mic = MicAction.STOP, timer = "0:42", level = .6f, showDiscard = true)
        val working = PanelUi(PanelMode.WORKING, StatusId.TRANSCRIBING_PROGRESS, index = 3, total = 12, mic = MicAction.DISABLED, spinner = true)
        var current by androidx.compose.runtime.mutableStateOf(recording)
        compose.setContent {
            BabbleFlowTheme(false) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) { VoiceKeyboardPanel(current, PanelActions(), SpeechPreview("en", true)) }
            }
        }
        compose.waitForIdle()
        val recordingPanel = compose.onNodeWithTag("voice-keyboard").getUnclippedBoundsInRoot()
        current = working
        compose.waitForIdle()
        val panel = compose.onNodeWithTag("voice-keyboard").getUnclippedBoundsInRoot()
        val status = compose.onNodeWithTag("vk-status").assertIsDisplayed().assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
        assertEquals("The working panel must be as tall as the recording panel", recordingPanel.bottom - recordingPanel.top, panel.bottom - panel.top)
        assertTrue("status $status must stay on the 320dp wide screen", status.left >= 0.dp && status.right <= 320.dp)
        assertTrue("status $status must stay inside the panel $panel", status.top >= panel.top && status.bottom <= panel.bottom)
    }

    @Test fun theAllowListOnlyShrinks() {
        val entries = TouchTargetAllowList.entries()
        assertEquals("The allow list has ${entries.size} entries. It may only shrink: fix the control, delete the entry, then lower ALLOWLIST_CEILING.", ALLOWLIST_CEILING, entries.size)
        assertTrue("Every entry needs a reason", entries.all { it.reason.isNotBlank() })
        assertEquals("Entries must be unique", entries.size, entries.map { it.key }.toSet().size)
    }

    private companion object {
        /** Today's number of allow list entries. Lower it with every entry you delete; never raise it. */
        const val ALLOWLIST_CEILING = 2

        /** Set BABBLE_AUDIT_RECORD to write every finding to artifacts/ui-audit/touch-findings.jsonl instead of failing. Used to rebuild the list once, never to grow it. */
        val RECORD = System.getenv("BABBLE_AUDIT_RECORD") != null
    }
}

/** Finds the controls on the screen that is up now that are laid out smaller than 48dp in either direction. */
internal object TouchTargets {
    const val MIN_DP = 48f

    /** Rounding in the pixel to dp conversion. */
    private const val EPSILON = 0.5f

    /** Controls under [MIN_DP], as "label" to "WxHdp". The label is clock free. */
    fun small(rule: ComposeTestRule, density: Float, rootTag: String? = null): List<Pair<String, String>> =
        rule.onAllNodes(hasClickAction() or isToggleable() or isSelectable(), useUnmergedTree = false).fetchSemanticsNodes()
            .filter { LayoutFindings.within(it, rootTag) && visible(it) && !isSheetDragHandle(it, density) }
            .mapNotNull { node ->
                val w = node.layoutInfo.width / density
                val h = node.layoutInfo.height / density
                if (w + EPSILON < MIN_DP || h + EPSILON < MIN_DP) label(node) to "${w.toInt()}x${h.toInt()}dp" else null
            }

    /**
     * The grab bar Material draws at the top of a bottom sheet: the Material spec makes it 32dp wide (48dp tall). The sheet is also dismissed by swipe, scrim and
     * Back, so the handle is never the only way to close it, and the framework owns the control, so the sweep leaves it out rather than listing it on every sheet.
     * It is matched narrowly: the description is the platform's own drag handle string, the node is 32dp wide, and it sits in a dialog window (a sheet). A normal
     * 32dp control, or any other node that happens to say "Drag handle" outside a sheet, is still measured.
     */
    private fun isSheetDragHandle(node: SemanticsNode, density: Float): Boolean {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val id = context.resources.getIdentifier("m3c_bottom_sheet_drag_handle_description", "string", context.packageName)
        if (id == 0) return false
        val description = node.config.getOrNull(SemanticsProperties.ContentDescription)?.singleOrNull() ?: return false
        val wide = node.layoutInfo.width / density
        return description == context.getString(id) && wide in 31.5f..32.5f && inDialog(node)
    }

    private fun inDialog(node: SemanticsNode): Boolean {
        var up: SemanticsNode? = node
        while (up != null) { if (up.config.contains(SemanticsProperties.IsDialog)) return true; up = up.parent }
        return false
    }

    private fun visible(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.InvisibleToUser) == null && node.layoutInfo.let { it.width > 0 && it.height > 0 }

    private fun label(node: SemanticsNode): String =
        LayoutFindings.words(node).ifBlank { node.config.getOrNull(SemanticsProperties.TestTag) ?: "(control without words)" }
}

/** The checked in list of controls under 48dp that exist today, each with the reason it is still there. */
internal object TouchTargetAllowList {
    internal data class Entry(val surface: String, val label: String, val reason: String) { val key get() = "$surface|$label" }

    private fun file() = File("src/test/kotlin/dev/sudharsana/babbleflow/touch-target-allowlist.json")

    fun entries(): List<Entry> {
        val array = JSONObject(file().readText()).getJSONArray("entries")
        return (0 until array.length()).map { array.getJSONObject(it).let { e -> Entry(e.getString("surface"), e.getString("label"), e.getString("reason")) } }
    }

    fun load(): Map<String, Entry> = entries().associateBy { it.key }
}
