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
