package dev.sudharsana.babbleflow

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.unit.dp
import java.time.Duration

/**
 * Guided connect, PR 2: the buttons in the connection editor (Get a key, Paste key, Check anyway), what survives Android closing the app (every field
 * but the key), and the clipboard after Save. No test sends a request: the editor's checker is replaced by a counter.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GuidedConnectEditorTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val clipboard get() = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private val groq = CONNECTION_PRESETS.first { it.title == "Groq" }
    private val openRouter = CONNECTION_PRESETS.first { it.title == "OpenRouter" }
    private val deepgram = CONNECTION_PRESETS.first { it.title == "Deepgram" }
    private val deepgramKey = "dg0123456789abcdef0123456789abcdef01234567"
    private val custom = CONNECTION_PRESETS.first { it.title == "Custom OpenAI compatible" }
    private val groqKey = "gsk_abcdefghijklmnopqrstuvwxyz1234"
    private val orKey = "sk-or-v1-abcdefghijklmnopqrstuvwxyz1234"
    private var asked = mutableListOf<String>()
    private var answer: KeyCheckResult = KeyCheckResult.Works

    @Before fun setup() {
        // The Keystore does not exist under Robolectric; Save with a key needs this stand-in.
        FakeAndroidKeyStore.install()
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        BrowserPanel.resetForTest()
        GuidedKeyInbox.clear()
        PhoneOnly.set(app, false)
        asked = mutableListOf()
        answer = KeyCheckResult.Works
        GuidedKeyChecks.run = { _, key -> asked += key; answer }
    }

    @After fun restore() {
        FakeAndroidKeyStore.remove()
        GuidedKeyChecks.run = { connection, key -> KeyCheck.checkKey(connection, key) }
        // Cancels the durable expiry job a test may have scheduled, so nothing is left running on a WorkManager thread after the test.
        BrowserPanel.endSession(app)
        BrowserPanel.resetForTest()
        PhoneOnly.set(app, false)
    }

    private fun panel(available: Boolean) { BrowserPanel.findBrowser = { if (available) "com.example.browser" else null } }
    private fun show(preset: ConnectionPreset?, existing: Connection? = null) =
        compose.setContent { BabbleFlowTheme(false) { ConnectionEditor(app, existing, preset, { _, _ -> }, {}) } }
    private fun keyText() = compose.onNodeWithText("API key").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
    private fun copy(text: String) {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        clipboard.setPrimaryClip(ClipData.newPlainText("from the page", text))
    }
    private fun getKeyLabel(title: String) = app.getString(R.string.get_key_from, title)
    private fun tapPaste() { compose.onNodeWithText("Paste key").performScrollTo().performClick(); compose.waitForIdle() }

    // Which buttons show

    @Test fun `Get a key is hidden with no browser panel, and Paste key is still there`() {
        panel(false)
        show(groq)
        compose.onAllNodesWithText(getKeyLabel("Groq")).assertCountEquals(0)
        compose.onNodeWithText("Paste key").assertExists()
    }

    @Test fun `Get a key shows with a browser panel and opens that provider's key page in it`() {
        panel(true)
        show(groq)
        compose.onNodeWithText(getKeyLabel("Groq")).performScrollTo().performClick()
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(groq.keyPage, intent.data.toString())
        assertEquals("com.example.browser", intent.`package`)
        assertEquals("Groq", BrowserPanel.session?.presetTitle)
        assertEquals("com.example.browser", BrowserPanel.session?.browserPackage)
    }

    @Test fun `a custom connection has neither button`() {
        panel(true)
        show(custom)
        compose.onAllNodesWithText("Paste key").assertCountEquals(0)
        compose.onAllNodesWithText(getKeyLabel("Custom OpenAI compatible")).assertCountEquals(0)
    }

    @Test fun `a restored connection with no key shows both buttons`() {
        panel(true)
        val restored = Connection("conn-groq", "Groq", ConnectionKind.OPENAI_COMPATIBLE, groq.baseUrl, false, false, "Groq")
        Connections.addWithoutKeys(app, listOf(restored))
        show(null, Connections.get(app, "conn-groq"))
        compose.onNodeWithText(getKeyLabel("Groq")).assertExists()
        compose.onNodeWithText("Paste key").assertExists()
    }

    // Use as connection key (text menu)

    @Test fun `a key from the text menu fills the editor through the paste path, and sends nothing until it matches`() {
        panel(true)
        show(groq)
        compose.onNodeWithText(getKeyLabel("Groq")).performScrollTo().performClick()
        GuidedKeyInbox.put("  $groqKey\n")
        compose.waitUntilIdling { asked.isNotEmpty() }
        assertEquals(groqKey.length, keyText().length)
        compose.onNodeWithText(app.getString(R.string.paste_key_pasted, KeyCleaner.maskedPreview(groqKey))).assertExists()
        assertEquals(listOf(groqKey), asked)
        assertNull("the inbox is emptied once taken", GuidedKeyInbox.pending.value)
    }

    @Test fun `a text menu selection that is no key of the provider is filled but not sent`() {
        panel(true)
        show(groq)
        compose.onNodeWithText(getKeyLabel("Groq")).performScrollTo().performClick()
        GuidedKeyInbox.put(orKey)
        compose.waitUntilIdling { GuidedKeyInbox.pending.value == null }
        compose.onNodeWithText(app.getString(R.string.paste_key_check_anyway)).assertExists()
        assertTrue(asked.isEmpty())
    }

    @Test fun `text waiting in the inbox is not taken by an editor that did not open the page`() {
        panel(true)
        show(groq)
        // No Get a key tap, so no setup belongs to this editor.
        GuidedKeyInbox.put(groqKey)
        compose.waitForIdle()
        assertEquals(groqKey, GuidedKeyInbox.pending.value)
        assertEquals("", keyText())
        assertTrue(asked.isEmpty())
    }

    // Paste key

    @Test fun `Paste fills the cleaned key, masks it, and checks it when it matches the provider`() {
        panel(true)
        show(groq)
        copy("  \"Bearer $groqKey\"\n")
        tapPaste()
        assertEquals("the field holds the cleaned key", groqKey.length, keyText().length)
        compose.onNodeWithText(app.getString(R.string.paste_key_pasted, KeyCleaner.maskedPreview(groqKey))).assertExists()
        compose.waitUntilIdling { asked.isNotEmpty() }
        assertEquals(listOf(groqKey), asked)
        compose.onNodeWithText(app.getString(R.string.key_check_works)).assertExists()
    }

    @Test fun `a key that fits a different provider is filled but not sent until Check anyway`() {
        panel(true)
        show(groq)
        copy(orKey)
        tapPaste()
        compose.onNodeWithText(app.getString(R.string.key_shape_looks_like, "OpenRouter"), substring = true).assertExists()
        compose.onNodeWithText(app.getString(R.string.paste_key_check_anyway)).assertExists()
        assertTrue("nothing is sent without a second tap", asked.isEmpty())
        compose.onNodeWithText(app.getString(R.string.paste_key_check_anyway)).performScrollTo().performClick()
        compose.waitUntilIdling { asked.isNotEmpty() }
        assertEquals(listOf(orKey), asked)
    }

    @Test fun `text that is no provider's key is filled but not sent, so a stray transcript is never uploaded`() {
        panel(true)
        show(groq)
        copy("hello this is something I dictated earlier")
        tapPaste()
        compose.onNodeWithText(app.getString(R.string.key_shape_mismatch, "Groq"), substring = true).assertExists()
        assertTrue(asked.isEmpty())
        compose.onNodeWithText(app.getString(R.string.paste_key_check_anyway)).assertExists()
    }

    @Test fun `a matching key is not sent while the address is not the provider's own, until Check anyway`() {
        panel(true)
        show(groq)
        compose.onNodeWithText("Base URL").performTextReplacement("https://proxy.example/v1")
        copy(groqKey)
        tapPaste()
        assertTrue("the key must not go to another address on its own", asked.isEmpty())
        compose.onNodeWithText(app.getString(R.string.paste_key_other_address, "Groq")).assertExists()
        compose.onNodeWithText(app.getString(R.string.paste_key_check_anyway)).assertExists()
    }

    @Test fun `an empty clipboard or a long text fills nothing and sends nothing`() {
        panel(true)
        show(groq)
        clipboard.clearPrimaryClip()
        tapPaste()
        compose.onNodeWithText(app.getString(R.string.paste_key_empty)).assertExists()
        copy("k".repeat(MAX_PASTED_KEY + 1))
        tapPaste()
        assertEquals("", keyText())
        assertTrue(asked.isEmpty())
    }

    @Test fun `under On this phone only Paste fills the key, says Not checked, and makes no request`() {
        panel(true)
        PhoneOnly.set(app, true)
        show(groq)
        copy(groqKey)
        tapPaste()
        compose.onNodeWithText(app.getString(R.string.key_check_phone_only)).assertExists()
        compose.waitForIdle()
        assertTrue("no request under On this phone only", asked.isEmpty())
        // Check anyway is also refused.
        copy(orKey)
        tapPaste()
        compose.onNodeWithText(app.getString(R.string.paste_key_check_anyway)).performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(asked.isEmpty())
        compose.onNodeWithText(app.getString(R.string.key_check_phone_only)).assertExists()
    }

    @Test fun `Get a key still opens the panel under On this phone only`() {
        panel(true)
        PhoneOnly.set(app, true)
        show(groq)
        compose.onNodeWithText(getKeyLabel("Groq")).performScrollTo().performClick()
        assertNotNull(shadowOf(app).nextStartedActivity)
    }

    // What survives Android closing the app

    @Test fun `the fields survive a restore and the key does not, and the editor says to paste it again`() {
        panel(true)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { BabbleFlowTheme(false) { ConnectionEditor(app, null, groq, { _, _ -> }, {}) } }
        compose.onNodeWithText("Name").performTextReplacement("My Groq")
        compose.onNodeWithText("Base URL").performTextReplacement("https://api.groq.com/openai/v2")
        compose.onNodeWithText("API key").performTextInput(groqKey)
        assertEquals(groqKey.length, keyText().length)
        compose.onAllNodesWithText(app.getString(R.string.paste_key_again)).assertCountEquals(0)
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertEquals("My Groq", compose.onNodeWithText("Name").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
        assertEquals("https://api.groq.com/openai/v2", compose.onNodeWithText("Base URL").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
        assertEquals("the key is never in saved state", "", keyText())
        compose.onNodeWithText(app.getString(R.string.paste_key_again)).assertExists()
    }

    @Test fun `a connection editor with a stored key shows no paste again note`() {
        panel(true)
        val keyless = Connection("conn-k", "Custom", ConnectionKind.OPENAI_COMPATIBLE, "https://models.example/v1", false, true, null)
        Connections.save(app, keyless, "")
        val restoration = StateRestorationTester(compose)
        restoration.setContent { BabbleFlowTheme(false) { ConnectionEditor(app, Connections.get(app, "conn-k"), null, { _, _ -> }, {}) } }
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        compose.onAllNodesWithText(app.getString(R.string.paste_key_again)).assertCountEquals(0)
    }

    @Test fun `the open editor of the speech flow reopens after a restore`() {
        panel(true)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { BabbleFlowTheme(false) { AddSpeechStep(app, {}, {}) } }
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        compose.onNodeWithText("New connection").assertExists()
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        compose.onNodeWithText("Base URL").assertExists()
        compose.onNodeWithText("Name").assertExists()
    }

    @Test fun `the open editor of the polishing and speaker flows reopens after a restore`() {
        panel(true)
        val polish = StateRestorationTester(compose)
        polish.setContent { BabbleFlowTheme(false) { AddPolishStep(app, {}, {}) } }
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        polish.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        compose.onNodeWithText("Base URL").assertExists()
    }

    @Test fun `Get a key and Paste key stay whole at a large font on a narrow screen`() {
        panel(true)
        compose.setContent {
            val d = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, 1.15f)) {
                BabbleFlowTheme(false) { androidx.compose.foundation.layout.Box(Modifier.width(300.dp)) { ConnectionEditor(app, null, openRouter, { _, _ -> }, {}) } }
            }
        }
        val get = compose.onNodeWithText(getKeyLabel("OpenRouter")).performScrollTo()
        val paste = compose.onNodeWithText("Paste key").performScrollTo()
        get.assertIsDisplayed(); paste.assertIsDisplayed()
        val g = get.fetchSemanticsNode().boundsInRoot; val p = paste.fetchSemanticsNode().boundsInRoot
        // Neither label is squeezed: each button is at least as wide as one touch target, and they share a row or stack, never overlap.
        assertTrue("Get a key too narrow: $g", g.width >= with(compose.density) { 48.dp.toPx() })
        assertTrue("Paste key too narrow: $p", p.width >= with(compose.density) { 48.dp.toPx() })
        assertFalse("buttons overlap: $g $p", g.overlaps(p))
        // The long label stays on one line, as tall as the short one: a squeezed Row wraps it onto two lines.
        assertEquals("Get a key wraps onto two lines: $g vs $p", p.height, g.height, 1f)
        compose.onNodeWithTag("key-buttons").assertExists()
    }

    @Config(qualifiers = "w320dp-h640dp-xhdpi")
    @Test fun `Get a key and Paste key are not clipped at font scale 2 on a 320dp window`() {
        panel(true)
        compose.setContent {
            val d = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, 2f)) {
                BabbleFlowTheme(false) { androidx.compose.foundation.layout.Box(Modifier.width(320.dp)) { ConnectionEditor(app, null, openRouter, { _, _ -> }, {}) } }
            }
        }
        val rootWidth = app.resources.displayMetrics.widthPixels.toFloat()
        for (label in listOf(getKeyLabel("OpenRouter"), "Paste key")) {
            val b = compose.onNodeWithText(label).performScrollTo().assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("$label is cut off at the right edge: $b of $rootWidth", b.left >= 0f && b.right <= rootWidth + 1f)
        }
        compose.onNodeWithTag("key-buttons").assertExists()
    }

    // The clipboard after Save

    @Test fun `Save clears the clipboard when it still holds the pasted key`() {
        panel(true)
        show(groq)
        copy(groqKey)
        tapPaste()
        compose.onNodeWithText("Save connection").performScrollTo().performClick()
        compose.waitForIdle()
        assertFalse("the key must not stay on the clipboard", clipboard.hasPrimaryClip() && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == groqKey)
    }

    @Test fun `Save leaves a clip the user copied after pasting`() {
        panel(true)
        show(groq)
        copy(groqKey)
        tapPaste()
        copy("my shopping list")
        compose.onNodeWithText("Save connection").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("my shopping list", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test fun `Save never clears the clipboard for a key that was typed`() {
        panel(true)
        show(groq)
        copy("something unrelated")
        compose.onNodeWithText("API key").performTextInput(groqKey)
        compose.onNodeWithText("Save connection").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("something unrelated", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    // A stored key and an edited address

    private fun savedGroq(): Connection {
        Connections.save(app, Connection("conn-groq", "Groq", ConnectionKind.OPENAI_COMPATIBLE, groq.baseUrl, false, false, "Groq"), groqKey)
        return Connections.get(app, "conn-groq")!!
    }
    private fun fieldText(label: String) = compose.onNodeWithText(label).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text

    // The Deepgram model list is public and carries no key, so Test connection is where a Deepgram key is checked.
    @Test fun `Test connection on a Deepgram connection checks the key through the guided key check`() {
        show(deepgram)
        compose.onNodeWithText("API key").performTextInput(deepgramKey)
        compose.onNodeWithText("Test connection").performScrollTo().performClick()
        compose.waitUntilIdling { asked.isNotEmpty() }
        assertEquals(listOf(deepgramKey), asked)
        compose.onNodeWithText(app.getString(R.string.key_check_works)).assertExists()
    }

    // A migrated or restored Deepgram connection has no preset title and may sit on a regional host. It must still get the key check.
    @Test fun `Test connection on a saved Deepgram connection with no preset and a regional address checks the key`() {
        val saved = Connection("conn-dg", "Deepgram", ConnectionKind.DEEPGRAM, "https://api.eu.deepgram.com/v1", false, false, null)
        Connections.save(app, saved, deepgramKey)
        show(null, Connections.get(app, "conn-dg"))
        compose.onNodeWithText("Test connection").performScrollTo().performClick()
        compose.waitUntilIdling { asked.isNotEmpty() }
        assertEquals(listOf(deepgramKey), asked)
    }

    // Only the key check looks at the address of a Deepgram connection that has no preset. Everything else (usage rows, prices, the guided buttons, the delete note) keeps what main does.
    @Test fun `a Deepgram connection with no preset finds the key check only on a Deepgram host`() {
        fun dg(url: String) = Connection("c", "Deepgram", ConnectionKind.DEEPGRAM, url, false, false, null)
        assertEquals("Deepgram", keyCheckPresetFor(dg("https://api.eu.deepgram.com/v1"))?.title)
        assertEquals("Deepgram", keyCheckPresetFor(dg("https://api.deepgram.com"))?.title)
        assertEquals(null, keyCheckPresetFor(dg("https://deepgram.com.evil.example/v1")))
        assertEquals(null, keyCheckPresetFor(dg("http://192.168.1.20:8080/v1")))
        assertEquals(KeyCheckSpec.DEEPGRAM, KeyCheck.specFor(dg("https://api.eu.deepgram.com/v1")))
    }

    @Test fun `a Deepgram connection with no preset keeps its old usage identity and preset`() {
        val saved = Connection("c", "Deepgram", ConnectionKind.DEEPGRAM, "https://api.eu.deepgram.com/v1", false, false, null)
        assertEquals(null, connectionPresetFor(saved))
        assertEquals(null, saved.usageIdentity().preset)
        assertEquals(UsageIdentity("c", ConnectionKind.DEEPGRAM.wire, saved.routeType(), null), saved.usageIdentity())
        assertEquals("", defaultModel(saved, Task.SPEECH))
    }

    // The OpenRouter list is public and carries no key. A connection saved under a preset with no key check (Custom OpenAI compatible) but pointed at openrouter.ai must still get the key check.
    @Test fun `Test connection on a Custom OpenAI compatible connection at openrouter ai runs the guided key check`() {
        val saved = Connection("conn-or", "Mine", ConnectionKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1", false, false, "Custom OpenAI compatible")
        Connections.save(app, saved, orKey)
        show(null, Connections.get(app, "conn-or"))
        compose.onNodeWithText("Test connection").performScrollTo().performClick()
        compose.waitUntilIdling { asked.isNotEmpty() }
        assertEquals(listOf(orKey), asked)
    }

    // OpenRouter also answers the OpenAI Responses and Anthropic Messages shapes, so a connection of those kinds can point there and read the same public list.
    private fun testConnectionAtOpenRouter(kind: ConnectionKind, preset: String) {
        val saved = Connection("conn-or", "Mine", kind, "https://openrouter.ai/api/v1", false, false, preset)
        Connections.save(app, saved, orKey)
        show(null, Connections.get(app, "conn-or"))
        compose.onNodeWithText("Test connection").performScrollTo().performClick()
        compose.waitUntilIdling { asked.isNotEmpty() }
        assertEquals(listOf(orKey), asked)
    }

    @Test fun `Test connection on a Custom Responses API connection at openrouter ai runs the guided key check`() =
        testConnectionAtOpenRouter(ConnectionKind.OPENAI_RESPONSES, "Custom Responses API")

    @Test fun `Test connection on a Custom Anthropic Messages API connection at openrouter ai runs the guided key check`() =
        testConnectionAtOpenRouter(ConnectionKind.ANTHROPIC, "Custom Anthropic Messages API")

    // The rule behind every case above: wherever the model list request carries no key, Test connection must not fall back to it.
    @Test fun `no connection kind or preset reaches a public model list without a key check`() {
        val addresses = listOf("https://openrouter.ai/api/v1", "https://openrouter.ai/api", "https://api.deepgram.com/v1", "https://api.eu.deepgram.com/v1", "https://api.au.deepgram.com", "https://api.in.deepgram.com/v1")
        val presets = CONNECTION_PRESETS.map { it.title } + listOf(null, "Not a preset")
        var publicLists = 0
        for (kind in ConnectionKind.entries) for (preset in presets) for (address in addresses) for (task in Task.entries.filter { it != Task.WRITING }) {
            val connection = Connection("c", "Mine", kind, address, false, false, preset)
            val profile = runCatching { connection.asProfile(task, "model") }.getOrNull() ?: continue
            // A list address that cannot be built sends nothing, so there is nothing to answer for.
            if (runCatching { profile.modelsUrl() }.isFailure) continue
            if (kind == ConnectionKind.PAIRED || !kind.hasModelList) continue
            if (modelListRequest(profile, "secret").header("Authorization") == null && profile.hasPublicModelList()) {
                publicLists++
                assertTrue("$kind / $preset / $address / $task: a public list answers any key, so a key check must run", KeyCheck.specFor(connection) != null)
            }
        }
        assertTrue("the table reaches public lists", publicLists > 20)
    }

    @Test fun `only the exact host openrouter ai gets the OpenRouter key check for a connection whose preset has none`() {
        fun c(url: String, preset: String? = "Custom OpenAI compatible", kind: ConnectionKind = ConnectionKind.OPENAI_COMPATIBLE) = Connection("c", "Mine", kind, url, false, false, preset)
        assertEquals("OpenRouter", keyCheckPresetFor(c("https://openrouter.ai/api/v1"))?.title)
        assertEquals("OpenRouter", keyCheckPresetFor(c("https://OpenRouter.ai/api/v1", preset = null))?.title)
        assertEquals(KeyCheckSpec.OPENROUTER, KeyCheck.specFor(c("https://openrouter.ai/api/v1")))
        // Look alike hosts and other kinds get no fallback: the own preset (no key check) is what comes back.
        assertEquals(null, keyCheckPresetFor(c("https://openrouter.ai.evil.example/api/v1"))?.keyCheck)
        assertEquals(null, keyCheckPresetFor(c("https://evil.example/openrouter.ai/api/v1"))?.keyCheck)
        assertEquals(null, keyCheckPresetFor(c("https://api.openrouter.ai/v1"))?.keyCheck)
        // Every kind that lists models through the address as typed gets the check at the exact host. Deepgram's list cannot be built there, and ElevenLabs and Sarvam have no list.
        for (kind in listOf(ConnectionKind.OPENAI_RESPONSES, ConnectionKind.ANTHROPIC, ConnectionKind.GEMINI, ConnectionKind.OPENAI_COMPATIBLE))
            assertEquals(kind.name, "OpenRouter", keyCheckPresetFor(c("https://openrouter.ai/api/v1", kind = kind, preset = null))?.title)
        for (kind in listOf(ConnectionKind.OPENAI_RESPONSES, ConnectionKind.ANTHROPIC, ConnectionKind.GEMINI))
            assertEquals(kind.name, null, keyCheckPresetFor(c("https://openrouter.ai.evil.example/api/v1", kind = kind, preset = null))?.keyCheck)
        for (kind in listOf(ConnectionKind.ELEVENLABS, ConnectionKind.SARVAM, ConnectionKind.DEEPGRAM))
            assertEquals(kind.name, null, keyCheckPresetFor(c("https://openrouter.ai/api/v1", kind = kind, preset = null))?.keyCheck)
        assertEquals(null, KeyCheck.specFor(c("https://openrouter.ai.evil.example/api/v1", preset = null)))
        // A connection under a preset that has its own key check keeps it.
        assertEquals("Groq", keyCheckPresetFor(c(groq.baseUrl, preset = "Groq"))?.title)
    }

    @Test fun `a Deepgram key the check rejects is reported as rejected`() {
        answer = KeyCheckResult.Rejected(ConnectionNote.KEY_NOT_ACCEPTED)
        show(deepgram)
        compose.onNodeWithText("API key").performTextInput(deepgramKey)
        compose.onNodeWithText("Test connection").performScrollTo().performClick()
        compose.waitUntilIdling { asked.isNotEmpty() }
        compose.onNodeWithText(app.getString(R.string.cm_key_not_accepted, "Deepgram")).assertExists()
    }

    @Test fun `a restore with an address of another origin starts with no key and sends nothing`() {
        panel(true)
        val existing = savedGroq()
        val restoration = StateRestorationTester(compose)
        restoration.setContent { BabbleFlowTheme(false) { ConnectionEditor(app, existing, null, { _, _ -> }, {}) } }
        assertEquals("the stored key is loaded", groqKey.length, keyText().length)
        compose.onNodeWithText("Base URL").performTextReplacement("https://other.example/v1")
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertEquals("https://other.example/v1", fieldText("Base URL"))
        assertEquals("the stored key must not be paired with the edited address", "", keyText())
        compose.onNodeWithText(app.getString(R.string.connection_key_cleared_note)).assertExists()
        compose.onNodeWithText(app.getString(R.string.paste_key_again)).assertExists()
        compose.onNodeWithText("Test connection").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue("no request carries a key to the new address", asked.isEmpty())
    }

    @Test fun `a restore with the same origin keeps the stored key`() {
        panel(true)
        val existing = savedGroq()
        val restoration = StateRestorationTester(compose)
        restoration.setContent { BabbleFlowTheme(false) { ConnectionEditor(app, existing, null, { _, _ -> }, {}) } }
        compose.onNodeWithText("Base URL").performTextReplacement("https://api.groq.com/openai/v2")
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertEquals("https://api.groq.com/openai/v2", fieldText("Base URL"))
        assertEquals(groqKey.length, keyText().length)
        compose.onAllNodesWithText(app.getString(R.string.connection_key_cleared_note)).assertCountEquals(0)
    }

    @Test fun `a live address change to another origin still clears the key`() {
        panel(true)
        show(null, savedGroq())
        assertEquals(groqKey.length, keyText().length)
        compose.onNodeWithText("Base URL").performTextReplacement("https://other.example/v1")
        assertEquals("", keyText())
        compose.onNodeWithText(app.getString(R.string.connection_key_cleared_note)).assertExists()
    }

    @Test fun `the stored key is refused for any origin but its own, and a typed key is not`() {
        val existing = savedGroq()
        assertEquals(groqKey, keyForRequest(existing, groqKey, " $groqKey ", groq.baseUrl))
        assertEquals(groqKey, keyForRequest(existing, groqKey, groqKey, "https://api.groq.com/openai/v2"))
        assertNull(keyForRequest(existing, groqKey, groqKey, "https://other.example/v1"))
        assertNull(keyForRequest(existing, groqKey, " $groqKey\n", "http://api.groq.com:8080/openai/v1"))
        assertEquals("a key typed in this editor is the user's choice", "typed-key", keyForRequest(existing, groqKey, "typed-key", "https://other.example/v1"))
        assertEquals("a new connection has no stored key", orKey, keyForRequest(null, "", orKey, "https://other.example/v1"))
    }

    // A provider with no key shape cannot tell a key from a transcript

    private val openAi = CONNECTION_PRESETS.first { it.title == "OpenAI" }

    @Test fun `a sentence pasted into a provider with no key shape is filled but not sent`() {
        panel(true)
        show(openAi)
        copy("please send my meeting notes to the team before friday")
        tapPaste()
        compose.waitForIdle()
        assertTrue("a stray transcript is never sent without a second tap", asked.isEmpty())
        compose.onNodeWithText(app.getString(R.string.paste_key_check_anyway)).assertExists()
    }

    @Test fun `a real looking key in a provider with no key shape also waits for the second tap`() {
        panel(true)
        show(openAi)
        copy("sk-proj-abcdefghijklmnopqrstuvwxyz1234567890")
        tapPaste()
        compose.waitForIdle()
        assertTrue(asked.isEmpty())
        compose.onNodeWithText(app.getString(R.string.paste_key_check_anyway)).performScrollTo().performClick()
        compose.waitUntilIdling { asked.isNotEmpty() }
    }

    @Test fun `raw clipboard text past the cap is refused even when cleaning would shrink it`() {
        panel(true)
        show(openAi)
        // 600 raw characters, a third of them spaces: cleaned, 400 remain, under the cap.
        copy("ab ".repeat(200))
        assertTrue("ab ".repeat(200).length > MAX_PASTED_KEY && KeyCleaner.clean("ab ".repeat(200)).length <= MAX_PASTED_KEY)
        tapPaste()
        assertEquals("", keyText())
        compose.onNodeWithText(app.getString(R.string.paste_key_empty)).assertExists()
        assertTrue(asked.isEmpty())
    }

    @Test fun `a matching key in a provider with a key shape still checks on its own`() {
        panel(true)
        show(groq)
        copy(groqKey)
        tapPaste()
        compose.waitUntilIdling { asked.isNotEmpty() }
        assertEquals(listOf(groqKey), asked)
    }

    // The clipboard after a fixed character

    @Test fun `fixing one character of a pasted key still clears the clipboard after Save`() {
        panel(true)
        show(groq)
        copy(groqKey)
        tapPaste()
        compose.onNodeWithText("API key").performTextInput("x")
        compose.onNodeWithText("Save connection").performScrollTo().performClick()
        compose.waitForIdle()
        assertFalse("the pasted key must not stay on the clipboard", clipboard.hasPrimaryClip() && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == groqKey)
    }
}
