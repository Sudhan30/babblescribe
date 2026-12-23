package dev.sudharsana.babbleflow

import android.provider.Settings
import android.view.MotionEvent
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.view.KeyEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** The consent gate: nothing reaches Android's Accessibility settings until the user agrees on the disclosure. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class AccessibilityDisclosureTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val prefs get() = compose.activity.appPrefs()
    private fun title() = compose.activity.getString(AccessibilityDisclosure.TITLE)

    private fun open() {
        compose.setContent { BabbleFlowApp(compose.activity, "setup") }
        compose.onNodeWithText("Open Accessibility settings").performScrollTo().performClick()
    }
    /** The decor view of the open dialog window: key and touch events sent here reach the dialog like real input. */
    private fun dialogWindowView(): View {
        val root = compose.onNode(isDialog()).fetchSemanticsNode().root as View
        return root.rootView
    }
    private fun assertShownAndIdle() {
        compose.onNodeWithText(title()).assertExists()
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }
    private fun assertGone() {
        compose.waitForIdle()
        compose.onNodeWithText(title()).assertDoesNotExist()
        assertNull(shadowOf(compose.activity).nextStartedActivity)
        assertFalse(prefs.contains(Prefs.A11Y_DISCLOSURE_VERSION))
    }

    @Test fun `the button shows the disclosure and starts nothing`() {
        open(); assertShownAndIdle()
        AccessibilityDisclosure.paragraphs(compose.activity).forEach { compose.onNodeWithText(it).assertExists() }
        assertFalse(prefs.contains(Prefs.A11Y_DISCLOSURE_VERSION))
    }

    @Test fun `No thanks starts nothing and records nothing`() {
        open(); compose.onNodeWithText("No thanks").performClick(); assertGone()
    }

    @Test fun `Back starts nothing and records nothing`() {
        open()
        val dialog = dialogWindowView()
        dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        assertGone()
    }

    /** Deliver the event to the actual dialog callback; dismissal must never record agreement. */
    @Test fun `an outside tap takes the same dismiss path as Back and nothing else`() {
        open()
        val root = compose.onNode(isDialog()).fetchSemanticsNode().root as View
        var view: View? = root
        while (view != null && view !is DialogWindowProvider) view = view.parent as? View
        val window = (checkNotNull(view) as DialogWindowProvider).window
        val dialog = window.callback as android.app.Dialog
        // Compose 1.12 dismisses on a press and release both outside the content, not on ACTION_OUTSIDE alone.
        val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, -10f, -10f, 0)
        val up = MotionEvent.obtain(0, 10, MotionEvent.ACTION_UP, -10f, -10f, 0)
        try { compose.runOnIdle { dialog.onTouchEvent(down); dialog.onTouchEvent(up) } } finally { down.recycle(); up.recycle() }
        assertGone()
    }

    @Test fun `Agree opens Accessibility settings and records the current version`() {
        open()
        compose.onNodeWithText("Agree and open settings").performClick()
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(compose.activity).nextStartedActivity.action)
        assertEquals(AccessibilityDisclosure.VERSION, prefs.getInt(Prefs.A11Y_DISCLOSURE_VERSION, 0))
        assertEquals(5, AccessibilityDisclosure.VERSION)
    }

    @Test fun `Refresh with the service off goes through the disclosure`() {
        assertNull(DictationOverlayService.instance)
        compose.setContent { BabbleFlowApp(compose.activity, "setup") }
        compose.onNodeWithText("Having trouble?").performScrollTo().performClick()
        compose.onNodeWithText("Refresh floating mic").performScrollTo().performClick()
        assertShownAndIdle()
    }

    private val disabled = mutableListOf<DictationOverlayService>()
    private fun withServiceOn(block: (DictationOverlayService) -> Unit) {
        val service = Robolectric.buildService(DictationOverlayService::class.java).create().get()
        DictationOverlayService.instance = service
        val original = AccessibilityDisclosure.disableService
        AccessibilityDisclosure.disableService = { disabled += it }
        try { block(service) } finally { DictationOverlayService.instance = null; AccessibilityDisclosure.disableService = original }
    }

    @Test fun `a connected service with no recorded consent gets the one time prompt, and agreeing stops it`() = withServiceOn {
        assertEquals(0, AccessibilityDisclosure.acceptedVersion(compose.activity))
        compose.setContent { BabbleFlowApp(compose.activity, "settings") }
        compose.onNodeWithText("Keep the floating mic on?").assertExists()
        compose.onNodeWithText("Agree").performClick()
        compose.waitForIdle()
        assertEquals(AccessibilityDisclosure.VERSION, prefs.getInt(Prefs.A11Y_DISCLOSURE_VERSION, 0))
        assertNull(shadowOf(compose.activity).nextStartedActivity)
        assertTrue(disabled.isEmpty())
        assertFalse(AccessibilityDisclosure.needsConsent(compose.activity))
    }

    @Test fun `turning it off disables the service and records nothing`() = withServiceOn {
        compose.setContent { BabbleFlowApp(compose.activity, "settings") }
        compose.onNodeWithText("Turn it off").performClick()
        compose.waitForIdle()
        assertEquals(listOf(it), disabled)
        assertFalse(prefs.contains(Prefs.A11Y_DISCLOSURE_VERSION))
        compose.onNodeWithText("Keep the floating mic on?").assertDoesNotExist()
    }

    @Test fun `someone who agreed to version 1 with the service on sees the prompt once more, and agreeing records the current version`() = withServiceOn {
        prefs.edit().putInt(Prefs.A11Y_DISCLOSURE_VERSION, 1).commit()
        assertTrue(AccessibilityDisclosure.needsConsent(compose.activity))
        compose.setContent { BabbleFlowApp(compose.activity, "settings") }
        compose.onNodeWithText("Keep the floating mic on?").assertExists()
        AccessibilityDisclosure.paragraphs(compose.activity).forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("Agree").performClick()
        compose.waitForIdle()
        assertEquals(AccessibilityDisclosure.VERSION, prefs.getInt(Prefs.A11Y_DISCLOSURE_VERSION, 0))
        assertFalse(AccessibilityDisclosure.needsConsent(compose.activity))
        assertNull(shadowOf(compose.activity).nextStartedActivity); assertTrue(disabled.isEmpty())
    }

    @Test fun `someone who agreed to version 4 with the service on must agree again, and nothing else is reset`() = withServiceOn {
        prefs.edit().putInt(Prefs.A11Y_DISCLOSURE_VERSION, 4).putBoolean("service_master_enabled", true).putString("kept_setting", "kept").commit()
        assertTrue(AccessibilityDisclosure.needsConsent(compose.activity))
        compose.setContent { BabbleFlowApp(compose.activity, "settings") }
        compose.onNodeWithText("Keep the floating mic on?").assertExists()
        compose.waitForIdle()
        fun others() = prefs.all.filterKeys { it != Prefs.A11Y_DISCLOSURE_VERSION }
        val before = others()
        compose.onNodeWithText("Agree").performClick()
        compose.waitForIdle()
        assertEquals(5, prefs.getInt(Prefs.A11Y_DISCLOSURE_VERSION, 0))
        assertEquals(before, others())
        assertFalse(AccessibilityDisclosure.needsConsent(compose.activity))
    }

    private fun keepTitle() = compose.onNodeWithText("Keep the floating mic on?")
    private fun back() {
        val dialog = dialogWindowView()
        dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        compose.waitForIdle()
    }
    private fun leaveAndReturn() {
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        compose.waitForIdle()
    }

    /** A new process has another name than the one a dismissal was saved under. The field is private to the app, so the test reaches it by name. */
    private fun newProcess() {
        val field = Class.forName("dev.sudharsana.babbleflow.AccessibilityDisclosureKt").getDeclaredField("consentProcess").apply { isAccessible = true }
        field.set(null, java.util.UUID.randomUUID().toString())
    }

    @Test fun `a dismissal lasts one launch, and a fresh launch or a new process asks again`() = withServiceOn {
        val tester = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        var open by mutableStateOf(true)
        tester.setContent { if (open) ExistingServiceConsent(compose.activity) }
        back(); keepTitle().assertDoesNotExist()
        tester.emulateSavedInstanceStateRestore()
        keepTitle().assertDoesNotExist()
        leaveAndReturn()
        keepTitle().assertDoesNotExist()
        // The app is swiped away and opened again: a fresh screen with no saved state, even while the process lives.
        open = false; compose.waitForIdle(); open = true; compose.waitForIdle()
        keepTitle().assertExists()
        back(); keepTitle().assertDoesNotExist()
        // The process is killed: saved state comes back, but it names the old process.
        newProcess()
        tester.emulateSavedInstanceStateRestore()
        keepTitle().assertExists()
        assertFalse(prefs.contains(Prefs.A11Y_DISCLOSURE_VERSION))
    }

    @Test fun `after Turn it off, a service that is on again without agreement is asked about on the next resume`() = withServiceOn {
        compose.setContent { ExistingServiceConsent(compose.activity) }
        compose.onNodeWithText("Turn it off").performClick()
        compose.waitForIdle()
        keepTitle().assertDoesNotExist()
        // The stand in for disableService leaves the service connected, which is what switching it on again looks like.
        leaveAndReturn()
        keepTitle().assertExists()
        assertFalse(prefs.contains(Prefs.A11Y_DISCLOSURE_VERSION))
    }

    @Test fun `a service that connects after the screen opened is asked about on the next resume`() {
        compose.setContent { ExistingServiceConsent(compose.activity) }
        keepTitle().assertDoesNotExist()
        withServiceOn {
            leaveAndReturn()
            keepTitle().assertExists()
        }
    }

    @Test fun `a dismissed question stays dismissed when the app resumes`() = withServiceOn {
        compose.setContent { ExistingServiceConsent(compose.activity) }
        back()
        leaveAndReturn()
        keepTitle().assertDoesNotExist()
    }

    @Test fun `current version consent needs no prompt`() = withServiceOn {
        prefs.edit().putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION).commit()
        assertFalse(AccessibilityDisclosure.needsConsent(compose.activity))
    }

    @Test fun `the disclosure names Undo and the policy text matches it`() {
        assertTrue(AccessibilityDisclosure.paragraphs(compose.activity).any { it.contains("Undo") })
        val privacy = File("../PRIVACY.md").takeIf { it.isFile } ?: File("PRIVACY.md")
        assertTrue(privacy.readText().contains("if you then tap Undo it reads the field once more"))
    }

    @Test fun `no prompt when consent is recorded or the service is off`() {
        compose.setContent { BabbleFlowApp(compose.activity, "settings") }
        compose.onNodeWithText("Keep the floating mic on?").assertDoesNotExist()
        assertFalse(AccessibilityDisclosure.needsConsent(compose.activity))
        withServiceOn {
            assertTrue(AccessibilityDisclosure.needsConsent(compose.activity))
            prefs.edit().putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION).commit()
            assertFalse(AccessibilityDisclosure.needsConsent(compose.activity))
        }
    }

    @Test fun `the Play declaration doc holds exactly the English text the dialog renders`() {
        val c = compose.activity
        val doc = (File("../docs/PLAY-ACCESSIBILITY-DECLARATION.md").takeIf { it.isFile } ?: File("docs/PLAY-ACCESSIBILITY-DECLARATION.md")).readText()
        fun section(name: String) = doc.substringAfter("## $name\n").substringBefore("\n## ").trim().split(Regex("\n\\s*\n")).map { it.trim() }.filter { it.isNotEmpty() }
        assertEquals(listOf(c.getString(AccessibilityDisclosure.TITLE)), section("Title"))
        assertEquals(AccessibilityDisclosure.paragraphs(c) + c.getString(R.string.a11y_command_recheck), section("Disclosure text"))
        assertEquals(listOf(c.getString(AccessibilityDisclosure.AGREE), c.getString(AccessibilityDisclosure.DECLINE)), section("Buttons"))
        assertTrue(doc.contains("Title: " + c.getString(R.string.a11y_keep_title)))
        assertTrue(doc.contains("Its buttons are " + c.getString(R.string.a11y_keep_agree) + " and " + c.getString(R.string.a11y_keep_off) + "."))
    }

    @Test fun `the disclosure says what the Play policy needs`() {
        val text = AccessibilityDisclosure.paragraphs(compose.activity).joinToString(" ")
        listOf("which app is in front", "just before and just after each paste", "add a space before your dictated words", "replace it for a voice command", "if you tap Undo", "stays on your phone and is not saved", "to your writing connection: your server or a cloud connection", "If you have not chosen one, it goes to your paired server",
            "skips fields that apps mark as passwords", "ads or analytics", "not an accessibility tool").forEach { assertTrue(it, text.contains(it)) }
        assertFalse(text.contains("—") || text.contains("–"))
    }

    private val guarded = listOf("ACCESSIBILITY_SETTINGS", "ACCESSIBILITY_DETAILS_SETTINGS", "AccessibilityDisclosure.agree(", "detailsIntent(")
    private fun offenders(root: File) = root.walkTopDown().filter { it.extension == "kt" && it.name != "AccessibilityDisclosure.kt" }
        .filter { f -> f.readText().let { t -> guarded.any { t.contains(it) } } }.map { it.name }.toList()

    @Test fun `only AccessibilityDisclosure starts Accessibility settings`() {
        assertEquals(emptyList<String>(), offenders(File("src/main/kotlin")))
        assertTrue(File("src/main/kotlin/dev/sudharsana/babbleflow/AccessibilityDisclosure.kt").readText().contains("ACTION_ACCESSIBILITY_SETTINGS"))
    }

    @Test fun `the scan catches a planted call in another file`() {
        val dir = kotlin.io.path.createTempDirectory("scan").toFile()
        try {
            for ((name, body) in mapOf("A.kt" to "c.openSystem(Settings.ACTION_ACCESSIBILITY_SETTINGS)", "B.kt" to "Intent(\"android.settings.ACCESSIBILITY_DETAILS_SETTINGS\")",
                "C.kt" to "AccessibilityDisclosure.detailsIntent(c)", "D.kt" to "AccessibilityDisclosure.agree(c)", "E.kt" to "val x = 1")) File(dir, name).writeText(body)
            assertEquals(listOf("A.kt", "B.kt", "C.kt", "D.kt"), offenders(dir).sorted())
        } finally { dir.deleteRecursively() }
    }
}
