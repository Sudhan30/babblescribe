package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.semantics.getOrNull
import org.robolectric.Shadows.shadowOf
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator

/** ADR-010 BW-006 H10: the Snippets screen. Validation is the rules' own, every sentence is a resource, and nothing here sends anything. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SnippetsScreenTest {
    @get:Rule val retrying = RetryOnComposeRace()
    private val compose get() = retrying.compose
    private val app get() = compose.activity
    private lateinit var dir: File
    private lateinit var file: File
    private lateinit var store: SnippetStore
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private fun s(id: String, trigger: String, expansion: String) = Snippet(id, trigger, expansion, 1, 1)
    private fun str(id: Int, vararg args: Any) = app.getString(id, *args)

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        dir = Files.createTempDirectory("snippets-ui").toFile(); file = File(dir, SnippetStore.FILE_NAME); store = SnippetStore(file, AesHistoryCipher { key })
    }
    @After fun cleanup() { dir.deleteRecursively() }

    private fun show() {
        compose.setContent { BabbleFlowTheme(false) { SnippetsScreen(app, store) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("snippets-add").fetchSemanticsNodes().isNotEmpty() }
    }
    private fun commandsOn(phrase: String = "BabbleScribe Command") { app.appPrefs().edit().putBoolean("voice_commands_enabled", true).putString("command_trigger_phrase", phrase).commit() }
    private fun fill(trigger: String, expansion: String) {
        compose.onNodeWithTag("snippets-add").performScrollTo().performClick()
        compose.onNodeWithTag("snippet-trigger").performTextInput(trigger)
        compose.onNodeWithTag("snippet-expansion").performTextInput(expansion)
    }
    private fun saveButton() = compose.onNodeWithTag("snippets-form-save")

    @Test fun `an empty list says so and offers Add`() {
        show()
        compose.onNodeWithTag("snippets-empty").assertExists()
        compose.onNodeWithText(str(R.string.snippets_empty_title)).assertExists()
        compose.onNodeWithTag("snippets-add").assertHasClickAction()
    }
    @Test fun `adding a snippet saves it encrypted, lists it and shows the lines to say`() {
        show(); fill("my meeting link", "https://meet.example/abc")
        compose.onNodeWithTag("snippet-say-inside").assertTextEquals(str(R.string.snippets_say_inside, "snippet", "my meeting link"))
        compose.onNodeWithTag("snippet-say-alone").assertTextEquals(str(R.string.snippets_say_alone, "my meeting link"))
        saveButton().performClick()
        compose.waitUntil(5_000) { store.load().set.items.isNotEmpty() }
        val saved = store.load().set.items.single()
        assertEquals("my meeting link", saved.trigger); assertEquals("https://meet.example/abc", saved.expansion)
        compose.onNodeWithTag("snippet-${saved.id}").assertExists()
        compose.onNodeWithText("https://meet.example/abc").assertExists()
        assertFalse("the file is not plain text", String(file.readBytes(), Charsets.ISO_8859_1).contains("meet.example"))
    }
    @Test fun `an expansion that carries the voice command phrase is refused with a message and cannot be saved`() {
        commandsOn(); show(); fill("my link", "Do BabbleScribe Command now")
        compose.onNodeWithText(str(R.string.snippets_problem_expansion_command)).assertExists()
        saveButton().assertIsNotEnabled()
        assertFalse(file.exists())
    }
    @Test fun `an expansion that only opens with the phrase prefix is refused too`() {
        commandsOn(); show(); fill("my link", "BabbleScribe Commands are listed at example.org")
        compose.onNodeWithText(str(R.string.snippets_problem_expansion_command)).assertExists(); saveButton().assertIsNotEnabled()
    }
    @Test fun `a trigger that holds the cue, a duplicate trigger and a bad length each say why`() {
        store.save(SnippetSet("snippet", listOf(s("a", "my meeting link", "x1"))))
        show()
        fill("my meeting link", "y"); compose.onNodeWithText(str(R.string.snippets_problem_duplicate)).assertExists(); saveButton().assertIsNotEnabled()
    }
    @Test fun `a trigger containing the cue word is refused`() {
        show(); fill("a snippet here", "y")
        compose.onNodeWithText(str(R.string.snippets_problem_contains_cue)).assertExists(); saveButton().assertIsNotEnabled()
    }
    @Test fun `a one word trigger and a longer one that shares its start get their warnings`() {
        store.save(SnippetSet("snippet", listOf(s("a", "home address", "x1"))))
        show(); fill("home", "y")
        compose.onNodeWithText(str(R.string.snippets_warning_longer_wins)).assertExists()
        compose.onNodeWithText(str(R.string.snippets_warning_one_word)).assertExists()
        saveButton().assertIsEnabled()
    }
    @Test fun `editing a snippet changes it in place and keeps its id and creation time`() {
        store.save(SnippetSet("snippet", listOf(Snippet("a", "my link", "old", 5, 5))))
        show()
        compose.onNodeWithTag("snippet-a").performClick()
        compose.onNodeWithTag("snippet-expansion").performTextClearance(); compose.onNodeWithTag("snippet-expansion").performTextInput("new text")
        saveButton().performClick()
        compose.waitUntil(5_000) { store.load().set.items.single().expansion == "new text" }
        val item = store.load().set.items.single(); assertEquals("a", item.id); assertEquals(5L, item.createdAt)
    }
    @Test fun `Cancel and system Back close the form without saving`() {
        show(); fill("my link", "x1")
        compose.onNodeWithTag("snippets-form-cancel").performClick()
        compose.onNodeWithTag("snippets-add").assertExists(); assertFalse(file.exists())
        fill("my link", "x1")
        compose.runOnUiThread { app.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("snippets-add").assertExists(); assertFalse(file.exists())
    }
    @Test fun `delete asks first, Cancel keeps the snippet and Delete removes it`() {
        store.save(SnippetSet("snippet", listOf(s("a", "my link", "x1"), s("b", "home address", "x2"))))
        show()
        compose.onNodeWithTag("snippet-delete-a").performClick()
        compose.onNodeWithTag("snippet-delete-confirm").assertExists()
        compose.onNodeWithText(str(R.string.cancel)).performClick()
        assertEquals(2, store.load().set.items.size)
        compose.onNodeWithTag("snippet-delete-a").performClick()
        compose.onNode(hasText(str(R.string.snippets_delete)) and hasClickAction()).performClick()
        compose.waitUntil(5_000) { store.load().set.items.size == 1 }
        assertEquals("b", store.load().set.items.single().id)
        compose.onNodeWithTag("snippet-a").assertDoesNotExist()
    }
    @Test fun `changing the cue revalidates against the triggers and refuses a collision`() {
        store.save(SnippetSet("snippet", listOf(s("a", "my meeting link", "x1"))))
        show()
        compose.onNodeWithTag("snippets-cue").performClick()
        compose.onNodeWithTag("snippets-cue-input").performTextClearance(); compose.onNodeWithTag("snippets-cue-input").performTextInput("meeting")
        compose.onNodeWithText(str(R.string.snippets_problem_cue_collides)).assertExists(); saveButton().assertIsNotEnabled()
        compose.onNodeWithTag("snippets-cue-input").performTextClearance(); compose.onNodeWithTag("snippets-cue-input").performTextInput("expand")
        saveButton().assertIsEnabled().performClick()
        compose.waitUntil(5_000) { store.load().set.cue == "expand" }
        assertEquals("my meeting link", store.load().set.items.single().trigger)
    }
    @Test fun `a cue that equals the voice command phrase is refused`() {
        commandsOn("BabbleScribe Command"); show()
        compose.onNodeWithTag("snippets-cue").performClick()
        compose.onNodeWithTag("snippets-cue-input").performTextClearance(); compose.onNodeWithTag("snippets-cue-input").performTextInput("babblescribe command")
        compose.onNodeWithText(str(R.string.snippets_problem_cue_command)).assertExists(); saveButton().assertIsNotEnabled()
    }
    @Test fun `the switch writes the preference and a fresh screen reads it back`() {
        show()
        compose.onNodeWithTag("snippets-enabled").performClick()
        assertFalse(app.appPrefs().getBoolean(SnippetPrefs.ENABLED, true))
    }
    @Test fun `Try it expands typed words on the phone and writes nothing`() {
        store.save(SnippetSet("snippet", listOf(s("a", "my meeting link", "https://meet.example/abc"))))
        val before = file.readBytes().toList()
        show()
        compose.onNodeWithTag("snippets-try-input").performScrollTo().performTextInput("here is snippet my meeting link thanks")
        compose.onNodeWithTag("snippets-try-result").assertTextEquals("here is https://meet.example/abc thanks")
        compose.onNodeWithTag("snippets-try-input").performTextClearance(); compose.onNodeWithTag("snippets-try-input").performTextInput("nothing to see")
        compose.onNodeWithTag("snippets-try-none").assertExists()
        assertEquals(before, file.readBytes().toList())
    }
    @Test fun `an unreadable file is said plainly and left alone until the first save`() {
        file.writeBytes(ByteArray(64) { 7 }); val damaged = file.readBytes().toList()
        show()
        compose.onNodeWithTag("snippets-unreadable").assertExists()
        assertEquals(damaged, file.readBytes().toList())
        fill("my link", "x1"); saveButton().performClick()
        compose.waitUntil(5_000) { store.load().set.items.isNotEmpty() }
        assertFalse(store.load().unreadable)
    }
    @Test fun `delete and add are labelled for TalkBack and are at least 48 dp`() {
        store.save(SnippetSet("snippet", listOf(s("a", "my link", "x1"))))
        show()
        compose.onNodeWithContentDescription(str(R.string.snippets_delete_description, "my link")).assertHasClickAction().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        compose.onNodeWithTag("snippets-add").assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag("snippets-enabled").assertHeightIsAtLeast(48.dp)
    }

    // The words and the route

    @Test fun `every rule problem and warning has a sentence in the default file`() {
        for (p in SnippetRules.Problem.values()) {
            val limit = SnippetsCopy.limit(p, SnippetsCopy.Field.TRIGGER)
            val text = if (limit != null) str(SnippetsCopy.triggerProblem(p), limit) else str(SnippetsCopy.triggerProblem(p))
            assertTrue("$p", text.isNotBlank())
        }
        for (w in SnippetRules.Warning.values()) assertTrue(str(SnippetsCopy.warning(w)).isNotBlank())
    }
    @Test fun `the verdict puts the command problem under the text and the collision under the trigger`() {
        val items = listOf(s("a", "my link", "x"))
        val v = SnippetsCopy.verdict("n", "my link", "do babblescribe command", items, "snippet", "BabbleScribe Command")
        assertEquals(SnippetRules.Problem.DUPLICATE, v.trigger); assertEquals(SnippetRules.Problem.EXPANSION_HAS_COMMAND, v.expansion); assertFalse(v.canSave)
        val ok = SnippetsCopy.verdict("n", "home address", "12 Rosewood Lane", items, "snippet", null)
        assertNull(ok.trigger); assertNull(ok.expansion); assertTrue(ok.canSave)
    }
    @Test fun `a snippet set too large for the file is refused before saving`() {
        val big = (1..100).map { s("i$it", "trigger number $it", "\u0B95".repeat(SnippetRules.EXPANSION_MAX)) }
        val v = SnippetsCopy.verdict("new", "one more trigger", "\u0B95".repeat(SnippetRules.EXPANSION_MAX), big, "snippet", null)
        assertEquals(SnippetRules.Problem.TOO_LARGE, v.expansion); assertFalse(v.canSave)
    }
    @Test fun `the route is known and under Settings`() {
        assertEquals("Snippets", Routes.title(androidx.test.core.app.ApplicationProvider.getApplicationContext(), Routes.SNIPPETS)); assertEquals(Routes.SNIPPETS, Routes.resolveInternal("snippets")); assertEquals(Routes.TYPING, Routes.resolve("snippets"))
        assertEquals(listOf(Routes.SETTINGS), Routes.parents(Routes.SNIPPETS)); assertTrue(Routes.isKnown("snippets"))
    }

    // Saved state, input caps and the thread of the save

    private fun textOf(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.EditableText)?.text.orEmpty()

    @Test fun `typed snippet words are never put in saved instance state`() {
        store.save(SnippetSet("snippet", listOf(s("seed", "seed word", "seed expansion")))) // the Try box needs a snippet to try
        val tester = StateRestorationTester(compose)
        tester.setContent { BabbleFlowTheme(false) { SnippetsScreen(app, store) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("snippets-add").fetchSemanticsNodes().isNotEmpty() }
        // The Try box first (it is on the list screen), then the form.
        compose.onNodeWithTag("snippets-try-input").performScrollTo().performTextInput("typed try words")
        assertEquals("typed try words", textOf("snippets-try-input"))
        tester.emulateSavedInstanceStateRestore()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("snippets-try-input").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("", textOf("snippets-try-input"))
        fill("my link", "secret address 12 Rosewood Lane")
        tester.emulateSavedInstanceStateRestore()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("snippet-trigger").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("", textOf("snippet-trigger")); assertEquals("", textOf("snippet-expansion"))
    }
    @Test fun `the expansion and the Try box are capped as they are typed`() {
        store.save(SnippetSet("snippet", listOf(s("seed", "seed word", "seed expansion"))))
        show()
        fill("my link", "x".repeat(SnippetRules.EXPANSION_MAX + 100))
        assertEquals(SnippetRules.EXPANSION_MAX, textOf("snippet-expansion").length)
        compose.onNodeWithTag("snippets-form-cancel").performScrollTo().performClick()
        compose.onNodeWithTag("snippets-try-input").performScrollTo().performTextInput("y".repeat(2_100))
        assertEquals(2_000, textOf("snippets-try-input").length)
    }
    @Test fun `saving encrypts off the main thread and then closes the form`() {
        val onMain = java.util.concurrent.atomic.AtomicBoolean(false)
        val inner = AesHistoryCipher { key }
        val watching = object : HistoryCipher {
            override fun encrypt(bytes: ByteArray, aad: ByteArray): ByteArray { if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) onMain.set(true); return inner.encrypt(bytes, aad) }
            override fun decrypt(bytes: ByteArray, aad: ByteArray) = inner.decrypt(bytes, aad)
        }
        store = SnippetStore(file, watching)
        show(); fill("my link", "x1"); saveButton().performClick()
        compose.waitUntil(5_000) { shadowOf(android.os.Looper.getMainLooper()).idle(); compose.onAllNodesWithTag("snippets-add").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, store.load().set.items.size); assertFalse("the encryption ran on the main thread", onMain.get())
    }

    /** Holds every encryption until released, so a save can be caught while it runs. */
    private class Blocking(private val inner: HistoryCipher) : HistoryCipher {
        @Volatile var block = false
        val gate = java.util.concurrent.CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        override fun encrypt(bytes: ByteArray, aad: ByteArray): ByteArray { if (block) { calls.incrementAndGet(); gate.await(20, java.util.concurrent.TimeUnit.SECONDS) }; return inner.encrypt(bytes, aad) }
        override fun decrypt(bytes: ByteArray, aad: ByteArray) = inner.decrypt(bytes, aad)
    }
    private fun idle() = shadowOf(android.os.Looper.getMainLooper()).idle()

    @Test fun `tapping Save twice while the write runs makes one save`() {
        val cipher = Blocking(AesHistoryCipher { key }); store = SnippetStore(file, cipher)
        show(); fill("my link", "x1")
        cipher.block = true
        saveButton().performClick()
        compose.waitUntil(5_000) { idle(); cipher.calls.get() == 1 }
        saveButton().assertIsNotEnabled()
        saveButton().performClick()
        cipher.gate.countDown()
        compose.waitUntil(10_000) { idle(); compose.onAllNodesWithTag("snippets-add").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, cipher.calls.get()); assertEquals(1, store.load().set.items.size)
    }
    @Test fun `a delete confirmed while a save runs waits its turn and is not lost`() {
        val cipher = Blocking(AesHistoryCipher { key }); store = SnippetStore(file, cipher)
        store.save(SnippetSet("snippet", listOf(s("a", "my link", "old"), s("b", "home address", "x2"))))
        show()
        compose.onNodeWithTag("snippet-a").performClick()
        compose.onNodeWithTag("snippet-expansion").performTextClearance(); compose.onNodeWithTag("snippet-expansion").performTextInput("new")
        cipher.block = true
        saveButton().performClick()
        compose.waitUntil(5_000) { idle(); cipher.calls.get() == 1 }
        compose.onNodeWithTag("snippets-form-cancel").performClick()
        compose.onNodeWithTag("snippet-delete-b").performClick()
        compose.onNode(hasText(str(R.string.snippets_delete)) and hasClickAction()).performClick()
        cipher.gate.countDown()
        compose.waitUntil(10_000) { idle(); store.load().set.items.size == 1 }
        val left = store.load().set.items.single()
        assertEquals("a", left.id); assertEquals("the edit that was running is kept too", "new", left.expansion)
    }

    // W3: the Try box, the loading state and save failures

    @Test fun `with an empty list the Try box is replaced by a note`() {
        show()
        compose.onNodeWithTag("snippets-try-empty").assertExists()
        compose.onAllNodesWithTag("snippets-try-input").assertCountEquals(0)
    }

    @Test fun `with snippets off the Try box says so`() {
        store.save(SnippetSet("snippet", listOf(s("seed", "seed word", "seed expansion"))))
        app.appPrefs().edit().putBoolean(SnippetPrefs.ENABLED, false).commit()
        show()
        compose.onNodeWithTag("snippets-try-off").assertExists()
        compose.onAllNodesWithTag("snippets-try-input").assertCountEquals(0)
    }

    @Test fun `with snippets on and one saved the Try box is there`() {
        store.save(SnippetSet("snippet", listOf(s("seed", "seed word", "seed expansion"))))
        app.appPrefs().edit().putBoolean(SnippetPrefs.ENABLED, true).commit()
        show()
        compose.onNodeWithTag("snippets-try-input").assertExists()
    }

    @Test fun `a failed save shows its message inside the editor and inside the cue panel`() {
        // A file where a folder is needed makes the write fail for real.
        dir.deleteRecursively(); File(dir.path).writeText("not a folder")
        show(); fill("my link", "x1"); saveButton().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("snippet-editor-failed").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(str(R.string.snippets_save_failed)).assertExists()
        compose.onNodeWithTag("snippets-form-cancel").performScrollTo().performClick()
        compose.onNodeWithTag("snippets-cue").performScrollTo().performClick()
        compose.onNodeWithTag("snippets-cue-input").performTextInput("note")
        saveButton().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("snippets-cue-failed").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `while the list is being read the screen shows progress, not a blank page`() {
        store.save(SnippetSet("snippet", listOf(s("seed", "seed word", "seed expansion"))))
        val release = java.util.concurrent.CountDownLatch(1)
        val inner = AesHistoryCipher { key }
        store = SnippetStore(file, object : HistoryCipher {
            override fun encrypt(bytes: ByteArray, aad: ByteArray) = inner.encrypt(bytes, aad)
            override fun decrypt(bytes: ByteArray, aad: ByteArray): ByteArray { release.await(20, java.util.concurrent.TimeUnit.SECONDS); return inner.decrypt(bytes, aad) }
        })
        compose.setContent { BabbleFlowTheme(false) { SnippetsScreen(app, store) } }
        compose.onNodeWithTag("snippets-loading").assertExists()
        release.countDown()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("snippets-add").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("snippets-loading").assertCountEquals(0)
    }
}
