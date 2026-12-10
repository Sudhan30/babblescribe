package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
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
 * Every screen and pop-up of the app, on a synthetic populated phone, at the font scales and window sizes that matter (1.0, the owner's 1.15, 2.0, and a
 * landscape window). It fails on clipped or cut off text, a word broken in the middle, or a control pushed off the side, except for the problems named in
 * layout-audit-allowlist.json, which holds today's known failures and may only shrink. [AuditApp] drives the screens; [LayoutFindings] judges them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WholeAppLayoutAuditTest {
    @get:org.junit.Rule val nightModeReset = NightModeReset()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun audit(dark: Boolean, scale: Float, populated: Boolean = true) {
        val app = AuditApp(compose, dark, scale, populated)
        try {
            app.start()
            val directory = File("../artifacts/ui-audit/${app.name}").apply { mkdirs() }
            val found = linkedMapOf<String, LayoutFinding>()
            val visited = mutableSetOf<String>()
            app.walk { surface, file, root ->
                visited += surface
                LayoutFindings.collect(compose, root).forEach { found.putIfAbsent(it.key(surface), it) }
                if (CAPTURE) ScreenCapture.capture(compose, compose.activity.window.decorView, File(directory, "$file.png"))
            }
            assertTrue("The walk never reached ${AuditApp.newScreens(populated) - visited}", visited.containsAll(AuditApp.newScreens(populated)))
            verify(app.name, found)
        } finally {
            app.restore()
        }
    }

    /** Fails on any finding that is not in the allow list, and (in record mode) writes what was found instead. */
    private fun verify(config: String, found: Map<String, LayoutFinding>) {
        val allowed = LayoutAllowList.load()
        if (RECORD) {
            val file = File("../artifacts/ui-audit/findings.jsonl").apply { parentFile.mkdirs() }
            found.forEach { (key, f) -> file.appendText(JSONObject().put("config", config).put("key", key).put("kind", f.kind).put("text", f.text).toString() + "\n") }
            return
        }
        val unexpected = found.keys.filter { it !in allowed.keys }
        assertTrue(
            "Layout audit ($config) found ${unexpected.size} problem(s) that are not in layout-audit-allowlist.json. Fix the layout; do not add entries.\n" +
                unexpected.joinToString("\n"),
            unexpected.isEmpty(),
        )
    }

    @Test fun theAllowListOnlyShrinks() {
        val entries = LayoutAllowList.entries()
        assertEquals("The allow list has ${entries.size} entries. It may only shrink: fix the layout, delete the entry, then lower ALLOWLIST_CEILING.", ALLOWLIST_CEILING, entries.size)
        assertTrue("Every entry needs a reason", entries.all { it.reason.isNotBlank() })
        assertEquals("Entries must be unique", entries.size, entries.map { it.key }.toSet().size)
    }

    @Config(qualifiers = "w412dp-h892dp-xhdpi", fontScale = 1f)
    @Test fun normalLight() = audit(false, 1f)
    @Config(qualifiers = "w412dp-h892dp-xhdpi", fontScale = 1f)
    @Test fun normalDark() = audit(true, 1f)
    /** The owner's font scale. */
    @Config(qualifiers = "w412dp-h892dp-xhdpi", fontScale = 1.15f)
    @Test fun ownerFontScale() = audit(false, 1.15f)
    @Config(qualifiers = "w640dp-h320dp-xhdpi", fontScale = 2f)
    @Test fun landscapeLargeText() = audit(false, 2f)
    @Config(fontScale = 2f)
    @Test fun narrowLightLargeText() = audit(false, 2f)
    @Config(fontScale = 2f)
    @Test fun narrowDarkLargeText() = audit(true, 2f)
    @Config(fontScale = 2f)
    @Test fun narrowEmpty() = audit(false, 2f, populated = false)

    private companion object {
        /** Today's number of allow list entries. Lower it with every entry you delete; never raise it. */
        const val ALLOWLIST_CEILING = 43

        /** Set BABBLE_UI_CAPTURE to draw a PNG per screen into artifacts/ui-audit (scripts/render_review.sh does). Off in the gate: drawing is slow. */
        val CAPTURE = System.getenv("BABBLE_UI_CAPTURE") != null

        /** Set BABBLE_AUDIT_RECORD to write every finding to artifacts/ui-audit/findings.jsonl instead of failing. Used to rebuild the list once, never to grow it. */
        val RECORD = System.getenv("BABBLE_AUDIT_RECORD") != null
    }
}

/** The checked in list of layout problems that exist today, each with the reason it is still there. */
internal object LayoutAllowList {
    internal data class Entry(val route: String, val kind: String, val text: String, val reason: String) { val key get() = "$route|$kind|$text" }

    private fun file() = File("src/test/kotlin/dev/sudharsana/babbleflow/layout-audit-allowlist.json")

    fun entries(): List<Entry> {
        val array = JSONObject(file().readText()).getJSONArray("entries")
        return (0 until array.length()).map { array.getJSONObject(it).let { e -> Entry(e.getString("route"), e.getString("kind"), e.getString("text"), e.getString("reason")) } }
    }

    fun load(): Map<String, Entry> = entries().associateBy { it.key }
}
