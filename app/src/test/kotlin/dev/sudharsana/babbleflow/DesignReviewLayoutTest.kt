package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.ChoiceListDialog
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.TopBarLiftState
import dev.sudharsana.babbleflow.ui.components.TopBarLiftedKey
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * The layout, alignment and sheet findings of the 0.32.0 design review (D-004 to D-019). Each test names the finding it pins and fails with that fix reverted.
 * Wrapped button labels, the Personal voice card, the Backup cards, the Insights empty state, the landscape Recorder, the top bar lift, sheet headings and
 * picker rows, the Usage and More pages, the connection editor and the delete dialogs are measured here; the Row to FlowRow swaps are pinned by a source scan at the end.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DesignReviewLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val cleanUsage = CleanUsageSinkRule()
    private val app get() = compose.activity
    private val key = MeetingTestSupport.key()
    private lateinit var history: TranscriptRepository

    @Before fun setup() {
        app.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "design-review-${UUID.randomUUID()}.db"), AesHistoryCipher { aes }))
        TranscriptRepository.createForTest(app, AesHistoryCipher { key })
        MeetingRuntime.createForTest(app, AesHistoryCipher { key })
        VoiceRecordingStore.createForTest(File(app.noBackupFilesDir, "drl-${UUID.randomUUID()}/voice-library"), AesHistoryCipher { key })
    }

    @After fun tearDown() { MeetingRuntime.resetForTest(); TranscriptRepository.resetForTest(); VoiceRecordingStore.resetForTest() }

    private fun barLifted(): Boolean = compose.onNode(SemanticsMatcher.keyIsDefined(TopBarLiftedKey), useUnmergedTree = true).fetchSemanticsNode().config[TopBarLiftedKey]

    // D-007

    @Test fun `wrapped button labels are centered`() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                BabbleFlowTheme(false) {
                    Column(Modifier.padding(24.dp)) {
                        PrimaryButton("Create encrypted backup file now", {}, Modifier.fillMaxWidth())
                        SecondaryButton("Restore from backup file today", {}, Modifier.fillMaxWidth())
                    }
                }
            }
        }
        for (label in listOf("Create encrypted backup file now", "Restore from backup file today")) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(label, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val result = layouts.single()
            assertTrue("$label must wrap at 2.0x in 320dp for this test to mean anything", result.lineCount > 1)
            assertEquals("Wrapped lines of $label sit on the button's center, not its left edge", TextAlign.Center, result.layoutInput.style.textAlign)
        }
    }

    // D-004

    @Test fun `the personal voice off card has vertical padding and no recording prompt above it`() {
        assumeTrue("Personal voice is not in this flavor", Distribution.personalVoice)
        compose.setContent { BabbleFlowTheme(false) { PersonalVoiceScreen(app) } }
        compose.waitForIdle()
        val text = compose.onNodeWithTag("personal-voice-off").assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.personal_voice_pick_title).uppercase()).assertDoesNotExist()
        val card = compose.onNodeWithTag("personal-voice-off").fetchSemanticsNode()
        // The tag sits inside the padding; the card draws the padding around it, so the text has room above and below inside its parent.
        val parent = card.parent!!.boundsInRoot
        val own = card.boundsInRoot
        val density = compose.density.density
        assertTrue("16dp above the text inside the card, was ${(own.top - parent.top) / density}dp", own.top - parent.top >= 16 * density - 1)
        assertTrue("16dp below the text inside the card, was ${(parent.bottom - own.bottom) / density}dp", parent.bottom - own.bottom >= 16 * density - 1)
        text.assertExists()
    }

    // D-006

    private class Keys(var value: String = "") : BackupKeyStore { override fun read() = value; override fun write(key: String) { value = key } }

    @Test fun `the voice archive card matches the backup file card in width and order`() {
        compose.setContent { BabbleFlowTheme(false) { Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp)) { VoiceArchiveSection(app, Keys()) } } }
        compose.waitForIdle()
        val button = compose.onNodeWithTag("archive-create-key").performScrollTo().fetchSemanticsNode().boundsInRoot
        val learn = compose.onNodeWithTag("archive-learn-more").performScrollTo().fetchSemanticsNode().boundsInRoot
        val summary = compose.onNodeWithText(app.getString(R.string.archive_summary)).fetchSemanticsNode().boundsInRoot
        assertEquals("The button fills the card like the backup file buttons", learn.width, button.width, 1f)
        assertTrue("The explanation comes first, then the button, then the Learn more link", summary.bottom <= button.top && button.bottom <= learn.top)
        compose.onNodeWithText(app.getString(R.string.archive_detail)).assertDoesNotExist()
    }

    // D-005

    @Config(qualifiers = "w412dp-h892dp-xhdpi")
    @Test fun `an empty Insights page keeps its four figures on one baseline and shows no zero comparison`() {
        compose.setContent { BabbleFlowApp(app, "insights", history) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("insight-time", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        val tops = listOf("insight-words", "insight-takes", "insight-time", "insight-saved").map {
            compose.onNodeWithTag(it, useUnmergedTree = true).fetchSemanticsNode()
        }
        val spoken = tops[2]
        assertNotEquals("The Spoken cell shows a short figure, not the wrapping words", app.getString(R.string.insx_fig_not_recorded), spoken.config[SemanticsProperties.Text].joinToString { it.text })
        assertEquals("Every figure sits on the same bottom line: " + tops.map { it.config[SemanticsProperties.Text].joinToString { t -> t.text } + "@" + it.boundsInRoot }, 1, tops.map { it.boundsInRoot.bottom.toInt() }.toSet().size)
        // Spoken and Saved both have nothing to work from, and both say so.
        compose.onAllNodes(hasContentDescription(app.getString(R.string.insx_fig_not_recorded)), useUnmergedTree = true).assertCountEquals(2)
        compose.onAllNodes(hasText("compared with", substring = true), useUnmergedTree = true).assertCountEquals(0)
    }

    // D-008

    @Config(qualifiers = "w891dp-h411dp-xhdpi")
    @Test fun `the Recorder keeps its mic and timer above the fold in landscape`() {
        shadowOf(app.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        app.saveConnection(profile, ""); app.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        val studio = StudioViewModel(app, history, { object : StudioAudioSource {
            override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) {}
            override fun stop() {}
            override fun cancel() {}
        } }, StudioSpeechProcessor { _, _ -> StudioText("x", language = "en") }, { route }, { true })
        compose.setContent { BabbleFlowApp(app, startScreen = "studio", repository = history, studioController = studio) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("record-button", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("recorder-panes", useUnmergedTree = true).assertExists()
        val page = compose.onNode(hasScrollAction()).fetchSemanticsNode().boundsInRoot
        val orb = compose.onNodeWithTag("record-button", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val timer = compose.onNodeWithText("0:00", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("The mic orb is inside the visible page without scrolling: orb bottom ${orb.bottom}, page bottom ${page.bottom}", orb.bottom <= page.bottom)
        assertTrue("The timer is inside the visible page without scrolling", timer.bottom <= page.bottom)
        assertTrue("The title stays on the left of the orb", compose.onNodeWithText("Ready to record.", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.right <= orb.left + 1)
    }

    // D-011

    private fun liftsOnScroll(route: String, ready: () -> Boolean) {
        val requests = MutableSharedFlow<String>(extraBufferCapacity = 1)
        compose.setContent { BabbleFlowApp(app, route, history, screenRequests = requests, topBarLift = TopBarLiftState()) }
        compose.waitUntilIdling { ready() && compose.onAllNodes(SemanticsMatcher.keyIsDefined(TopBarLiftedKey), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        assertFalse("flat at the top of $route", barLifted())
        compose.onNode(hasScrollAction()).performTouchInput { swipeUp() }
        compose.waitUntilIdling { barLifted() }
        assertTrue("scrolling $route lifts the bar", barLifted())
    }

    @Config(qualifiers = "w320dp-h400dp-xhdpi")
    @Test fun `Insights lifts the top bar when it scrolls`() = liftsOnScroll("insights") { compose.onAllNodesWithTag("insight-words", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }

    @Config(qualifiers = "w320dp-h400dp-xhdpi")
    @Test fun `the Recorder lifts the top bar when it scrolls`() = liftsOnScroll("studio") { compose.onAllNodesWithTag("record-button", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }

    @Config(qualifiers = "w320dp-h400dp-xhdpi")
    @Test fun `the Meeting recorder lifts the top bar when it scrolls`() = liftsOnScroll(Routes.MEETING) { compose.onAllNodes(hasScrollAction()).fetchSemanticsNodes().isNotEmpty() }

    // D-012

    private val isHeading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)

    @Test fun `the speakers and polishing sheets announce their title as a heading`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                FindSpeakersSheet(FindSheetUi("Stays on this phone", packReady = true, hasSpeakerStep = true, chargingOffer = false), {}, {}, {}, {}, {})
            }
        }
        compose.waitUntilIdling { compose.onAllNodesWithTag("find-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNode(isHeading and hasText(app.getString(R.string.meeting_find_title))).assertExists()
    }

    @Test fun `the polishing model sheet announces the model name as a heading`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                PolishingModelSheet(app, PolishingRow(LocalPolishModels.GEMMA_4_E2B, LocalPolishSpeed.FASTEST, false, PolishingRowState.Installed(false)), {}, {})
            }
        }
        compose.waitUntilIdling { compose.onAllNodesWithTag("polishing-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNode(isHeading and hasText(LocalPolishModels.GEMMA_4_E2B.displayName)).assertExists()
    }

    private val isRadio = SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.RadioButton)

    private fun pickerHasNoRadios(step: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent { BabbleFlowTheme(false) { step() } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("choice-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onAllNodes(hasClickAction()).assertAny(hasClickAction())
        compose.onAllNodes(isRadio).assertCountEquals(0)
    }

    @Test fun `the add a polishing step picker draws no radio circles`() = pickerHasNoRadios { AddPolishStep(app, {}, {}) }

    @Test fun `the add a speaker step picker draws no radio circles`() = pickerHasNoRadios { AddSpeakerStep(app, {}, {}) }

    // D-017

    @Config(qualifiers = "w320dp-h320dp-xhdpi")
    @Test fun `a sheet cut by its edge shows a scroll cue and the last row can be reached whole`() {
        val items = (1..14).map { "id$it" to "Provider $it" }
        compose.setContent { BabbleFlowTheme(false) { ChoiceListDialog("Add a connection", items, "", {}, {}, plain = true) } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("choice-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithTag("sheet-scroll-cue", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Provider 14").performScrollTo()
        repeat(3) { compose.onNodeWithTag("choice-sheet").performTouchInput { swipeUp() } }
        compose.waitForIdle()
        compose.onNodeWithText("Provider 14").assertIsDisplayed()
        compose.onNodeWithTag("sheet-scroll-cue", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun `the connection editor keeps its long explanation behind Learn more`() {
        val preset = offeredPresets.first { it.kind == ConnectionKind.OPENAI_COMPATIBLE }
        compose.setContent { BabbleFlowTheme(false) { ConnectionEditor(app, null, preset, { _, _ -> }, {}) } }
        compose.waitForIdle()
        compose.onNodeWithTag("connection-will-it-work", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("audio/transcriptions", substring = true).assertDoesNotExist()
    }

    // D-016

    @Test fun `the More page draws no lone section badge`() {
        compose.setContent { BabbleFlowTheme(false) { MoreSettingsScreen(app, app.appPrefs(), 0, history, emptyList()) {} } }
        compose.onAllNodesWithTag("section-badge", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test fun `Usage leaves out the fixed Your server and This phone cards while they hold no calls`() {
        compose.setContent { BabbleFlowTheme(false) { UsageScreen(app) } }
        compose.waitUntilIdling { compose.onAllNodesWithText(app.getString(R.string.l10n_set_usage_no_calls)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(app.getString(R.string.l10n_fin_b_your_server).uppercase()).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.l10n_fin_b_this_phone).uppercase()).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.l10n_set_usage_recent_calls).uppercase()).assertExists()
    }

    // D-019

    @Test fun `the meeting delete dialog arms its Delete button only after the double tap timeout`() {
        val id = "m" + UUID.randomUUID().toString().take(8)
        val repo = TranscriptRepository.get(app)
        VoiceRecordingStore.get(app).let { r -> r.create(id, 16000); r.append(id, ByteArray(9600)); r.modify(id) { it.copy(status = "complete") } }
        runBlocking { repo.save(TranscriptEntry(id = id, text = "meeting words", recordingId = id), repo.policy()) }
        MeetingRuntime.get(app).putMeeting(MeetingRecord(id, MeetingStatus.RECORDED, updatedAt = 5), runBlocking { repo.policy() }.epoch)
        compose.setContent { BabbleFlowTheme(false) { MeetingViewScreen(app, id) {} } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("meeting-view-more").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("meeting-view-more").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("meeting-view-delete").fetchSemanticsNodes().isNotEmpty() }
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("meeting-view-delete").performClick()
        compose.mainClock.advanceTimeByFrame()
        // Let the recording facts load off the main thread without the composition clock moving, then draw one frame: the button is not armed yet.
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(25) }
        compose.mainClock.advanceTimeByFrame()
        compose.onNode(hasText("Delete") and hasClickAction()).assertIsNotEnabled()
        compose.mainClock.advanceTimeBy(1_000)
        compose.mainClock.autoAdvance = true
        compose.waitUntilIdling { compose.onAllNodes(hasText("Delete") and hasClickAction() and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    }

    // Source scan: swaps that no layout measurement in a 320dp window can tell from the old code without a device

    private fun source(name: String) = File("src/main/kotlin/dev/sudharsana/babbleflow/$name").readText()

    @Test fun `list chevrons all use KeyboardArrowRight`() {
        for (file in listOf("StudioScreen.kt", "HistoryScreen.kt", "DictationBreakdown.kt", "HomeScreen.kt")) {
            assertFalse("$file draws a list chevron with ArrowForward", source(file).contains("ArrowForward"))
        }
    }

    @Test fun `button pairs and chip groups wrap in a FlowRow`() {
        assertTrue(source("ServerScreen.kt").contains("FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {\n                    listOf(R.string.l10n_srv_chip_large"))
        assertTrue(source("PairSetup.kt").contains("FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {\n                SecondaryButton(stringResource(R.string.pair_setup_download)"))
        assertTrue(source("HistorySettingsScreen.kt").contains("FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {\n                TextButton({ confirming = true }"))
        assertTrue(source("TextTools.kt").contains("FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {\n                        TextAction({ TranscriptActions.copy(c, result) })"))
        assertTrue(source("SpeechJobsSection.kt").contains("FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {\n                        TextAction({ exporting = id;"))
    }

    @Test fun `heatmap cells meet the 48dp touch target`() {
        assertTrue(source("InsightsExtras.kt").contains("Modifier.weight(1f).heightIn(min = 48.dp).clip(shape)"))
    }
}
