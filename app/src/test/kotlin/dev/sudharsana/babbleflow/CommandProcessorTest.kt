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

    @Test fun `a longer word that starts like the phrase is not the phrase`() {
        assertNull(detect("babble scribe commander Shepard is late", "BabbleScribe Command, summarize"))
        assertNull(detect("babble scribe commands are late", "BabbleScribe Command, summarize"))
        // A combining mark carries the word on too.
        assertNull(detect("babble scribe command\u0301 summarize", "BabbleScribe Command, summarize"))
        assertNull(detect("hello babble scribe commander summarize", "Hello. BabbleScribe command, summarize"))
        assertNull(detect("hello babble scribe command\u0301 summarize", "Hello. BabbleScribe command, summarize"))
    }

    @Test fun `scripts written without spaces need no space after the phrase`() {
        val japanese = "\u8981\u7d04\u3057\u3066"
        assertEquals(leading(japanese), detect("BabbleScribe command$japanese", "BabbleScribe Command, $japanese"))
        val phrase = "\u30b3\u30de\u30f3\u30c9"
        assertEquals(leading(japanese), CommandProcessor.detect("$phrase$japanese", "$phrase$japanese", phrase))
    }

    @Test fun `filler sounds before the phrase still make it a leading command`() {
        val said = "Um, BabbleScribe command, summarize"
        assertEquals(leading("summarize"), CommandProcessor.detect(said, "BabbleScribe Command, summarize.", trigger, "en"))
        // Polishing left the filler where it was: still not dictated words.
        assertEquals(leading("summarize"), CommandProcessor.detect(said, said, trigger, "en"))
        assertEquals(leading("summarize"), CommandProcessor.detect("Uh, hmm, BabbleScribe command, summarize", "BabbleScribe Command, summarize", trigger, null))
    }

    @Test fun `real words before the phrase are never dropped to make it leading`() {
        assertNull(CommandProcessor.detect("Hello. BabbleScribe command, summarize", "BabbleScribe Command, summarize", trigger, "en"))
        // "um" is a word outside English.
        assertNull(CommandProcessor.detect("Um BabbleScribe command, summarize", "BabbleScribe Command, summarize", trigger, "de"))
        // Words the recogniser heard after the filler stay dictated words.
        assertNull(CommandProcessor.detect("Um, hello BabbleScribe command, summarize", "BabbleScribe Command, summarize", trigger, "en"))
    }

    @Test fun `an apostrophe hyphen underscore or joiner carries the word on`() {
        for (said in listOf("command's been great", "command\u2019s been great", "command-line tools", "command\u2010line", "command_line",
            "command\u200Cline", "command\u200Dline")) {
            assertNull(said, detect("babble scribe $said", "BabbleScribe Command, summarize"))
            assertNull(said, detect("hello babble scribe $said", "Hello. BabbleScribe command, summarize"))
        }
    }

    @Test fun `punctuation after the phrase still ends the word`() {
        for (said in listOf("command - summarize", "command, summarize", "command: summarize", "command. summarize", "command\u2014summarize"))
            assertNotNull(said, detect("BabbleScribe $said", "BabbleScribe Command, summarize"))
        assertNotNull(detect("BabbleScribe command 'summarize'", "BabbleScribe Command, summarize"))
    }

    @Test fun `katakana runs on after a phrase that ends in katakana`() {
        val phrase = "\u30b3\u30de\u30f3\u30c9"
        val line = "\u30e9\u30a4\u30f3"
        for (said in listOf("$phrase$line", "$phrase\u30fc")) assertNull(said, CommandProcessor.detect(said, "$phrase$line", phrase))
        // Hiragana and kanji after it are the instruction.
        val japanese = "\u8981\u7d04\u3057\u3066"
        assertEquals(leading(japanese), CommandProcessor.detect("$phrase$japanese", "$phrase$japanese", phrase))
    }
}

