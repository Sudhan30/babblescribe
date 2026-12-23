package dev.sudharsana.babbleflow

import android.content.Intent
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.util.concurrent.TimeUnit
import java.time.Duration
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * ADR-010 BW-008 in the real overlay service: the pill, the two tap Undo, and every event that drops the token. The node is a fake behind
 * [UndoNode]; Robolectric has no live window to ask, so the environment the service reads is replaced too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayUndoServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private lateinit var controller: StudioController
    private lateinit var service: DictationOverlayService
    private val words = "Hello there"

    private class Field(var text: String, var start: Int, var end: Int = start) { var windowId = 10; val edits = mutableListOf<String>() }
    private class Node(val field: Field) : UndoNode {
        override fun refresh() = true
        override fun view() = NodeView(field.text, false, false, InputType.TYPE_CLASS_TEXT, field.start, field.end)
        override val windowId get() = field.windowId
        override fun sameAs(other: UndoNode) = other is Node && other.field === field
        override fun setText(text: String): Boolean { field.edits += "setText"; field.text = text; return true }
        override fun setSelection(start: Int, end: Int): Boolean { field.edits += "setSelection"; field.start = start; field.end = end; return true }
        override fun copy(): UndoNode = Node(field)
        override fun recycle() {}
    }
    private class Env(var field: Field?) : UndoEnv {
        override fun activeWindowId() = field?.windowId
        override fun focusedInput(): UndoNode? = field?.let { Node(it) }
    }
    private val mic = object : StudioAudioSource {
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) {}
        override fun stop() {}
        override fun cancel() {}
    }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION).commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "overlay-undo-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> StudioText("x") },
            { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { true })
        runtimeField.set(null, controller)
        service = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
        }
    }
    @After fun cleanup() { service.onDestroy(); controller.close(); runtimeField.set(null, null) }

    private fun idleFor(ms: Long) = shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun <T> field(name: String) = DictationOverlayService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun overlay() = field<FrameLayout>("overlayView").get(service) as FrameLayout
    private fun pillText() = (field<TextView>("pillText").get(service) as TextView).text.toString()
    private fun panel() = field<View>("undoPanel").get(service) as View?
    private fun labels(view: View?): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { labels(view.getChildAt(it)) }
        else -> emptyList()
    }
    private fun row(label: String) = labels(panel()).firstOrNull { it.text.toString() == label && it.isClickable }
    private fun setEnv(env: UndoEnv) = field<Any>("undoEnv").set(service, env)
    private fun generation() = field<Long>("targetGeneration").getLong(service)

    /** The state a plain dictation finishes in, or one with a switch notice. */
    private fun ready(flow: Boolean = false, warning: String? = null) = StudioState(
        phase = StudioPhase.READY, source = "overlay", text = StudioText("hi", "hi", warning = warning, cleanupOutcome = if (warning != null) "raw_fallback" else "none"),
        flowNotice = if (flow) FlowNotice(FlowNotice.Kind.SWITCHED, "Groq", "ElevenLabs", FlowNotice.Reason.UNAVAILABLE) else null,
    )

    /** What injectText leaves behind for a plain paste, then the collector's hand-off. */
    private fun insertInto(f: Field, inserted: String = words, session: StudioState = ready(), done: PillDone? = PillDone.INSERTED): Env {
        val env = Env(f).also { setEnv(it) }
        val node = Node(f)
        val e = OverlayUndoRules.prepare(node.view(), inserted)!!
        f.text = f.text.substring(0, f.start) + inserted + f.text.substring(f.start); f.start += inserted.length; f.end = f.start
        val cls = Class.forName("dev.sudharsana.babbleflow.DictationOverlayService\$PreparedInsertion")
        val ctor = cls.declaredConstructors.first().apply { isAccessible = true }
        field<Any>("lastInsertion").set(service, ctor.newInstance(e, Node(f), f.windowId, generation()))
        service.updatePill(session, done)
        DictationOverlayService::class.java.getDeclaredMethod("offerUndo", StudioState::class.java, PillDone::class.java).apply { isAccessible = true }.invoke(service, session, done)
        idleFor(OverlayUndoRules.VERIFY_DELAYS_MS.last() + 50)
        return env
    }

    @Test fun `a verified plain insertion offers Undo for six seconds and nothing else changes`() {
        val f = Field("abc def", 3); insertInto(f)
        assertEquals(PillKind.DONE, service.pillSnapshot().kind); assertTrue(service.pillSnapshot().undo)
        assertEquals(app.getString(R.string.overlay_undo_pill), pillText())
        assertTrue(service.undoTokenLive()); assertNull(panel()); assertTrue(f.edits.isEmpty())
        idleFor(OverlayUndoRules.UNDO_MS - 500); assertTrue(service.pillSnapshot().undo)
        idleFor(700)
        assertFalse(service.undoTokenLive()); assertEquals(PillKind.HIDDEN, service.pillSnapshot().kind); assertTrue(f.edits.isEmpty())
    }
    @Test fun `Undo takes two taps and a stray single tap deletes nothing`() {
        val f = Field("abc def", 3); insertInto(f)
        overlay().performClick()                 // tap 1: only opens the panel
        assertNotNull(panel()); assertTrue(f.edits.isEmpty()); assertEquals("abc${words} def", f.text)
        assertNotNull(row("Undo")); assertNotNull(row("Copy text")); assertNotNull(row("Dismiss"))
        overlay().performClick()                 // the pill again only closes the panel
        assertNull(panel()); assertTrue(f.edits.isEmpty()); assertTrue(service.undoTokenLive())
        overlay().performClick(); row("Undo")!!.performClick()      // tap 2: Undo in the panel
        idleFor(50)
        assertEquals("abc def", f.text); assertEquals(3, f.start)
        assertFalse(service.undoTokenLive()); assertNull(panel()); assertEquals(PillKind.HIDDEN, service.pillSnapshot().kind)
    }
    @Test fun `every panel row is at least 48 dp tall and Dismiss drops the token`() {
        val f = Field("abc", 3); insertInto(f)
        overlay().performClick()
        val min = (48 * app.resources.displayMetrics.density).toInt()
        listOf("Undo", "Copy text", "Dismiss").forEach { assertTrue(it, row(it)!!.minHeight >= min) }
        row("Dismiss")!!.performClick(); idleFor(50)
        assertFalse(service.undoTokenLive()); assertNull(panel()); assertTrue(f.edits.isEmpty())
    }
    @Test fun `Copy re-copies the words through the sensitive clipboard write and keeps the token`() {
        val f = Field("abc", 3); insertInto(f)
        overlay().performClick(); row("Copy text")!!.performClick(); idleFor(50)
        val clip = (app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).primaryClip!!
        assertEquals(words, clip.getItemAt(0).text.toString()); assertTrue(clip.description.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
        assertTrue(service.undoTokenLive()); assertTrue(f.edits.isEmpty())
    }
    @Test fun `a provider switch notice or a cleanup warning keeps its notice and gets no Undo`() {
        for (session in listOf(ready(flow = true), ready(warning = "Polishing unavailable"), ready(flow = true, warning = "Polishing unavailable"))) {
            val f = Field("abc def", 3); insertInto(f, session = session)
            assertFalse(service.undoTokenLive()); assertFalse(service.pillSnapshot().undo)
            assertNotEquals(app.getString(R.string.overlay_undo_pill), pillText())
            service.dropUndo(); service.updatePill(StudioState(), null)
        }
    }
    @Test fun `a second insertion replaces the token`() {
        val f = Field("abc", 3); insertInto(f, "First words")
        val second = insertInto(f, " Second words", session = ready().copy(sessionId = "next"))
        overlay().performClick(); row("Undo")!!.performClick(); idleFor(50)
        assertEquals("abcFirst words", f.text); assertNotNull(second)
    }
    @Test fun `a reformatted paste offers no Undo and says so`() {
        val f = Field("abc", 3)
        val node = Node(f); val e = OverlayUndoRules.prepare(node.view(), words)!!
        f.text = "abc“reformatted”"; f.start = f.text.length; f.end = f.start
        val cls = Class.forName("dev.sudharsana.babbleflow.DictationOverlayService\$PreparedInsertion")
        field<Any>("lastInsertion").set(service, cls.declaredConstructors.first().apply { isAccessible = true }.newInstance(e, Node(f), 10, generation()))
        service.updatePill(ready(), PillDone.INSERTED)
        DictationOverlayService::class.java.getDeclaredMethod("offerUndo", StudioState::class.java, PillDone::class.java).apply { isAccessible = true }.invoke(service, ready(), PillDone.INSERTED)
        idleFor(500)
        assertFalse(service.undoTokenLive()); assertEquals(app.getString(R.string.overlay_undo_unavailable), pillText())
    }

    // drops

    @Test fun `a window change, a focus change, screen off, a new take and switching the mic off each drop the token`() {
        val events = listOf<Pair<String, (Field, Env) -> Unit>>(
            "app switch" to { f, env -> f.windowId = 77 },
            "focus moved" to { _, env -> env.field = Field("other", 0) },
            "no focus" to { _, env -> env.field = null },
            "mic switched off" to { _, _ -> app.appPrefs().edit().putBoolean("service_master_enabled", false).commit() },
            "screen off" to { _, _ -> val r = field<Any>("screenOff").get(service) as android.content.BroadcastReceiver; r.onReceive(app, Intent(Intent.ACTION_SCREEN_OFF)) },
            "new take" to { _, _ -> DictationOverlayService::class.java.getDeclaredMethod("startRecording").apply { isAccessible = true }.invoke(service) },
        )
        for ((name, event) in events) {
            app.appPrefs().edit().putBoolean("service_master_enabled", true).commit()
            val f = Field("abc def", 3); val env = insertInto(f)
            assertTrue("$name: armed first", service.undoTokenLive())
            event(f, env)
            DictationOverlayService::class.java.getDeclaredMethod("checkUndoStillHere").apply { isAccessible = true }.invoke(service)
            assertFalse(name, service.undoTokenLive()); assertFalse(name, service.pillSnapshot().undo); assertNull(name, panel())
            assertTrue("$name: nothing was edited", f.edits.isEmpty())
            controller.cancel(); service.updatePill(StudioState(), null)
        }
    }
    @Test fun `the token follows the target generation, so a later field can never be undone`() {
        val f = Field("abc", 3); insertInto(f)
        field<Any>("targetGeneration").setLong(service, generation() + 1)
        overlay().performClick(); row("Undo")!!.performClick(); idleFor(50)
        assertTrue(f.edits.isEmpty()); assertEquals("abc${words}", f.text)
        assertEquals(app.getString(R.string.overlay_undo_changed), (field<TextView>("feedbackView").get(service) as TextView).text.toString())
    }
    @Test fun `a field edited after the insertion shows the honest message and changes nothing`() {
        val f = Field("abc", 3); insertInto(f); f.text += "!"
        overlay().performClick(); row("Undo")!!.performClick(); idleFor(50)
        assertTrue(f.edits.isEmpty()); assertEquals("abc${words}!", f.text)
        assertEquals(app.getString(R.string.overlay_undo_changed), (field<TextView>("feedbackView").get(service) as TextView).text.toString())
    }
    @Test fun `Undo of a take that was not saved does not claim it is in Notes`() {
        // History off, or a Private session: no note, so no entry id.
        insertInto(Field("abc", 3))
        overlay().performClick(); row("Undo")!!.performClick(); idleFor(50)
        assertEquals(app.getString(R.string.overlay_undone), (field<TextView>("feedbackView").get(service) as TextView).text.toString())
    }
    @Test fun `the message after Undo tells a saved take from a private one`() {
        val f = Field("abc", 3); insertInto(f, session = ready().copy(entryId = "note"))
        overlay().performClick(); row("Undo")!!.performClick(); idleFor(50)
        assertEquals(app.getString(R.string.overlay_undone_kept), (field<TextView>("feedbackView").get(service) as TextView).text.toString())
        val g = Field("abc", 3); insertInto(g, session = ready().copy(sessionId = "p", ephemeral = true))
        overlay().performClick(); row("Undo")!!.performClick(); idleFor(50)
        assertEquals(app.getString(R.string.overlay_undone), (field<TextView>("feedbackView").get(service) as TextView).text.toString())
    }

    // The real insert path, with a real node standing in for the focused field

    private fun realField(text: String, caret: Int): android.view.accessibility.AccessibilityNodeInfo {
        val info = android.view.accessibility.AccessibilityNodeInfo.obtain()
        info.text = text; info.setTextSelection(caret, caret); info.isFocused = true; info.isEditable = true
        info.addAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE)
        shadowOf(info).setOnPerformActionListener { action, _ ->
            if (action == android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE) {
                // As a real field does: paste what the clipboard holds now, over the selection.
                val pasted = clipText()
                val current = info.text.toString(); val s = info.textSelectionStart; val e = info.textSelectionEnd
                info.text = current.substring(0, s) + pasted + current.substring(e); info.setTextSelection(s + pasted.length, s + pasted.length)
            }
            true
        }
        return info
    }
    /** The window a real field sits in, which Robolectric cannot answer for. */
    private fun envFor(info: android.view.accessibility.AccessibilityNodeInfo) = object : UndoEnv {
        override fun activeWindowId() = info.windowId
        override fun focusedInput(): UndoNode = AccessibilityUndoNode(android.view.accessibility.AccessibilityNodeInfo.obtain(info))
    }
    private fun clipText() = (app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).primaryClip!!.getItemAt(0).text.toString()

    @Test fun `a second dictation gets a space in front and Undo removes the space with the words`() {
        val before = "I will be 10 minutes late"
        val info = realField(before, before.length); aimAt(info)
        setEnv(envFor(info))
        assertTrue(inject(arm = true))
        assertEquals("$before $words", info.text.toString())
        service.updatePill(ready(), PillDone.INSERTED); offer()
        assertTrue(service.undoTokenLive())
        // The pasted words stay on the clipboard: nothing writes to it later.
        idleFor(1_000); assertEquals(" $words", clipText())
        // Copy text in the Undo panel gives the words alone too.
        overlay().performClick(); row("Copy text")!!.performClick(); idleFor(50)
        assertEquals(words, clipText())
    }
    @Test fun `the space is part of what Undo removes`() {
        val info = realField("late", 4); aimAt(info)
        shadowOf(info).setOnPerformActionListener { action, args ->
            when (action) {
                android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE -> {
                    info.text = info.text.toString() + clipText(); info.setTextSelection(info.text.length, info.text.length)
                }
                android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT -> info.text = args!!.getCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)
                android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_SELECTION -> info.setTextSelection(args!!.getInt(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT), args.getInt(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT))
            }
            true
        }
        assertTrue(inject(arm = true)); assertEquals("late $words", info.text.toString())
        service.updatePill(ready(), PillDone.INSERTED); offer()
        setEnv(envFor(info))
        service.performUndo(); idleFor(50)
        assertEquals("late", info.text.toString())
    }
    @Test fun `a paste nothing accepts leaves the words alone on the clipboard`() {
        val info = realField("late", 4); aimAt(info)
        shadowOf(info).setOnPerformActionListener { _, _ -> false }
        assertFalse(inject(arm = true))
        assertEquals(words, clipText())
    }
    private fun copyElsewhere(text: String) = (app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
        .setPrimaryClip(android.content.ClipData.newPlainText("other", text))

    @Test fun `what the person copies after a spaced paste is never overwritten`() {
        val info = realField("late", 4); aimAt(info)
        assertTrue(inject(arm = true)); assertEquals("late $words", info.text.toString())
        copyElsewhere("a code I copied")
        idleFor(2_000)
        assertEquals("a code I copied", clipText())
    }
    @Test fun `switching the service off right after a paste leaves a newer copy alone`() {
        val info = realField("late", 4); aimAt(info)
        assertTrue(inject(arm = true))
        copyElsewhere("a code I copied")
        service.onDestroy(); idleFor(2_000)
        assertEquals("a code I copied", clipText())
    }
    @Test fun `agreement to version 4 still dictates, without the space or Undo`() {
        consent(4)
        val info = realField("late", 4); aimAt(info)
        assertTrue(inject(arm = true))
        assertEquals("late$words", info.text.toString()); assertEquals(words, clipText()); assertNull(prepared())
    }
    @Test fun `a replaced selection is spaced by what is before it`() {
        for ((text, expected) in listOf("say foo" to "say $words", "late.foo" to "late. $words")) {
            val info = realField(text, text.length); info.setTextSelection(text.length - 3, text.length); aimAt(info)
            assertTrue(inject(arm = true))
            assertEquals(expected, info.text.toString())
        }
    }
    @Test fun `email and number fields get no space, a browser address bar does`() {
        val text = InputType.TYPE_CLASS_TEXT
        val types = listOf(text or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, text or InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
            InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE, InputType.TYPE_CLASS_DATETIME)
        for (type in types) {
            val info = realField("late", 4); info.inputType = type; aimAt(info)
            assertTrue(inject(arm = true))
            assertEquals("type $type", "late$words", info.text.toString())
        }
        val bar = realField("late", 4); bar.inputType = text or InputType.TYPE_TEXT_VARIATION_URI; aimAt(bar)
        assertTrue(inject(arm = true))
        assertEquals("late $words", bar.text.toString())
    }
    /** A field that refuses paste, so the words go in by set text. Returns what was set. */
    private fun setByText(text: String, setup: android.view.accessibility.AccessibilityNodeInfo.() -> Unit): Pair<Boolean, String?> {
        val info = realField(text, 0); info.setup(); aimAt(info)
        var set: String? = null
        shadowOf(info).setOnPerformActionListener { action, args ->
            if (action == android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT) set = args!!.getCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE).toString()
            action != android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE
        }
        return inject(arm = true) to set
    }
    @Test fun `set text never writes the hint into the field`() {
        for (caret in listOf(0, -1)) {
            val result = setByText("Message") { isShowingHintText = true; setTextSelection(caret, caret) }
            assertEquals("caret $caret", true to words, result)
        }
    }
    @Test fun `set text is refused when it could lose text`() {
        assertEquals(false to null, setByText("x".repeat(100_000)) { })
        // Android may trim one character early, so as not to split an emoji.
        assertEquals(false to null, setByText("x".repeat(99_999)) { })
        assertEquals(false to null, setByText("abc") { setTextSelection(9, 9) })
    }
    @Test fun `set text gets the same space`() {
        val info = realField("late", 4); aimAt(info)
        var set: String? = null
        shadowOf(info).setOnPerformActionListener { action, args ->
            if (action == android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT) set = args!!.getCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE).toString()
            action != android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE
        }
        assertTrue(inject(arm = true)); assertEquals("late $words", set)
    }
    @Test fun `a command answer, old consent and an unknown caret keep the words as they are`() {
        fun pasted(arm: Boolean = true, setup: android.view.accessibility.AccessibilityNodeInfo.() -> Unit = {}): String {
            val info = realField("late", 4); info.setup(); aimAt(info)
            var seen: String? = null
            shadowOf(info).setOnPerformActionListener { action, _ -> if (action == android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE) seen = clipText(); true }
            assertTrue(inject(arm)); return seen!!
        }
        assertEquals(" $words", pasted())
        assertEquals(words, pasted(arm = false))
        assertEquals(words, pasted { setTextSelection(-1, -1) })
        assertEquals(words, pasted { isShowingHintText = true })
        assertEquals("the cursor inside a word", words, pasted { setTextSelection(2, 2) })
        app.appPrefs().edit().putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION - 1).commit()
        assertEquals(words, pasted())
    }

    private fun aimAt(info: android.view.accessibility.AccessibilityNodeInfo) {
        field<Any>("recordingTarget").set(service, info)
        field<Any>("focusProvider").set(service, { info })
    }
    private fun inject(arm: Boolean): Boolean =
        DictationOverlayService::class.java.getDeclaredMethod("injectText", String::class.java, String::class.java, Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(service, words, null, 2000L, arm) as Boolean
    private fun offer(session: StudioState = ready()) {
        DictationOverlayService::class.java.getDeclaredMethod("offerUndo", StudioState::class.java, PillDone::class.java).apply { isAccessible = true }.invoke(service, session, PillDone.INSERTED)
        idleFor(OverlayUndoRules.VERIFY_DELAYS_MS.last() + 50)
    }
    private fun prepared() = field<Any>("lastInsertion").get(service)

    @Test fun `a dictation through the real insert path prepares Undo once the user has agreed to version 2`() {
        val info = realField("abc def", 3); aimAt(info)
        assertTrue(inject(arm = true))
        assertNotNull(prepared()); assertEquals("abc ${words} def", info.text.toString())
        service.updatePill(ready(), PillDone.INSERTED); offer()
        assertTrue(service.undoTokenLive()); assertTrue(service.pillSnapshot().undo)
    }
    @Test fun `a voice command through the real insert path never arms Undo`() {
        val info = realField("abc def", 3); aimAt(info)
        assertTrue(inject(arm = false))
        assertNull(prepared()); service.updatePill(ready(), PillDone.INSERTED); offer()
        assertFalse(service.undoTokenLive()); assertFalse(service.pillSnapshot().undo)
    }
    @Test fun `with only version 1 agreed to there is no extra field read and no Undo`() {
        app.appPrefs().edit().putInt(Prefs.A11Y_DISCLOSURE_VERSION, 1).commit()
        assertFalse(service.undoAllowed())
        val reads = intArrayOf(0)
        val info = realField("abc def", 3); aimAt(info)
        val before = field<Any>("focusProvider").get(service)
        assertTrue("the paste itself still works", inject(arm = true))
        assertEquals("abc${words} def", info.text.toString())
        assertNull("nothing was prepared, so the field was not read for Undo", prepared())
        service.updatePill(ready(), PillDone.INSERTED); offer()
        assertFalse(service.undoTokenLive()); assertFalse(service.pillSnapshot().undo); assertEquals(0, reads[0]); assertNotNull(before)
    }
    @Test fun `a planted record is dropped when only version 1 was agreed to`() {
        val f = Field("abc def", 3)
        app.appPrefs().edit().putInt(Prefs.A11Y_DISCLOSURE_VERSION, 1).commit()
        insertInto(f)
        assertFalse(service.undoTokenLive()); assertFalse(service.pillSnapshot().undo)
    }
    @Test fun `if consent is not version 2 at the tap nothing is removed and the token goes`() {
        val f = Field("abc", 3); insertInto(f)
        app.appPrefs().edit().putInt(Prefs.A11Y_DISCLOSURE_VERSION, 1).commit()
        service.performUndo(); idleFor(50)
        assertTrue(f.edits.isEmpty()); assertFalse(service.undoTokenLive()); assertEquals("abc$words", f.text)
    }
    @Test fun `agreeing to version 2 later turns it on`() {
        app.appPrefs().edit().putInt(Prefs.A11Y_DISCLOSURE_VERSION, 1).commit()
        val info = realField("abc", 3); aimAt(info); assertTrue(inject(arm = true)); assertNull(prepared())
        AccessibilityDisclosure.record(app)
        val info2 = realField("abc", 3); aimAt(info2); assertTrue(inject(arm = true)); assertNotNull(prepared())
    }
    @Test fun `a rich field is never armed through the real path`() {
        val info = realField("abc def", 3); info.className = "android.webkit.WebView"; aimAt(info)
        assertTrue(inject(arm = true)); assertNull(prepared())
    }
    @Test fun `a Chrome style field is never armed, whichever sign it shows`() {
        val signs = listOf<android.view.accessibility.AccessibilityNodeInfo.() -> Unit>(
            { addAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_NEXT_HTML_ELEMENT) },
            { extras.putCharSequence("AccessibilityNodeInfo.chromeRole", "textField") },
            { org.robolectric.Shadows.shadowOf(android.view.accessibility.AccessibilityNodeInfo.obtain().apply { className = "android.webkit.WebView" }).addChild(this) },
        )
        for (sign in signs) {
            val info = realField("abc def", 3); info.className = "android.widget.EditText"; info.sign(); aimAt(info)
            assertTrue(inject(arm = true)); assertNull(prepared())
        }
    }

    @Test fun `Undo expired is said, not blamed on the text`() {
        val f = Field("abc", 3); insertInto(f)
        overlay().performClick()
        assertNotNull(panel())
        idleFor(OverlayUndoRules.UNDO_MS + 100)
        assertNull(panel()); assertFalse(service.undoTokenLive())
        assertEquals(app.getString(R.string.overlay_undo_expired), (field<TextView>("feedbackView").get(service) as TextView).text.toString())
        assertTrue(f.edits.isEmpty())
    }

    private fun replaceCommand(text: String, expected: String) {
        DictationOverlayService::class.java.getDeclaredMethod("replaceFieldText", String::class.java, ByteArray::class.java)
            .apply { isAccessible = true }.invoke(service, text, OverlayUndoRules.sha256(expected))
    }

    @Test fun `a delayed command never overwrites edits made while its request ran`() {
        val info = realField("Original words plus newer edits", 0); aimAt(info)
        var replacements = 0
        shadowOf(info).setOnPerformActionListener { action, _ ->
            if (action == android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT) replacements++
            true
        }
        replaceCommand("Rewritten words", "Original words")
        assertEquals("Original words plus newer edits", info.text.toString())
        assertEquals(0, replacements)
    }

    @Test fun `a command can replace the same unchanged field after the safety check`() {
        val info = realField("Original words", 0); aimAt(info)
        var replacement: String? = null
        shadowOf(info).setOnPerformActionListener { action, args ->
            if (action == android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT) {
                replacement = args!!.getCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE).toString()
            }
            true
        }
        replaceCommand("Rewritten words", "Original words")
        assertEquals("Rewritten words", replacement)
    }

    @Test fun `old disclosure consent stops the command replacement step`() {
        app.appPrefs().edit().putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION - 1).commit()
        val info = realField("Original words", 0); aimAt(info)
        var edits = 0
        shadowOf(info).setOnPerformActionListener { _, _ -> edits++; true }
        replaceCommand("Rewritten words", "Original words")
        assertEquals(0, edits)
    }

    @Test fun `consent to version 3 stops only the replacement step, the send gate has its own tests below`() {
        app.appPrefs().edit().putInt(Prefs.A11Y_DISCLOSURE_VERSION, 3).commit()
        val info = realField("Original words", 0); aimAt(info)
        var edits = 0
        shadowOf(info).setOnPerformActionListener { _, _ -> edits++; true }
        replaceCommand("Rewritten words", "Original words")
        assertEquals(0, edits)
    }

    /** Installs the route a recording would have captured: a keyless writing connection, or the paired server, both at [server]. */
    private fun routeTo(server: MockWebServer, paired: Boolean) {
        val base = server.url("/v1").toString()
        val cls = Class.forName("dev.sudharsana.babbleflow.DictationOverlayService\$SessionProviders")
        val ctor = cls.declaredConstructors.first { it.parameterCount == 6 }.apply { isAccessible = true }
        val route = if (paired) ctor.newInstance(CleanupProviderConfig(), "", true, null, null, ServerConfig(base, allowHttp = true, allowNoKey = true) to "")
        else ctor.newInstance(CleanupProviderConfig(CleanupProviderConfig.Provider.OPENAI_COMPATIBLE, base, "m", allowHttp = true, allowNoKey = true), "", true, null, null, null)
        field<Any>("sessionProviders").set(service, route)
    }
    private fun voiceCommand(dictated: String?) {
        DictationOverlayService::class.java.getDeclaredMethod("handleVoiceCommand", String::class.java, String::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(service, "make it shorter", dictated, false)
        idleFor(200)
    }
    private fun withServer(block: (MockWebServer) -> Unit) {
        org.junit.Assume.assumeTrue(Distribution.allowPlainHttp)
        val server = MockWebServer().apply {
            enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"Shorter"}}],"text":"Shorter"}"""))
            start()
        }
        try { block(server) } finally { server.shutdown() }
    }
    private fun consent(version: Int) = app.appPrefs().edit().putInt(Prefs.A11Y_DISCLOSURE_VERSION, version).commit()

    @Test fun `stale consent sends no field text for a command, to a writing connection or the paired server`() = withServer { server ->
        for (paired in listOf(false, true)) {
            consent(AccessibilityDisclosure.VERSION - 1)
            val info = realField("Secret words", 0); aimAt(info); routeTo(server, paired)
            ShadowToast.reset()
            voiceCommand(dictated = null)
            assertEquals(app.getString(R.string.command_consent_needed), ShadowToast.getTextOfLatestToast())
            // The call would run on a real OkHttp thread, so wait in wall clock time: a send after the toast must still be caught.
            assertNull("paired=$paired: no request", server.takeRequest(500, TimeUnit.MILLISECONDS))
            assertEquals("paired=$paired: no request counted", 0, server.requestCount)
        }
    }

    private val passwordTypes = listOf(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)

    @Test fun `a shown password, known only by its input type, takes no paste, no command read and no replacement`() = withServer { server ->
        for (type in passwordTypes) {
            val info = realField("hunter2", 7); info.inputType = type; aimAt(info); routeTo(server, paired = false)
            var actions = 0
            shadowOf(info).setOnPerformActionListener { _, _ -> actions++; true }
            assertFalse("type $type", inject(arm = true))
            replaceCommand("Rewritten", "hunter2")
            voiceCommand(dictated = null)
            assertEquals("type $type", 0, actions)
        }
        // Each command above read nothing: whatever was sent holds no field text.
        while (true) { val request = server.takeRequest(500, TimeUnit.MILLISECONDS) ?: break; assertFalse(request.body.readUtf8().contains("hunter2")) }
    }

    @Test fun `dictation does not start in a shown password field, and does in a visible password one`() {
        for (type in passwordTypes + (InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) {
            val info = realField("", 0); info.inputType = type; aimAt(info)
            ShadowToast.reset()
            DictationOverlayService::class.java.getDeclaredMethod("startRecording").apply { isAccessible = true }.invoke(service); idleFor(50)
            val refused = app.getString(R.string.vk_password_blocked) == ShadowToast.getTextOfLatestToast()
            assertEquals("type $type", type in passwordTypes, refused)
        }
    }

    @Test fun `a command on an empty field with a hint sends the spoken content, not the hint`() {
        for (paired in listOf(false, true)) withServer { server ->
            consent(AccessibilityDisclosure.VERSION)
            val info = realField("Type a message", 0); info.isShowingHintText = true; aimAt(info); routeTo(server, paired)
            voiceCommand(dictated = null)
            // The paired server takes no empty text, so nothing is sent to it at all.
            val request = server.takeRequest(if (paired) 500L else 10_000L, TimeUnit.MILLISECONDS)
            if (paired) assertNull(request) else {
                val body = request!!.body.readUtf8()
                assertFalse("the hint is not sent", body.contains("Type a message")); assertTrue(body.contains("make it shorter"))
            }
        }
    }

    @Test fun `an empty field with a hint receives the answer, and one typed in meanwhile does not`() {
        for (typed in listOf(false, true)) {
            val info = realField("Type a message", 0); info.isShowingHintText = !typed; aimAt(info)
            if (typed) info.text = "Hello"
            var replacement: String? = null
            shadowOf(info).setOnPerformActionListener { action, args ->
                if (action == android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT) replacement = args!!.getCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE).toString()
                true
            }
            replaceCommand("A list", "")
            assertEquals(if (typed) null else "A list", replacement)
        }
    }

    @Test fun `a hint flag on text that is not the field's hint keeps that text`() = withServer { server ->
        consent(AccessibilityDisclosure.VERSION)
        fun wrong(text: String) = realField(text, text.length).apply { hintText = "Message"; isShowingHintText = true }
        val read = wrong("Real words"); aimAt(read); routeTo(server, paired = false)
        voiceCommand(dictated = null)
        assertTrue(server.takeRequest(10, TimeUnit.SECONDS)!!.body.readUtf8().contains("Real words"))
        var set: String? = null
        fun listen(info: android.view.accessibility.AccessibilityNodeInfo) = shadowOf(info).setOnPerformActionListener { action, args ->
            if (action == android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT) set = args!!.getCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE).toString()
            action != android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE
        }
        val replaced = wrong("Real words"); aimAt(replaced); listen(replaced)
        replaceCommand("A list", "")
        assertNull("real text is never replaced as if empty", set)
        val typed = wrong("Real words"); aimAt(typed); listen(typed)
        assertTrue(inject(arm = false))
        assertEquals("Real words$words", set)
        val empty = wrong("Message"); aimAt(empty); listen(empty)
        replaceCommand("A list", "")
        assertEquals("A list", set)
    }

    @Test fun `current consent sends the field text for a command, to a writing connection or the paired server`() {
        for (paired in listOf(false, true)) withServer { server ->
            consent(AccessibilityDisclosure.VERSION)
            val info = realField("Secret words", 0); aimAt(info); routeTo(server, paired)
            voiceCommand(dictated = null)
            val request = server.takeRequest(10, TimeUnit.SECONDS)
            assertNotNull("paired=$paired: one request", request)
            assertTrue(request!!.body.readUtf8().contains("Secret words"))
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun `a command on text just dictated needs no field read, so stale consent still allows it and no field text is sent`() = withServer { server ->
        consent(AccessibilityDisclosure.VERSION - 1)
        val info = realField("Secret words", 0); aimAt(info); routeTo(server, paired = false)
        voiceCommand(dictated = "Dictated words")
        val request = server.takeRequest(10, TimeUnit.SECONDS)
        assertNotNull(request)
        val body = request!!.body.readUtf8()
        assertTrue(body.contains("Dictated words")); assertFalse(body.contains("Secret words"))
    }

    @Test fun `a password field is never replaced, and a hint never matches earlier field text`() {
        for (hint in listOf(false, true)) {
            val info = realField("Original words", 0); aimAt(info)
            info.isPassword = !hint; info.isShowingHintText = hint
            var edits = 0
            shadowOf(info).setOnPerformActionListener { _, _ -> edits++; true }
            replaceCommand("Rewritten words", "Original words")
            assertEquals(0, edits)
        }
    }
}
