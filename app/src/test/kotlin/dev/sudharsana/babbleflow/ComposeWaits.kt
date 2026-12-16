package dev.sudharsana.babbleflow

import android.os.Looper
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.onRoot
import org.robolectric.Shadows.shadowOf

/**
 * The wall-clock budget for a wait on real work (disk, SQLite, Keystore) done on another thread. A passing wait returns at once, so a long budget costs
 * nothing; it only has to outlast a starved machine. The single CI runner runs Gradle workers, other jobs and this suite together, and 5 to 10
 * seconds was not enough there. A real hang still fails, after this long.
 */
const val WAIT_MILLIS = 20_000L

/**
 * Waits for [condition] while letting work that finished on another thread reach the screen.
 *
 * Robolectric's main looper is paused: a task posted to it from an IO thread (a coroutine resuming on `Dispatchers.Main`, a `produceState` result, a
 * `LaunchedEffect` that loaded something) runs only when the test thread idles the looper. Compose's own `waitUntil` sleeps between polls without
 * idling it, so a result that arrives after the first idle is never delivered and the wait runs out. This idles the looper on every poll. It is
 * the same wait as `waitUntil`, with the same wall-clock timeout, so a real hang still fails.
 */
fun ComposeTestRule.waitUntilIdling(timeoutMillis: Long = WAIT_MILLIS, condition: () -> Boolean) {
    try {
        // The one plain waitUntil in the tree on purpose: this is waitUntilIdling itself, idling the looper inside the condition.
        waitUntil(timeoutMillis) { shadowOf(Looper.getMainLooper()).idle(); condition() }
    } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
        // A timeout here is rare and only seen in a full suite run, so say what the other threads were doing.
        throw androidx.compose.ui.test.ComposeTimeoutException("${timeout.message}\n${runtimeState(this)}\n${workerThreads()}")
    }
}

/**
 * What a stuck wait is looking at: the main dispatcher (a leaked `Dispatchers.setMain` shows as a TestMainDispatcher), the paused looper, the heap and the
 * semantics tree. A wait that times out with every worker parked is a result that never reached the screen, and this says where it stopped.
 */
private fun runtimeState(rule: ComposeTestRule): String {
    val rt = Runtime.getRuntime()
    val looper = runCatching { shadowOf(Looper.getMainLooper()).let { "looperIdle=${it.isIdle} paused=${it.isPaused}" } }.getOrElse { "looper=?" }
    val config = runCatching { android.content.res.Resources.getSystem().configuration.let { "fontScale=${it.fontScale} locales=${it.locales} dpi=${it.densityDpi} w=${it.screenWidthDp} h=${it.screenHeightDp}" } }.getOrElse { "config=?" }
    return "main=${kotlinx.coroutines.Dispatchers.Main} $looper heapMb=${(rt.totalMemory() - rt.freeMemory()) shr 20}/${rt.maxMemory() shr 20} locale=${java.util.Locale.getDefault()} $config\n${semanticsLines(rule)}"
}

/** Every tag and text on screen with its top edge, one line each, so a missing node shows what was there instead. */
private fun semanticsLines(rule: ComposeTestRule): String = runCatching {
    val lines = mutableListOf<String>()
    fun walk(node: androidx.compose.ui.semantics.SemanticsNode) {
        val cfg = node.config
        val tag = cfg.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)
        val text = cfg.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.joinToString("|") { it.text }
        val selected = cfg.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Selected)
        if (tag != null || text != null) lines += "y=${node.boundsInRoot.top.toInt()} h=${node.boundsInRoot.height.toInt()} tag=$tag sel=$selected text=${text?.take(60)}"
        node.children.forEach(::walk)
    }
    walk(rule.onRoot(useUnmergedTree = true).fetchSemanticsNode())
    "nodes=${lines.size}\n" + lines.take(120).joinToString("\n")
}.getOrElse { "tree unavailable: ${it.message}" }

/** The coroutine worker threads and what each is doing, for a timeout message. */
private fun workerThreads(): String {
    val all = Thread.getAllStackTraces()
    val workers = all.filterKeys { it.name.startsWith("DefaultDispatcher") }
    val lines = workers.entries.sortedBy { it.key.name }.map { (t, frames) -> "${t.name} ${t.state}: " + frames.take(4).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}" } }
    return "threads=${all.size} dispatcherWorkers=${workers.size}\n" + lines.take(70).joinToString("\n")
}

/** Waits until a node with [tag] is on screen, for UI that is filled in by a load on another thread. */
fun ComposeTestRule.awaitTag(tag: String, timeoutMillis: Long = WAIT_MILLIS) =
    waitUntilIdling(timeoutMillis) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

/**
 * Waits for [condition] on a plain JVM thread, for work done on another thread that never touches the main looper (a poll of a file, a counter, a
 * flag). It checks, sleeps a few milliseconds, and checks again until [timeoutMillis] (the project's [WAIT_MILLIS] by default), then fails with
 * [what] and [seen], the state as it stood at the last look, so a timeout reads as "waited for X, saw Y" and not as a later, unrelated assertion.
 * A passing wait returns at once. The poll interval is only how often it looks; the deadline decides when it gives up.
 */
fun awaitTrue(what: String, timeoutMillis: Long = WAIT_MILLIS, seen: () -> Any? = { "nothing recorded" }, condition: () -> Boolean) {
    val end = System.nanoTime() + timeoutMillis * 1_000_000
    while (true) {
        if (condition()) return
        if (System.nanoTime() >= end) throw AssertionError("gave up after $timeoutMillis ms waiting for $what; last seen: ${seen()}")
        Thread.sleep(POLL_MILLIS)
    }
}

