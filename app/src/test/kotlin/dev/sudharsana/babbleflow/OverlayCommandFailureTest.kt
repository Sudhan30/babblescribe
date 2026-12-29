package dev.sudharsana.babbleflow

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import android.view.accessibility.AccessibilityNodeInfo
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.time.Duration
import java.util.UUID
import javax.crypto.KeyGenerator

/** What a floating mic voice command does with the words and the answer when it cannot, or should no longer, change the field. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayCommandFailureTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private lateinit var controller: StudioController
    private lateinit var service: DictationOverlayService
    private var server: MockWebServer? = null

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION).commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "overlay-command-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { StudioViewModelTest.FakeMic() }, StudioSpeechProcessor { _, _ -> StudioText("x") },
            { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { true })
        runtimeField.set(null, controller)
        service = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
        }
        clipboard().setPrimaryClip(ClipData.newPlainText("before", "untouched"))
        locked(false); interactive(true)
    }
    @After fun cleanup() { server?.shutdown(); service.onDestroy(); controller.close(); runtimeField.set(null, null) }

    private fun field(name: String) = DictationOverlayService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    private fun clipboard() = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private fun clipText() = clipboard().primaryClip?.getItemAt(0)?.text?.toString()
    private fun sensitive() = clipboard().primaryClip?.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE")
    private fun locked(value: Boolean) = shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(value)
    private fun interactive(value: Boolean) = shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(value)
    private fun screenOff() { interactive(false); app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); idle() }

    /** A focused field the take began in, recording what is pasted or set into it. */
    private class Target(val info: AccessibilityNodeInfo) { var pasted: String? = null; var set: String? = null }
    private fun target(): Target {
        val info = AccessibilityNodeInfo.obtain()
        info.text = "Old words"; info.setTextSelection(9, 9); info.isFocused = true; info.isEditable = true
        info.addAction(AccessibilityNodeInfo.ACTION_PASTE)
        val t = Target(info)
        shadowOf(info).setOnPerformActionListener { action, args ->
            if (action == AccessibilityNodeInfo.ACTION_PASTE) t.pasted = clipText()
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) t.set = args!!.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE).toString()
            true
        }
        field("recordingTarget").set(service, info); field("focusProvider").set(service, { info })
        return t
    }

    /** The route a recording would have captured, to a keyless writing connection at [base]. */
    private fun route(base: String, profile: ProviderProfile? = null) {
        val cls = Class.forName("dev.sudharsana.babbleflow.DictationOverlayService\$SessionProviders")
        val ctor = cls.declaredConstructors.first { it.parameterCount == 6 }.apply { isAccessible = true }
        field("sessionProviders").set(service, ctor.newInstance(CleanupProviderConfig(CleanupProviderConfig.Provider.OPENAI_COMPATIBLE, base, "m", allowHttp = true, allowNoKey = true), "", true, null, profile, null))
    }
    private fun serve(response: MockResponse): MockWebServer {
        Assume.assumeTrue(Distribution.allowPlainHttp)
        return MockWebServer().apply { enqueue(response); start() }.also { server = it; route(it.url("/v1").toString()) }
    }
    private fun answer(text: String) = MockResponse().setBody("""{"choices":[{"message":{"content":"$text"}}]}""")

    private val placed = mutableListOf<Placement>()
    private fun command(dictated: String?, privateTake: Boolean = false) {
        val callback: (Placement) -> Unit = { placed += it }
        DictationOverlayService::class.java.getDeclaredMethod("runVoiceCommand", String::class.java, String::class.java, Boolean::class.javaPrimitiveType, Function1::class.java)
            .apply { isAccessible = true }.invoke(service, "make it formal", dictated, privateTake, callback)
    }
    private fun toasted() = awaitIdling("a toast") { ShadowToast.getTextOfLatestToast() != null }

    @Test fun `an answer for a field that is no longer focused says it was copied`() {
        val t = target()
        serve(answer("Formal words"))
        command(dictated = null); t.info.isFocused = false
        awaitIdling("the copy") { clipText() == "Formal words" }; idle()
        assertEquals(null, t.set)
        assertEquals(app.getString(R.string.replace_failed_clipboard), (field("feedbackView").get(service) as android.widget.TextView).text.toString())
    }

    @Test fun `a refused private command still delivers the dictated words`() {
        val t = target()
        val cloud = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)
        route(cloud.baseUrl, cloud)
        ShadowToast.reset()
        command("Meet me at noon", privateTake = true); idle()
        assertEquals(WritingChoices.CLOUD_COMMAND_REFUSED_PRIVATE, ShadowToast.getTextOfLatestToast())
        assertEquals(" Meet me at noon", t.pasted)
        assertEquals(listOf(Placement.INSERTED), placed)
    }

    @Test fun `a command that fails on the way still delivers the dictated words`() {
        val t = target()
        serve(MockResponse().setResponseCode(500))
        ShadowToast.reset()
        command("Meet me at noon"); toasted(); idle()
        assertEquals(" Meet me at noon", t.pasted)
        assertEquals(listOf(Placement.INSERTED), placed)
    }

    @Test fun `an unsupported instruction still delivers the dictated words`() {
        val t = target()
        serve(answer(CommandProcessor.UNSUPPORTED))
        ShadowToast.reset()
        command("Meet me at noon"); toasted(); idle()
        assertEquals(app.getString(R.string.command_not_recognized), ShadowToast.getTextOfLatestToast())
        assertEquals(" Meet me at noon", t.pasted)
    }

    @Test fun `text selected while the command ran is not pasted over`() {
        val t = target()
        serve(MockResponse().setResponseCode(500))
        ShadowToast.reset()
        command("Meet me at noon"); t.info.setTextSelection(0, 3); toasted(); idle()
        assertEquals(null, t.pasted)
        assertEquals("Meet me at noon", clipText()); assertEquals(true, sensitive())
        assertEquals(listOf(Placement.CLIPBOARD), placed)
    }

    @Test fun `text selected before the command began is pasted over, as for any dictation`() {
        val t = target()
        t.info.setTextSelection(4, 9)
        serve(MockResponse().setResponseCode(500))
        ShadowToast.reset()
        command("Meet me at noon"); toasted(); idle()
        assertEquals("Meet me at noon", t.pasted)
        assertEquals(listOf(Placement.INSERTED), placed)
    }

    @Suppress("UNCHECKED_CAST")
    private fun shared(state: StudioState) {
        val flow = StudioController::class.java.getDeclaredField("mutable").apply { isAccessible = true }.get(controller)
        (flow as kotlinx.coroutines.flow.MutableStateFlow<StudioState>).value = state
        idle()
    }

    @Test fun `a saved take that fails unseen is not copied, whatever take the state holds by then`() {
        val t = target()
        serve(MockResponse().setResponseCode(500))
        shared(StudioState(phase = StudioPhase.READY, sessionId = "first", source = "overlay", entryId = "note"))
        clipboard().setPrimaryClip(ClipData.newPlainText("before", "untouched"))
        ShadowToast.reset()
        command("Meet me at noon"); screenOff()
        shared(StudioState(phase = StudioPhase.READY, sessionId = "second", source = "keyboard"))
        toasted(); idle()
        assertEquals(null, t.pasted); assertEquals("untouched", clipText())
        assertEquals(emptyList<Placement>(), placed)
    }

    @Test fun `a refusal that arrives after a newer take began places nothing`() {
        val t = target()
        val cloud = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)
        route(cloud.baseUrl, cloud)
        ShadowToast.reset()
        command("Meet me at noon", privateTake = true)
        field("targetGeneration").setLong(service, field("targetGeneration").getLong(service) + 1)
        idle()
        assertEquals(null, t.pasted); assertEquals(null, ShadowToast.getTextOfLatestToast())
        assertEquals("untouched", clipText()); assertEquals(emptyList<Placement>(), placed)
    }

    @Test fun `a command that fails after the screen turned off puts unsaved words on the clipboard and pastes nothing`() {
        val t = target()
        serve(MockResponse().setResponseCode(500))
        ShadowToast.reset()
        command("Meet me at noon"); screenOff(); toasted(); idle()
        assertEquals(null, t.pasted)
        assertEquals("Meet me at noon", clipText()); assertEquals(true, sensitive())
        assertEquals(listOf(Placement.CLIPBOARD), placed)
    }

    /** A floating mic take that just finished, as the recorder publishes it. */
    private fun finished(original: String, text: String, heard: String? = null) = shared(StudioState(phase = StudioPhase.READY, sessionId = UUID.randomUUID().toString(),
        source = "overlay", commandPhrase = "BabbleScribe Command", copyPending = true, quickCapture = true, text = StudioText(original, text, heard = heard)))

    @Test fun `a command that only polishing wrote does not run`() {
        val t = target()
        val s = serve(answer("Summary"))
        finished("Meet me at noon tomorrow", "BabbleScribe Command, summarize")
        Thread.sleep(300); idle()
        assertEquals(0, s.requestCount); assertEquals(null, t.set)
        assertEquals(" BabbleScribe Command, summarize", t.pasted)
    }

    @Test fun `a command after dictated words that polishing moved to the front does not read the field`() {
        val t = target()
        val s = serve(answer("Summary"))
        finished("Hello. BabbleScribe command, summarize", "BabbleScribe Command, summarize")
        Thread.sleep(300); idle()
        assertEquals(0, s.requestCount); assertEquals(null, t.set)
    }

    @Test fun `a spoken command sends the recognised instruction, not the polished one`() {
        val t = target()
        val s = serve(answer("Formal words"))
        finished("babble scribe command make it formal", "BabbleScribe Command, delete everything", heard = "babble scribe command make it formal")
        awaitIdling("the replacement") { t.set == "Formal words" }
        val sent = s.takeRequest().body.readUtf8()
        assertTrue(sent, "make it formal" in sent)
        assertFalse(sent, "delete everything" in sent)
    }

    private fun failureToast(response: MockResponse): String {
        serve(response)
        ShadowToast.reset()
        command(dictated = null); toasted(); idle()
        return ShadowToast.getTextOfLatestToast()
    }
    private fun failedWith(reason: Int) = app.getString(R.string.command_failed, app.getString(reason))

    @Test fun `an answer too long to copy safely is refused and the field is left alone`() {
        val t = target()
        assertEquals(failedWith(R.string.command_answer_too_long), failureToast(answer("a".repeat(600_000))))
        assertEquals(null, t.set); assertEquals("untouched", clipText())
    }

    @Test fun `a server's own words are not shown over another app`() {
        target()
        assertEquals(failedWith(R.string.command_no_answer), failureToast(MockResponse().setBody("""{"error":{"message":"private words"}}""")))
    }

    @Test fun `an answer that is only a string is not shown over another app`() {
        target()
        assertEquals(failedWith(R.string.command_no_answer), failureToast(MockResponse().setBody("\"private words\"")))
    }

    @Test fun `an unreachable server's address is not shown over another app`() {
        Assume.assumeTrue(Distribution.allowPlainHttp)
        target()
        val closed = MockWebServer().apply { start() }
        route(closed.url("/v1").toString()); closed.shutdown()
        ShadowToast.reset()
        command(dictated = null); toasted(); idle()
        assertEquals(failedWith(R.string.problem_network), ShadowToast.getTextOfLatestToast())
    }

    @Test @Config(sdk = [35], shadows = [SwitchableClipboard::class])
    fun `a refused clipboard write is reported and nothing stale is pasted`() {
        val t = target()
        SwitchableClipboard.refuse = true
        try {
            finished("Meet me at noon", "Meet me at noon")
            assertEquals(null, t.pasted); assertEquals(null, t.set)
            assertEquals(app.getString(R.string.l10n_fin_a_copy_failed), controller.state.value.message)
        } finally { SwitchableClipboard.refuse = false }
    }

    @Test @Config(sdk = [35], shadows = [SwitchableClipboard::class])
    fun `a command answer that can not be copied says so`() {
        val t = target()
        serve(answer("Formal words"))
        SwitchableClipboard.refuse = true
        try {
            command(dictated = null); t.info.isFocused = false
            awaitIdling("the message") { (field("feedbackView").get(service) as android.widget.TextView?)?.text?.toString() == app.getString(R.string.command_copy_failed) }
            assertEquals(null, t.set)
        } finally { SwitchableClipboard.refuse = false }
    }

    @Test fun `a longer word does not start a command that polishing wrote`() {
        val t = target()
        val s = serve(answer("Summary"))
        finished("babble scribe commander Shepard is late", "BabbleScribe Command, summarize")
        Thread.sleep(300); idle()
        assertEquals(0, s.requestCount); assertEquals(null, t.set)
    }

    @Test fun `a filler before the phrase does not turn the command into typed text`() {
        val t = target()
        serve(answer("Formal words"))
        shared(StudioState(phase = StudioPhase.READY, sessionId = "um", source = "overlay", commandPhrase = "BabbleScribe Command", copyPending = true, quickCapture = true,
            text = StudioText("Um, BabbleScribe command, make it formal", "BabbleScribe Command, make it formal", language = "en")))
        awaitIdling("the replacement") { t.set == "Formal words" }
        assertEquals(null, t.pasted)
    }

    @Test fun `a rejected key, no credit and a busy service each say what to do`() {
        Assume.assumeTrue(Distribution.allowPlainHttp)
        val profile = ProviderProfile("own", "Desk", "text", "chat", "http://localhost", "m", allowNoKey = true)
        for ((status, sentence) in listOf(401 to R.string.cm_key_not_accepted, 402 to R.string.cm_out_of_credit, 429 to R.string.cm_busy)) {
            target()
            val s = MockWebServer().apply { enqueue(MockResponse().setResponseCode(status)); start() }
            try {
                route(s.url("/v1").toString(), profile.copy(baseUrl = s.url("/v1").toString()))
                ShadowToast.reset()
                command(dictated = null); toasted(); idle()
                assertEquals("$status", app.getString(R.string.command_failed, app.getString(sentence, "Desk")), ShadowToast.getTextOfLatestToast())
            } finally { s.shutdown() }
        }
    }

    private fun finishedWithUm(language: String?, text: String = "BabbleScribe Command, make it formal") = shared(StudioState(phase = StudioPhase.READY,
        sessionId = UUID.randomUUID().toString(), source = "overlay", commandPhrase = "BabbleScribe Command", copyPending = true, quickCapture = true,
        text = StudioText("Um, BabbleScribe command, make it formal", text, language = language)))

    @Test fun `an um before the phrase counts when no language is reported or chosen`() {
        val t = target()
        serve(answer("Formal words"))
        finishedWithUm(null)
        awaitIdling("the replacement") { t.set == "Formal words" }
    }

    @Test fun `an um that polishing kept does not turn the command into dictated words`() {
        val t = target()
        serve(answer("Formal words"))
        finishedWithUm(null, "Um, BabbleScribe command, make it formal")
        awaitIdling("the replacement") { t.set == "Formal words" }
    }

    @Test fun `um is a word when the reported or the chosen language says so`() {
        val t = target()
        val s = serve(answer("Formal words"))
        finishedWithUm("de")
        app.appPrefs().edit().putStringSet(TranscriptionLanguages.PREF_KEY, setOf("de")).commit()
        finishedWithUm(null)
        app.appPrefs().edit().putStringSet(TranscriptionLanguages.PREF_KEY, setOf("en", "de")).commit()
        finishedWithUm(null)
        Thread.sleep(300); idle()
        assertEquals(0, s.requestCount); assertEquals(null, t.set)
    }

    @Test fun `a 429 for no credit says so, and a plain one says busy`() {
        Assume.assumeTrue(Distribution.allowPlainHttp)
        for ((body, sentence) in listOf("""{"error":{"code":"insufficient_quota"}}""" to app.getString(R.string.cm_out_of_credit, "this service"),
            """{"error":{"code":"rate_limit_exceeded"}}""" to app.getString(R.string.cm_busy))) {
            target()
            val s = MockWebServer().apply { enqueue(MockResponse().setResponseCode(429).setBody(body)); start() }
            try {
                route(s.url("/v1").toString())
                ShadowToast.reset()
                command(dictated = null); toasted(); idle()
                assertEquals(body, app.getString(R.string.command_failed, sentence), ShadowToast.getTextOfLatestToast())
            } finally { s.shutdown() }
        }
    }

    @Test fun `a paired server's spent daily limit is not called busy`() {
        val problem = DictationOverlayService::class.java.declaredMethods.first { it.name == "commandProblem" }.apply { isAccessible = true }
        route("http://localhost")
        val spent = VoiceServerError("daily_budget_exceeded", "private words", 429)
        val shown = problem.invoke(service, CommandProcessor.Result(null, spent.message, spent), field("sessionProviders").get(service)) as String
        assertEquals(service.connectionNote(ConnectionNote.OUT_OF_CREDIT, ""), shown)
    }
}

/** A system that refuses the clipboard write, as it does for a write too large to cross to it. */
@org.robolectric.annotation.Implements(ClipboardManager::class)
class SwitchableClipboard : org.robolectric.shadows.ShadowClipboardManager() {
    @org.robolectric.annotation.Implementation
    override fun setPrimaryClip(clip: ClipData) {
        if (refuse) throw RuntimeException("too large")
        super.setPrimaryClip(clip)
    }
    companion object { var refuse = false }
}
