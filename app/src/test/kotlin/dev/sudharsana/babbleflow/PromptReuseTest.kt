package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** The instruction reuse rules of onphone-speed S3b, on fake conversations (the runtime itself is native and runs only on a phone). */
class PromptReuseTest {
    private class Chat(val system: String, val prefill: Boolean, val parent: Chat? = null) : AutoCloseable {
        val sent = mutableListOf<String>()
        var cancelled = false
        var closed = false
        fun send(text: String) { check(!closed); sent += text }
        override fun close() { closed = true }
    }

    private class Fixture(var cloneFails: Boolean = false, var createFailsForTemplate: Boolean = false) {
        val made = mutableListOf<Chat>()
        val reuse = PromptReuse<Chat>(
            create = { system, prefill -> if (prefill && createFailsForTemplate) error("no template"); Chat(system, prefill).also { made += it } },
            copy = { if (cloneFails) error("no clone"); Chat(it.system, it.prefill, parent = it).also { c -> made += c } },
        )
    }

    @Test fun `the template reads the instructions at creation, takes no user text and is never handed out`() {
        val f = Fixture()
        val lease = f.reuse.acquire("rules", true)
        val template = f.made.first()
        assertTrue(template.prefill)                       // the instructions are read when it is made, before any take exists
        assertTrue(template.sent.isEmpty())
        assertNotSame(template, lease.conversation)        // a request sends to the copy
        assertSame(template, lease.conversation.parent)
        assertTrue(lease.reused)
        lease.conversation.send("take one"); lease.conversation.close()
        assertTrue(template.sent.isEmpty()); assertFalse(template.closed)
        // Later requests copy the same template: one instruction read in total.
        val second = f.reuse.acquire("rules", true)
        assertSame(template, second.conversation.parent)
        assertEquals(1, f.made.count { it.parent == null })
        assertTrue(template.sent.isEmpty())
    }

    @Test fun `each instruction text has its own template and a style change never reuses another one`() {
        val f = Fixture()
        val light = f.reuse.acquire("light", true).conversation; val polished = f.reuse.acquire("polished", true).conversation
        assertNotSame(light.parent, polished.parent)
        assertEquals("light", light.system); assertEquals("polished", polished.system)
        assertEquals(2, f.reuse.size)
    }

    @Test fun `with reuse off the request gets a plain conversation that does not prefill and no template is made`() {
        val f = Fixture()
        val lease = f.reuse.acquire("rules", false)
        assertFalse(lease.reused); assertNull(lease.conversation.parent); assertFalse(lease.conversation.prefill)
        assertEquals(0, f.reuse.size); assertEquals(1, f.made.size)
    }

    @Test fun `a clone that throws falls back to a plain conversation, says reused false and stays off for this engine`() {
        val f = Fixture(cloneFails = true)
        val lease = f.reuse.acquire("rules", true)
        assertFalse(lease.reused); assertNull(lease.conversation.parent); assertFalse(lease.conversation.prefill)
        assertTrue(f.reuse.isBroken); assertEquals(0, f.reuse.size)
        assertTrue(f.made.first { it.prefill }.closed)     // the failed template is closed, not leaked
        // No second attempt against a runtime that cannot copy, even if it would work now.
        f.cloneFails = false
        val again = f.reuse.acquire("rules", true)
        assertFalse(again.reused); assertEquals(1, f.made.count { it.prefill })
    }

    @Test fun `a template that cannot be made also falls back`() {
        val f = Fixture(createFailsForTemplate = true)
        val lease = f.reuse.acquire("rules", true)
        assertFalse(lease.reused); assertTrue(f.reuse.isBroken)
    }

    @Test fun `the template is rebuilt at the next engine load and closed with the engine`() {
        val f = Fixture()
        val first = f.reuse.acquire("rules", true).conversation.parent!!
        f.reuse.close()
        assertTrue(first.closed); assertEquals(0, f.reuse.size)
        // A closed engine makes no new template (a request that raced the close runs plain).
        assertFalse(f.reuse.acquire("rules", true).reused)
        // The next load is a new set, so its template is a new conversation.
        val g = Fixture()
        val next = g.reuse.acquire("rules", true).conversation.parent!!
        assertNotSame(first, next); assertTrue(next.prefill)
    }

    @Test fun `a cancel and a close of a request touch only its copy`() {
        val f = Fixture()
        val lease = f.reuse.acquire("rules", true)
        val template = lease.conversation.parent!!
        lease.conversation.cancelled = true; lease.conversation.close()
        assertFalse(template.cancelled); assertFalse(template.closed)
        // The next request is unaffected.
        val next = f.reuse.acquire("rules", true)
        assertTrue(next.reused); assertFalse(next.conversation.closed); assertSame(template, next.conversation.parent)
    }

    @Test fun `templates are capped and the oldest is closed`() {
        val f = Fixture()
        for (i in 1..PromptReuse.MAX_TEMPLATES + 1) f.reuse.acquire("rules $i", true)
        assertEquals(PromptReuse.MAX_TEMPLATES, f.reuse.size)
        assertTrue(f.made.first { it.prefill && it.system == "rules 1" }.closed)
    }

    @Test fun `a copy that fails before its first token is retried once on a plain conversation and reuse stays off`() {
        val f = Fixture()
        val used = mutableListOf<Chat>()
        val result = f.reuse.run("rules", true) { lease ->
            used += lease.conversation
            if (lease.reused) throw PromptReuse.BeforeFirstToken(IllegalStateException("clone cannot run"))
            "plain answer"
        }
        assertEquals("plain answer", result)
        assertEquals(2, used.size); assertNotNull(used[0].parent); assertNull(used[1].parent); assertFalse(used[1].prefill)
        assertTrue(f.reuse.isBroken); assertEquals(0, f.reuse.size)
        assertTrue(f.made.first { it.prefill }.closed)
        // The next request does not try a copy again.
        assertFalse(f.reuse.acquire("rules", true).reused)
    }

    @Test fun `a failure of the plain path before the first token is rethrown as it was and not retried`() {
        val f = Fixture(); var calls = 0
        val boom = IllegalStateException("engine failed")
        val thrown = assertThrows(IllegalStateException::class.java) { f.reuse.run("rules", false) { calls++; throw PromptReuse.BeforeFirstToken(boom) } }
        assertSame(boom, thrown); assertEquals(1, calls)
    }

    @Test fun `a cancelled request is not retried and a failure after the first token is never retried`() {
        val f = Fixture(); var calls = 0
        val boom = IllegalStateException("cancelled run")
        assertSame(boom, assertThrows(IllegalStateException::class.java) { f.reuse.run("rules", true, { true }) { calls++; throw PromptReuse.BeforeFirstToken(boom) } })
        assertEquals(1, calls); assertFalse(f.reuse.isBroken)
        val late = IllegalStateException("died mid answer")
        assertSame(late, assertThrows(IllegalStateException::class.java) { f.reuse.run("rules", true) { calls++; throw late } })
        assertEquals(2, calls); assertFalse(f.reuse.isBroken)
    }

    @Test fun `the time to get a conversation is reported apart, and a template build counts in it`() {
        val f = Fixture(); var now = 0L
        val clock = { now += 5_000_000L; now }       // every read advances 5 ms
        assertEquals(5L, f.reuse.acquire("rules", true, clock).prepareMs)
    }
}
