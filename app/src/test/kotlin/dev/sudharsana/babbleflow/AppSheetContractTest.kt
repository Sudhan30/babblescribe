package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.components.ChoiceListDialog
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Dismissing a sheet only closes it (docs/designs/finished-look.md, Part 3). A swipe down, a tap on the scrim and Back all reach the sheet's
 * `onDismiss`, so a sheet whose dismiss confirmed, sent or started something would act on a gesture the user never meant as a yes.
 *
 * The test finds every `AppSheet(` use in the app by scanning the sources, and fails until each one has a harness here. Each harness shows the
 * real sheet with every non dismiss callback wired to [fired]; the test then dismisses it three ways and asserts nothing in [fired] ran.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppSheetContractTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class Harness(
        /** The composable that holds the `AppSheet(` call, as the scan names it. */
        val owner: String,
        val tag: String,
        val show: @Composable (c: android.content.Context, onDismiss: () -> Unit, fired: (String) -> Unit) -> Unit,
        /** Extra proof that nothing outside the callbacks ran, for a sheet that has none to inject. */
        val untouched: () -> Boolean = { true },
    )

    private val harnesses = listOf(
        Harness("FindSpeakersSheet", "find-sheet", { _, close, fired ->
            FindSpeakersSheet(
                FindSheetUi("Stays on this phone", packReady = true, hasSpeakerStep = true, chargingOffer = true),
                onStart = { fired("start:$it") }, onWhenCharging = { fired("charging") }, onGetPack = { fired("pack") }, onPlain = { fired("plain") }, onDismiss = close,
            )
        }),
        Harness("ConfirmSendHost", "confirm-sheet", { c, close, _ ->
            // Its send is the pass runtime, so the proof is that no pass was queued (checked below).
            ConfirmSendHost(c, "contract-note", 600_000, ConfirmKind.PLAIN, resume = false, chargedProvider = "Provider", onClose = close)
        }, untouched = { !MeetingPassRuntime.state.value.running && MeetingPassRuntime.take() == null }),
        Harness("PolishingModelSheet", "polishing-sheet", { c, close, fired ->
            PolishingModelSheet(
                c, PolishingRow(LocalPolishModels.GEMMA_4_E2B, LocalPolishSpeed.FASTEST, false, PolishingRowState.Installed(false)),
                onDismiss = close, onRemove = { fired("remove") },
            )
        }),
        Harness("ChoiceListDialog", "choice-sheet", { _, close, fired ->
            ChoiceListDialog("Pick one", listOf("a" to "Alpha", "b" to "Beta"), "a", onSelect = { fired("select:$it") }, onClose = close)
        }),
        Harness("ModelStepDialog", "step-sheet", { c, close, fired ->
            val connection = ProviderProfile("x", "Xservice", "speech", "transcription", "https://x.example.com/v1", "m").toConnection()
            ModelStepDialog(c, connection, Task.SPEECH, "Choose a model", "m", "auto", "Save", onDismiss = close, onConfirm = { m, l -> fired("confirm:$m:$l") })
        }),
        Harness("PreferencesDialog", "prefs-sheet", { c, close, fired ->
            PreferencesDialog(c, c.appPrefs(), "languages", openLicences = { fired("licences") }, openModels = { fired("models:$it") }, close = close)
        }, untouched = { !compose.activity.appPrefs().contains(TranscriptionLanguages.PREF_KEY) }),
        Harness("TranscribeAgainSheetFor", "transcribe-again-sheet", { c, close, fired ->
            // Its send is onRun: a dismissal must never reach it.
            TranscribeAgainSheetFor(c, VoiceRecording("rec-1", 1_700_000_000_000, 16000, frames = 16000L * 270, status = "complete"), "studio", close, { fired("run") })
        }),
        // Its Start is the intake: a dismissal must never reach it.
        Harness("ShareSheet", "share-sheet", { c, close, fired ->
            ShareSheet(c, 2, 0, 120_000, false, onStart = { d, l -> fired("start:$d:$l") }, onDismiss = close, facts = FakeShareFacts())
        }),
        Harness("NoteToolsSheet", "note-tools-sheet", { _, close, fired ->
            // A tool's own button is the only way to start work: a dismissal must never reach it.
            NoteToolsSheet(close) { androidx.compose.material3.Button({ fired("tool") }) { androidx.compose.material3.Text("Start a tool") } }
        }),
        Harness("LanguagePickerSheet", "pair-first-sheet", { _, close, fired -> LanguagePickerSheet("Language 1", "en", "pair-first", close) { fired("pick:$it") } }),
        Harness("LanguageSheet", "polish-sheet", { _, close, fired -> LanguageSheet(onDismiss = close, onPick = { fired("pick:$it") }) }),
    )

    private val fired = mutableListOf<String>()
    private var dismissed = false
    private var current by mutableStateOf<Harness?>(null)

    private fun setUp() {
        compose.setContent {
            BabbleFlowTheme {
                current?.let { h -> key(h.owner) { h.show(compose.activity, { dismissed = true; current = null }, { fired += it }) } }
            }
        }
    }

    /** Opens [h] and waits until it is really on screen: a sheet slides in, so nothing is trusted before the clock has run. */
    private fun open(h: Harness) {
        dismissed = false; fired.clear()
        current = h
        compose.waitUntilIdling { compose.onAllNodesWithTag(h.tag).fetchSemanticsNodes().isNotEmpty() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithTag(h.tag).assertIsDisplayed()
    }

    private fun swipeDown(h: Harness) = compose.onNodeWithTag(h.tag).performTouchInput { swipeDown() }
    // The scrim's own click action, because a tall sheet covers the middle of the scrim and a pointer tap there would land on the sheet.
    private fun tapScrim(h: Harness) = compose.onNodeWithContentDescription("Close sheet").performSemanticsAction(SemanticsActions.OnClick)
    private fun back(h: Harness) {
        val root = compose.onNodeWithTag(h.tag).fetchSemanticsNode().root as android.view.View
        compose.runOnUiThread { root.findViewTreeOnBackPressedDispatcherOwner()!!.onBackPressedDispatcher.onBackPressed() }
    }

    private fun dismissAll(how: String, gesture: (Harness) -> Unit) {
        setUp()
        for (h in harnesses) {
            open(h)
            gesture(h)
            try { compose.waitUntilIdling { dismissed } } catch (e: androidx.compose.ui.test.ComposeTimeoutException) { throw AssertionError("${h.owner}: $how never reached onDismiss", e) }
            compose.waitForIdle()
            assertTrue("${h.owner}: $how did not reach onDismiss", dismissed)
            assertEquals("${h.owner}: $how ran an action", emptyList<String>(), fired.toList())
            assertTrue("${h.owner}: $how started work", h.untouched())
            assertTrue("${h.owner}: the sheet is still on screen after $how", compose.onAllNodesWithTag(h.tag).fetchSemanticsNodes().isEmpty())
        }
    }

    @Test fun `a swipe down only closes every sheet`() = dismissAll("a swipe") { swipeDown(it) }
    @Test fun `a tap on the scrim only closes every sheet`() = dismissAll("a scrim tap") { tapScrim(it) }
    @Test fun `Back only closes every sheet`() = dismissAll("Back") { back(it) }

    @Test fun `every sheet is displayed once the clock has run, before any screenshot is trusted`() {
        setUp()
        for (h in harnesses) { open(h); current = null; compose.waitForIdle() }
    }

    // ---- the scan: a new AppSheet use is covered here or this fails ----

    /** The enclosing top level function name (local functions are skipped) of each `AppSheet(` call in the main sources, outside AppSheet.kt itself. Comments are ignored. */
    private fun scannedOwners(): Set<String> {
        val owners = sortedSetOf<String>()
        File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" && it.name != "AppSheet.kt" }.forEach { file ->
            val source = stripComments(file.readText())
            Regex("""(?<![\w])AppSheet\(""").findAll(source).forEach { call ->
                val owner = Regex("""(?m)^(?:@\w+\s+)*(?:(?:private|internal|public)\s+)*fun\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?(\w+)\s*\(""").findAll(source.substring(0, call.range.first)).lastOrNull()?.groupValues?.get(1)
                owners += "${file.name}:${owner ?: "?"}"
            }
        }
        return owners
    }

    private fun stripComments(source: String): String {
        val out = StringBuilder(); var i = 0
        while (i < source.length) {
            when {
                source.startsWith("//", i) -> while (i < source.length && source[i] != '\n') i++
                source.startsWith("/*", i) -> i = source.indexOf("*/", i + 2).let { if (it < 0) source.length else it + 2 }
                else -> out.append(source[i++])
            }
        }
        return out.toString()
    }

    @Test fun `every AppSheet in the app has a contract harness and every harness has a sheet`() {
        val scanned = scannedOwners().map { it.substringAfter(':') }
        assertTrue("the scan found no AppSheet use at all, so it is broken", scanned.isNotEmpty())
        assertEquals("add a harness for each new AppSheet use (and drop one whose sheet is gone)", harnesses.map { it.owner }.sorted(), scanned.sorted())
        assertNull("a harness owner must be a real function name", scanned.firstOrNull { it == "?" })
    }

    @Test fun `no raw ModalBottomSheet remains outside AppSheet`() {
        val raw = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" && it.name != "AppSheet.kt" }
            .filter { Regex("""(?<![\w])ModalBottomSheet\(""").containsMatchIn(stripComments(it.readText())) }.map { it.name }.toList()
        assertEquals("these files still call ModalBottomSheet directly", emptyList<String>(), raw)
    }
}
