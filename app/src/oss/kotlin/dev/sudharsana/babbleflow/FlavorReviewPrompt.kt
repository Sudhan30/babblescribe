package dev.sudharsana.babbleflow

import android.app.Activity
import android.content.Context

/** The GitHub build never asks for a rating: nothing is counted, stored or shown. */
internal fun flavorReviewPrompt(): ReviewPrompt = NoReviewPrompt

private object NoReviewPrompt : ReviewPrompt {
    override fun dictationFinished(context: Context, producedText: Boolean, privateTake: Boolean) = Unit
    override fun dictationFailed(context: Context) = Unit
    override fun maybeAsk(activity: Activity, state: StudioState) = Unit
}
