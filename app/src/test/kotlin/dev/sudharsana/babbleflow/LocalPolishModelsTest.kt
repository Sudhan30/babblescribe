package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalPolishModelsTest {
    private fun model(id: String = "m-1", rank: Int = 1, styles: Set<String> = setOf(PolishStyles.LIGHT), languages: Set<String> = emptySet()) =
        LocalPolishModel(id, "M", listOf("https://x/y"), 1, "0".repeat(64), 1L, "v", speedRank = rank, styles = styles, languages = languages)

    @Test fun `the two Gemma models keep today's behaviour`() {
        for (m in LocalPolishModels.ALL) {
            assertEquals(LocalPolishLicence.APACHE_2, m.licence)
            assertTrue(m.languages.isEmpty()); assertTrue(PolishStyles.LIGHT in m.styles)
            assertFalse(m.thinkingOff); assertFalse(m.freshEnginePerTake)
            assertEquals(LocalPolishBackend.GPU, m.preferredBackend)
        }
        assertEquals(1, LocalPolishModels.GEMMA_4_E2B.speedRank); assertEquals(2, LocalPolishModels.GEMMA_4_E4B.speedRank)
    }
    @Test fun `ranks are unique in the catalog`() = assertEquals(LocalPolishModels.ALL.size, LocalPolishModels.ALL.map { it.speedRank }.toSet().size)
    @Test fun `only E4B passed Polished and no model passed Custom`() {
        assertEquals(setOf(PolishStyles.LIGHT), LocalPolishModels.GEMMA_4_E2B.styles)
        assertEquals(setOf(PolishStyles.LIGHT, PolishStyles.POLISHED), LocalPolishModels.GEMMA_4_E4B.styles)
        assertTrue(LocalPolishModels.ALL.none { PolishStyles.CUSTOM in it.styles })
    }

    @Test fun `styles must contain light`() {
        assertThrows(IllegalArgumentException::class.java) { model(styles = setOf(PolishStyles.POLISHED)) }
        assertThrows(IllegalArgumentException::class.java) { model(styles = emptySet()) }
        model(styles = setOf(PolishStyles.LIGHT, PolishStyles.POLISHED))
    }
    @Test fun `rank starts at one`() { assertThrows(IllegalArgumentException::class.java) { model(rank = 0) } }
    @Test fun `languages are lower case base codes`() {
        model(languages = setOf("en", "ta"))
        assertThrows(IllegalArgumentException::class.java) { model(languages = setOf("EN")) }
        assertThrows(IllegalArgumentException::class.java) { model(languages = setOf("en-US")) }
        assertThrows(IllegalArgumentException::class.java) { model(languages = setOf("")) }
    }

    @Test fun `the Models card names the styles as the rest of the app does`() {
        val c = RuntimeEnvironment.getApplication()
        val m = model(styles = PolishStyles.IDS.toSet())
        val text = PolishingList.stylesText(m, c)
        assertEquals("Remove fillers only, Light polish, Polished, Custom", text)
        assertFalse(text.contains("Fillers only"))
        assertEquals(text, PolishingList.stylesText(m))
    }
}
