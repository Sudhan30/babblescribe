package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.rules.ActivityScenarioRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * The whole app on a synthetic, populated phone, driven screen by screen. Shared by the layout audit and the touch target sweep so both look at the
 * same screens: [walk] opens each in turn and hands it, and each pop-up that opens from it, to the caller.
 *
 * Old route names such as `flow` and `models` now open a Settings step when they come from outside, so the inner screens are reached by tapping, as a
 * user does. A pop-up is its own window; [walk] checks that one really opened before it hands the surface over.
 */
internal class AuditApp(
    private val compose: AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>,
    private val dark: Boolean, private val scale: Float, private val populated: Boolean,
) {
    private val c get() = compose.activity
    private var route by mutableStateOf(Routes.HOME)
    private var generation by mutableIntStateOf(0)
    private var shareSheet by mutableStateOf(false)
    private var meetingShown by mutableStateOf<MeetingResult?>(null)
    /** The "stopped early" text the phone shows with Continue and Finish while a meeting waits in the sweep; null for every other state. */
    private var meetingInterrupted by mutableStateOf<String?>(null)
    /** The note id of the Meeting view being shown alone; null for every other state. */
    private var meetingViewShown by mutableStateOf<String?>(null)
    /** The cipher of this walk's stores, so the Meeting view's own stores (it reads the shared ones) can be made on demand. */
    private var cipher: AesHistoryCipher? = null
    private var meetingStoresMade = false
    private var history: TranscriptRepository? = null
    private var lastMonthSeeded = false

    /** The name of this configuration, for the output folder. */
    val name: String get() = "${if (dark) "dark" else "light"}-${c.resources.configuration.screenWidthDp}x${c.resources.configuration.screenHeightDp}-$scale-${if (populated) "populated" else "empty"}"

    fun restore() { VoiceRecordingStore.resetForTest(); UsageSinks.resetForTest(); BrowserPanel.resetForTest(); if (meetingStoresMade) { MeetingRuntime.resetForTest(); TranscriptRepository.resetForTest(); meetingStoresMade = false } }

    fun start() {
        // The editor shows Get a key only when a browser panel exists; Robolectric has none, so name one (nothing is ever opened).
        BrowserPanel.findBrowser = { "com.example.browser" }
        // The usage log is a process wide singleton. One left by an earlier test in the same JVM shows rows on the Usage screen and changes what the audit finds.
        // Wait for the application's own startup work first: its usage thread could otherwise build a sink right after this reset.
        awaitStartupStamp(c)
        UsageSinks.resetForTest()
        c.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").putString("appearance", if (dark) "Dark" else "Light").commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = AesHistoryCipher { key }
        this.cipher = cipher
        val history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "audit-${UUID.randomUUID()}.db"), cipher))
        this.history = history
        val recordings = VoiceRecordingStore.createForTest(File(c.cacheDir, "audit-recordings-${UUID.randomUUID()}"), cipher)
        if (populated) populate(history, recordings)
        // The font scale is the activity's real configuration (`@Config(fontScale = ...)` on the test), not a fake LocalDensity: a dialog or a sheet is its
        // own window with its own density, and a faked scale never reaches it (design finished look, Q7).
        assertEquals("The test must set @Config(fontScale = $scale)", scale, c.resources.configuration.fontScale)
        compose.setContent {
            // The share sheet lives in its own activity, over another app. Here it stands alone, so no screen of this app sits behind it and gets judged as part of it.
            // The Meeting screen after a save needs a finished recording in the studio's state, which a walk cannot make; it stands alone, like the share sheet.
            // It sits on the page background the app's own Scaffold gives every route, so dark colours are judged on a dark page.
            val done = meetingShown
            if (done != null) BabbleFlowTheme(dark) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    MeetingContent(MeetingUi(spaceLine = "About 3 h 40 min of space", finished = done, note = done.message, interrupted = meetingInterrupted))
                }
            }
            else if (meetingViewShown != null) BabbleFlowTheme(dark) {
                // The Meeting view is reached by tapping a meeting row, which the walk's own history cannot hold (the view reads the shared stores), so it stands alone on the page background.
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    MeetingViewScreen(c, checkNotNull(meetingViewShown), onBack = {}, backDescription = "Back to notes", navigate = {})
                }
            }
            else if (!shareSheet) key(route, generation) { BabbleFlowApp(c, route, history) }
            else BabbleFlowTheme(dark) {
                ShareSheet(c, 2, 0, 120_000L, false, { _, _ -> }, { shareSheet = false }, FakeShareFacts(languages = listOf("ta", "en")))
            }
        }
    }

    private fun populate(history: TranscriptRepository, recordings: VoiceRecordingStore) {
        val model = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
        ModelDownloader.modelDir(c, model).apply {
            mkdirs(); File(this, "base-tokens.txt").writeText("a 0")
            File(this, "base-encoder.int8.onnx").writeText("fixture"); File(this, "base-decoder.int8.onnx").writeText("fixture")
        }
        c.appPrefs().edit().putString("model_name", model.archive).putBoolean("use_local", true)
            .putBoolean("asked_recording_notifications", true).putBoolean("provider_profiles_migrated", true).commit()
        // One speech connection in the flow, so the flow screen has a step to open.
        c.saveConnection(ProviderProfile("alpha", "Alpha", "speech", "transcription", "https://alpha.example.com/v1", "model-alpha", allowNoKey = true), "")
        SpeechFlows.save(c, SpeechFlow(steps = listOf(FlowStep("alpha", addedAt = 1, model = "model-alpha"))))
        shadowOf(c.application).grantPermissions(android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.POST_NOTIFICATIONS)
        recordings.create("audit-take", 16000)
        recordings.append("audit-take", ByteArray(32000))
        recordings.text("audit-take", 0, StudioText("A synthetic saved recording with words to review."))
        recordings.update(recordings.get("audit-take").copy(status = "complete"))
        // A take with no note: Notes shows it as a row of its own and it opens as the audio only page.
        recordings.create("audit-take-only", 16000)
        recordings.append("audit-take-only", ByteArray(32000))
        runBlocking {
            repeat(12) { index ->
                val text = ("This is a synthetic sample paragraph for reviewing long notes and their controls.\n\n").repeat(20)
                history.save(TranscriptEntry(id = "audit-$index", createdAt = maxOf(java.time.LocalDate.now().with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY)).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(), System.currentTimeMillis() - index * 3600000L),
                    text = text, original = "Original recognition.\n$text", title = "A sample note with a longer title to exercise wrapping and editing $index",
                    durationMs = 83000, recordingId = if (index == 0) "audit-take" else null, pinned = index == 1,
                    languages = setOf("en"), recognitionMs = 2300, textProcessingMs = 1200), history.policy())
            }
        }
    }

    /**
     * Scrolls the Notes list to the row tagged [tag]. The rows come from stores read on another thread and the join with the audio index lands later, so right
     * after a screen opens the list may be empty or hold only part of the rows, and scrolling to the tag then fails with "No node found". Wait until the scroll
     * finds it, idling the paused main looper on every poll, within the shared wall-clock budget.
     */
    private fun scrollToAuditRow(tag: String) = compose.waitUntilIdling {
        runCatching { compose.onAllNodes(hasScrollAction())[0].performScrollToNode(hasTestTag(tag)) }.isSuccess
    }

    /**
     * Scrolls the Notes list to the first seeded note, once the audio index has joined. Until then the list shows note rows only; the row keeps its item
     * identity across the join (`NotesRows.identity`), but its content and its target change (a meeting opens the Meeting view, not the note page), so the tap
     * waits for the final state. The row under its final tag (`swipe-take:audit-take`, tagged by SwipeToPinRow) exists only after the join, so waiting for it
     * proves exactly that; the idle waits let the rows that were just added finish their fade in.
     */
    private fun scrollToFirstAuditNote() {
        scrollToAuditRow("swipe-take:audit-take")
        compose.waitForIdle()
        scrollToAuditRow("transcript-audit-0")
        compose.waitForIdle()
    }

    /** A screen reached from [start] by tapping each of [taps] in turn. */
    private class Visit(val name: String, val start: String, val taps: List<String> = emptyList(), val prepare: () -> Unit = {}, val then: () -> Unit = {})

    private fun open(visit: Visit) {
        visit.prepare()
        compose.runOnIdle { route = visit.start; generation++; shareSheet = false; meetingShown = null; meetingInterrupted = null; meetingViewShown = null }
        compose.waitForIdle()
        visit.taps.forEach { compose.onNodeWithText(it).performScrollTo().performClick(); compose.waitForIdle() }
        visit.then()
    }

    /**
     * A finished meeting with two speakers and a few turns, for the Meeting view. That screen reads the shared stores, not the walk's own, so they are made here.
     */
    private fun seedMeetingView() {
        // Each pop-up of the visit opens on a fresh copy of the screen and runs this again; the stores are made once per walk.
        if (meetingStoresMade) return
        val cipher = checkNotNull(cipher)
        val repo = TranscriptRepository.createForTest(c, cipher)
        meetingStoresMade = true
        val meetings = MeetingRuntime.createForTest(c, cipher)
        val recordings = VoiceRecordingStore.get(c)
        recordings.create(MEETING_VIEW_ID, 16000); recordings.append(MEETING_VIEW_ID, ByteArray(9600)); recordings.modify(MEETING_VIEW_ID) { it.copy(status = "complete") }
        val epoch = runBlocking {
            repo.save(TranscriptEntry(id = MEETING_VIEW_ID, text = "Plain meeting words", recordingId = MEETING_VIEW_ID, source = "meeting", title = "Planning the quarter with the whole team"), repo.policy())
            repo.policy().epoch
        }
        meetings.putMeeting(MeetingRecord(MEETING_VIEW_ID, MeetingStatus.READY, updatedAt = 5, names = mapOf("p1" to mapOf("A" to "Priya"))), epoch)
        meetings.putPass(MEETING_VIEW_ID, SpeakerPass("p1", 1, speakers = listOf(SpeakerInfo("A", "s0", 50_000), SpeakerInfo("B", "s1", 30_000)),
            segments = List(14) { SpeakerSegment(if (it % 2 == 0) "A" else "B", it * 6_000L, it * 6_000L + 5_000, "This is a synthetic turn number $it with enough words to wrap onto a second line on a narrow phone.") }), epoch, emptySet())
    }

    private fun showMeetingView() { compose.runOnIdle { meetingViewShown = MEETING_VIEW_ID }; compose.awaitTag("meeting-view-dock") }

    private fun seedLastMonth() {
        if (!populated || lastMonthSeeded) return
        lastMonthSeeded = true
        val zone = java.time.ZoneId.systemDefault()
        val day = java.time.LocalDate.now().withDayOfMonth(1).minusDays(15)
        val repo = checkNotNull(history)
        runBlocking {
            repeat(4) { index ->
                val text = "A synthetic sentence from last month for the recap. ".repeat(30 + index)
                repo.save(TranscriptEntry(id = "audit-recap-$index", createdAt = day.minusDays(index.toLong()).atTime(9, 0).atZone(zone).toInstant().toEpochMilli(),
                    text = text, original = text, durationMs = 61000, languages = setOf("en")), repo.policy())
            }
        }
    }

    /** What a new install sees: no model, no connection, no stored speech choice, so Home opens the First Run flow. */
    private fun unconfigure() {
        // Written straight to the prefs: Connections.remove reaches for the Keystore, which a JVM test does not have.
        c.appPrefs().edit().remove(FirstRun.KEY).remove("model_name").remove("selected_speech_profile").remove(Connections.KEY).remove("server_url")
            .putBoolean("server_enabled", false).putBoolean("use_local", false).commit()
        assertTrue("First Run must be needed for this visit", FirstRun.needed(c, c.appPrefs()))
    }

    private fun visits(): List<Visit> = listOf(Routes.HOME, Routes.HISTORY, Routes.PERSONAL_VOICE, Routes.SETTINGS, Routes.SPEECH, Routes.POLISHING, Routes.WRITING,
        Routes.TYPING, Routes.MORE, Routes.PROVIDERS, Routes.SERVER, Routes.BACKUP, Routes.SETUP, Routes.STUDIO, Routes.INSIGHTS,
        Routes.LICENCES, Routes.USAGE).map { Visit(it, it) } + listOf(
        Visit(Routes.ADVANCED, Routes.SETTINGS, listOf("Advanced")),
        Visit(Routes.FLOW, Routes.SETTINGS, listOf("Advanced", "Speech flow")), Visit(Routes.MODELS, Routes.SETTINGS, listOf("Advanced", "Models on this phone")),
        Visit(Routes.SPEAKER_FLOW, Routes.SETTINGS, listOf("Advanced", "Speaker labels")),
        Visit(Routes.POLISH_FLOW, Routes.SETTINGS, listOf("Advanced", "Polishing flow")),
        Visit(Routes.SNIPPETS, Routes.TYPING, listOf(c.getString(R.string.snippets_title))),
    ) + (if (populated) listOf(Visit(AUDIO_ONLY, Routes.HISTORY, then = {
        // The audio only take comes from the audio index, which joins the list after the notes are on screen.
        scrollToAuditRow("take-audit-take-only")
        compose.waitForIdle()
        compose.onNodeWithTag("take-audit-take-only").performScrollTo().performClick()
        compose.awaitTag("audio-only-detail")
    }), Visit(MEETING_VIEW, Routes.HOME, prepare = ::seedMeetingView, then = { showMeetingView() })) else emptyList()) + listOf(
        // The recap card needs a month or a year behind it, so last month's notes are added here, after the visits that count this week's.
        Visit(RECAP_CARD, Routes.INSIGHTS, prepare = ::seedLastMonth, then = {
            if (populated) { compose.awaitTag("insight-period-recap"); compose.onNodeWithTag("insight-period-recap").performScrollTo(); compose.waitForIdle() }
        }),
        Visit(Routes.RECAP, Routes.RECAP, prepare = ::seedLastMonth, then = { compose.awaitTag(if (populated) "recap-picture" else "recap-empty") }),
        // Last: it removes the connection and the stored choice the other visits need.
        Visit(FIRST_RUN, Routes.HOME, prepare = ::unconfigure, then = { compose.awaitTag("first-run-card-phone") }),
    )

    /** The pop-ups that open from [visit]: a name and the taps that open it. Each runs on a fresh copy of the screen, so one never sits on another. */
    private fun popups(visit: Visit): List<Pair<String, () -> Unit>> = when (visit.name) {
        Routes.FLOW -> if (populated) listOf(
            "flow-step-dialog" to { compose.onAllNodes(SemanticsMatcher("opens a step") { it.config.getOrNull(SemanticsActions.OnClick)?.label?.startsWith("Change the model of") == true })[0].performScrollTo().performClick() },
            "flow-add-picker" to { compose.onNodeWithText("Add a connection").performScrollTo().performClick() },
        ) else emptyList()
        Routes.LICENCES -> listOf("licences-third-party-notice" to {
            compose.onNodeWithTag("legal-row-litertlm-THIRD_PARTY_NOTICE.txt").performScrollTo().performClick()
            compose.awaitTag("legal-text-list")
        })
        Routes.TYPING -> listOf("typing-size-dialog" to { compose.onNodeWithText("Size and position").performScrollTo().performClick() })
        Routes.MORE -> listOf("more-privacy-dialog" to { compose.onNodeWithText("Privacy").performScrollTo().performClick() })
        Routes.PROVIDERS -> listOf("connection-editor-guided" to {
            // Groq has a key page, so the editor shows the Get a key and Paste key row.
            compose.onNodeWithText("Add a connection").performScrollTo().performClick(); compose.waitForIdle()
            compose.onNodeWithText("Groq").performClick(); compose.waitForIdle()
            compose.waitUntilIdling { compose.onAllNodesWithText("Paste key").fetchSemanticsNodes().isNotEmpty() }
        })
        Routes.SPEECH -> if (!populated) listOf(
            "guided-speech-list" to {
                compose.onNodeWithText("My cloud key").performScrollTo().performClick()
                compose.awaitTag("choice-sheet")
            },
            "plain-key-form" to {
                compose.onNodeWithText("My cloud key").performScrollTo().performClick()
                compose.onNodeWithText("Groq").performScrollTo().performClick()
                compose.waitUntilIdling { compose.onAllNodesWithText("Continue").fetchSemanticsNodes().isNotEmpty() }
            },
            "guided-speech-confirm" to {
                compose.onNodeWithText("My cloud key").performScrollTo().performClick()
                compose.onNodeWithText("Groq").performScrollTo().performClick()
                compose.onNodeWithText("API key").performTextInput("gsk_test_12345")
                compose.onNodeWithText("Continue").performScrollTo().performClick()
                compose.waitUntilIdling { compose.onAllNodesWithText("Use for dictation").fetchSemanticsNodes().isNotEmpty() }
            },
            "guided-server-code" to {
                compose.onNodeWithText("My GPU server").performScrollTo().performClick()
                compose.awaitTag("guided-server-code-field")
            },
        ) else emptyList()
        Routes.HOME -> listOf("share-sheet" to { compose.runOnIdle { shareSheet = true }; compose.awaitTag("share-sheet") })
        else -> emptyList()
    }

    /** Follow-on surfaces reached from a visit: the First Run model step (by tapping) and the saved and the interrupted Meeting screen (each stood alone). Each runs on a fresh copy of the screen. */
    private fun steps(visit: Visit): List<Pair<String, () -> Unit>> = when (visit.name) {
        FIRST_RUN -> listOf("first-run-model" to { compose.onNodeWithTag("first-run-card-phone").performScrollTo().performClick(); compose.waitForIdle() })
        // The nine detail sections of Insights sit behind one closed row. Open it, once at its own edge and once at the bottom of the page, so they stay audited.
        Routes.INSIGHTS -> {
            fun openDetails() {
                // The page first draws from an empty history and is rebuilt when the notes arrive from another thread. A tap made before that rebuild can land on a row that
                // has moved off screen and is lost, so wait for the figures of the whole history, as the walk does, before scrolling to the row.
                awaitInsightsLoaded()
                compose.awaitTag("insight-more-details"); compose.onNodeWithTag("insight-more-details").performScrollTo().performClick(); compose.waitForIdle()
                // The processing section is the one detail section that is always there (also with no notes), so a row that did not open fails the walk here.
                compose.awaitTag("insight-speech-wait")
            }
            listOf(
                INSIGHTS_DETAILS to { openDetails() },
                INSIGHTS_DETAILS_BOTTOM to {
                    openDetails()
                    compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange), useUnmergedTree = true).fetchSemanticsNodes()
                        .firstOrNull { it.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0 }?.let { node ->
                            compose.runOnIdle {
                                val range = node.config[SemanticsProperties.VerticalScrollAxisRange]
                                node.config[SemanticsActions.ScrollBy].action?.invoke(0f, range.maxValue() - range.value())
                            }
                        }
                },
            )
        }
        // The More menu is a window over the page; it holds Delete meeting.
        MEETING_VIEW -> listOf(MEETING_VIEW_MORE to {
            showMeetingView()
            compose.onNodeWithTag("meeting-view-more").performClick()
            compose.waitUntilIdling { compose.onAllNodesWithTag("meeting-view-delete").fetchSemanticsNodes().isNotEmpty() }
        })
        Routes.HOME -> listOf(
            MEETING_SAVED to { compose.runOnIdle { meetingShown = MeetingResult("audit-meeting", 3_600_000L, MeetingStatus.RECORDED, "Meeting saved on this phone · 60 min", true) }; compose.awaitTag("meeting-open") },
            MEETING_INTERRUPTED to { compose.runOnIdle { meetingShown = MeetingResult("audit-meeting", 3_600_000L, MeetingStatus.INTERRUPTED, "Microphone interrupted; the captured audio has been kept.", true); meetingInterrupted = "42 min kept" }; compose.awaitTag("meeting-finish") },
        )
        else -> emptyList()
    }

    /** A pop-up is its own window and takes its density from its own context. Every text on screen, in every window, must be laid out at the scale under test. */
    private fun assertEveryWindowHasTheScale(surface: String) {
        val scales = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes().flatMap { node ->
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
            layouts.map { it.layoutInput.density.fontScale }
        }.toSet()
        assertTrue("$surface is laid out at font scale $scales, not $scale", scales.all { it == scale })
    }

    /** Waits until Insights shows the figures of the whole seeded history (12 notes, or the empty state with no history), not the page it draws before the notes load. */
    private fun awaitInsightsLoaded() = compose.waitUntilIdling {
        // With no notes the page shows its empty state and no figures.
        if (!populated) compose.onAllNodesWithTag("insights-empty-record", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        else compose.onAllNodesWithTag("insight-takes", useUnmergedTree = true).fetchSemanticsNodes().any { node ->
            node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == "12" }
        }
    }

    /**
     * Opens every screen and pop-up in turn and calls [onSurface] with the surface name (stable, used in allow lists) and a file name (unique, used for
     * pictures). The surface is settled and, for a pop-up, known to be a window over its screen.
     */
    fun walk(onSurface: (surface: String, file: String, rootTag: String?) -> Unit) {
        fun here(surface: String, file: String) { ScreenCapture.settle(compose); assertEveryWindowHasTheScale(surface); onSurface(surface, file, null) }
        visits().forEach { visit ->
            val target = visit.name
            open(visit)
            compose.mainClock.advanceTimeBy(1000)
            if (target == Routes.INSIGHTS) awaitInsightsLoaded()
            here(target, target)
            val scrollables = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange), useUnmergedTree = true).fetchSemanticsNodes()
            scrollables.firstOrNull { it.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0 }?.let { node ->
                compose.runOnIdle {
                    val range = node.config[SemanticsProperties.VerticalScrollAxisRange]
                    node.config[SemanticsActions.ScrollBy].action?.invoke(0f, range.maxValue() - range.value())
                }
                here(target, "$target-bottom")
            }
            if (target == Routes.HISTORY && populated) {
                // The list is lazy and was just scrolled to its end, so the first row is not composed until it is scrolled back into reach.
                scrollToFirstAuditNote()
                compose.awaitTag("transcript-audit-0")
                compose.onNodeWithTag("transcript-audit-0").performScrollTo().performClick()
                compose.waitUntilIdling { compose.onAllNodesWithText("Transcribe again").fetchSemanticsNodes().isNotEmpty() }
                here("note", "transcript-detail")
                // The two technical cards are one closed section at the bottom of the page; it is drawn closed, then open.
                compose.onNodeWithText("Details").performScrollTo().assertIsDisplayed()
                compose.onAllNodesWithText("Show original").assertCountEquals(0)
                here("note", "transcript-detail-bottom")
                compose.onNodeWithText("Details").performClick()
                compose.waitUntilIdling { compose.onAllNodesWithText("Show original").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Show original").performScrollTo().assertIsDisplayed()
                here("note", "transcript-detail-details")
                compose.onNodeWithText("Transcribe again").assertIsDisplayed().performClick()
                compose.waitUntilIdling { compose.onAllNodesWithTag("transcribe-again-sheet").fetchSemanticsNodes().isNotEmpty() }
                here("transcribe-again-sheet", "transcribe-again-dialog")
                // The Tools sheet and the More options menu are windows over the note page; each is reached from a freshly opened note.
                listOf("note-tools-sheet" to "dock-tools", "note-more-menu" to "note-more").forEach { (surface, tag) ->
                    open(visit)
                    scrollToFirstAuditNote()
                    compose.awaitTag("transcript-audit-0")
                    compose.onNodeWithTag("transcript-audit-0").performScrollTo().performClick()
                    compose.awaitTag(tag)
                    compose.onNodeWithTag(tag).performClick()
                    compose.waitUntilIdling { compose.onAllNodesWithTag(if (surface == "note-tools-sheet") "note-tools-sheet" else "menu-delete").fetchSemanticsNodes().isNotEmpty() }
                    here(surface, surface)
                }
                // Save is drawn only once the note has an edit, so the page is drawn again after one.
                open(visit)
                scrollToFirstAuditNote()
                compose.awaitTag("transcript-audit-0")
                compose.onNodeWithTag("transcript-audit-0").performScrollTo().performClick()
                compose.awaitTag("transcript-text")
                compose.onNodeWithTag("transcript-text").performTextReplacement("An edited sample note.")
                compose.awaitTag("note-save")
                here("note", "transcript-detail-edited")
            }
            popups(visit).forEach { (surface, openIt) ->
                open(visit)
                openIt()
                ScreenCapture.settle(compose)
                assertEveryWindowHasTheScale(surface)
                assertTrue("$surface did not open a window over $target", ScreenCapture.windows(c.window.decorView).size > 1)
                // A scoped audit that finds no root would check nothing and pass, so a missing or renamed tag fails the walk here.
                POPUP_ROOTS[surface]?.let { compose.onNodeWithTag(it, useUnmergedTree = true).assertExists() }
                onSurface(surface, surface, POPUP_ROOTS[surface])
            }
            steps(visit).forEach { (surface, openIt) ->
                open(visit)
                openIt()
                compose.mainClock.advanceTimeBy(1000)
                here(surface, surface)
            }
        }
    }

    companion object {
        /** Pop-ups that are audited alone: the test tag of the pop-up's own root. The screen behind is audited under its own surface name. */
        private val POPUP_ROOTS = mapOf("licences-third-party-notice" to "legal-text-dialog")
        private const val AUDIO_ONLY = "audio-only-note"
        private const val RECAP_CARD = "insights-recap-card"
        private const val FIRST_RUN = "first-run"
        private const val MEETING_VIEW = "meeting-view"
        private const val MEETING_VIEW_MORE = "meeting-view-more-menu"
        private const val MEETING_VIEW_ID = "audit-meeting-view"
        private const val MEETING_SAVED = "meeting-saved"
        private const val MEETING_INTERRUPTED = "meeting-interrupted"
        private const val INSIGHTS_DETAILS = "insights-details"
        private const val INSIGHTS_DETAILS_BOTTOM = "insights-details-bottom"

        /** The newest screens. A walk that never reached one of them has silently stopped auditing it, so both tests assert these were visited. */
        fun newScreens(populated: Boolean): Set<String> =
            setOf(Routes.ADVANCED, Routes.RECAP, RECAP_CARD, FIRST_RUN, "first-run-model", "share-sheet", "connection-editor-guided", MEETING_SAVED, MEETING_INTERRUPTED, INSIGHTS_DETAILS, INSIGHTS_DETAILS_BOTTOM) + (if (populated) setOf(AUDIO_ONLY, MEETING_VIEW, MEETING_VIEW_MORE) else setOf("plain-key-form"))
    }
}
