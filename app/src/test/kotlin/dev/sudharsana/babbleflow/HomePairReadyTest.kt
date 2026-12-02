package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Home with the language toggle on: ready only when both languages can run, and the model shown is the last used language's (design section 8). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomePairReadyTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val support by lazy { BilingualTestState(app) }
    @Before fun setUp() {
        support.setUp()
        PhoneOnly.set(app, true)
    }
    @After fun tearDown() { support.tearDown(); ModelFixtures.clear(app) }

    private fun home() = homeState(app, app.appPrefs(), WeeklyScorecard.calculate(emptyList()), StudioState(), "", emptyList(), microphone = true)

    @Test fun `ready only when both pair languages can run`() {
        ModelFixtures.install(app, ModelFixtures.PARAKEET_110M)
        app.appPrefs().edit().putString("model_name", ModelFixtures.PARAKEET_110M).commit()
        assertNull("without a pair, English alone is ready", home().step)
        LanguagePair.setPair(app, "en", "ta")
        assertNotNull("Tamil has no model, so Home is not ready", home().step)
        ModelFixtures.install(app, ModelFixtures.INDIC_TA)
        assertNull(home().step)
    }

    @Test fun `the model shown is the one for the last used language`() {
        ModelFixtures.install(app, ModelFixtures.PARAKEET_110M); ModelFixtures.install(app, ModelFixtures.INDIC_TA)
        app.appPrefs().edit().putString("model_name", ModelFixtures.PARAKEET_110M).commit()
        LanguagePair.setPair(app, "en", "ta")
        assertEquals(ModelFixtures.model(ModelFixtures.PARAKEET_110M).name.substringBefore(" ("), home().speech)
        LanguagePair.remember(app, "ta")
        assertEquals(ModelFixtures.model(ModelFixtures.INDIC_TA).name.substringBefore(" ("), home().speech)
    }

    @Test fun `with the feature off Home is today's`() {
        ModelFixtures.install(app, ModelFixtures.PARAKEET_110M)
        app.appPrefs().edit().putString("model_name", ModelFixtures.PARAKEET_110M).commit()
        LanguagePair.setPair(app, "en", "ta")
        BilingualFlags.feature = false; LanguagePair.refresh()
        assertNull(home().step)
    }

    @Test fun `Home lists Language 1 first`() {
        ModelFixtures.install(app, ModelFixtures.PARAKEET_110M); ModelFixtures.install(app, ModelFixtures.INDIC_TA)
        app.appPrefs().edit().putString("model_name", ModelFixtures.PARAKEET_110M).commit()
        LanguagePair.setPair(app, "ta", "en")
        assertEquals("${TranscriptionLanguages.displayName("ta")} + ${TranscriptionLanguages.displayName("en")}", home().language)
        LanguagePair.setPair(app, "en", "ta")
        assertEquals("${TranscriptionLanguages.displayName("en")} + ${TranscriptionLanguages.displayName("ta")}", home().language)
    }
}