/**
 * [awaitTrue] for a reply that another thread posts to Robolectric's paused main looper (a `Handler` or `Messenger` on the main looper, a task a
 * coroutine resumes through). The looper runs only when the test thread idles it, so this idles it on every pass before it checks [condition], and
 * once more before it fails, so a reply that landed in the last poll interval still counts. Compose tests use [waitUntilIdling] instead.
 */
fun awaitIdling(what: String, timeoutMillis: Long = WAIT_MILLIS, seen: () -> Any? = { "nothing recorded" }, condition: () -> Boolean) {
    val looper = shadowOf(Looper.getMainLooper())
    val end = System.nanoTime() + timeoutMillis * 1_000_000
    while (true) {
        looper.idle()
        if (condition()) return
        if (System.nanoTime() >= end) throw AssertionError("gave up after $timeoutMillis ms waiting for $what; last seen: ${seen()}")
        Thread.sleep(POLL_MILLIS)
    }
}

private const val POLL_MILLIS = 5L

/**
 * Lets a Compose test wait for the phone model check that a polishing screen runs on `Dispatchers.IO` (`produceState` reading [LocalPhoneModel.deviceProvider]).
 *
 * Until that check lands the screen holds no phone model, and the switch takes its "nothing to run on" path: a tap made first never opens the consent
 * dialog or adds the installed model, whatever the test set up. Nothing on screen says the check is done (a first run with no steps shows no model line),
 * so this watches the thread that did it. [install] wraps the current provider to remember the first thread that is not the test thread to call it. That
 * thread runs the whole check without suspending, so once the provider has returned and the thread is parked (WAITING or TIMED_WAITING) the check has finished and its result is posted to the main
 * looper, which [awaitPhoneModelLoaded] then idles. Call [install] after the test sets its own provider and before `setContent`.
 */
class PhoneModelLoadProbe {
    @Volatile private var loader: Thread? = null
    private val running = java.util.concurrent.atomic.AtomicInteger()
    private val returned = java.util.concurrent.atomic.AtomicInteger()

    fun install() {
        val test = Thread.currentThread()
        val real = LocalPhoneModel.deviceProvider
        loader = null
        running.set(0)
        returned.set(0)
        LocalPhoneModel.deviceProvider = { context ->
            val background = Thread.currentThread() !== test
            if (background) { loader = Thread.currentThread(); running.incrementAndGet() }
            try { real(context) } finally { if (background) returned.incrementAndGet() }
        }
    }

    /** How many phone model checks have started on a background thread since [install]. Take it before the event that should start another check. */
    val reads: Int get() = running.get()

    /**
     * Like [awaitPhoneModelLoaded], but for a check that an event started after [readsBefore] was taken: it waits for a check beyond that count to have
     * started and finished, so a check that had already finished before the event cannot satisfy it. Use it after something that makes the page read the phone again.
     */
    fun awaitPhoneModelLoadedAfter(rule: ComposeTestRule, readsBefore: Int) {
        rule.waitUntilIdling { running.get() > readsBefore }
        awaitPhoneModelLoaded(rule)
    }

    fun awaitPhoneModelLoaded(rule: ComposeTestRule) {
        // The provider has returned (it may park inside, as a slowed one does), and the thread that called it has gone back to waiting.
        rule.waitUntilIdling {
            returned.get() > 0 && returned.get() == running.get() && loader?.state.let { it == Thread.State.WAITING || it == Thread.State.TIMED_WAITING }
        }
        // The result was posted just before the thread parked, after the last idle of the wait above.
        shadowOf(Looper.getMainLooper()).idle()
        rule.waitForIdle()
        // That read is the first of several: the screen starts a second one for the model a step names, and one for the line under the styles, each only
        // after the first has landed. Until they land the page shows the state from before them.
        rule.awaitBackgroundWorkDone()
    }
}

/**
 * Waits until no task is running on the coroutine worker threads (`Dispatchers.IO` and `Default`), looking again after each idle of the paused main looper,
 * because a result that lands on the screen can start the next load. Quiet means three looks in a row with every worker parked and nothing left to run on
 * the looper. A worker is busy when a task is on its stack (`CoroutineScheduler.runSafely`), whether it computes, reads a file or sleeps inside the task.
 *
 * This is for a screen whose state is filled in by loads that follow one another and shows something else until the last one lands: a tag that an earlier state
 * has too (a fallback button under the same tag), or an assertion that something is absent. For a tap that needs one specific button, wait for that button
 * with its real text as well.
 */
fun ComposeTestRule.awaitBackgroundWorkDone() {
    var quiet = 0
    waitUntilIdling {
        waitForIdle()
        val looperBusy = !shadowOf(Looper.getMainLooper()).isIdle
        quiet = if (!looperBusy && !coroutineWorkersBusy()) quiet + 1 else 0
        quiet >= QUIET_LOOKS
    }
}

private const val QUIET_LOOKS = 3

private fun coroutineWorkersBusy(): Boolean = Thread.getAllStackTraces().any { (thread, frames) ->
    thread.name.startsWith("DefaultDispatcher-worker") && frames.any { it.className.startsWith("kotlinx.coroutines.scheduling.CoroutineScheduler") && it.methodName == "runSafely" }
}
