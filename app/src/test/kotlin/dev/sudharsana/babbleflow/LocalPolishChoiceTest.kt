package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

class LocalPolishChoiceTest {
    private val gib = 1024L * 1024 * 1024
    private fun m(id: String, rank: Int, memGib: Long = 1, languages: Set<String> = emptySet()) =
        LocalPolishModel(id, id, listOf("https://x/y"), 1, "0".repeat(64), memGib * gib, "v", speedRank = rank, languages = languages)
    private fun phone(memGib: Long, abis: List<String> = listOf("arm64-v8a")) = LocalPolishDevice(abis, memGib * gib, 0)
    private fun labels(n: Int): List<LocalPolishSpeed> { val c = (1..n).map { m("m$it", it) }.shuffled(); return c.sortedBy { it.speedRank }.map { LocalPolishChoice.speedLabel(it, c) } }

    @Test fun `one model is balanced`() = assertEquals(listOf(LocalPolishSpeed.BALANCED), labels(1))
    @Test fun `two models are fastest and slowest`() = assertEquals(listOf(LocalPolishSpeed.FASTEST, LocalPolishSpeed.SLOWEST), labels(2))
    @Test fun `five models spread over all labels`() =
        assertEquals(listOf(LocalPolishSpeed.FASTEST, LocalPolishSpeed.FAST, LocalPolishSpeed.BALANCED, LocalPolishSpeed.SLOW, LocalPolishSpeed.SLOWEST), labels(5))
    @Test fun `any size has fastest first and slowest last`() { for (n in 2..9) { val l = labels(n); assertEquals(LocalPolishSpeed.FASTEST, l.first()); assertEquals(LocalPolishSpeed.SLOWEST, l.last()); assertEquals(l, l.sortedBy { it.ordinal }) } }
    @Test fun `the default catalog labels the Gemma pair`() {
        assertEquals(LocalPolishSpeed.FASTEST, LocalPolishChoice.speedLabel(LocalPolishModels.GEMMA_4_E2B))
        assertEquals(LocalPolishSpeed.SLOWEST, LocalPolishChoice.speedLabel(LocalPolishModels.GEMMA_4_E4B))
    }
    @Test fun `a model outside the catalog is refused`() { assertThrows(IllegalArgumentException::class.java) { LocalPolishChoice.speedLabel(m("x", 1), listOf(m("y", 1))) } }

    @Test fun `recommended is the fastest that fits the memory`() {
        val catalog = listOf(m("slow", 3, 8), m("fast", 1, 8), m("mid", 2, 4))
        assertEquals("fast", LocalPolishChoice.recommended(phone(8), "en", catalog)!!.id)
        assertEquals("mid", LocalPolishChoice.recommended(phone(4), "en", catalog)!!.id)
        assertNull(LocalPolishChoice.recommended(phone(2), "en", catalog))
    }
    @Test fun `recommended needs arm64`() = assertNull(LocalPolishChoice.recommended(phone(16, listOf("x86_64")), "en", listOf(m("a", 1))))
    @Test fun `recommended skips a model that did not pass the language`() {
        val catalog = listOf(m("en-only", 1, languages = setOf("en")), m("all", 2))
        assertEquals("all", LocalPolishChoice.recommended(phone(8), "ta", catalog)!!.id)
        assertEquals("en-only", LocalPolishChoice.recommended(phone(8), "en-US", catalog)!!.id)
        assertEquals("en-only", LocalPolishChoice.recommended(phone(8), "EN_gb", catalog)!!.id)
        assertEquals("en-only", LocalPolishChoice.recommended(phone(8), null, catalog)!!.id)
        assertNull(LocalPolishChoice.recommended(phone(8), "ta", listOf(m("en-only", 1, languages = setOf("en")))))
    }
    @Test fun `recommended with the real catalog`() {
        assertEquals(LocalPolishModels.GEMMA_4_E2B, LocalPolishChoice.recommended(phone(8), "ta"))
        assertNull(LocalPolishChoice.recommended(phone(4), "ta"))
    }
}
