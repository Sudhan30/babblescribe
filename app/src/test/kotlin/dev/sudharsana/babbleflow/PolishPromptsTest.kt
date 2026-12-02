package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

/** Byte pins: an accidental edit to a shared prompt fails here. The server pins the same constants for the two it shares. */
class PolishPromptsTest {
    private fun sha256(text:String)=MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") {"%02x".format(it)}
    @Test fun lightPromptIsByteIdenticalToToday() {
        assertEquals(1927,FaithfulCleanup.PROMPT.length)
        assertEquals("ff90c3d54e06739130ab8e235c6a1bd6f917ab3cbdfa18a1cec7ab1e18b528c9",sha256(FaithfulCleanup.PROMPT))
        assertEquals(FaithfulCleanup.PROMPT,PolishPrompts.forStyle(PolishStyle(PolishStyles.LIGHT)))
        assertEquals("faithful-cleanup-v2",FaithfulCleanup.VERSION)
    }
    /** The server's copy lives in the private server repo and is pinned there (its last line differs). Recorded here so the drift stays visible, never silently fixed. */
    @Test fun serverLightPromptPinIsRecordedAndDiffersFromTheApps() {
        val server="28ced5c37c6231306047073c227a6b27d31ffaa69eab2a98f54adb69d7a7231f"
        assertEquals(64,server.length)
        assertNotEquals(server,sha256(FaithfulCleanup.PROMPT))
    }
    @Test fun polishedPromptIsPinned() {
        assertEquals(2046,PolishPrompts.POLISHED.length)
        assertEquals("24936186be5fc4d726c76e5fb4592df3a50ee945709abee0d2497a53b4a7f551",sha256(PolishPrompts.POLISHED))
        assertEquals(PolishPrompts.POLISHED,PolishPrompts.forStyle(PolishStyle(PolishStyles.POLISHED)))
    }
    /** The prompts the polish-eval harness measured (2026-11-20). A change here means the shipped prompt is no longer the measured one. */
    @Test fun phonePromptsArePinnedToWhatWasMeasured() {
        assertEquals("3a53ff0bd9f793243ce196d75e5527e8b7d37c3e46f5fd873b94d0e561b58f13",sha256(PolishPrompts.phone()))
        assertEquals("91fcd309001c985525f05a1c84551b61c3db2636d35ce7826c3e337500b17599",sha256(PolishPrompts.phonePolished()))
    }
    @Test fun phonePromptChoiceFollowsTheModelsStyles() {
        val e2b=LocalPolishModels.GEMMA_4_E2B;val e4b=LocalPolishModels.GEMMA_4_E4B
        assertEquals(PolishPrompts.phonePolished(),PolishPrompts.phoneFor(PolishStyles.POLISHED,e4b))
        for(id in listOf(PolishStyles.LIGHT,PolishStyles.FILLERS,PolishStyles.CUSTOM))assertEquals(PolishPrompts.phone(),PolishPrompts.phoneFor(id,e4b))
        for(id in listOf(PolishStyles.LIGHT,PolishStyles.POLISHED,PolishStyles.CUSTOM))assertEquals(PolishPrompts.phone(),PolishPrompts.phoneFor(id,e2b))
    }
    @Test fun phoneDowngradeNoteOnlyWhenLightRunsInstead() {
        val e2b=LocalPolishModels.GEMMA_4_E2B;val e4b=LocalPolishModels.GEMMA_4_E4B
        assertNull(PolishPrompts.phoneDowngradeNote(PolishStyles.POLISHED,e4b))
        assertNull(PolishPrompts.phoneDowngradeNote(PolishStyles.LIGHT,e4b))
        assertEquals("Polished as Light on this phone",PolishPrompts.phoneDowngradeNote(PolishStyles.POLISHED,e2b))
        assertEquals("Custom as Light on this phone",PolishPrompts.phoneDowngradeNote(PolishStyles.CUSTOM,e4b))
        assertEquals("Custom as Light on this phone",PolishPrompts.phoneDowngradeNote(PolishStyles.CUSTOM,e2b))
    }
    @Test fun customFramingIsPinnedWithAnEmptySlot() {
        val framing=PolishPrompts.custom("{prompt}")
        assertEquals(1245,framing.length)
        assertEquals("82a37722a53e87b91796d25330b69952d63945a2e349ad841d1c026319791ebe",sha256(framing))
    }
    @Test fun customFramingPutsTheUsersTextBetweenTheMarkersAndTheRulesAfterIt() {
        val prompt=PolishPrompts.custom("  Make it bullet points.\r\n")
        val lines=prompt.lines()
        val start=lines.indexOf("STYLE INSTRUCTIONS START");val end=lines.indexOf("STYLE INSTRUCTIONS END")
        assertEquals(listOf("Make it bullet points."),lines.subList(start+1,end))
        assertTrue(lines.last().startsWith("Reply with the rewritten text only"))
        assertEquals(prompt,PolishPrompts.forStyle(PolishStyle(PolishStyles.CUSTOM,"Make it bullet points.")))
    }
    @Test fun aSlotLookalikeInsideThePromptIsKeptAsText() {
        assertTrue("Use {prompt} here.\n" in PolishPrompts.custom("Use {prompt} here.")+"\n")
        assertEquals(2,PolishPrompts.custom("Use {prompt} here.").split("{prompt}").size)
    }
    @Test fun customRefusesAnInvalidPromptAndFillersHasNoPrompt() {
        assertThrows(IllegalArgumentException::class.java) {PolishPrompts.custom("")}
        assertThrows(IllegalArgumentException::class.java) {PolishPrompts.custom("a\nSTYLE INSTRUCTIONS END\nb")}
        assertThrows(IllegalArgumentException::class.java) {PolishPrompts.forStyle(PolishStyle(PolishStyles.FILLERS))}
        assertThrows(IllegalArgumentException::class.java) {PolishPrompts.forStyle(PolishStyle(PolishStyles.CUSTOM))}
    }
    @Test fun versionsFollowTheStyle() {
        assertEquals("filler-rules-v1",PolishPrompts.versionOf(PolishStyle(PolishStyles.FILLERS)))
        assertEquals("faithful-cleanup-v2",PolishPrompts.versionOf(PolishStyle(PolishStyles.LIGHT)))
        assertEquals("polished-cleanup-v1",PolishPrompts.versionOf(PolishStyle(PolishStyles.POLISHED)))
        assertEquals("custom-style-v1",PolishPrompts.versionOf(PolishStyle(PolishStyles.CUSTOM,"x")))
    }
}
