package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Modifier

/**
 * ADR 0018, rule 5: the polishing failure notices a run stores are frozen English keys, and one table turns each key into the phone's language.
 * The keys are read from [PolishNotices] by reflection, so a new constant that is left out of [UserText] fails here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PolishNoticesTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val ending = "Your words are kept as they were."

    /** Every stored key: each String constant of [PolishNotices] except the shared ending. */
    private val keys: List<String> = PolishNotices::class.java.declaredFields
        .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java && it.name != "KEPT" }
        .map { it.isAccessible = true; it.get(null) as String }
        .plus(LocalPolishPlan.Skip.values().map { PolishNotices.skipped(it) })

    /** Every notice the cleaner can build: each kind and reason it counts, in every style that changes the words. */
    private fun everyNotice(): Set<String> {
        val cleaner = AndroidDictationCleaner(c)
        val kinds = listOf(
            "unconfigured", "custom_unsupported", "timeout", "busy", "unavailable", "rejected", "something_else",
            AndroidDictationCleaner.KIND_MODEL_REFUSED, AndroidDictationCleaner.KIND_SETUP, AndroidDictationCleaner.KIND_SERVICE,
        )
        val customReasons = listOf("empty", "too_long", "assistant", "script", "overflow", "prompt", "something_else")
        val phoneReasons = listOf("needs_model", "timeout", "busy", "unavailable", "custom_unsupported") + LocalPolishPlan.Skip.values().map { it.name }
        val styles = listOf(PolishStyles.CUSTOM, PolishStyles.POLISHED, PolishStyles.LIGHT, PolishStyles.FILLERS)
        val out = mutableSetOf<String>()
        for (style in styles) {
            for (kind in kinds) {
                out += cleaner.notice(mapOf(kind to 1), emptyMap(), PolishStyle(style))
                for (reason in customReasons) out += cleaner.notice(mapOf(kind to 1), mapOf(reason to 1), PolishStyle(style))
            }
            for (reason in phoneReasons) out += cleaner.notice(emptyMap(), mapOf("phone:$reason" to 1), PolishStyle(style))
        }
        return out
    }

    @Test fun `the keys keep the English words they were stored with`() {
        assertEquals("Server busy · original words kept", PolishNotices.BUSY)
        assertEquals("Polishing setup needed · original words kept", PolishNotices.SETUP_NEEDED)
        assertEquals("Not polished on this phone: it is hot · original words kept", PolishNotices.skipped(LocalPolishPlan.Skip.HOT))
        assertEquals("Polishing changed too much, so your original words were kept", PolishNotices.CHANGED_TOO_MUCH)
        assertTrue("found ${keys.size}", keys.size >= 25)
    }

    @Test fun `every notice the cleaner builds is a stored key`() {
        val built = everyNotice()
        assertTrue(built.toString(), built.size >= 21)
        listOf(PolishNotices.MODEL_REFUSED, PolishNotices.SERVICE_SETUP, PolishNotices.SERVICE_UNAVAILABLE).forEach { assertTrue("never built: $it", it in built) }
        built.forEach { assertTrue("not a key: $it", it in keys) }
    }

    @Test fun `in English every key reads as one plain message that ends the same way and never says BabbleScribe server`() {
        val notices = keys.filter { it != PolishNotices.CHOOSE_MODEL }
        notices.forEach {
            val shown = userText(c, it)
            assertTrue("$it -> $shown", shown.endsWith(ending))
            assertFalse(shown, shown.contains("BabbleScribe server"))
            assertFalse(shown, shown.contains("original words"))
        }
        // The keys collapse to twelve messages for a failed run (three of them for a connection step), plus the one for a failed sample.
        assertEquals(13, notices.map { userText(c, it) }.toSet().size)
    }

    @Test fun `the server that has no polishing set up is named My GPU server and does not send the user to Settings alone`() {
        val shown = userText(c, PolishNotices.UNCONFIGURED)
        assertTrue(shown, shown.startsWith("My GPU server")); assertNotEquals(userText(c, PolishNotices.SETUP_NEEDED), shown)
    }

    @Test fun `a cloud failure and a changed setting never blame the GPU server or send a set up user to Settings`() {
        listOf(PolishNotices.TIMEOUT, PolishNotices.BUSY).forEach { assertFalse(userText(c, it), userText(c, it).contains("GPU server")) }
        assertEquals(userText(c, PolishNotices.TIMEOUT), userText(c, PolishNotices.BUSY))
        assertTrue(userText(c, PolishNotices.UNAVAILABLE).startsWith("My GPU server"))
        assertNotEquals(userText(c, PolishNotices.SETUP_NEEDED), userText(c, PolishNotices.SETTINGS_CHANGED))
        assertFalse(userText(c, PolishNotices.SETTINGS_CHANGED).contains("not set up"))
    }

    @Test fun `the notices of a connection step say service, never My GPU server, and name no model`() {
        val refused = userText(c, PolishNotices.MODEL_REFUSED)
        val setup = userText(c, PolishNotices.SERVICE_SETUP)
        val trouble = userText(c, PolishNotices.SERVICE_UNAVAILABLE)
        assertEquals("The service did not accept the model chosen for polishing. Choose another model for that step in Settings. $ending", refused)
        assertEquals("The service did not accept the polishing request. Check its connection and model in Settings. $ending", setup)
        assertEquals("The service did not answer or had a problem. Try again in a moment. $ending", trouble)
        listOf(refused, setup, trouble).forEach { assertFalse(it, it.contains("GPU")); assertFalse(it, it.contains("BabbleScribe server")) }
        assertEquals(5, setOf(refused, setup, trouble, userText(c, PolishNotices.UNAVAILABLE), userText(c, PolishNotices.CHANGED_TOO_MUCH)).size)
        // The stored keys are frozen words of their own, and none of them says a model id.
        assertEquals("Polishing model not accepted · original words kept", PolishNotices.MODEL_REFUSED)
        assertEquals("Polishing service needs setup · original words kept", PolishNotices.SERVICE_SETUP)
        assertEquals("Polishing service unavailable · original words kept", PolishNotices.SERVICE_UNAVAILABLE)
    }

    @Test @Config(qualifiers = "fr") fun `in French a connection step's notices are in the phone's language and keep their step name`() {
        listOf(PolishNotices.MODEL_REFUSED, PolishNotices.SERVICE_SETUP, PolishNotices.SERVICE_UNAVAILABLE).forEach { key ->
            val shown = userText(c, key)
            assertNotEquals(key, shown); assertFalse(shown, shown.contains("kept")); assertFalse(shown, shown.contains("service did"))
            assertEquals(c.getString(R.string.tdy_step_notice, "Groq", shown), userText(c, PolishNotices.named("Groq", key)))
        }
    }

    @Test @Config(qualifiers = "ja") fun `in Japanese every key is in the phone's language`() {
        keys.forEach { key -> assertTrue("still English: $key", userText(c, key).any { it.code > 0x2FF }) }
    }

    @Test @Config(qualifiers = "fr") fun `in French no key is left in English`() {
        keys.forEach { key -> assertNotEquals(key, userText(c, key)); assertFalse(userText(c, key), userText(c, key).contains("kept")) }
    }

    @Test @Config(qualifiers = "ja") fun `a notice that names its step uses the phone's own colon and the two built in steps are not named twice`() {
        val shown = userText(c, PolishNotices.named("Groq", PolishNotices.BUSY))
        assertTrue(shown, shown.startsWith("Groq：") && shown.any { it.code > 0x2FF })
        // A name with a colon in it still finds its notice.
        assertTrue(userText(c, PolishNotices.named("Home: NAS", PolishNotices.TIMEOUT)).startsWith("Home: NAS："))
        // The two names the run writes for its own steps are dropped: the message already says which one it is about.
        listOf("GPU server", "This phone").forEach { name ->
            val line = userText(c, PolishNotices.named(name, PolishNotices.BUSY))
            assertEquals(line, userText(c, PolishNotices.BUSY)); assertTrue(line, line.any { it.code > 0x2FF })
        }
    }

    @Test fun `in English a named step joins its name and notice and a built in step shows the message alone`() {
        assertEquals("Groq: " + userText(c, PolishNotices.BUSY), userText(c, PolishNotices.named("Groq", PolishNotices.BUSY)))
        assertEquals(userText(c, PolishNotices.PHONE_BUSY), userText(c, PolishNotices.named("This phone", PolishNotices.PHONE_BUSY)))
    }

    @Test @Config(qualifiers = "ja") fun `the tidy line that carries a notice reads in Japanese`() {
        val line = userText(c, "${TidyRun.NOTHING_CHANGED} · ${PolishNotices.CHANGED_TOO_MUCH}")
        assertFalse(line, line.contains("Nothing changed")); assertFalse(line, line.contains("Polishing changed"))
        assertTrue(line, line.startsWith(c.getString(R.string.tdy_nothing_changed) + " · "))
    }

    @Test @Config(qualifiers = "ja") fun `the hint a custom style failure adds reads in Japanese and is not shown in English`() {
        PolishNotices::class.java.declaredFields.map { it.name }.filter { it.startsWith("CUSTOM_") }.forEach { name ->
            val key = PolishNotices::class.java.getDeclaredField(name).also { it.isAccessible = true }.get(null) as String
            val line = userText(c, StudioText("a", warning = key, editStyleHint = true).noticeLine())
            assertEquals(name, userText(c, key), line)
            assertFalse(line, line.contains("Edit your style")); assertTrue(line, line.any { it.code > 0x2FF })
        }
        // A named failure with the hint keeps its name.
        val named = userText(c, StudioText("a", warning = PolishNotices.named("Groq", PolishNotices.CUSTOM_EMPTY), editStyleHint = true).noticeLine())
        assertTrue(named, named.startsWith("Groq：") && !named.contains("Edit your style"))
    }

    @Test @Config(qualifiers = "ja") fun `the missing step message reads in Japanese`() {
        assertTrue(userText(c, PolishNotices.CHOOSE_MODEL).any { it.code > 0x2FF })
    }

    @Test fun `an unknown text is shown as it is, also with a colon in it`() {
        assertEquals("Groq: a provider said no", userText(c, "Groq: a provider said no"))
    }
}
