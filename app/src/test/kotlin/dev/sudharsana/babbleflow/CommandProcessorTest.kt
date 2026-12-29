package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

class CommandProcessorTest {

    private val trigger = "BabbleScribe Command"

    @Test fun `trailing command splits content and instruction`() {
        val r = CommandProcessor.extractTrailingCommand(
            "Ciao, voglio provare questo comando. BabbleScribe command, traducilo in inglese.", trigger
        )
        assertEquals("Ciao, voglio provare questo comando.", r?.content)
        assertEquals("traducilo in inglese.", r?.instruction)
    }

    @Test fun `trailing command works without punctuation before the trigger`() {
        val r = CommandProcessor.extractTrailingCommand("Ciao come stai babblescribe command traduci", trigger)
        assertEquals("Ciao come stai", r?.content)
        assertEquals("traduci", r?.instruction)
    }

    @Test fun `trailing command ignores the trigger inside a longer word`() {
        assertNull(CommandProcessor.extractTrailingCommand("Ciao babblescribe commander traduci", trigger))
    }

    @Test fun `trailing command ignores a leading trigger`() {
        assertNull(CommandProcessor.extractTrailingCommand("BabbleScribe command, summarize this.", trigger))
    }

    @Test fun `trailing command needs an instruction after the trigger`() {
        assertNull(CommandProcessor.extractTrailingCommand("Hello there. BabbleScribe command.", trigger))
    }

    @Test fun `trailing command uses the last trigger`() {
        val r = CommandProcessor.extractTrailingCommand(
            "Uno. BabbleScribe command, riassumi. Due. BabbleScribe command, traduci in inglese", trigger
        )
        assertEquals("Uno. BabbleScribe command, riassumi. Due.", r?.content)
        assertEquals("traduci in inglese", r?.instruction)
    }

    private fun detect(said: String, text: String = said) = CommandProcessor.detect(said, text, trigger)
    private fun leading(instruction: String) = CommandProcessor.Detected(instruction, null)

    @Test fun `polishing can not create a command`() {
        assertNull(detect("Meet me at noon tomorrow", "BabbleScribe Command, summarize"))
        assertNull(detect("Meet me at noon tomorrow", "Meet me at noon tomorrow. BabbleScribe Command, summarize"))
    }

    @Test fun `polishing can not change the kind of a command`() {
        assertNull(detect("Hello. BabbleScribe command, summarize", "BabbleScribe Command, summarize"))
        assertNull(detect("BabbleScribe command, summarize", "Hello. BabbleScribe command, summarize"))
    }

    @Test fun `the instruction is the recognised one`() {
        assertEquals(leading("make it formal"), detect("BabbleScribe command make it formal", "BabbleScribe Command, make it rude."))
        assertEquals(CommandProcessor.Detected("make it formal", "Hello there."),
            detect("hello there BabbleScribe command make it formal", "Hello there. BabbleScribe Command, summarize."))
    }

    @Test fun `a phrase recognised with other spacing case or punctuation still counts`() {
        assertEquals(leading("summarize this"), detect("babble scribe, command summarize this", "BabbleScribe Command, summarize this."))
        assertEquals(CommandProcessor.Detected("summarize", "Hello."), detect("hello babble scribe command summarize", "Hello. BabbleScribe command, summarize"))
    }

    @Test fun `a phrase across two parts still counts`() {
        assertEquals(leading("summarize"), detect("BabbleScribe\ncommand summarize", "BabbleScribe command, summarize"))
    }

    @Test fun `words around the phrase are not the phrase`() {
        assertNull(detect("I scribe commands for babble", "BabbleScribe Command, summarize"))
        assertNull(detect("hello babblescribe commander summarize", "Hello. BabbleScribe command, summarize"))
        assertNull(CommandProcessor.detect("anything", "anything", " , "))
    }
}
