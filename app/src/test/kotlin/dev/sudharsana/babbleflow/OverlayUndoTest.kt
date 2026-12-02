package dev.sudharsana.babbleflow

import android.text.InputType
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** ADR-010 BW-008, floating mic path, against fake nodes: every refusal, and the one way an insertion is removed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayUndoTest {
    /** The field itself. Nodes are views of it, so a copy sees the same text, like a real node refreshed from the same view. */
    private class Field(var text: String, var start: Int = text.length, var end: Int = text.length) {
        var hint = false; var password = false; var inputType = InputType.TYPE_CLASS_TEXT
        var refreshOk = true; var windowId = 10
        var rich = false; var acceptSetText = true; var ignoreSetText = false
        /** Runs at the n-th refresh (1-based) of any node of this field: stands in for the user typing in the gap before the edit. */
        var onRefresh: Pair<Int, () -> Unit>? = null
        var refreshes = 0
        val edits = mutableListOf<String>()
        fun paste(inserted: String, reformat: (String) -> String = { it }) {
            val s = start
            text = text.substring(0, s) + reformat(inserted) + text.substring(s)
            start = s + reformat(inserted).length; end = start
        }
    }
    private class FakeNode(val field: Field) : UndoNode {
        var recycled = false
        override fun refresh(): Boolean { field.refreshes++; field.onRefresh?.let { (n, hook) -> if (field.refreshes == n) hook() }; return field.refreshOk }
        override fun view() = NodeView(if (field.hint) "" else field.text, field.hint, field.password, field.inputType, field.start, field.end, field.rich)
        override val windowId get() = field.windowId
        override fun sameAs(other: UndoNode) = other is FakeNode && other.field === field
        override fun setText(text: String): Boolean { field.edits += "setText"; if (!field.acceptSetText) return false; if (!field.ignoreSetText) field.text = text; return true }
        override fun setSelection(start: Int, end: Int): Boolean { field.edits += "setSelection($start,$end)"; field.start = start; field.end = end; return true }
        override fun copy(): UndoNode = FakeNode(field)
        override fun recycle() { recycled = true }
    }
    private class Env(var window: Int? = 10, var focus: Field? = null) : UndoEnv {
        override fun activeWindowId() = window
        override fun focusedInput(): UndoNode? = focus?.let { FakeNode(it) }
    }

    private var now = 0L
    private val undo = OverlayUndo { now }
    private val words = "Hello there"

    /** Prepares, pastes (optionally late), and verifies. Returns the field and the env that matches it. */
    private fun insert(field: Field, inserted: String = words, generation: Long = 1, privateTake: Boolean = false, paste: Boolean = true): Env {
        val node = FakeNode(field)
        val expectation = OverlayUndoRules.prepare(node.view(), inserted)
        assertNotNull("armable", expectation)
        if (paste) field.paste(inserted)
        undo.begin(expectation!!, node.copy(), field.windowId, generation, privateTake)
        assertEquals(VerifyStep.ARMED, undo.verifyStep())
        return Env(field.windowId, field)
    }
    private fun armable(f: Field, inserted: String = words) = OverlayUndoRules.prepare(FakeNode(f).view(), inserted) != null

    // arming (before the paste)

    @Test fun `a known, collapsed caret in an ordinary field arms`() {
        assertTrue(armable(Field("")))
        assertTrue(armable(Field("abc def", 3, 3)))
        assertTrue(armable(Field("abc", 0, 0)))
    }
    @Test fun `a selection replace never arms`() {
        assertFalse(armable(Field("abc def", 0, 3)))
        assertFalse(armable(Field("abc def", 3, 0)))
    }
    @Test fun `an unknown or inconsistent caret never arms`() {
        assertFalse(armable(Field("abc", -1, -1)))
        assertFalse(armable(Field("abc", 9, 9)))
    }
    @Test fun `a password never arms, whether flagged or only by input type`() {
        assertFalse(armable(Field("").apply { password = true }))
        listOf(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
        ).forEach { assertFalse("$it", armable(Field("").apply { inputType = it })) }
    }
    @Test fun `empty words and words over 8,000 units never arm`() {
        assertFalse(armable(Field(""), ""))
        assertTrue(armable(Field(""), "a".repeat(OverlayUndoRules.MAX_UNITS)))
        assertFalse(armable(Field(""), "a".repeat(OverlayUndoRules.MAX_UNITS + 1)))
    }
    @Test fun `hint text counts as an empty field`() {
        val f = Field("Type a message", -1, -1).apply { hint = true }
        val node = FakeNode(f)
        val e = OverlayUndoRules.prepare(node.view(), words)!!
        assertEquals(0, e.start)
        f.hint = false; f.text = words; f.start = words.length; f.end = words.length      // the app drops its hint and holds the words
        undo.begin(e, node.copy(), f.windowId, 1, false)
        assertEquals(VerifyStep.ARMED, undo.verifyStep())
    }

    // verifying (after the paste)

    @Test fun `the paste is verified by the field text and the caret`() {
        val f = Field("abc def", 3, 3); insert(f)
        assertEquals(words, undo.token()!!.inserted); assertEquals(3, undo.token()!!.start)
    }
    @Test fun `a late paste is retried and still arms`() {
        val f = Field("abc", 3, 3); val node = FakeNode(f)
        val e = OverlayUndoRules.prepare(node.view(), words)!!
        undo.begin(e, node.copy(), 10, 1, false)
        assertEquals(VerifyStep.RETRY, undo.verifyStep())
        f.paste(words)
        assertEquals(VerifyStep.ARMED, undo.verifyStep())
    }
    @Test fun `a reformatted paste never arms`() {
        for (reformat in listOf<(String) -> String>({ it.replace("Hello", "“Hello”") }, { it.uppercase() }, { it.take(5) }, { "$it " }, { it.replace(" ", "\u00a0") })) {
            val f = Field("abc", 3, 3); val node = FakeNode(f)
            val e = OverlayUndoRules.prepare(node.view(), words)!!
            f.paste(words, reformat)
            undo.begin(e, node.copy(), 10, 1, false)
            assertEquals(VerifyStep.RETRY, undo.verifyStep()); assertEquals(VerifyStep.RETRY, undo.verifyStep()); assertEquals(VerifyStep.FAILED, undo.verifyStep())
            assertNull(undo.token()); assertFalse(undo.isLive)
        }
    }
    @Test fun `a paste that lands but leaves the caret elsewhere never arms`() {
        val f = Field("abc", 3, 3); val node = FakeNode(f)
        val e = OverlayUndoRules.prepare(node.view(), words)!!
        f.paste(words); f.start = 0; f.end = 0
        undo.begin(e, node.copy(), 10, 1, false)
        repeat(2) { assertEquals(VerifyStep.RETRY, undo.verifyStep()) }; assertEquals(VerifyStep.FAILED, undo.verifyStep())
    }
    @Test fun `a field that cannot be refreshed never arms`() {
        val f = Field("abc", 3, 3); val node = FakeNode(f)
        val e = OverlayUndoRules.prepare(node.view(), words)!!
        f.paste(words); f.refreshOk = false
        undo.begin(e, node.copy(), 10, 1, false)
        repeat(2) { undo.verifyStep() }; assertEquals(VerifyStep.FAILED, undo.verifyStep())
    }

    // the tap

    @Test fun `Undo removes exactly the insertion and puts the caret back`() {
        val f = Field("abc def", 3, 3); val env = insert(f)
        assertEquals("abc${words} def", f.text)
        assertEquals(OverlayUndoResult.REMOVED, undo.undo(env, 1))
        assertEquals("abc def", f.text); assertEquals(3, f.start); assertEquals(3, f.end)
        assertEquals("one set text, then the caret back where the words began", listOf("setText", "setSelection(3,3)"), f.edits)
        assertEquals("the token is spent", OverlayUndoResult.NO_TOKEN, undo.undo(env, 1)); assertEquals(2, f.edits.size)
    }
    @Test fun `Undo works with Tamil text and emoji in the field`() {
        val f = Field("வணக்கம் 😀 ", 9, 9); val env = insert(f, "நான் வருவேன் 😀")
        assertEquals(OverlayUndoResult.REMOVED, undo.undo(env, 1)); assertEquals("வணக்கம் 😀 ", f.text)
    }
    @Test fun `text edited elsewhere refuses and changes nothing`() {
        for (edit in listOf<(Field) -> Unit>({ it.text = "X" + it.text; it.start++; it.end++ }, { it.text += "!" }, { it.text = it.text.replace("Hello", "Jello") })) {
            val f = Field("abc def", 3, 3); val env = insert(f); edit(f)
            val before = f.text
            assertEquals(OverlayUndoResult.TEXT_CHANGED, undo.undo(env, 1)); assertEquals(before, f.text); assertTrue(f.edits.isEmpty())
        }
    }
    @Test fun `text edited and then restored still removes exactly the insertion`() {
        val f = Field("abc def", 3, 3); val env = insert(f)
        val at = f.text.length; f.text += "XYZ"; f.start = f.text.length; f.end = f.start     // the user typed
        f.text = f.text.substring(0, at); f.start = 3 + words.length; f.end = f.start         // and deleted it again, caret back at the end of the words
        assertEquals(OverlayUndoResult.REMOVED, undo.undo(env, 1)); assertEquals("abc def", f.text)
    }
    @Test fun `a moved cursor refuses`() {
        val f = Field("abc def", 3, 3); val env = insert(f); f.start = 0; f.end = 0
        assertEquals(OverlayUndoResult.CURSOR_MOVED, undo.undo(env, 1)); assertTrue(f.edits.isEmpty())
        val g = Field("abc def", 3, 3); val env2 = insert(g); g.end = g.start + 2
        assertEquals(OverlayUndoResult.CURSOR_MOVED, undo.undo(env2, 1)); assertTrue(g.edits.isEmpty())
    }
    @Test fun `an app switch refuses`() {
        val f = Field("abc", 3, 3); val env = insert(f); env.window = 99
        assertEquals(OverlayUndoResult.WINDOW_CHANGED, undo.undo(env, 1)); assertTrue(f.edits.isEmpty())
        val g = Field("abc", 3, 3); val env2 = insert(g); env2.window = null
        assertEquals(OverlayUndoResult.WINDOW_CHANGED, undo.undo(env2, 1))
    }
    @Test fun `focus on another field or none refuses`() {
        val f = Field("abc", 3, 3); val env = insert(f); env.focus = Field("other", 5, 5)
        assertEquals(OverlayUndoResult.FOCUS_CHANGED, undo.undo(env, 1)); assertTrue(f.edits.isEmpty())
        val g = Field("abc", 3, 3); val env2 = insert(g); env2.focus = null
        assertEquals(OverlayUndoResult.FOCUS_CHANGED, undo.undo(env2, 1))
    }
    @Test fun `a changed target generation refuses`() {
        val f = Field("abc", 3, 3); val env = insert(f, generation = 4)
        assertEquals(OverlayUndoResult.GENERATION_CHANGED, undo.undo(env, 5)); assertTrue(f.edits.isEmpty())
    }
    @Test fun `a field that no longer refreshes refuses`() {
        val f = Field("abc", 3, 3); val env = insert(f); f.refreshOk = false
        assertEquals(OverlayUndoResult.REFRESH_FAILED, undo.undo(env, 1)); assertTrue(f.edits.isEmpty())
    }
    @Test fun `a field that became a password refuses, by flag and by input type`() {
        val f = Field("abc", 3, 3); val env = insert(f); f.password = true
        assertEquals(OverlayUndoResult.PASSWORD, undo.undo(env, 1)); assertTrue(f.edits.isEmpty())
        val g = Field("abc", 3, 3); val env2 = insert(g); g.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        assertEquals(OverlayUndoResult.PASSWORD, undo.undo(env2, 1)); assertTrue(g.edits.isEmpty())
    }
    @Test fun `a field showing its hint refuses`() {
        val f = Field("", 0, 0); val env = insert(f); f.hint = true
        assertEquals(OverlayUndoResult.HINT, undo.undo(env, 1)); assertTrue(f.edits.isEmpty())
    }
    @Test fun `a refused edit is not retried and the token is spent`() {
        val f = Field("abc", 3, 3); val env = insert(f); f.acceptSetText = false
        assertEquals(OverlayUndoResult.EDIT_REFUSED, undo.undo(env, 1)); assertEquals(listOf("setText"), f.edits)
        f.acceptSetText = true
        assertEquals(OverlayUndoResult.NO_TOKEN, undo.undo(env, 1)); assertEquals(listOf("setText"), f.edits)
    }
    @Test fun `text typed in the gap before the edit is seen by the last look and nothing is changed`() {
        val f = Field("abc", 3, 3); val env = insert(f)
        f.onRefresh = f.refreshes + 2 to { f.text = f.text.replace("Hello", "Jello") }    // changes as the field is read for the last time before the edit
        assertEquals(OverlayUndoResult.TEXT_CHANGED, undo.undo(env, 1))
        assertTrue(f.edits.isEmpty()); assertEquals("abcJello there", f.text)
    }
    @Test fun `a caret that moves in the gap before the edit also stops it`() {
        val f = Field("abc", 3, 3); val env = insert(f)
        f.onRefresh = f.refreshes + 2 to { f.start = 0; f.end = 0 }
        assertEquals(OverlayUndoResult.TEXT_CHANGED, undo.undo(env, 1)); assertTrue(f.edits.isEmpty())
    }
    @Test fun `a field that turns rich in the gap before the edit also stops it`() {
        val f = Field("abc", 3, 3); val env = insert(f)
        f.onRefresh = f.refreshes + 2 to { f.rich = true }
        assertEquals(OverlayUndoResult.TEXT_CHANGED, undo.undo(env, 1)); assertTrue(f.edits.isEmpty())
    }
    @Test fun `an edit the field ignores or changes is reported as unconfirmed`() {
        val f = Field("abc", 3, 3); val env = insert(f); f.ignoreSetText = true
        assertEquals(OverlayUndoResult.UNCONFIRMED, undo.undo(env, 1))
    }
    @Test fun `only the inserted span goes and everything around it stays`() {
        val f = Field("Dear team,\n\nPlease see below.\n\nThanks", 10, 10)
        val env = insert(f, " Quick update first.")
        assertEquals(OverlayUndoResult.REMOVED, undo.undo(env, 1))
        assertEquals("Dear team,\n\nPlease see below.\n\nThanks", f.text); assertEquals(10, f.start)
        assertEquals(listOf("setText", "setSelection(10,10)"), f.edits)
    }
    @Test fun `rich text and web views are never armed and never undone`() {
        val rich = Field("abc", 3, 3).apply { this.rich = true }
        assertNull(OverlayUndoRules.prepare(FakeNode(rich).view(), words))
        val f = Field("abc", 3, 3); val env = insert(f); f.rich = true
        assertEquals(OverlayUndoResult.RICH, undo.undo(env, 1)); assertTrue(f.edits.isEmpty())
        // a field that turns rich only after the paste never arms
        val g = Field("abc", 3, 3); val node = FakeNode(g); val e = OverlayUndoRules.prepare(node.view(), words)!!
        g.paste(words); g.rich = true; undo.begin(e, node.copy(), 10, 1, false)
        repeat(2) { undo.verifyStep() }; assertEquals(VerifyStep.FAILED, undo.verifyStep())
    }
    @Test fun `a second insertion replaces the token so Undo removes only the second`() {
        val f = Field("abc", 3, 3); insert(f, "First words")
        val env = insert(f, " Second words")
        assertEquals(" Second words", undo.token()!!.inserted)
        assertEquals(OverlayUndoResult.REMOVED, undo.undo(env, 1)); assertEquals("abcFirst words", f.text)
    }
    @Test fun `the token expires`() {
        val f = Field("abc", 3, 3); val env = insert(f)
        now = OverlayUndoRules.UNDO_MS - 1; assertNotNull(undo.token())
        now = OverlayUndoRules.UNDO_MS; assertNull(undo.token())
        assertEquals("a tap just after the time is up says it expired", OverlayUndoResult.EXPIRED, undo.undo(env, 1)); assertTrue(f.edits.isEmpty()); assertFalse(undo.isLive)
        val g = Field("abc", 3, 3); val env2 = insert(g); now += OverlayUndoRules.UNDO_MS
        assertTrue(undo.expireIfDue()); assertFalse(undo.isLive)
        assertEquals(OverlayUndoResult.NO_TOKEN, undo.undo(env2, 1)); assertTrue(g.edits.isEmpty())
    }
    @Test fun `staying put keeps the token and leaving the window or field drops the need`() {
        val f = Field("abc", 3, 3); val env = insert(f)
        assertTrue(undo.stillHere(env))
        env.window = 5; assertFalse(undo.stillHere(env)); env.window = 10
        env.focus = Field("other"); assertFalse(undo.stillHere(env)); env.focus = null; assertFalse(undo.stillHere(env))
    }
    @Test fun `dropping recycles the held node`() {
        val f = Field("abc", 3, 3); val node = FakeNode(f)
        val e = OverlayUndoRules.prepare(node.view(), words)!!
        val held = node.copy() as FakeNode
        f.paste(words); undo.begin(e, held, 10, 1, false); undo.verifyStep()
        undo.drop(); assertTrue(held.recycled)
    }

    // what is kept

    @Test fun `only a hash of the field text is kept, never the text`() {
        val secret = "PRIVATE-FIELD-CONTENT-8842"
        val f = Field("$secret and more", secret.length, secret.length); val env = insert(f)
        val token = undo.token()!!
        val strings = mutableListOf<String>()
        for (obj in listOf<Any>(token, token.expectation)) generateSequence(obj.javaClass) { it.superclass }.filter { it != Any::class.java }.forEach { c ->
            c.declaredFields.forEach { field -> field.isAccessible = true; (field.get(obj) as? String)?.let { strings += it } }
        }
        assertEquals("only the app's own words are held as text", listOf(words), strings.distinct())
        assertFalse(token.toString().contains(words)); assertFalse(token.expectation.toString().contains(words))
        assertEquals(32, token.expectation.hash.size)
        assertEquals(OverlayUndoResult.REMOVED, undo.undo(env, 1))
    }
    @Test fun `the Undo code logs nothing and requests no new event`() {
        val dir = File("src/main/kotlin/dev/sudharsana/babbleflow")
        val text = File(dir, "OverlayUndo.kt").readText()
        assertFalse(Regex("android\\.util\\.Log|\\bLog\\.[a-z]\\(|println\\(|Timber").containsMatchIn(text))
        assertFalse(text.contains("AccessibilityEvent") || text.contains("serviceInfo") || text.contains("setServiceInfo"))
        // Nothing in the service logs the inserted words or a field's text either.
        val service = File(dir, "DictationOverlayService.kt").readText()
        assertFalse(Regex("Log\\.[a-z]\\([^\\n]*(inserted|expectation|\\.hash)").containsMatchIn(service))
    }

    // the real node

    @Test fun `the real node wrapper reads hint text as empty, and the password flag and input type as they are`() {
        val info = android.view.accessibility.AccessibilityNodeInfo.obtain()
        info.text = "Type a message"; info.isShowingHintText = true; info.setTextSelection(0, 0)
        val node = AccessibilityUndoNode(info)
        val hint = node.view()
        assertEquals("", hint.text); assertTrue(hint.hint); assertFalse(hint.password)
        info.isShowingHintText = false; info.text = "abc def"; info.setTextSelection(3, 3); info.isPassword = true
        info.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val real = node.view()
        assertEquals(NodeView("abc def", false, true, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, 3, 3), real)
        assertTrue(OverlayUndoRules.passwordLike(real))
        val copy = node.copy(); assertEquals(real, copy.view()); assertTrue(node.sameAs(node)); copy.recycle(); node.recycle()
    }

    @Test fun `the real node wrapper tells styled text, links and web views from plain text`() {
        fun node(configure: android.view.accessibility.AccessibilityNodeInfo.() -> Unit) = android.view.accessibility.AccessibilityNodeInfo.obtain().apply(configure).let { AccessibilityUndoNode(it) }
        assertFalse(node { text = "plain text" }.view().rich)
        assertFalse(node { text = android.text.SpannableString("plain").apply { setSpan(android.text.style.SuggestionSpan(app, arrayOf("x"), 0), 0, 3, 0) } }.view().rich)
        assertTrue(node { text = android.text.SpannableString("bold").apply { setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, 4, 0) } }.view().rich)
        assertTrue(node { text = android.text.SpannableString("link").apply { setSpan(android.text.style.URLSpan("https://example.org"), 0, 4, 0) } }.view().rich)
        assertFalse(node { text = "an edit text"; className = "android.widget.EditText" }.view().rich)
        assertTrue(node { text = "the view itself"; className = "android.webkit.WebView" }.view().rich)
    }
    private fun webField(configure: android.view.accessibility.AccessibilityNodeInfo.() -> Unit) =
        android.view.accessibility.AccessibilityNodeInfo.obtain().apply { text = "a web field"; className = "android.widget.EditText"; configure() }
    @Test fun `a Chrome field with the HTML navigation action alone is web`() {
        assertTrue(isRich(webField { addAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_NEXT_HTML_ELEMENT) }))
        assertTrue(isRich(webField { addAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_PREVIOUS_HTML_ELEMENT) }))
        assertFalse(isRich(webField { addAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE) }))
    }
    @Test fun `a Chrome field with the chromeRole extra alone is web`() {
        assertTrue(isRich(webField { extras.putCharSequence("AccessibilityNodeInfo.chromeRole", "textField") }))
        assertFalse(isRich(webField { extras.putCharSequence("some.other.extra", "x") }))
    }
    @Test fun `a plain field under a WebView ancestor alone is web, however far up`() {
        fun chain(topClass: String, middle: Int): android.view.accessibility.AccessibilityNodeInfo {
            var parent = android.view.accessibility.AccessibilityNodeInfo.obtain().apply { className = topClass }
            repeat(middle) { val next = android.view.accessibility.AccessibilityNodeInfo.obtain().apply { className = "android.view.View" }; org.robolectric.Shadows.shadowOf(parent).addChild(next); parent = next }
            return webField { }.also { org.robolectric.Shadows.shadowOf(parent).addChild(it) }
        }
        assertTrue(isRich(chain("android.webkit.WebView", 0)))
        assertTrue(isRich(chain("android.webkit.WebView", 3)))
        assertTrue(isRich(chain("org.chromium.content.browser.ContentView", 1)))
        assertFalse(isRich(chain("android.widget.FrameLayout", 3)))
    }
    @Test fun `a Firefox field with a gecko extra alone is web, and so is a GeckoView ancestor`() {
        assertTrue(isRich(webField { extras.putCharSequence("AccessibilityNodeInfo.geckoRole", "entry") }))
        val parent = android.view.accessibility.AccessibilityNodeInfo.obtain().apply { className = "org.mozilla.geckoview.GeckoView" }
        assertTrue(isRich(webField { }.also { org.robolectric.Shadows.shadowOf(parent).addChild(it) }))
    }
    @Test fun `a very deep page still finds the WebView`() {
        var parent = android.view.accessibility.AccessibilityNodeInfo.obtain().apply { className = "android.webkit.WebView" }
        repeat(40) { val next = android.view.accessibility.AccessibilityNodeInfo.obtain().apply { className = "android.view.View" }; org.robolectric.Shadows.shadowOf(parent).addChild(next); parent = next }
        assertTrue(isRich(webField { }.also { org.robolectric.Shadows.shadowOf(parent).addChild(it) }))
    }
    @Test fun `a failure while looking counts as web`() {
        val plain = webField { }
        assertFalse(isWebNode(plain))
        assertTrue(isWebNode(plain) { throw IllegalStateException("boom") })
    }
    @Test fun `U+FEFF, how a single line field shows a carriage return, is rich`() {
        assertTrue(isRich(webField { text = "one\uFEFFtwo" }))
    }
    @Test fun `an object replacement character is rich, and so is a line break in a single line field`() {
        assertTrue(isRich(webField { text = "a\uFFFCb" }))
        val single = InputType.TYPE_CLASS_TEXT
        assertTrue(isRich(webField { text = "one\ntwo"; inputType = single }))
        assertFalse(isRich(webField { text = "one\ntwo"; inputType = single or InputType.TYPE_TEXT_FLAG_MULTI_LINE }))
        assertFalse(isRich(webField { text = "one two"; inputType = single }))
    }
    @Test fun `spell check, easy edit and suggestion range spans are not rich`() {
        fun spanned(span: Any) = webField { text = android.text.SpannableString("hello").apply { setSpan(span, 0, 3, 0) } }
        assertFalse(isRich(spanned(Class.forName("android.text.style.SpellCheckSpan").getDeclaredConstructor().newInstance())))
        assertFalse(isRich(spanned(android.text.style.SuggestionRangeSpan())))
        assertTrue(isRich(spanned(android.text.style.StyleSpan(android.graphics.Typeface.BOLD))))
    }
    private val app get() = org.robolectric.RuntimeEnvironment.getApplication()
    @Test fun `the real node wrapper compares by node, so a copy is the same field and another field is not`() {
        val info = android.view.accessibility.AccessibilityNodeInfo.obtain().apply { text = "a" }
        val node = AccessibilityUndoNode(info)
        val copy = node.copy()
        assertTrue(node.sameAs(copy)); assertTrue(copy.sameAs(node))
        val other = AccessibilityUndoNode(android.view.accessibility.AccessibilityNodeInfo.obtain().apply { text = "a" })
        assertEquals("two nodes with no source are told apart only when they differ", node.sameAs(other), other.sameAs(node))
        assertFalse(node.sameAs(FakeNode(Field("a"))))
    }
    @Test fun `the real node wrapper performs set text and selection, and nothing else`() {
        val info = android.view.accessibility.AccessibilityNodeInfo.obtain().apply { text = "abc"; setTextSelection(0, 3) }
        val node = AccessibilityUndoNode(info)
        assertTrue(node.setText("ac")); assertTrue(node.setSelection(1, 2))
        val performed = org.robolectric.Shadows.shadowOf(info).performedActionsWithArgs
        assertEquals(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, performed[0].first)
        assertEquals("ac", performed[0].second.getCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE).toString())
        assertEquals(2, performed.size)
        assertEquals(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_SELECTION, performed[1].first)
        assertEquals(1, performed[1].second.getInt(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT))
        assertEquals(2, performed[1].second.getInt(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT))
    }
    @Test fun `hint text is read as empty through the real wrapper and a hint field arms at the start`() {
        val info = android.view.accessibility.AccessibilityNodeInfo.obtain().apply { text = "Type a message"; isShowingHintText = true; setTextSelection(-1, -1) }
        val node = AccessibilityUndoNode(info)
        assertEquals("", node.view().text)
        assertEquals(0, OverlayUndoRules.prepare(node.view(), words)!!.start)
    }
    @Test fun `Undo never touches the clipboard or uses cut or copy`() {
        val dir = File("src/main/kotlin/dev/sudharsana/babbleflow")
        val undoCode = File(dir, "OverlayUndo.kt").readText()
        assertFalse(undoCode.contains("lipboard") || undoCode.contains("ACTION_CUT") || undoCode.contains("ACTION_COPY") || undoCode.contains("canCut"))
        val service = File(dir, "DictationOverlayService.kt").readText()
        val performUndo = service.substringAfter("internal fun performUndo()").substringBefore("private fun hideErrorPanel")
        assertTrue(performUndo.length > 100); assertFalse(performUndo.contains("lipboard"))
        assertFalse(service.contains("saveClipboard") || service.contains("restoreClipboard") || service.contains("ACTION_CUT"))
        // The env the service hands to Undo has no clipboard at all.
        assertEquals(setOf("activeWindowId", "focusedInput"), UndoEnv::class.java.declaredMethods.map { it.name }.toSet())
    }
}
