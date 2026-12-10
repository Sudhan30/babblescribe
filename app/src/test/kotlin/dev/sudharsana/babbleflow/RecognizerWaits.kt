package dev.sudharsana.babbleflow

/**
 * The one wait for "the earlier phone speech recognizers are gone", used by every test that starts a second run (Retry, a recovered recording, Transcribe
 * again) or a second take after a run that held a recognizer, and by every tearDown that must leave none counted.
 *
 * A recognizer closes on a background thread after the phase that ended its run was published, and [TakeRecognizer.alive] goes back down only when that
 * native close has returned. A test that acts on the phase alone races that thread: the next run's load is refused while the count is above zero, and
 * the test then sees one load fewer. This waits for what can be observed: every flag in [closed] (a fake's own "closed") is true and the count is 0.
 * The bound is the 60 seconds the tests already use; it only decides when to give up, a wait that is already satisfied returns at once.
 */
internal fun awaitRecognizersGone(vararg closed: () -> Boolean) {
    awaitTrue("the earlier recognizers to be closed and the count to return to 0", timeoutMillis = 60_000, seen = { "closed=${closed.map { it() }} alive=${TakeRecognizer.alive.get()}" }) {
        closed.all { it() } && TakeRecognizer.alive.get() == 0
    }
}
