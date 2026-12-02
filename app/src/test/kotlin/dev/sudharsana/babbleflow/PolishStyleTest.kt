package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

class PolishStyleTest {
    @Test fun idsAreFrozen() {
        assertEquals(listOf("fillers","light","polished","custom"),PolishStyles.IDS)
        assertEquals("light",PolishStyles.DEFAULT.id)
    }
    @Test fun absentOrUnknownReadsAsLight() {
        assertEquals(PolishStyles.DEFAULT,PolishStyles.resolve(null,null))
        assertEquals(PolishStyles.DEFAULT,PolishStyles.resolve("",null))
        assertEquals(PolishStyles.DEFAULT,PolishStyles.resolve("verbatim","kept"))
        assertEquals(PolishStyles.DEFAULT,PolishStyles.resolve("LIGHT",null))
    }
    @Test fun presetsIgnoreTheStoredPrompt() {
        assertEquals(PolishStyle("polished"),PolishStyles.resolve("polished","Make it short."))
        assertEquals(PolishStyle("fillers"),PolishStyles.resolve("fillers",null))
    }
    @Test fun customNeedsAValidPromptOtherwiseRunsAsLight() {
        assertEquals(PolishStyle("custom","Make it short."),PolishStyles.resolve("custom"," Make it short.\r\n"))
        assertEquals(PolishStyles.DEFAULT,PolishStyles.resolve("custom",null))
        assertEquals(PolishStyles.DEFAULT,PolishStyles.resolve("custom","  "))
        assertEquals(PolishStyles.DEFAULT,PolishStyles.resolve("custom","a‮b"))
        assertEquals(PolishStyles.DEFAULT,PolishStyles.resolve("custom","a".repeat(4001)))
    }
    @Test fun toStringPrintsTheIdNeverThePrompt() {
        val style=PolishStyle("custom","secret instructions")
        assertEquals("custom",style.toString())
        assertFalse("secret" in "$style" || "secret" in listOf(style).toString())
    }
}
