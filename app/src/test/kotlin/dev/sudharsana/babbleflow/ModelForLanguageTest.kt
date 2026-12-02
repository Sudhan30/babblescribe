package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The model pick rule of design language-toggle section 2 (decision D10). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelForLanguageTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val state get() = BilingualTestState(c)
    private val parakeet110 get() = ModelFixtures.model(ModelFixtures.PARAKEET_110M)
    private val parakeet06 get() = ModelFixtures.model(ModelFixtures.PARAKEET_06B)
    private val indic get() = ModelFixtures.model(ModelFixtures.INDIC_TA)
    private val whisperBase get() = ModelFixtures.model(ModelFixtures.WHISPER_BASE)
    private val whisperBaseEn get() = ModelFixtures.model(ModelFixtures.WHISPER_BASE_EN)

    @Before fun setUp() { ModelFixtures.clear(c) }
    @After fun tearDown() { ModelFixtures.clear(c) }

    @Test fun `English with Parakeet 0_6B active picks it even with Parakeet 110M installed`() {
        assertEquals(parakeet06, ModelForLanguage.pick("en", listOf(parakeet110, parakeet06), parakeet06.archive))
    }

    @Test fun `Tamil with Parakeet 0_6B active picks IndicConformer, which is the only one listing Tamil`() {
        assertEquals(indic, ModelForLanguage.pick("ta", listOf(parakeet06, indic), parakeet06.archive))
    }

    @Test fun `Tamil with multilingual Whisper Base active still picks IndicConformer`() {
        assertEquals(indic, ModelForLanguage.pick("ta", listOf(whisperBase, indic), whisperBase.archive))
    }

    @Test fun `English and Spanish with Parakeet 0_6B active use one model, so a flip never reloads`() {
        val installed = listOf(parakeet06, indic)
        assertEquals(parakeet06, ModelForLanguage.pick("en", installed, parakeet06.archive))
        assertEquals(parakeet06, ModelForLanguage.pick("es", installed, parakeet06.archive))
    }

    @Test fun `with multilingual Whisper active the most specialised model for the language wins, ties by catalog order`() {
        // Whisper Base lists English too, but is multilingual: Parakeet 110M and Whisper Base .en list one language each, and 110M comes first in the catalog.
        assertEquals(parakeet110, ModelForLanguage.pick("en", listOf(whisperBase, whisperBaseEn, parakeet110), whisperBase.archive))
    }

    @Test fun `multilingual Whisper is picked when it is the only installed model that lists the language`() {
        assertEquals(whisperBase, ModelForLanguage.pick("ja", listOf(parakeet06, whisperBase), parakeet06.archive))
    }

    private val omni = MODEL_CATALOG.single { it.archive == "sherpa-onnx-omnilingual-asr-1600-languages-300M-ctc-int8-2025-11-12" }
    private val turbo = MODEL_CATALOG.single { it.archive == "sherpa-onnx-whisper-turbo" }

    @Test fun `Whisper Turbo active with Omnilingual installed keeps Whisper for English and Japanese`() {
        // Omnilingual lists fewer languages than Whisper (98 against 99), so a plain fewest languages rule would hand it English at 21.8 against 4.8 word errors.
        val installed = listOf(turbo, omni)
        assertEquals(turbo, ModelForLanguage.pick("en", installed, turbo.archive))
        assertEquals(turbo, ModelForLanguage.pick("ja", installed, turbo.archive))
        assertEquals("order of the list does not matter", turbo, ModelForLanguage.pick("en", listOf(omni, turbo), turbo.archive))
    }

    @Test fun `Nemotron is wide too, so Whisper Turbo active keeps English and Nemotron active gives way to a narrower model`() {
        val nemotron = MODEL_CATALOG.single { it.archive == "sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-1120ms-int8-2026-06-11" }
        assertTrue(nemotron.wide)
        assertEquals(turbo, ModelForLanguage.pick("en", listOf(turbo, nemotron), turbo.archive))
        assertEquals(turbo, ModelForLanguage.pick("ja", listOf(nemotron, turbo), turbo.archive))
        assertEquals(parakeet110, ModelForLanguage.pick("en", listOf(nemotron, parakeet110), nemotron.archive))
    }

    @Test fun `an active wide model is not kept for a language a narrower installed model lists`() {
        assertTrue(omni.wide)
        assertEquals(parakeet110, ModelForLanguage.pick("en", listOf(omni, parakeet110), omni.archive))
        assertEquals("a language only the wide model lists still goes to it", omni, ModelForLanguage.pick("sw", listOf(omni, parakeet110), omni.archive))
        assertEquals(omni, ModelForLanguage.pick("ta", listOf(omni, parakeet110), omni.archive))
    }

    @Test fun `null when no installed model lists the language`() {
        assertNull(ModelForLanguage.pick("ta", listOf(parakeet110, parakeet06), parakeet06.archive))
        assertNull(ModelForLanguage.pick("en", emptyList(), null))
    }

    @Test fun `an active model that is not installed is never picked`() {
        assertEquals(parakeet110, ModelForLanguage.pick("en", listOf(parakeet110), parakeet06.archive))
    }

    @Test fun `toDownload is null when an installed model that is not the active one serves the language`() {
        ModelFixtures.install(c, ModelFixtures.INDIC_TA)
        c.appPrefs().edit().putString("model_name", ModelFixtures.PARAKEET_06B).commit()
        assertNull(ModelForLanguage.toDownload(c, "ta"))
        assertEquals(indic, ModelForLanguage.pickInstalled(c, "ta"))
    }

    @Test fun `toDownload names the most specialised catalog model when nothing installed serves the language`() {
        c.appPrefs().edit().putString("model_name", ModelFixtures.PARAKEET_06B).commit()
        assertEquals(indic, ModelForLanguage.toDownload(c, "ta"))
        // English: the active model is not installed, so the catalog pick applies and the active model is chosen when it lists the language.
        assertEquals(parakeet06, ModelForLanguage.toDownload(c, "en"))
    }
}
