package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Pins the floating mic's accessibility scope (ADR-007 section 1a). Parses the source XML so every attribute is visible. */
@RunWith(RobolectricTestRunner::class)
class AccessibilityConfigTest {
    private val ns = "http://schemas.android.com/apk/res/android"
    private val attrs: Map<String, String> by lazy {
        val file = listOf("src/main/res/xml/accessibility_service_config.xml", "app/src/main/res/xml/accessibility_service_config.xml")
            .map(::File).first { it.isFile }
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val node = factory.newDocumentBuilder().parse(file).documentElement
        assertEquals("accessibility-service", node.tagName)
        (0 until node.attributes.length).map { node.attributes.item(it) }
            .filter { it.namespaceURI == ns }
            .associate { it.localName to it.nodeValue }
    }

    private fun set(name: String) = attrs.getValue(name).split("|").toSet()

    @Test fun `event mask is only window wake ups`() {
        assertEquals(setOf("typeWindowStateChanged", "typeWindowsChanged"), set("accessibilityEventTypes"))
    }

    @Test fun `only interactive windows flag is set`() {
        assertEquals(setOf("flagRetrieveInteractiveWindows"), set("accessibilityFlags"))
    }

    @Test fun `window content is retrievable and it says it is not an accessibility tool`() {
        assertEquals("true", attrs["canRetrieveWindowContent"])
        assertEquals("false", attrs["isAccessibilityTool"])
    }

    @Test fun `no attribute outside the decided set`() {
        val allowed = setOf(
            "accessibilityEventTypes", "accessibilityFeedbackType", "accessibilityFlags",
            "canRetrieveWindowContent", "isAccessibilityTool", "notificationTimeout", "description",
        )
        assertEquals(emptySet<String>(), attrs.keys - allowed)
        for (absent in listOf(
            "canPerformGestures", "canTakeScreenshot", "canRequestFilterKeyEvents", "packageNames",
            "settingsActivity", "canControlMagnification", "canRequestTouchExplorationMode",
        )) assertFalse("$absent must stay absent", attrs.containsKey(absent))
    }

    private fun configText() = listOf("src/main/res/xml/accessibility_service_config.xml", "app/src/main/res/xml/accessibility_service_config.xml")
        .map(::File).first { it.isFile }.readText()
    private fun attrsOf(xml: String): Map<String, String> {
        val node = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(xml.byteInputStream()).documentElement
        return (0 until node.attributes.length).map { node.attributes.item(it) }.filter { it.namespaceURI == ns }.associate { it.localName to it.nodeValue }
    }
    private val pinnedEvents = setOf("typeWindowStateChanged", "typeWindowsChanged")
    private val pinnedFlags = setOf("flagRetrieveInteractiveWindows")

    /**
     * Mutation check (ADR-010 BW-008): Undo works inside this config, so the pins above must fail when the config grows. Each mutation edits the real
     * file text and is read back; the scripts/tests Play P0 test fails an extra event type the same way.
     */
    @Test fun `an extra event type or flag in the config would fail the pins`() {
        val real = configText()
        assertEquals(pinnedEvents, attrsOf(real).getValue("accessibilityEventTypes").split("|").toSet())
        for (extra in listOf("typeViewTextChanged", "typeViewTextSelectionChanged", "typeWindowContentChanged", "typeViewFocused")) {
            val mutated = real.replace("typeWindowsChanged\"", "typeWindowsChanged|$extra\"")
            assertNotEquals(real, mutated)
            assertNotEquals("$extra must fail the event pin", pinnedEvents, attrsOf(mutated).getValue("accessibilityEventTypes").split("|").toSet())
        }
        for (extra in listOf("flagReportViewIds", "flagIncludeNotImportantViews", "flagRequestFilterKeyEvents")) {
            val mutated = real.replace("flagRetrieveInteractiveWindows\"", "flagRetrieveInteractiveWindows|$extra\"")
            assertNotEquals(real, mutated)
            assertNotEquals("$extra must fail the flag pin", pinnedFlags, attrsOf(mutated).getValue("accessibilityFlags").split("|").toSet())
        }
    }

    @Test fun `Undo asks for no event, flag or capability`() {
        val source = File("src/main/kotlin/dev/sudharsana/babbleflow/OverlayUndo.kt").readText()
        assertFalse(source.contains("TYPE_VIEW") || source.contains("setServiceInfo") || source.contains("AccessibilityEvent"))
        assertEquals(pinnedEvents, set("accessibilityEventTypes")); assertEquals(pinnedFlags, set("accessibilityFlags"))
    }

    @Test fun `dropped flags and events stay dropped`() {
        val all = set("accessibilityEventTypes") + set("accessibilityFlags")
        for (dropped in listOf(
            "typeWindowContentChanged", "typeViewClicked", "typeViewFocused", "flagInputMethodEditor",
            "flagReportViewIds", "flagRequestTouchExplorationMode", "flagRequestAccessibilityButton",
        )) assertTrue("$dropped must stay absent", dropped !in all)
    }
}
