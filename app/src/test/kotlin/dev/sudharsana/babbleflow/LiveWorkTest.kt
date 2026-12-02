package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class LiveWorkTest {
    @Before @After fun clean() = LiveWork.clearForTest()

    @Test fun `a registered id is live until it is unregistered`() {
        assertFalse(LiveWork.isLive("a"))
        LiveWork.register("a", LiveKind.SHARE_IMPORT)
        assertTrue(LiveWork.isLive("a")); assertEquals(setOf("a"), LiveWork.ids())
        LiveWork.unregister("a")
        assertFalse(LiveWork.isLive("a"))
    }

    @Test fun `takeLive follows only takes`() {
        LiveWork.register("p", LiveKind.MEETING_PASS); LiveWork.register("l", LiveKind.LABEL_RUN); LiveWork.register("s", LiveKind.SHARE_IMPORT)
        assertFalse(LiveWork.takeLive())
        LiveWork.register("t", LiveKind.TAKE)
        assertTrue(LiveWork.takeLive())
        LiveWork.unregister("t", LiveKind.TAKE)
        assertFalse(LiveWork.takeLive())
    }

    @Test fun `unregister with a kind leaves the other kinds of the same id`() {
        LiveWork.register("x", LiveKind.TAKE); LiveWork.register("x", LiveKind.MEETING_PASS)
        LiveWork.unregister("x", LiveKind.TAKE)
        assertTrue(LiveWork.isLive("x")); assertTrue(LiveWork.isLiveOutsideTake("x"))
        LiveWork.unregister("x")
        assertFalse(LiveWork.isLive("x"))
    }

    @Test fun `a take alone is not live outside the take rules`() {
        LiveWork.register("t", LiveKind.TAKE)
        assertTrue(LiveWork.isLive("t")); assertFalse(LiveWork.isLiveOutsideTake("t"))
    }

    @Test fun `registering twice is one entry and a blank id is ignored`() {
        LiveWork.register("a", LiveKind.SHARE_IMPORT); LiveWork.register("a", LiveKind.SHARE_IMPORT); LiveWork.register("", LiveKind.TAKE)
        assertEquals(1, LiveWork.jobs.value.size); assertFalse(LiveWork.isLive(""))
        LiveWork.unregister("a")
        assertTrue(LiveWork.jobs.value.isEmpty())
    }

    @Test fun `unregistering what is not live does nothing`() {
        LiveWork.unregister("nope"); LiveWork.unregister("nope", LiveKind.TAKE)
        assertTrue(LiveWork.jobs.value.isEmpty())
    }

    @Test fun `run ends the job when the block throws`() {
        assertThrows(IllegalStateException::class.java) { LiveWork.run("j", LiveKind.LABEL_RUN) { assertTrue(LiveWork.isLive("j")); error("boom") } }
        assertFalse(LiveWork.isLive("j"))
    }

    @Test fun `run returns the block's value and ends the job`() {
        assertEquals(7, LiveWork.run("j", LiveKind.MEETING_PASS) { 7 })
        assertFalse(LiveWork.isLive("j"))
    }

    @Test fun `the controller keeps its take in the record in step with the session id`() {
        val state = LiveTakeState(kotlinx.coroutines.flow.MutableStateFlow(StudioState()))
        state.value = StudioState(phase = StudioPhase.RECORDING, sessionId = "s1")
        assertTrue(LiveWork.isLive("s1")); assertTrue(LiveWork.takeLive())
        state.value = state.value.copy(phase = StudioPhase.PROCESSING)
        assertTrue(LiveWork.isLive("s1"))
        state.compareAndSet(state.value, StudioState(phase = StudioPhase.RECORDING, sessionId = "s2"))
        assertFalse(LiveWork.isLive("s1")); assertTrue(LiveWork.isLive("s2"))
        state.value = StudioState()
        assertFalse(LiveWork.takeLive()); assertTrue(LiveWork.jobs.value.isEmpty())
    }
}
