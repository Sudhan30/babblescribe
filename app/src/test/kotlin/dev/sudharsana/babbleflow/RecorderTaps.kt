package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo

/**
 * Taps "Start recording" on the Recorder screen and waits until "Stop and transcribe" is there, so the test goes on only once the take has begun.
 *
 * The race this closes: the route badge above the orb is read on an IO thread (a `produceState` that calls [SpeechPreview.read]) and the orb sits
 * lower once it arrives, by the height of the badge. A tap aims at the middle of the orb where it is when the test looks, and the touch reaches the
 * screen a moment later. When the badge lands in between (the main looper is idled while the touch is delivered), the tap hits the empty space the
 * orb has just left. Nothing happens: the take never starts and no later wait would see it start, so a look for Stop fails with no node. On a
 * loaded runner that gap is wide enough to hit. So the tap waits for the badge first, and the screen then stands still. The badge only exists when
 * a speech step can run, so the wait asks the same question the screen asks ([SpeechPreview.read] for the language the toggle shows, and for a private session when the switch is on).
 */
internal fun ComposeTestRule.startRecordingOnScreen(context: Context, studio: StudioViewModel) {
    if (recorderBadgeShows(context, studio.state.value)) awaitTag("route-badge")
    onNodeWithContentDescription("Start recording").performScrollTo().performClick()
    waitUntilIdling { onAllNodesWithContentDescription("Stop and transcribe").fetchSemanticsNodes().isNotEmpty() }
}

/** Whether the Recorder draws the route badge for [state]: the question the screen asks, with the language the toggle shows and the Private session switch. */
internal fun recorderBadgeShows(context: Context, state: StudioState): Boolean =
    SpeechPreview.read(context, LanguageToggleRules.shown(state), state.privateSession) != null
