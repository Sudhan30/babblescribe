package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

class ExportedIntentTest {
    @Test fun `known routes and legacy aliases are accepted`() {
        for (r in listOf("home", "history", "recordings", "settings", "models", "providers", "server", "backup", "setup", "studio", "insights", "playground", "provider-editor", "licences", "model-licences"))
            assertEquals(r, screenFor("home", 0, r))
    }
    @Test fun `unknown or malformed screen values are ignored`() {
        for (r in listOf("", " ", "HOME", "../etc", "providers/../server", "javascript:alert(1)", "unknown", "studio ", "x".repeat(10_000)))
            assertEquals("home", screenFor("home", 0, r))
        assertEquals("home", screenFor("home", 0, null))
    }
    @Test fun `an unknown screen keeps the entry activity's own start screen`() {
        assertEquals("providers", screenFor("providers", 0, "nonsense"))
        assertEquals("models", screenFor("providers", 0, "models"))
    }
    @Test fun `tab two opens settings only from the main entry and other tabs are ignored`() {
        assertEquals("settings", screenFor("home", 2, null))
        assertEquals("settings", screenFor("home", 2, "bogus"))
        assertEquals("home", screenFor("home", 7, null))
        assertEquals("home", screenFor("home", -1, null))
        assertEquals("providers", screenFor("providers", 2, null))
    }
}
