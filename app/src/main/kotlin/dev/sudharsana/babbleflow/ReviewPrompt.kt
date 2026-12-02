package dev.sudharsana.babbleflow

import android.app.Activity
import android.content.Context

/**
 * Asks for a Google Play rating once. Only the Play build does anything. The GitHub build's implementation does nothing,
 * stores nothing and has no review library on its classpath.
 */
internal interface ReviewPrompt {
    /** A take ended with its result. [producedText] is false for a take with no words; [privateTake] covers a private session and a private field. */
    fun dictationFinished(context: Context, producedText: Boolean, privateTake: Boolean)

    /** A take ended in an error. */
    fun dictationFailed(context: Context)

    /** Called when the app comes to the front. [state] is the dictation session right now. */
    fun maybeAsk(activity: Activity, state: StudioState)
}
