package dev.sudharsana.babbleflow

import org.junit.rules.ExternalResource
import org.robolectric.RuntimeEnvironment

/**
 * Starts every test of a class that waits with [awaitNotePageSettled] from a note page that remembers nothing about the last title route read.
 *
 * Why it is needed. The note page decides before its own read lands whether to hold the title row's room, from the last read it kept
 * ([TitleButtonRoute.lastPageReadWasReady]). That memory is a static that outlives a test class (Robolectric reuses its sandbox and one worker runs many
 * classes), so what an earlier class left decides what a later one starts from. With nothing kept the page holds the room from the first frame, so the read
 * landing moves nothing whatever the route is; with a kept "no" and a route that is ready now, the button row is inserted when the read lands and Save moves
 * after a test has worked out where to tap (the dropped Save tap that [notePageSettled] explains). A rule, not a habit: [notePageSettled] fails with a message
 * naming this rule when a class waits for the page without having it, so a new suite cannot forget it.
 */
class FreshNotePageReadMemory : ExternalResource() {
    override fun before() { reset(); active = true }
    override fun after() { active = false; reset() }
    private fun reset() = TitleButtonRoute.resetPageReadMemory(RuntimeEnvironment.getApplication())

    companion object {
        /** True while a test that has the rule is running. Read by [notePageSettled]. */
        @Volatile internal var active = false
    }
}
