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

/** The floating mic follows the in app Appearance choice, and a switch that arrives while it is busy lands once it is idle. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayRestyleServiceTest {
    @get:org.junit.Rule val nightModeReset = NightModeReset()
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

    private fun field(name: String) = DictationOverlayService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun styleDark() = (field("styleCache").get(service) as OverlayStyle?)?.dark
    private fun setState(name: String) {
        val enum = Class.forName("dev.sudharsana.babbleflow.DictationOverlayService\$State").enumConstants.first { (it as Enum<*>).name == name }
        field("state").set(service, enum)
    }
    private fun idle() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    private fun poll() = (field("focusPoller").get(service) as Runnable).run()

    @Test fun `an idle overlay is rebuilt dark when the in app choice becomes Dark on a light phone`() {
        assertEquals(false, styleDark())
        app.appPrefs().edit().putString("appearance", "Dark").commit(); idle()
        assertEquals(true, styleDark())
    }

    @Test fun `a switch that arrives while the take is busy waits and lands when idle`() {
        setState("RECORDING")
        app.appPrefs().edit().putString("appearance", "Dark").commit(); idle()
        assertEquals("not rebuilt during a take", false, styleDark())
        setState("IDLE")
        poll(); idle()
        assertEquals("the next poll after idle rebuilds it", true, styleDark())
    }
}
