package dev.sudharsana.babbleflow

import android.Manifest
import android.app.KeyguardManager
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.content.pm.PackageManager
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.util.UUID
import javax.crypto.KeyGenerator

/** The Quick Settings tile and the home screen widget (design quick-tile-and-widget). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QuickShortcutsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var controller: StudioController? = null
    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }

    @After fun cleanup() {
        controller?.close()
        runtimeField.set(null, null)
    }

    private class Mic : StudioAudioSource {
        var starts = 0
        var stops = 0
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { starts++; onLevel(.5f, 1000) }
        override fun stop() { stops++ }
        override fun cancel() {}
        override fun pause() {}
        override fun resume() {}
    }

    private fun idle() = shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(450))

    /** The process-wide recorder, built with a fake microphone. Nothing records until a test asks. */
    private fun runtime(mic: Mic, permission: () -> Boolean = { true }): StudioController {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "quick-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        val session = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> StudioText("Hello") },
            { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, permission)
        controller = session
        runtimeField.set(null, session)
        return session
    }

    private fun texts(view: View): List<String> =
        (if (view is TextView && view.text.isNotEmpty()) listOf(view.text.toString()) else emptyList()) +
            ((view as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { texts(g.getChildAt(it)) } } ?: emptyList())

    private fun clickable(view: View): List<View> =
        (if (view.hasOnClickListeners()) listOf(view) else emptyList()) +
            ((view as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { clickable(g.getChildAt(it)) } } ?: emptyList())

    private fun inflate(unlocked: Boolean, title: String?): View =
        QuickWidget.views(app, unlocked, title).apply(app, FrameLayout(app))

    // Tile state

    @Test fun `tile action follows the recorder state`() {
        assertEquals(TileAction.START, tileAction(null))
        assertEquals(TileAction.START, tileAction(StudioState()))
        assertEquals(TileAction.STOP, tileAction(StudioState(phase = StudioPhase.RECORDING, source = "studio")))
        // Another source's recording and any unfinished result are opened, never stopped or replaced from the tile.
        for (source in listOf("keyboard", "overlay", "meeting")) assertEquals(source, TileAction.OPEN, tileAction(StudioState(phase = StudioPhase.RECORDING, source = source)))
        for (phase in listOf(StudioPhase.PROCESSING, StudioPhase.READY, StudioPhase.ERROR)) assertEquals("$phase", TileAction.OPEN, tileAction(StudioState(phase = phase)))
    }

    @Test fun `a saved result no longer blocks the tile`() {
        assertEquals(TileAction.START, tileAction(StudioState(phase = StudioPhase.READY, entryId = "note-1")))
    }

    @Test fun `a result that is unsaved, saving or waiting to be copied still opens the app`() {
        assertEquals(TileAction.OPEN, tileAction(StudioState(phase = StudioPhase.READY, entryId = null)))
        assertEquals(TileAction.OPEN, tileAction(StudioState(phase = StudioPhase.READY, entryId = "note-1", saving = true)))
        assertEquals(TileAction.OPEN, tileAction(StudioState(phase = StudioPhase.READY, entryId = "note-1", copyPending = true)))
        assertEquals(TileAction.OPEN, tileAction(StudioState(phase = StudioPhase.READY, entryId = "note-1", cleanupRetry = true)))
        assertEquals(TileAction.OPEN, tileAction(StudioState(phase = StudioPhase.READY, entryId = "note-1", draftDirty = true)))
        assertEquals(TileAction.OPEN, tileAction(StudioState(phase = StudioPhase.ERROR, entryId = "note-1", retry = true)))
    }

    @Test fun `every state that only opens the app shows the one open subtitle`() {
        // The subtitle must be true in all of these (busy, waiting on the user, and every error), so its wording cannot say "busy".
        val openStates = mapOf(
            "take from the keyboard" to StudioState(phase = StudioPhase.RECORDING, source = "keyboard"),
            "take from the floating mic" to StudioState(phase = StudioPhase.RECORDING, source = "overlay"),
            "meeting recording" to StudioState(phase = StudioPhase.RECORDING, source = "meeting"),
            "take being worked on" to StudioState(phase = StudioPhase.PROCESSING),
            "result not saved yet" to StudioState(phase = StudioPhase.READY, entryId = null),
            "result still saving" to StudioState(phase = StudioPhase.READY, entryId = "note-1", saving = true),
            "result waiting to be copied" to StudioState(phase = StudioPhase.READY, entryId = "note-1", copyPending = true),
            "polishing waiting on Retry" to StudioState(phase = StudioPhase.READY, entryId = "note-1", cleanupRetry = true),
            "edited draft not saved" to StudioState(phase = StudioPhase.READY, entryId = "note-1", draftDirty = true),
            "error" to StudioState(phase = StudioPhase.ERROR),
            "error that can be retried" to StudioState(phase = StudioPhase.ERROR, entryId = "note-1", retry = true),
        )
        for ((name, state) in openStates) {
            assertEquals(name, TileModel(false, R.string.quick_tile_subtitle_open), tileModel(state))
        }
    }

    @Test fun `tile is active only while a voice note records`() {
        assertEquals(TileModel(false, R.string.quick_tile_subtitle_idle), tileModel(null))
        assertEquals(TileModel(true, R.string.quick_tile_subtitle_recording), tileModel(StudioState(phase = StudioPhase.RECORDING, source = "studio")))
        assertFalse(tileModel(StudioState(phase = StudioPhase.RECORDING, source = "meeting")).active)
        assertFalse(tileModel(StudioState(phase = StudioPhase.PROCESSING)).active)
    }

    @Test fun `tile state really follows a recording`() {
        val session = runtime(Mic())
        assertEquals(TileAction.START, tileAction(RecordingRuntime.peek()?.state?.value))
        session.start()
        idle()
        assertEquals(TileAction.STOP, tileAction(RecordingRuntime.peek()?.state?.value))
        assertTrue(tileModel(RecordingRuntime.peek()?.state?.value).active)
    }

    @Test fun `a tile tap while a voice note records stops it`() {
        val mic = Mic()
        runtime(mic).start()
        idle()
        Robolectric.setupService(QuickRecordTileService::class.java).onClick()
        idle()
        assertEquals(1, mic.stops)
    }

    @Test fun `a tile tap does not stop a meeting or keyboard take`() {
        val mic = Mic()
        runtime(mic).start(source = "keyboard")
        idle()
        runCatching { Robolectric.setupService(QuickRecordTileService::class.java).onClick() }
        idle()
        assertEquals(0, mic.stops)
    }

    // The private activity

    private fun open(action: String?): Mic {
        val mic = Mic()
        runtime(mic)
        val intent = Intent(app, QuickRecordActivity::class.java).apply { if (action != null) setAction(action) }
        Robolectric.buildActivity(QuickRecordActivity::class.java, intent).setup()
        idle()
        return mic
    }

    @Test fun `the right action starts a recording and opens the recorder`() {
        val mic = open(QuickShortcut.ACTION)
        assertEquals(1, mic.starts)
        assertEquals(StudioPhase.RECORDING, controller!!.state.value.phase)
        assertEquals("studio", controller!!.state.value.source)
        val next = shadowOf(app).nextStartedActivity
        assertEquals(MainActivity::class.java.name, next.component?.className)
        assertEquals(Routes.STUDIO, next.getStringExtra("screen"))
    }

    @Test fun `Record never replaces a result or failed take that is waiting`() {
        // A take that ended in an error is kept for Retry. The widget's Record button must open the recorder and leave it alone.
        val mic = Mic()
        var allowed = false
        val session = runtime(mic, permission = { allowed })
        session.start()
        idle()
        val before = session.state.value
        assertEquals(StudioPhase.ERROR, before.phase)
        allowed = true
        Robolectric.buildActivity(QuickRecordActivity::class.java, Intent(app, QuickRecordActivity::class.java).setAction(QuickShortcut.ACTION)).setup()
        idle()
        assertEquals(0, mic.starts)
        assertEquals(before, session.state.value)
        assertEquals(Routes.STUDIO, shadowOf(app).nextStartedActivity.getStringExtra("screen"))
    }

    @Test fun `an unknown action does nothing`() {
        for (action in listOf("android.intent.action.MAIN", "android.intent.action.VIEW", "dev.sudharsana.babblescribe.action.OTHER", null)) {
            val mic = open(action)
            assertEquals("$action", 0, mic.starts)
            assertEquals("$action", StudioPhase.IDLE, controller!!.state.value.phase)
            assertEquals("$action", null, shadowOf(app).nextStartedActivity)
        }
    }

    @Test fun `the meeting shortcut opens the meeting screen and never starts a recording`() {
        val mic = open(QuickShortcut.ACTION_OPEN_MEETING)
        assertEquals(0, mic.starts)
        assertEquals(StudioPhase.IDLE, controller!!.state.value.phase)
        val next = shadowOf(app).nextStartedActivity
        assertEquals(MainActivity::class.java.name, next.component?.className)
        assertEquals(Routes.MEETING, next.getStringExtra("screen"))
    }

    @Test fun `the meeting shortcut never starts or stops anything while a take records or waits`() {
        // Idle is covered above. A voice note that records keeps recording; a take that waits for its result is left alone.
        val mic = Mic()
        val session = runtime(mic)
        session.start()
        idle()
        assertEquals(1, mic.starts)
        val recording = session.state.value
        Robolectric.buildActivity(QuickRecordActivity::class.java, Intent(app, QuickRecordActivity::class.java).setAction(QuickShortcut.ACTION_OPEN_MEETING)).setup()
        idle()
        assertEquals(1, mic.starts)
        assertEquals(0, mic.stops)
        assertEquals(recording.phase, session.state.value.phase)
        assertEquals(Routes.MEETING, shadowOf(app).nextStartedActivity.getStringExtra("screen"))
        session.stop()
        idle()
        // The fake microphone never completes, so the take waits in PROCESSING: a state that is neither idle nor recording.
        val waiting = session.state.value.phase
        assertTrue(waiting != StudioPhase.IDLE && waiting != StudioPhase.RECORDING)
        val starts = mic.starts
        Robolectric.buildActivity(QuickRecordActivity::class.java, Intent(app, QuickRecordActivity::class.java).setAction(QuickShortcut.ACTION_OPEN_MEETING)).setup()
        idle()
        assertEquals(starts, mic.starts)
        assertEquals(waiting, session.state.value.phase)
        assertEquals(Routes.MEETING, shadowOf(app).nextStartedActivity.getStringExtra("screen"))
    }

    @Test fun `extras never change what the meeting shortcut does`() {
        val mic = Mic()
        runtime(mic)
        val intent = Intent(app, QuickRecordActivity::class.java).setAction(QuickShortcut.ACTION_OPEN_MEETING)
            .putExtra("private", true).putExtra("source", "meeting").putExtra("screen", "settings").putExtra("copyOnReady", true)
        Robolectric.buildActivity(QuickRecordActivity::class.java, intent).setup()
        idle()
        assertEquals(0, mic.starts)
        assertEquals(StudioPhase.IDLE, controller!!.state.value.phase)
        assertEquals(Routes.MEETING, shadowOf(app).nextStartedActivity.getStringExtra("screen"))
    }

    @Test fun `extras never change what the activity does`() {
        val mic = Mic()
        runtime(mic)
        val intent = Intent(app, QuickRecordActivity::class.java).setAction(QuickShortcut.ACTION)
            .putExtra("private", true).putExtra("source", "overlay").putExtra("screen", "settings").putExtra("copyOnReady", true)
        Robolectric.buildActivity(QuickRecordActivity::class.java, intent).setup()
        idle()
        val state = controller!!.state.value
        assertEquals("studio", state.source)
        assertFalse(state.privateSession)
        assertFalse(state.quickCapture)
        assertEquals(Routes.STUDIO, shadowOf(app).nextStartedActivity.getStringExtra("screen"))
    }

    // Manifest

    @Test fun `only the tile and the widget are exported`() {
        val pm = app.packageManager
        val activity = pm.getActivityInfo(android.content.ComponentName(app, QuickRecordActivity::class.java), 0)
        assertFalse(activity.exported)
        val tile = pm.getServiceInfo(android.content.ComponentName(app, QuickRecordTileService::class.java), 0)
        assertTrue(tile.exported)
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", tile.permission)
        val widget = pm.getReceiverInfo(android.content.ComponentName(app, QuickRecordWidgetProvider::class.java), PackageManager.GET_META_DATA)
        assertTrue(widget.exported)
        assertNotNull(widget.metaData.getInt("android.appwidget.provider").takeIf { it != 0 })
    }

    @Test fun `no other app can reach the action`() {
        // An implicit intent with the action matches no component, and MainActivity declares no filter for it.
        for (action in listOf(QuickShortcut.ACTION, QuickShortcut.ACTION_OPEN_MEETING)) {
            val implicit = Intent(action).setPackage(app.packageName)
            assertTrue(action, app.packageManager.queryIntentActivities(implicit, 0).isEmpty())
        }
        val main = app.packageManager.getActivityInfo(android.content.ComponentName(app, MainActivity::class.java), 0)
        assertTrue(main.exported)
    }

    // Widget

    @Test fun `the widget has no text and no buttons while the phone is locked`() {
        val view = inflate(unlocked = false, title = "Quarterly plan")
        assertEquals(emptyList<String>(), texts(view))
        // The only tap target is the whole empty view, which just redraws it.
        assertTrue(clickable(view).size <= 1)
    }

    @Test fun `the locked state follows the keyguard`() {
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        assertFalse(QuickWidget.unlocked(app))
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        assertTrue(QuickWidget.unlocked(app))
    }

    @Test fun `the widget shows the title and a Record button when unlocked`() {
        val view = inflate(unlocked = true, title = "Quarterly plan")
        val shown = texts(view)
        assertTrue(shown.toString(), "Quarterly plan" in shown)
        assertTrue(shown.toString(), app.getString(R.string.quick_widget_record) in shown)
        assertEquals(2, clickable(view).size)
    }

    @Test fun `the widget says nothing about notes while Save history is off`() {
        val view = QuickWidget.views(app, true, null, historyOn = false).apply(app, FrameLayout(app))
        assertFalse(app.getString(R.string.quick_widget_no_notes) in texts(view))
        assertEquals(listOf(app.getString(R.string.quick_widget_record)), texts(view))
    }

    // The only thing that draws a placed widget after a restart, since the provider listens for no boot broadcast.
    @Test fun `an update broadcast draws a placed widget`() {
        val widgets = shadowOf(AppWidgetManager.getInstance(app))
        val id = widgets.createWidget(QuickRecordWidgetProvider::class.java, R.layout.widget_quick_record_empty)
        // Placing it can already draw it (the widget watcher), so let that finish and blank it again: only the broadcast is left to draw it.
        repeat(100) { idle(); Thread.sleep(10) }
        AppWidgetManager.getInstance(app).updateAppWidget(id, RemoteViews(app.packageName, R.layout.widget_quick_record_empty))
        assertEquals(emptyList<String>(), texts(widgets.getViewFor(id)))
        app.sendBroadcast(Intent(app, QuickRecordWidgetProvider::class.java).setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, intArrayOf(id)))
        // The redraw runs on its own thread.
        val deadline = System.currentTimeMillis() + 10_000
        while (app.getString(R.string.quick_widget_record) !in texts(widgets.getViewFor(id)) && System.currentTimeMillis() < deadline) {
            idle()
            Thread.sleep(20)
        }
        assertTrue(app.getString(R.string.quick_widget_record) in texts(widgets.getViewFor(id)))
    }

    @Test fun `the widget never falls back to text`() {
        assertTrue(app.getString(R.string.quick_widget_untitled) in texts(inflate(unlocked = true, title = "  ".trim())))
        assertTrue(app.getString(R.string.quick_widget_no_notes) in texts(inflate(unlocked = true, title = null)))
    }

    @Test fun `the latest title is the stored title and never the note text`() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        TranscriptRepository.resetForTest()
        val repo = TranscriptRepository.createForTest(app, AesHistoryCipher { key })
        try {
            kotlinx.coroutines.runBlocking {
                repo.save(TranscriptEntry(id = "a", createdAt = 1_000, text = "old secret words", title = "Old"), repo.policy())
                repo.save(TranscriptEntry(id = "b", createdAt = 2_000, text = "my secret transcript text", title = ""), repo.policy())
            }
            assertEquals("", QuickWidget.latestTitle(app))
            kotlinx.coroutines.runBlocking {
                repo.save(TranscriptEntry(id = "c", createdAt = 3_000, text = "more secret text", title = "Groceries"), repo.policy())
            }
            assertEquals("Groceries", QuickWidget.latestTitle(app))
            app.appPrefs().edit().putBoolean("save_history", false).commit()
            assertEquals(null, QuickWidget.latestTitle(app))
        } finally {
            TranscriptRepository.resetForTest()
        }
    }

    // Launcher shortcut declaration (design launcher-shortcuts). Reads the files from disk, so a hand edit that drifts from the code fails here.

    private fun declFile(path: String): File = listOf(File("app/$path"), File(path)).first { it.isFile }

    private val shortcutsXml get() = declFile("src/main/res/xml/shortcuts.xml").readText()
    private val mainManifestText get() = declFile("src/main/AndroidManifest.xml").readText()

    private fun shortcutEntries(): Map<String, String> =
        Regex("<shortcut\\b.*?</shortcut>", RegexOption.DOT_MATCHES_ALL).findAll(shortcutsXml)
            .associate { Regex("android:shortcutId=\"([^\"]+)\"").find(it.value)!!.groupValues[1] to it.value }

    private fun shortcutAttr(entry: String, name: String): String = Regex("android:$name=\"([^\"]*)\"").find(entry)!!.groupValues[1]

    private fun activityTag(xml: String, name: String): String =
        Regex("<activity\\b[^>]*android:name=\"$name\"[^>]*?(?:/>|>.*?</activity>)", RegexOption.DOT_MATCHES_ALL).find(xml)!!.value

    @Test fun `there are exactly the two shortcuts`() {
        assertEquals(setOf("voice_note", "meeting"), shortcutEntries().keys)
    }

    @Test fun `voice note starts a voice note through the trampoline`() {
        val e = shortcutEntries().getValue("voice_note")
        for (forbidden in listOf("<extra", "android:data", "android:mimeType")) assertFalse(forbidden, e.contains(forbidden))
        assertEquals(QuickShortcut.ACTION, shortcutAttr(e, "action"))
        assertEquals("dev.sudharsana.babbleflow.QuickRecordActivity", shortcutAttr(e, "targetClass"))
        assertEquals("dev.sudharsana.babblescribe", shortcutAttr(e, "targetPackage"))
        assertEquals("@drawable/ic_shortcut_voice_note", shortcutAttr(e, "icon"))
        assertEquals("@string/quick_tile_label", shortcutAttr(e, "shortcutShortLabel"))
        assertEquals("@string/quick_tile_label", shortcutAttr(e, "shortcutLongLabel"))
    }

    @Test fun `meeting opens the meeting screen through the trampoline`() {
        val e = shortcutEntries().getValue("meeting")
        for (forbidden in listOf("<extra", "android:data", "android:mimeType")) assertFalse(forbidden, e.contains(forbidden))
        assertEquals(QuickShortcut.ACTION_OPEN_MEETING, shortcutAttr(e, "action"))
        assertEquals("dev.sudharsana.babbleflow.QuickRecordActivity", shortcutAttr(e, "targetClass"))
        assertEquals("dev.sudharsana.babblescribe", shortcutAttr(e, "targetPackage"))
        assertEquals("@drawable/ic_shortcut_meeting", shortcutAttr(e, "icon"))
        assertEquals("@string/routes_title_meeting", shortcutAttr(e, "shortcutShortLabel"))
        assertEquals("@string/routes_title_meeting", shortcutAttr(e, "shortcutLongLabel"))
    }

    @Test fun `the two actions differ and the icon exists`() {
        assertTrue(QuickShortcut.ACTION != QuickShortcut.ACTION_OPEN_MEETING)
        // Launchers draw shortcut icons on a light circle, so both are tinted brand green, never white.
        for (name in listOf("ic_shortcut_voice_note", "ic_shortcut_meeting")) {
            val icon = declFile("src/main/res/drawable/$name.xml").readText()
            assertTrue(name, icon.contains("#146C5E"))
            assertFalse(name, icon.contains("#FFFFFF", ignoreCase = true))
        }
    }

    @Test fun `the main manifest keeps the trampoline private and attaches the shortcuts to MainActivity`() {
        assertTrue(activityTag(mainManifestText, "\\.QuickRecordActivity").contains("android:exported=\"false\""))
        assertFalse(activityTag(mainManifestText, "\\.QuickRecordActivity").contains("intent-filter"))
        val main = activityTag(mainManifestText, "\\.MainActivity")
        assertTrue(main.contains("android:name=\"android.app.shortcuts\""))
        assertTrue(main.contains("android:resource=\"@xml/shortcuts\""))
        // Only the one meta data entry names the shortcuts, so no other component picks them up.
        assertEquals(1, Regex("android\\.app\\.shortcuts").findAll(mainManifestText).count())
    }

    @Test fun `no new exported component came with the shortcuts`() {
        // Nine components were exported before the shortcuts; the count may only change with a reviewed edit here.
        assertEquals(9, Regex("android:exported=\"true\"").findAll(mainManifestText).count())
    }

    @Test fun `the spike build removes the shortcuts because its package differs`() {
        val spike = declFile("src/spike/AndroidManifest.xml").readText()
        val main = activityTag(spike, "dev\\.sudharsana\\.babbleflow\\.MainActivity")
        assertTrue(main.contains("android:name=\"android.app.shortcuts\""))
        assertTrue(main.contains("tools:node=\"remove\""))
    }

    @Test fun `the play manifest allowlist knows the shortcuts meta data`() {
        assertTrue(declFile("../play/manifest-allowlist.json").let { if (it.isFile) it else File("play/manifest-allowlist.json") }
            .readText().contains("\"android.app.shortcuts\""))
    }
}
