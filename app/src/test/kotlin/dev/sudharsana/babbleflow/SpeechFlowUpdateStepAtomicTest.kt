package dev.sudharsana.babbleflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** `SpeechFlows.updateStep` is all or nothing: the new model is stored and it returns, or it throws with the flow as it was. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechFlowUpdateStepAtomicTest {
    private val c: Context = ApplicationProvider.getApplicationContext()

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        c.saveConnection(ProviderProfile("or", "OpenRouter", "both", "openai", "https://openrouter.ai/api/v1", "m", allowNoKey = false), "k-1")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("or", addedAt = 1, id = "a", model = "old", language = "auto"))))
    }

    @After fun tearDown() { FakeAndroidKeyStore.remove() }

    @Test fun `a mirror failure after the flow is stored still returns, with the new model stored`() {
        FakeAndroidKeyStore.failGetKey = { Throwable().stackTrace.any { it.methodName == "saveServerApiKey" } }
        SpeechFlows.updateStep(c, "a", "new", "auto")
        FakeAndroidKeyStore.failGetKey = null
        assertEquals("new", SpeechFlows.load(c).steps.single().model)
    }

    @Test fun `a refused commit throws and leaves the old model`() {
        val flaky = FlakyPrefsContext(c) { it == Prefs.FILE }
        assertThrows(IllegalStateException::class.java) { SpeechFlows.updateStep(flaky, "a", "new", "auto") }
        assertEquals("old", SpeechFlows.load(c).steps.single().model)
    }

    @Test fun `RefusedModelAction apply answers true exactly when the new model is stored`() {
        val action = refusedModelAction(c, "a", Task.SPEECH)!!
        FakeAndroidKeyStore.failGetKey = { Throwable().stackTrace.any { it.methodName == "saveServerApiKey" } }
        assertEquals(true, action.apply(c, "new", "auto"))
        FakeAndroidKeyStore.failGetKey = null
        assertEquals("new", SpeechFlows.load(c).steps.single().model)
    }
}
