package dev.sudharsana.babbleflow

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SensitiveClipTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val clipboard get() = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    @Test fun `the copied secret is marked sensitive and is taken back after a minute`() {
        SensitiveClip.copy(context, SensitiveClip.PASSWORD_LABEL, "ABCD-EFGH")
        val clip = clipboard.primaryClip!!
        assertEquals("ABCD-EFGH", clip.getItemAt(0).text.toString())
        assertTrue(clip.description.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(SensitiveClip.CLEAR_AFTER_MS - 1000))
        assertNotNull("still there before the minute is up", clipboard.primaryClip)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2000))
        assertTrue("gone after it", clipboard.primaryClip == null || clipboard.primaryClip!!.itemCount == 0 || clipboard.primaryClipDescription == null)
        assertFalse(clipboard.hasPrimaryClip() && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "ABCD-EFGH")
    }
    @Test fun `something the user copied meanwhile is left alone`() {
        SensitiveClip.copy(context, SensitiveClip.PASSWORD_LABEL, "ABCD-EFGH")
        clipboard.setPrimaryClip(ClipData.newPlainText("note", "my own copy"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(SensitiveClip.CLEAR_AFTER_MS + 1000))
        assertEquals("my own copy", clipboard.primaryClip!!.getItemAt(0).text.toString())
        assertFalse(SensitiveClip.clearIfStillOurs(context, SensitiveClip.PASSWORD_LABEL))
    }
    @Test fun `clearing reports whether it cleared`() {
        SensitiveClip.copy(context, SensitiveClip.PASSWORD_LABEL, "x")
        assertTrue(SensitiveClip.clearIfStillOurs(context, SensitiveClip.PASSWORD_LABEL))
        assertFalse(SensitiveClip.clearIfStillOurs(context, SensitiveClip.PASSWORD_LABEL))
    }
    @Test fun `a clip the timer could not read stays pending and is cleared when the dialog closes`() {
        SensitiveClip.copy(context, SensitiveClip.PASSWORD_LABEL, "ABCD-EFGH")
        assertTrue(SensitiveClip.PASSWORD_LABEL in SensitiveClip.pendingLabels())
        // The app comes back before the minute is up: nothing is taken yet. The dialog closing takes it at once.
        assertFalse(SensitiveClip.clearPending(context, onlyExpired = true))
        assertNotNull(clipboard.primaryClip)
        assertTrue(SensitiveClip.clearPending(context, onlyExpired = false))
        assertFalse(SensitiveClip.PASSWORD_LABEL in SensitiveClip.pendingLabels())
        assertFalse(clipboard.hasPrimaryClip() && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "ABCD-EFGH")
    }
    @Test fun `coming back to the front after the minute clears it, and another app's clip ends the wait without being touched`() {
        SensitiveClip.copy(context, SensitiveClip.PASSWORD_LABEL, "ABCD-EFGH")
        // Time passes with the timer unable to read (modelled by the pending entry aging).
        val field = SensitiveClip::class.java.getDeclaredField("pending").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") val map = field.get(SensitiveClip) as java.util.concurrent.ConcurrentHashMap<String, Long>
        map[SensitiveClip.PASSWORD_LABEL] = System.currentTimeMillis() - SensitiveClip.CLEAR_AFTER_MS - 1
        assertTrue(SensitiveClip.clearPending(context, onlyExpired = true))
        SensitiveClip.copy(context, SensitiveClip.PASSWORD_LABEL, "again")
        clipboard.setPrimaryClip(ClipData.newPlainText("note", "mine"))
        assertFalse(SensitiveClip.clearPending(context, onlyExpired = false))
        assertEquals("mine", clipboard.primaryClip!!.getItemAt(0).text.toString())
        assertTrue(SensitiveClip.pendingLabels().isEmpty())
    }
    @Test fun `a clipboard the app may not read leaves the clip pending, and it is cleared once it can be read`() {
        SensitiveClip.copy(context, SensitiveClip.PASSWORD_LABEL, "ABCD-EFGH")
        SensitiveClip.describe = { null } // the app is in the background on Android 10 or later
        try {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(SensitiveClip.CLEAR_AFTER_MS + 1000))
            assertNotNull("the timer could not clear it", clipboard.primaryClip)
            assertTrue(SensitiveClip.PASSWORD_LABEL in SensitiveClip.pendingLabels())
            assertFalse(SensitiveClip.clearPending(context, onlyExpired = false))
            assertNotNull(clipboard.primaryClip)
        } finally {
            SensitiveClip.describe = { it.primaryClipDescription }
        }
        // The window has focus again.
        val field = SensitiveClip::class.java.getDeclaredField("pending").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") (field.get(SensitiveClip) as java.util.concurrent.ConcurrentHashMap<String, Long>)[SensitiveClip.PASSWORD_LABEL] = System.currentTimeMillis() - SensitiveClip.CLEAR_AFTER_MS - 1
        assertTrue(SensitiveClip.clearPending(context, onlyExpired = true))
        assertFalse(clipboard.hasPrimaryClip() && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "ABCD-EFGH")
    }

    // The editor clears a pasted key's clip after Save, but only when the clipboard still holds that same item.
    private fun copyFromAnotherApp(text: String): Long {
        // A clip's timestamp is taken when it is made; let the clock move so two clips never share one.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        clipboard.setPrimaryClip(ClipData.newPlainText("from the page", text))
        return SensitiveClip.currentTimestamp(context)!!
    }

    @Test fun `clearIfUnchanged clears a clip whose timestamp is the one remembered`() {
        val stamp = copyFromAnotherApp("pasted-key-value")
        assertTrue(SensitiveClip.clearIfUnchanged(context, stamp))
        assertFalse(clipboard.hasPrimaryClip() && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "pasted-key-value")
    }

    @Test fun `clearIfUnchanged leaves a newer clip alone`() {
        val stamp = copyFromAnotherApp("pasted-key-value")
        val newer = copyFromAnotherApp("something the user copied after")
        assertNotEquals(stamp, newer)
        assertFalse(SensitiveClip.clearIfUnchanged(context, stamp))
        assertEquals("something the user copied after", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test fun `clearIfUnchanged clears nothing without a remembered timestamp or a readable clipboard`() {
        val stamp = copyFromAnotherApp("pasted-key-value")
        assertFalse(SensitiveClip.clearIfUnchanged(context, null))
        SensitiveClip.describe = { null }
        try { assertFalse(SensitiveClip.clearIfUnchanged(context, stamp)) } finally { SensitiveClip.describe = { it.primaryClipDescription } }
        assertEquals("pasted-key-value", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test fun `clearIfUnchanged reads only the clip description, never the text`() {
        // Reading the clip itself would make Android show its "pasted" notice again, so the proof is structural: the body names the description
        // and clearPrimaryClip, and nothing that reads the clip's items.
        val source = java.io.File("src/main/kotlin/dev/sudharsana/babbleflow/SensitiveClip.kt").readText()
        val body = source.substringAfter("fun clearIfUnchanged").substringBefore("/** How the clipboard's description")
        assertTrue(body.contains("describe(clipboard)"))
        assertFalse(Regex("\\.primaryClip\\b(?!Description)|getPrimaryClip\\(|getItemAt|\\.text\\b").containsMatchIn(body.replace("clearPrimaryClip", "")))
    }
}
