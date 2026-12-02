package dev.sudharsana.babbleflow

import android.view.View
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

/** The floating mic's read-only language label in the real service (design language-toggle D6). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayLanguageLabelServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private val support by lazy { BilingualTestState(app) }
    private lateinit var controller: StudioController
    private lateinit var service: DictationOverlayService
    private val mic = object : StudioAudioSource {
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) {}
        override fun stop() {}
        override fun cancel() {}
    }

    @Before fun setup() {
        support.setUp()
        app.appPrefs().edit().putBoolean("use_local", false).putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION).commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "overlay-lang-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> StudioText("x") },
            { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { true },
            languageRoute = { _, _ -> StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) })
        runtimeField.set(null, controller)
        service = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
        }
    }
    @After fun cleanup() { service.onDestroy(); controller.close(); runtimeField.set(null, null); support.tearDown() }

    private fun view(name: String) = DictationOverlayService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(service) as View
    private fun feedbackText() = (DictationOverlayService::class.java.getDeclaredField("feedbackView").apply { isAccessible = true }.get(service) as TextView).text.toString()
    private fun show(s: StudioState) = DictationOverlayService::class.java.getDeclaredMethod("showLanguageLabel", StudioState::class.java).apply { isAccessible = true }.invoke(service, s)

    @Test fun `with no pair the label is hidden, after it was shown`() {
        show(StudioState(pair = PairState("en", "ta", "en")))
        assertEquals(View.VISIBLE, view("languageChip").visibility)
        show(StudioState())
        assertEquals(View.GONE, view("languageChip").visibility); assertEquals(View.GONE, view("languageHud").visibility)
        assertEquals("", (view("languageChip") as TextView).text.toString())
    }

    @Test fun `a label that did not change is not written again`() {
        val s = StudioState(pair = PairState("en", "ta", "en"))
        show(s); val writes = service.labelWrites
        show(s.copy(level = 0.4f)); show(s)
        assertEquals(writes, service.labelWrites)
        show(s.copy(nextLanguage = "ta"))
        assertTrue(service.labelWrites > writes)
    }

    private fun overlayDescription() = (DictationOverlayService::class.java.getDeclaredField("overlayView").apply { isAccessible = true }.get(service) as View).contentDescription.toString()
    private fun call(name: String) = DictationOverlayService::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(service)

    @Test fun `the bubble's description names the language while the pair is on, and not otherwise`() {
        val base = app.getString(R.string.overlay_content_description)
        show(StudioState(pair = PairState("en", "ta", "en")))
        assertEquals("$base. ${TranscriptionLanguages.displayName("en")}", overlayDescription())
        show(StudioState(pair = PairState("en", "ta", "en"), nextLanguage = "ta"))
        assertEquals("$base. ${TranscriptionLanguages.displayName("ta")}", overlayDescription())
        show(StudioState())
        assertEquals(base, overlayDescription())
    }

    @Test fun `collapsing the overlay keeps the Phone only and language parts of the description`() {
        PhoneOnly.set(app, true)
        show(StudioState(pair = PairState("en", "ta", "en")))
        val expected = "${app.getString(R.string.overlay_content_description)}. ${app.getString(R.string.vk_phone_only)}. ${TranscriptionLanguages.displayName("en")}"
        DictationOverlayService::class.java.getDeclaredField("isExpanded").apply { isAccessible = true }.setBoolean(service, true)
        call("collapseOverlay")
        assertEquals(expected, overlayDescription())
    }

    @Test fun `a rebuilt overlay shows the label again from the current state`() {
        LanguagePair.setPair(app, "en", "ta")
        controller.setLanguage("ta")
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        call("removeOverlay"); call("showOverlay")
        assertEquals(View.VISIBLE, view("languageChip").visibility); assertEquals("TA", (view("languageChip") as TextView).text.toString())
        assertEquals(TranscriptionLanguages.displayName("ta"), (view("languageHud") as TextView).text.toString())
        assertTrue(overlayDescription().endsWith(". ${TranscriptionLanguages.displayName("ta")}"))
    }

    @Test fun `with a large font the HUD shows the code and the name is capped`() {
        service.resources.configuration.fontScale = 1.5f
        show(StudioState(pair = PairState("en", "ta", "en")))
        assertEquals("EN", (view("languageHud") as TextView).text.toString())
        service.resources.configuration.fontScale = 1.0f
        show(StudioState(pair = PairState("en", "ta", "en"), nextLanguage = "ta"))
        assertEquals(TranscriptionLanguages.displayName("ta"), (view("languageHud") as TextView).text.toString())
        assertEquals((56 * service.resources.displayMetrics.density).toInt(), (view("languageHud") as TextView).maxWidth)
    }

    @Test fun `with the pair on the chip and the HUD show the language of the controller state`() {
        val pair = PairState("en", "ta", "en")
        show(StudioState(pair = pair))
        assertEquals(View.VISIBLE, view("languageChip").visibility); assertEquals("EN", (view("languageChip") as TextView).text.toString())
        assertEquals(TranscriptionLanguages.displayName("en"), (view("languageHud") as TextView).text.toString())
        show(StudioState(phase = StudioPhase.RECORDING, pair = pair, takeLanguage = "ta", nextLanguage = "en"))
        assertEquals("TA", (view("languageChip") as TextView).text.toString())
        assertEquals(TranscriptionLanguages.displayName("ta"), (view("languageHud") as TextView).text.toString())
    }

    @Test fun `the chip text is hidden from accessibility and the HUD name is a tall control`() {
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, view("languageChip").importantForAccessibility)
        assertFalse(view("languageChip").isClickable)
        assertTrue(view("languageHud").isClickable)
        val dp = service.resources.displayMetrics.density
        assertTrue(view("languageHud").layoutParams.height >= 48 * dp)
    }

    private fun field(name: String) = DictationOverlayService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(service)
    private val root get() = field("overlayView") as View
    private fun px(dp: Float) = dp * service.resources.displayMetrics.density
    /** Lays the bubble out at the given size (Robolectric has no window) and sends a tap at ([x], [y]) dp from its top start corner. */
    private fun tap(xDp: Float, yDp: Float, sizeDp: Int = 48) {
        root.layout(0, 0, px(sizeDp.toFloat()).toInt(), px(sizeDp.toFloat()).toInt())
        val t = android.os.SystemClock.uptimeMillis()
        for ((i, action) in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP).withIndex()) {
            val e = android.view.MotionEvent.obtain(t, t + i * 20L, action, px(xDp), px(yDp), 0)
            root.dispatchTouchEvent(e); e.recycle()
        }
        idle()
    }
    private fun chipCorner() = tap(4f, 44f)
    private fun idle() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    private fun flipToggle(s: StudioState) = DictationOverlayService::class.java.getDeclaredMethod("flipToggle", StudioState::class.java).apply { isAccessible = true }.invoke(service, s) as ToggleUi?
    private fun pairOn() { LanguagePair.setPair(app, "en", "ta"); idle() }
    private fun record() { controller.start(copyOnReady = true, fromOverlay = true); idle() }

    @Test fun `a tap on the idle chip sets the next language to the other one of the pair`() {
        pairOn()
        val first = controller.state.value.pair!!.last
        val other = if (first == "en") "ta" else "en"
        chipCorner()
        assertEquals(other, controller.state.value.nextLanguage)
        assertEquals(other.uppercase(), (view("languageChip") as TextView).text.toString())
        chipCorner()
        assertEquals(first, controller.state.value.nextLanguage)
    }

    @Test fun `a tap on the HUD name while recording flips the whole take and shows the first flip notice once`() {
        pairOn(); record()
        val take = controller.state.value.takeLanguage!!
        val other = if (take == "en") "ta" else "en"
        view("languageHud").performClick(); idle()
        assertEquals(other, controller.state.value.takeLanguage)
        assertTrue(controller.state.value.flipNoticeShown)
        assertEquals(app.getString(R.string.lang_flip_notice, TranscriptionLanguages.displayName(other)), (feedbackText()))
    }

    @Test fun `the flip is refused while the phone is locked`() {
        pairOn()
        org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.KeyguardManager::class.java)).setKeyguardLocked(true)
        chipCorner()
        assertNull(controller.state.value.nextLanguage)
        org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.KeyguardManager::class.java)).setKeyguardLocked(false)
    }

    @Test fun `the toggle is disabled while processing and for a meeting, and a take another surface owns`() {
        val pair = PairState("en", "ta", "en")
        assertTrue(flipToggle(StudioState(pair = pair))!!.enabled)
        assertFalse(flipToggle(StudioState(phase = StudioPhase.PROCESSING, pair = pair, takeLanguage = "en", source = "overlay"))!!.enabled)
        assertNull(flipToggle(StudioState(phase = StudioPhase.RECORDING, pair = pair, takeLanguage = "en", source = "meeting")))
        assertFalse(flipToggle(StudioState(phase = StudioPhase.RECORDING, pair = pair, takeLanguage = "en", source = "keyboard"))!!.enabled)
        assertTrue(flipToggle(StudioState(phase = StudioPhase.RECORDING, pair = pair, takeLanguage = "en", source = "overlay"))!!.enabled)
    }

    @Test fun `without the pair there is no control and a tap does nothing`() {
        assertNull(flipToggle(StudioState()))
        chipCorner(); view("languageHud").performClick(); idle()
        assertNull(controller.state.value.nextLanguage)
    }

    @Test fun `a screen reader gets the flip as an action on the bubble, with the language named`() {
        pairOn()
        val last = controller.state.value.pair!!.last
        val other = if (last == "en") "ta" else "en"
        val label = app.getString(R.string.overlay_language_flip_action, TranscriptionLanguages.displayName(other))
        val action = root.createAccessibilityNodeInfo().actionList.firstOrNull { it.label?.toString() == label }
        assertNotNull(action)
        assertEquals(app.getString(R.string.lang_toggle_cd_speaking, TranscriptionLanguages.displayName(last)), (view("languageHud")).contentDescription.toString())
        root.performAccessibilityAction(action!!.id, null); idle()
        assertEquals(other, controller.state.value.nextLanguage)
    }

    @Test fun `the flip zone never contains the bubble centre at any size, and still covers the chip corner`() {
        val dp = service.resources.displayMetrics.density
        for (percent in BubbleSize.MIN_PERCENT..BubbleSize.MAX_PERCENT step BubbleSize.STEP_PERCENT) {
            val ring = (BubbleSize.dimensions(percent).ringDp * dp).toInt()
            assertFalse("centre at $percent", BubbleSize.inLanguageFlipZone(ring / 2f, ring / 2f, ring, ring, dp))
            for (r in 0..(4 * dp).toInt()) for (c in 0..(4 * dp).toInt())
                assertFalse("near centre at $percent", BubbleSize.inLanguageFlipZone(ring / 2f - c, ring / 2f + r, ring, ring, dp).also { if (it) println("hit ${ring / 2f - c},${ring / 2f + r}") })
            assertTrue("corner at $percent", BubbleSize.inLanguageFlipZone(2 * dp, ring - 2 * dp, ring, ring, dp))
        }
    }

    @Test fun `a tap on the bubble centre starts recording and does not flip the language`() {
        pairOn()
        tap(24f, 24f)
        assertNull(controller.state.value.nextLanguage)
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
    }

    @Test fun `a drag that starts on the chip corner moves the bubble and flips nothing`() {
        pairOn()
        root.layout(0, 0, px(48f).toInt(), px(48f).toInt())
        val t = android.os.SystemClock.uptimeMillis()
        val down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, px(4f), px(44f), 0)
        val up = android.view.MotionEvent.obtain(t, t + 50, android.view.MotionEvent.ACTION_UP, px(4f) + px(120f), px(44f), 0)
        root.dispatchTouchEvent(down); root.dispatchTouchEvent(up); idle()
        assertNull(controller.state.value.nextLanguage)
    }

    @Test fun `the controller's own state reaches the label through the service collector`() {
        LanguagePair.setPair(app, "en", "ta")
        controller.setLanguage("ta")
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("TA", (view("languageChip") as TextView).text.toString())
    }
}
