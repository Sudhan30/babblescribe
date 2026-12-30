package dev.sudharsana.babbleflow

import android.app.Activity
import android.app.KeyguardManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.UserManager
import android.widget.RemoteViews
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * The Quick Settings tile, the home screen widget (design quick-tile-and-widget) and the launcher shortcuts (design launcher-shortcuts). All reach the app through
 * [QuickRecordActivity], because Android does not let a tile start a microphone foreground service from the background, and a visible activity may.
 */
internal object QuickShortcut {
    /** Starts a voice note. One of the two actions [QuickRecordActivity] acts on. The activity is not exported, so only this app's own PendingIntents and launcher shortcuts can carry it. */
    const val ACTION = "dev.sudharsana.babblescribe.action.QUICK_RECORD"

    /** Opens the meeting screen, idle. The other action [QuickRecordActivity] acts on. It never starts a recording. */
    const val ACTION_OPEN_MEETING = "dev.sudharsana.babblescribe.action.QUICK_OPEN_MEETING"

    /** An explicit intent for the private trampoline. No extras, no data. */
    fun recordIntent(c: Context): Intent = Intent(c, QuickRecordActivity::class.java).setAction(ACTION)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)

    fun recordPendingIntent(c: Context): PendingIntent =
        PendingIntent.getActivity(c, 61, recordIntent(c), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** Opens the app on [screen] without starting anything. */
    fun openIntent(c: Context, screen: String): Intent = Intent(c, MainActivity::class.java).putExtra("screen", screen)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    fun openPendingIntent(c: Context, screen: String, requestCode: Int): PendingIntent =
        PendingIntent.getActivity(c, requestCode, openIntent(c, screen), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
}

/** What a tile tap does. */
internal enum class TileAction { START, STOP, OPEN }

/**
 * A tap stops a voice note recording and starts a new one only when nothing is running and nothing waits to be looked at. A result already
 * saved in history (and not still saving, waiting to be copied, waiting on Retry polishing or holding an edited draft that is not saved) waits for nothing, so it counts as idle. Every other case opens the app: a result not saved yet, a failed take that can be retried, a meeting, a keyboard take or the floating mic are never replaced or stopped from the tile.
 */
internal fun tileAction(state: StudioState?): TileAction = when {
    state == null -> TileAction.START
    state.phase == StudioPhase.IDLE -> TileAction.START
    state.phase == StudioPhase.READY && state.entryId != null && !state.saving && !state.copyPending && !state.cleanupRetry && !state.draftDirty -> TileAction.START
    state.phase == StudioPhase.RECORDING && state.source == "studio" -> TileAction.STOP
    else -> TileAction.OPEN
}

/** Active while a voice note records; the subtitle says what a tap does. */
internal data class TileModel(val active: Boolean, val subtitle: Int)

internal fun tileModel(state: StudioState?): TileModel = when (tileAction(state)) {
    TileAction.STOP -> TileModel(true, R.string.quick_tile_subtitle_recording)
    TileAction.START -> TileModel(false, R.string.quick_tile_subtitle_idle)
    TileAction.OPEN -> TileModel(false, R.string.quick_tile_subtitle_open)
}

/**
 * Starts a voice note and opens the recorder, or opens the meeting screen. Not exported: only the tile and the widget reach it with their own PendingIntents,
 * and the launcher shortcuts with the app's own identity. It reads no extras and no data, and an intent with any other action just closes it.
 */
class QuickRecordActivity : Activity() {
    private var handled = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handled = savedInstanceState?.getBoolean("handled") == true
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("handled", handled)
    }
    /** The activity is visible and resumed, so the app counts as in the foreground and Android lets the microphone service start. */
    override fun onResume() {
        super.onResume()
        if (handled) return
        handled = true
        if (intent?.action == QuickShortcut.ACTION_OPEN_MEETING) {
            // Opens the meeting screen and starts nothing: Start stays a deliberate press there, and MeetingGate refuses it while a take runs.
            runCatching { startActivity(QuickShortcut.openIntent(this, Routes.MEETING)) }
        } else if (intent?.action == QuickShortcut.ACTION) {
            // The same call the Record button makes, and only when the tile would start too: a result not saved yet, a failed take that can be
            // retried and any take in progress are never replaced. Then the recorder just opens. With no microphone permission it shows its Allow microphone panel.
            runCatching { RecordingRuntime.get(this).let { if (tileAction(it.state.value) == TileAction.START) { it.start(); it.lock() } } }
            runCatching { startActivity(QuickShortcut.openIntent(this, Routes.STUDIO)) }
        }
        finish()
    }
}

