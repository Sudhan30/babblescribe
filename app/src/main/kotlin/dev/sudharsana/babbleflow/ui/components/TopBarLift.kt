package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsPropertyKey

/**
 * Whether the top bar is "lifted": the page under it has scrolled, so the bar draws a hairline. Writers (a scrolling page) each report under
 * their own key, so a page that is leaving cannot clear the page that is arriving, and the bar is lifted while any live writer says so.
 * The app shell [reset]s it on every route change. It is plain state: no animation reads it.
 */
@Stable internal class TopBarLiftState {
    private val writers = mutableStateMapOf<Any, Boolean>()

    val lifted: Boolean get() = writers.values.any { it }

    fun set(owner: Any, lifted: Boolean) { writers[owner] = lifted }
    fun release(owner: Any) { writers.remove(owner) }
    fun reset() { writers.clear() }
}

/** The lift state of the nearest provider, or null where none is provided (a dialog window, a preview). A null state never lifts. */
internal val LocalTopBarLift = staticCompositionLocalOf<TopBarLiftState?> { null }

/** Marks the top bar in the semantics tree with whether it is lifted, so tests can read it. Carries no meaning for screen readers. */
internal val TopBarLiftedKey = SemanticsPropertyKey<Boolean>("TopBarLifted")

@Composable private fun ReportLift(lifted: Boolean) {
    val lift = LocalTopBarLift.current ?: return
    val owner = remember { Any() }
    // Writes only when the value changes, so a route reset is not undone by a page that did not scroll.
    LaunchedEffect(lift, owner, lifted) { lift.set(owner, lifted) }
    DisposableEffect(lift, owner) { onDispose { lift.release(owner) } }
}

/** Reports whether [scroll] has moved off the top to the top bar. Returns the receiver unchanged: it only adds the reporting effect. */
@Composable internal fun Modifier.topBarLift(scroll: ScrollState): Modifier {
    val lifted by remember(scroll) { derivedStateOf { scroll.value > 0 } }
    ReportLift(lifted)
    return this
}

/** The same for a lazy list: lifted once the first item is scrolled past or partly off. */
@Composable internal fun Modifier.topBarLift(list: LazyListState): Modifier {
    val lifted by remember(list) { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 0 } }
    ReportLift(lifted)
    return this
}
