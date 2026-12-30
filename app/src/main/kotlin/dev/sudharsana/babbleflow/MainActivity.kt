package dev.sudharsana.babbleflow

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity

/** The product UI is independent of the speech engines and existing private settings. */
open class BabbleFlowActivity(private val initialScreen: String = "home") : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        drawBehindSystemBars()
        // The keyboard must arrive as an inset that the content pads itself by, not move the whole window (needed before Android 15).
        @Suppress("DEPRECATION")
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        RoutingMigration.ensure(this)
        VoiceSyncWorker.schedule(this)
        // A meeting that was recording when the process died is marked interrupted, and the user is offered Continue or Finish.
        Thread({ MeetingSweep.run(applicationContext) }, "babblescribe-meeting-sweep").start()
        val screen = requestedScreen(initialScreen, intent)
        setContent { BabbleFlowApp(this, screen, screenRequests = requests) }
    }
    override fun onStart() {super.onStart();AppVisibility.visible(this,true)}
    override fun onResume() {
        super.onResume()
        // Play build only (the GitHub build's prompt does nothing). Never while a take is recording or processing, and not right after an error.
        // On a cold start no session exists yet (the first composition makes it, after this), and then nothing is recording or private.
        runCatching {flavorReviewPrompt().maybeAsk(this,RecordingRuntime.peek()?.state?.value ?: StudioState())}
    }
    override fun onStop() {AppVisibility.visible(this,false);super.onStop()}
    override fun onNewIntent(intent:android.content.Intent) {super.onNewIntent(intent);setIntent(intent)
        // The running content is kept: the request moves its navigation, so unsaved input is never thrown away.
        val screen = requestedScreen(initialScreen, intent)
        if (shouldNavigate(initialScreen, intent, screen)) requests.tryEmit(screen)
    }
    private val requests = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 4)
}
class MainActivity : BabbleFlowActivity()
/** Opened by Android's keyboard settings for the voice keyboard. It ignores extras and shows Settings at Typing. */
class VoiceKeyboardSettingsActivity : BabbleFlowActivity("typing") {
    // Exported so Android's keyboard settings can launch it, so any caller can add extras. Drop them all.
    override fun onCreate(savedInstanceState: Bundle?) {
        intent.replaceExtras(Bundle())
        super.onCreate(savedInstanceState)
    }
    override fun onNewIntent(intent: android.content.Intent) {
        intent.replaceExtras(Bundle())
        super.onNewIntent(intent)
    }
}

/** MainActivity is exported, so `screen` and `tab` come from untrusted callers; unknown values are ignored. */
internal fun requestedScreen(initialScreen: String, intent: android.content.Intent): String {
    val tab = runCatching { intent.getIntExtra("tab", 0) }.getOrDefault(0)
    val screen = runCatching { intent.getStringExtra("screen") }.getOrNull()
    val target = screenFor(initialScreen, tab, screen)
    // The voice keyboard's "not downloaded" marker asks for Models filtered to one language. The extra is untrusted: only a known code counts.
    val language = runCatching { intent.getStringExtra("language") }.getOrNull()
    return if (target == Routes.MODELS && language != null && language in TranscriptionLanguages.CODES) Routes.models(language) else target
}
/** The route a new intent should move to, or null when the app is already there (the current route may be a note over History). */
internal fun routeChange(current: String?, requested: String): String? {
    val route = Routes.resolve(requested)
    return route.takeIf { it != current && !(route == Routes.HISTORY && current?.startsWith("history") == true) }
}
internal fun screenFor(initialScreen: String, tab: Int, screen: String?): String =
    if (initialScreen == "home" && tab == 2) "settings"
    else screen?.takeIf { Routes.isKnown(it) } ?: initialScreen

/**
 * True when a new intent asks to move the running content. A screen that differs from the activity's own start screen always moves. "home" is that
 * start screen, so it moves only when the intent names it (a `screen` or `tab` extra), which is how a notification asks to return to Home.
 */
internal fun shouldNavigate(initialScreen: String, intent: android.content.Intent, screen: String): Boolean =
    screen != initialScreen || runCatching { intent.hasExtra("screen") || intent.hasExtra("tab") }.getOrDefault(false)