/** The Quick Settings tile. Bound by the system only (BIND_QUICK_SETTINGS_TILE). */
class QuickRecordTileService : TileService() {
    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        val runtime = RecordingRuntime.peek()
        render(runtime?.state?.value)
        scope?.cancel()
        // Follows the recorder while the tile is on screen. The tile never creates the recorder just to look at it.
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { s ->
            runtime?.let { r -> s.launch { r.state.collect { render(it) } } }
        }
    }

    override fun onStopListening() {
        scope?.cancel(); scope = null
        super.onStopListening()
    }

    private fun render(state: StudioState?) {
        val tile = qsTile ?: return
        val model = tileModel(state)
        tile.state = if (model.active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.quick_tile_label)
        tile.subtitle = getString(model.subtitle)
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        when (tileAction(RecordingRuntime.peek()?.state?.value)) {
            // The same call as the Stop action of the recording notification. It starts no microphone service.
            TileAction.STOP -> RecordingRuntime.peek()?.stop()
            TileAction.START -> launch(QuickShortcut.recordIntent(this))
            TileAction.OPEN -> launch(QuickShortcut.openIntent(this, Routes.STUDIO))
        }
    }

    /**
     * Starting needs the app on screen, so a locked phone is unlocked first. The compat call uses startActivityAndCollapse(PendingIntent) on
     * Android 14 and newer, where the Intent form is deprecated, and the Intent form below that.
     */
    private fun launch(intent: Intent) {
        val go = {
            TileServiceCompat.startActivityAndCollapse(this, PendingIntentActivityWrapper(this, 63, intent,
                PendingIntent.FLAG_UPDATE_CURRENT, false))
        }
        if (isLocked) unlockAndRun { go() } else go()
    }
}

/**
 * The widget's view and refresh (design quick-tile-and-widget). It shows the stored title of the latest note and never any transcript text.
 * While the phone is locked, or the user's storage is not unlocked yet, it builds a view with no text and no buttons.
 */
internal object QuickWidget {
    /** Redraws the widget. The provider is exported, so any app may send it; it only redraws. */
    const val ACTION_REFRESH = "dev.sudharsana.babblescribe.action.WIDGET_REFRESH"

    private fun component(c: Context) = ComponentName(c, QuickRecordWidgetProvider::class.java)
    fun ids(c: Context): IntArray = runCatching { AppWidgetManager.getInstance(c)?.getAppWidgetIds(component(c)) }.getOrNull() ?: IntArray(0)
    fun hasInstances(c: Context): Boolean = ids(c).isNotEmpty()

    /** True when the home screen content may be shown: the screen is not locked and the credential protected storage is readable. */
    fun unlocked(c: Context): Boolean =
        c.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false && c.getSystemService(UserManager::class.java)?.isUserUnlocked == true

    /**
     * The title to show: null when history is off or there is no saved note of the user's own voice (a shared note is skipped); blank when the latest note has no title (never the first line of its text).
     * Reads notes on the calling thread, so call it off the main thread.
     */
    fun latestTitle(c: Context): String? {
        if (!c.appPrefs().getBoolean("save_history", true)) return null
        val latest = runCatching { runBlocking { TranscriptRepository.get(c).latestOwnVoice() } }.getOrNull() ?: return null
        return latest.title.trim()
    }

