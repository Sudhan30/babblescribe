package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo

/**
 * Taps "Start recording" on the Recorder screen and waits until "Stop and transcribe" is there, so the test goes on only once the take has begun.
 *
 * The race this closes: the route badge above the orb is read on an IO thread (a `produceState` that calls [SpeechPreview.recorderRead]). Until the
 * read lands an invisible stand in holds the badge row. When a speech step can run, the badge takes that room. When none can, the row goes away and the
 * orb moves up. A tap aims at the middle of the orb where it is when the test looks, and the touch reaches the screen a moment later. A read that lands
 * in between (the main looper is idled while the touch is delivered) moves the orb out from under the tap, so the take never starts. So the tap waits
 * until the stand in is gone, and then the screen stands still. When a badge is due ([recorderBadgeShows], the question the screen asks) it waits for
 * the badge too.
 */
internal fun ComposeTestRule.startRecordingOnScreen(context: Context, studio: StudioViewModel) {
    if (recorderBadgeShows(context, studio.state.value)) awaitTag("route-badge")
    waitUntilIdling { onAllNodesWithTag("route-badge-room").fetchSemanticsNodes().isEmpty() }
    onNodeWithContentDescription("Start recording").performScrollTo().performClick()
    waitUntilIdling { onAllNodesWithContentDescription("Stop and transcribe").fetchSemanticsNodes().isNotEmpty() }
}

/** Whether the Recorder draws the route badge for [state]: the question the screen asks, with the language the toggle shows and the Private session switch. */
internal fun recorderBadgeShows(context: Context, state: StudioState): Boolean =
    SpeechPreview.read(context, LanguageToggleRules.shown(state), state.privateSession) != null
