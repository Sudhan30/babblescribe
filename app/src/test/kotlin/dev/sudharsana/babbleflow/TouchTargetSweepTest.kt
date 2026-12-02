package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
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
            app.walk { surface, _ -> visited += surface; TouchTargets.small(compose, density).forEach { (label, size) -> found.putIfAbsent("$surface|$label", size) } }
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
    fun small(rule: ComposeTestRule, density: Float): List<Pair<String, String>> =
        rule.onAllNodes(hasClickAction() or isToggleable() or isSelectable(), useUnmergedTree = false).fetchSemanticsNodes()
            .filter { visible(it) && !isSheetDragHandle(it, density) }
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