    fun views(c: Context, unlocked: Boolean, title: String?, historyOn: Boolean = true): RemoteViews {
        if (!unlocked) {
            // No text, no buttons. A tap redraws, so a widget drawn while locked recovers without waiting for the next update.
            return RemoteViews(c.packageName, R.layout.widget_quick_record_empty).apply {
                setOnClickPendingIntent(R.id.widget_root, PendingIntent.getBroadcast(c, 64,
                    Intent(c, QuickRecordWidgetProvider::class.java).setAction(ACTION_REFRESH), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            }
        }
        val shown = when {
            // With Save history off notes may exist that the widget does not read, so it says nothing rather than "No notes yet".
            !historyOn -> ""
            title == null -> c.getString(R.string.quick_widget_no_notes)
            title.isBlank() -> c.getString(R.string.quick_widget_untitled)
            else -> title
        }
        return RemoteViews(c.packageName, R.layout.widget_quick_record).apply {
            setTextViewText(R.id.widget_title, shown)
            setContentDescription(R.id.widget_title, if (shown.isEmpty()) c.getString(R.string.quick_widget_history_description) else c.getString(R.string.quick_widget_latest_description, shown))
            setOnClickPendingIntent(R.id.widget_record, QuickShortcut.recordPendingIntent(c))
            setOnClickPendingIntent(R.id.widget_title, QuickShortcut.openPendingIntent(c, Routes.HISTORY, 65))
        }
    }

    /** Redraws every instance. Blocking: call it off the main thread. */
    fun update(c: Context) {
        val manager = AppWidgetManager.getInstance(c) ?: return
        val ids = ids(c)
        if (ids.isEmpty()) return
        val unlocked = unlocked(c)
        val historyOn = c.appPrefs().getBoolean("save_history", true)
        val remote = views(c, unlocked, if (unlocked && historyOn) latestTitle(c) else null, historyOn)
        ids.forEach { manager.updateAppWidget(it, remote) }
    }

    private val watching = java.util.concurrent.atomic.AtomicBoolean(false)
    // Strong references: SharedPreferences keeps its listeners weakly, and the receiver lives as long as the process.
    private var prefsListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var unlockReceiver: android.content.BroadcastReceiver? = null

    /**
     * Redraws the widget when the notes change, when Save history is switched, and when the user unlocks the phone or the screen goes off, for as long as the
     * process lives. Starts once, and only when a widget instance exists. The widget check runs off the calling thread.
     */
    fun watch(c: Context) {
        val app = c.applicationContext
        if (!watching.compareAndSet(false, true)) return
        runCatching {
            Thread({
                try {
                    if (!hasInstances(app)) return@Thread
                    val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == "save_history") updateAsync(app) }
                    prefsListener = listener
                    app.appPrefs().registerOnSharedPreferenceChangeListener(listener)
                    val receiver = object : android.content.BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: Intent) { if (intent.action == Intent.ACTION_USER_PRESENT || intent.action == Intent.ACTION_SCREEN_OFF) updateAsync(app) }
                    }
                    unlockReceiver = receiver
                    androidx.core.content.ContextCompat.registerReceiver(app, receiver, android.content.IntentFilter(Intent.ACTION_USER_PRESENT).apply { addAction(Intent.ACTION_SCREEN_OFF) },
                        androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
                    runBlocking {
                        @OptIn(kotlinx.coroutines.FlowPreview::class)
                        TranscriptRepository.get(app).changes.drop(1).debounce(1_000).collect { updateAsync(app) }
                    }
                } catch (_: Throwable) {
                } finally {
                    runCatching { prefsListener?.let { app.appPrefs().unregisterOnSharedPreferenceChangeListener(it) } }
                    runCatching { unlockReceiver?.let { app.unregisterReceiver(it) } }
                    prefsListener = null; unlockReceiver = null
                    watching.set(false)
                }
            }, "babblescribe-widget-watch").apply { isDaemon = true }.start()
        }.onFailure { watching.set(false) }
    }

    private val redrawing = java.util.concurrent.atomic.AtomicBoolean(false)
    private val dirty = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * [update] on a short lived thread. One redraw runs at a time: a request that arrives meanwhile only marks it dirty, so a flood of
     * broadcasts (the provider is exported) costs one extra pass, not a thread each. [pending] keeps the receiver alive until its request is served.
     */
    fun updateAsync(c: Context, pending: android.content.BroadcastReceiver.PendingResult? = null) {
        val app = c.applicationContext
        watch(app)
        dirty.set(true)
        if (!redrawing.compareAndSet(false, true)) { pending?.finish(); return }
        runCatching {
            Thread({
                try {
                    while (dirty.compareAndSet(true, false)) runCatching { update(app) }
                } finally {
                    redrawing.set(false)
                    // A request that came in after the last check but before the flag was cleared still gets its pass.
                    if (dirty.get()) updateAsync(app)
                    pending?.finish()
                }
            }, "babblescribe-widget").start()
        }.onFailure { redrawing.set(false); pending?.finish() }
    }
}

/**
 * The home screen widget. Exported because a widget host must reach it; it acts on nothing but a redraw and takes no extras.
 * After a restart Android sends it an update once the user unlocks (the app is not direct boot aware), so it needs no boot broadcast.
 * Keep it that way: Play warns about a boot receiver in an app that has data sync foreground services. So with no widget placed, a restart no
 * longer starts the app process for us: what [BabbleFlowApplication] does at start (the shared audio paused notice, the sweeps of stale private
 * takes, discarded takes and old exports) then waits for the next start.
 */
class QuickRecordWidgetProvider : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            AppWidgetManager.ACTION_APPWIDGET_UPDATE, AppWidgetManager.ACTION_APPWIDGET_ENABLED,
            QuickWidget.ACTION_REFRESH -> QuickWidget.updateAsync(context, goAsync())
            else -> Unit
        }
    }
}
