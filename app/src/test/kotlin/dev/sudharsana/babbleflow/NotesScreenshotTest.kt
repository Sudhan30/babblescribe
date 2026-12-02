package dev.sudharsana.babbleflow

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * Renders History, the transcript page, the Recorder and the Library in the states the owner reviews,
 * light and dark, to ../artifacts/screenshots/notes-*.png. Assertions check the words on screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotesScreenshotTest {
    @get:org.junit.Rule val nightModeReset = NightModeReset()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel
    private val gate = CompletableDeferred<Unit>()
    private val spoken = "Draft the Q3 roadmap note. Three themes, an owner for each, and what we are dropping this quarter. " +
        "Keep the tone direct and send it to the leads before Friday."

    private class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) {
            complete = onComplete
            onLevel(.65f, 83_000)
        }
        override fun stop() { complete!!(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    @Before fun setup() {
        val c = compose.activity
        c.appPrefs().edit().clear().commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "notes-shot-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        c.saveConnection(profile, "")
        c.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        studio = StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> gate.await(); StudioText(spoken, language = "en") }, { route }, { true })
        val key2 = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = VoiceRecordingStore(File(c.cacheDir, "notes-shot-voices-${UUID.randomUUID()}"), AesHistoryCipher { key2 })
        VoiceRecordingStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, store)
    }

    private fun capture(name: String, appearance: String) {
        compose.waitForIdle()
        compose.runOnIdle {
            val view = WindowInspector.getGlobalWindowViews().lastOrNull { it.isShown && it.width > 0 } ?: compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val out = File("../artifacts/screenshots").apply { mkdirs() }
            File(out, "notes-$name-${appearance.lowercase()}.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(File("../artifacts/screenshots/notes-$name-${appearance.lowercase()}.png").length() > 5_000)
    }

    /**
     * Age in ms that keeps a note on its intended local day at any time of day. Ages under 6 hours stay today
     * (squeezed between local midnight and now when midnight is close). 26 and 27 hours land at 22:00 and 21:00
     * yesterday. Older ages are unchanged (80 hours is always at least three days back).
     */
    private fun dayStableAge(now: Long, age: Long): Long {
        val hour = 3_600_000L
        val midnight = java.time.LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val sinceMidnight = now - midnight
        return when {
            age < 6 * hour -> minOf(age, maxOf(1L, sinceMidnight * age / (6 * hour)))
            age < 48 * hour -> sinceMidnight + (age - 24 * hour)
            else -> age
        }
    }

    private fun seedNotes() {
        val now = System.currentTimeMillis()
        val minute = 60_000L
        val hour = 60 * minute
        val rows = listOf(
            Triple("Standup moved to 10:30 tomorrow, same room, bring the benchmark numbers.", 12 * minute, 21_000L),
            Triple("Draft the Q3 roadmap note: three themes, an owner for each, and what we are dropping.", 3 * hour, 84_000L),
            Triple("Remind me to book the dentist and send the invoice to Marta before Friday.", 5 * hour, 18_000L),
            Triple("Thoughts on the onboarding flow. Keep the first screen to one decision and cut the tour.", 26 * hour, 46_000L),
            Triple("Offsite agenda ideas: mornings for deep work, afternoons for workshops, one long dinner.", 27 * hour, 52_000L),
            Triple("Notes from the vendor call: pricing holds through March, renewal needs two weeks of notice.", 80 * hour, 133_000L),
        )
        val entries = rows.mapIndexed { i, (text, age, duration) ->
            TranscriptEntry(
                id = "note-$i", createdAt = now - dayStableAge(now, age), text = text, durationMs = duration, languages = setOf("en"),
                pinned = i == 1, provider = "My GPU", model = "whisper-large-v3", cleanupOutcome = if (i == 1) "cleaned" else "none",
                title = if (i == 1) "Q3 roadmap" else "",
            )
        }
        runBlocking { entries.forEach { history.save(it, history.policy()) } }
    }

    private fun app(screen: String, appearance: String) {
        compose.activity.appPrefs().edit().putString("appearance", appearance).commit()
        compose.setContent { BabbleFlowApp(compose.activity, screen, history, studio) }
    }

    private fun historyList(appearance: String) {
        seedNotes()
        app("history", appearance)
        compose.waitUntilIdling { compose.onAllNodesWithTextCount("Today") > 0 }
        compose.onNodeWithText("Today").assertIsDisplayed()
        capture("history-list", appearance)
    }

    private fun transcriptDetail(appearance: String) {
        seedNotes()
        app("history", appearance)
        compose.waitUntilIdling { compose.onAllNodesWithTextCount("Today") > 0 }
        compose.onNodeWithTag("transcript-note-1").performClick()
        capture("transcript-detail", appearance)
        // The rewrite tools are in the Tools sheet since the note page layout change.
        compose.onNodeWithTag("dock-tools").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-tools-sheet").fetchSemanticsNodes().isNotEmpty() }
        capture("transcript-detail-tools", appearance)
    }

    private fun studioStates(appearance: String) {
        app("studio", appearance)
        compose.onNodeWithText("Ready to record.").assertIsDisplayed()
        capture("studio-idle", appearance)
        compose.onNodeWithContentDescription("Start recording").performClick()
        compose.onNodeWithText("Listening…").assertIsDisplayed()
        capture("studio-recording", appearance)
        compose.onNodeWithContentDescription("Stop and transcribe").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Transcribing…").assertIsDisplayed()
        capture("studio-processing", appearance)
        gate.complete(Unit)
        compose.waitUntilIdling { shadowOf(android.os.Looper.getMainLooper()).idle(); studio.state.value.phase == StudioPhase.READY }
        compose.waitForIdle()
        compose.onNodeWithText("Copy text").assertIsDisplayed()
        capture("studio-result", appearance)
        compose.onNodeWithText("SHAPE YOUR THOUGHTS").performScrollTo()
        capture("studio-result-tools", appearance)
        compose.runOnIdle { studio.cancel() }
    }

    private fun library(appearance: String) {
        val c = compose.activity
        val store = VoiceRecordingStore.get(c)
        val now = System.currentTimeMillis()
        val hour = 3_600_000L
        fun record(id: String, age: Long, seconds: Int, status: String, synced: Int, parts: List<String>) {
            store.create(id, 16000)
            var left = seconds
            while (left > 0) {
                val take = minOf(left, 30)
                store.append(id, ByteArray(take * 16000 * 2) { if (it % 2 == 0) 0 else 8 })
                left -= take
            }
            parts.forEachIndexed { i, text -> store.text(id, i, StudioText(text, text, "en")) }
            store.update(store.get(id).copy(createdAt = now - dayStableAge(now, age), status = status, syncedChunks = synced))
        }
        record(
            "take-a", 3 * hour, 84, "complete", 3,
            listOf(
                "Draft the Q3 roadmap note. Three themes, an owner for each, and what we are dropping this quarter.",
                "Keep the tone direct and send it to the leads before Friday.",
                "Add a line about the benchmark numbers.",
            ),
        )
        record("take-b", 27 * hour, 18, "complete", 0, listOf("Remind me to book the dentist and send the invoice to Marta."))
        record("take-c", 80 * hour, 46, "complete", 1, listOf("Thoughts on the onboarding flow. Keep the first screen to one decision."))
        // Library is gone: the same takes are rows of the one Notes list, each saying what to do next.
        app("history", appearance)
        compose.waitUntilIdling { compose.onAllNodesWithTextCount("Not transcribed yet") > 0 }
        capture("notes-list-audio-only", appearance)
        compose.onAllNodesWithText("Not transcribed yet").onFirst().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTextCount("Try again") > 0 }
        capture("audio-only-detail", appearance)
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.onAllNodesWithTextCount(text: String): Int =
        onAllNodesWithText(text, substring = true, ignoreCase = true).fetchSemanticsNodes().size

    @Test fun historyWhileRecordingLight() {
        seedNotes()
        app("history", "Light")
        compose.waitUntilIdling { compose.onAllNodesWithTextCount("Today") > 0 }
        compose.runOnIdle { studio.start(); studio.lock() }
        compose.waitUntilIdling { compose.onAllNodesWithTextCount("Recording locked") > 0 }
        compose.onNodeWithText("Stop").assertIsDisplayed()
        compose.onNodeWithText("Listening…").assertDoesNotExist()
        capture("history-recording", "Light")
        compose.runOnIdle { studio.cancel() }
    }

    @Test fun recorderHidesTheAppPanelWhileRecording() {
        app("studio", "Light")
        compose.onNodeWithContentDescription("Start recording").performClick()
        compose.onNodeWithText("Listening…").assertIsDisplayed()
        compose.onNodeWithTag("bar-panel-cue").assertDoesNotExist()
        compose.runOnIdle { studio.cancel() }
    }

    @Test fun historyListLight() = historyList("Light")
    @Test fun historyListDark() = historyList("Dark")
    @Test fun transcriptDetailLight() = transcriptDetail("Light")
    @Test fun transcriptDetailDark() = transcriptDetail("Dark")
    @Test fun studioLight() = studioStates("Light")
    @Test fun studioDark() = studioStates("Dark")
    @Test fun libraryLight() = library("Light")
    @Test fun libraryDark() = library("Dark")

    @Test fun headlinesNameTheStepAndPart() {
        val base = StudioState()
        assertEquals("Ready to record.", studioHeadline(org.robolectric.RuntimeEnvironment.getApplication(), base, true))
        assertEquals("Allow the microphone to begin.", studioHeadline(org.robolectric.RuntimeEnvironment.getApplication(), base, false))
        assertEquals("Listening…", studioHeadline(org.robolectric.RuntimeEnvironment.getApplication(), base.copy(phase = StudioPhase.RECORDING), true))
        assertEquals("Paused.", studioHeadline(org.robolectric.RuntimeEnvironment.getApplication(), base.copy(phase = StudioPhase.RECORDING, paused = true), true))
        val processing = base.copy(phase = StudioPhase.PROCESSING)
        assertEquals("Transcribing…", studioHeadline(org.robolectric.RuntimeEnvironment.getApplication(), processing, true))
        assertEquals("Transcribing 3 of 12", studioHeadline(org.robolectric.RuntimeEnvironment.getApplication(), processing.copy(chunk = 3, chunks = 12), true))
        assertEquals("Polishing 2 of 4", studioHeadline(org.robolectric.RuntimeEnvironment.getApplication(), processing.copy(stage = StudioStage.CLEANING, section = 2, sections = 4), true))
        assertEquals("Polishing…", studioHeadline(org.robolectric.RuntimeEnvironment.getApplication(), processing.copy(stage = StudioStage.CLEANING), true))
        assertEquals("Ready", studioHeadline(org.robolectric.RuntimeEnvironment.getApplication(), base.copy(phase = StudioPhase.READY), true))
    }

    @Test fun pinnedNotesComeFirstThenNewest() {
        val notes = listOf(
            TranscriptEntry(id = "old", createdAt = 1_000, text = "old note"),
            TranscriptEntry(id = "new", createdAt = 3_000, text = "new note"),
            TranscriptEntry(id = "pin", createdAt = 2_000, text = "pinned note", pinned = true),
        )
        val rows = NotesRows.overlay(notes, null)
        assertEquals(listOf("pin", "new", "old"), NotesRows.filter(rows, "").map { it.note!!.id })
        assertEquals(listOf("new"), NotesRows.filter(rows, "NEW").map { it.note!!.id })
    }

    @Test fun dayLabelsReadTodayYesterdayThenDate() {
        val today = LocalDate.of(2026, 10, 23)
        assertEquals("Today", historyDayLabel(org.robolectric.RuntimeEnvironment.getApplication(), today, today))
        assertEquals("Yesterday", historyDayLabel(org.robolectric.RuntimeEnvironment.getApplication(), today.minusDays(1), today))
        assertTrue(historyDayLabel(org.robolectric.RuntimeEnvironment.getApplication(), LocalDate.of(2026, 10, 12), today).contains("12"))
        assertTrue(historyDayLabel(org.robolectric.RuntimeEnvironment.getApplication(), LocalDate.of(2025, 10, 12), today).contains("2025"))
    }

    @Test fun recordingsNameTheirSyncState() {
        val base = VoiceRecording("a", 0, 16000, chunks = 3, frames = 16000L * 84, status = "complete")
        assertEquals("Not synced", recordingStateLabel(compose.activity, base))
        assertEquals("1 of 3 synced", recordingStateLabel(compose.activity, base.copy(syncedChunks = 1)))
        assertEquals("Synced", recordingStateLabel(compose.activity, base.copy(syncedChunks = 3)))
        assertEquals("Interrupted", recordingStateLabel(compose.activity, base.copy(status = "interrupted")))
        assertTrue(recordingMeta(compose.activity, base.copy(syncedChunks = 3)).startsWith("1:24 · "))
    }
}
