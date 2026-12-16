package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlowScreenTest {
    @get:org.junit.Rule val armDevice = ArmDeviceRule()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity

    private fun speech(id: String, name: String, host: String = "$id.example.com") =
        ProviderProfile(id, name, "speech", "transcription", "https://$host/v1", "model-$id", allowNoKey = true)
    private fun st(target: String) = FlowStep(target, addedAt = 1, model = "model-$target")
    private fun targets() = SpeechFlows.load(c).steps.map { it.target }

    @Before fun seed() {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        listOf(speech("alpha", "Alpha"), speech("beta", "Beta")).forEach { c.saveConnection(it, "") }
        SpeechFlows.save(c, SpeechFlow(steps = listOf(st("alpha"), st("beta"))))
    }

    private val navigated = mutableListOf<String>()
    private fun show(phone: Boolean = false, entries: List<TranscriptEntry> = emptyList()) =
        compose.setContent { FlowScreen(c, 0, entries, { navigated += it }, phoneAvailable = phone) }

    /** Taps a connection that is not in the flow, types the model of its first step and moves on to the consent sheet. */
    private fun chooseModel(model: String) {
        compose.onNodeWithText("Not in your flow · Add").performScrollTo().performClick()
        compose.onNodeWithText("Model ID").performTextInput(model)
        compose.onNodeWithText("Next").performClick()
    }

    private fun menu(name: String, item: String) {
        compose.onNodeWithContentDescription("More for $name").performScrollTo().performClick()
        compose.onNodeWithText(item).performClick()
    }

    @Test fun moveUpAndDownReorderAndPersist() {
        show()
        menu("Beta", "Move up")
        assertEquals(listOf("beta", "alpha"), targets())
        menu("Beta", "Move down")
        assertEquals(listOf("alpha", "beta"), targets())
    }

    @Test fun theFirstStepCannotMoveUpAndTheLastCannotMoveDown() {
        show()
        compose.onNodeWithContentDescription("More for Alpha").performScrollTo().performClick()
        compose.onNodeWithText("Move up").assertIsNotEnabled()
        compose.onNodeWithText("Move down").assertIsEnabled()
    }

    @Test fun dragHandleReordersByRowHeights() {
        show()
        compose.onNodeWithTag("flow-handle-0", useUnmergedTree = true).performScrollTo().performTouchInput {
            down(center); moveBy(Offset(0f, 220f)); up()
        }
        compose.waitForIdle()
        assertEquals(listOf("beta", "alpha"), targets())
    }

    @Test fun theEnableSwitchTurnsAStepOffAndKeepsAtLeastOneOn() {
        show()
        compose.onNodeWithContentDescription("Beta in flow").performScrollTo().performClick()
        assertEquals(listOf(true, false), SpeechFlows.load(c).steps.map { it.enabled })
        compose.onNodeWithText("Off").assertExists()
        compose.onNodeWithContentDescription("Alpha in flow").performScrollTo().performClick()
        assertEquals(listOf(true, false), SpeechFlows.load(c).steps.map { it.enabled })
        compose.onNodeWithText("Keep at least one speech step on").assertExists()
    }

    @Test fun removeDropsTheStepButKeepsTheConnectionToAddLater() {
        show()
        menu("Beta", "Remove")
        assertEquals(listOf("alpha"), targets())
        assertNotNull(Connections.get(c, "beta"))
        compose.onNodeWithText("Not in your flow · Add").assertExists()
    }

    @Test fun theLastResortRowShowsOnlyForTwoOrMoreEnabledStepsWithAPhoneModel() {
        show(phone = true)
        compose.onNodeWithText("Last resort · never leaves your phone").performScrollTo().assertExists()
        compose.onNodeWithContentDescription("Beta in flow").performScrollTo().performClick()
        compose.onNodeWithText("Last resort · never leaves your phone").assertDoesNotExist()
    }

    @Test fun noLastResortRowWithoutAPhoneModel() {
        show(phone = false)
        compose.onNodeWithText("Last resort · never leaves your phone").assertDoesNotExist()
    }

    @Test fun addingShowsTheSheetAndOnlyTheTapJoinsTheFlow() {
        c.saveConnection(speech("gamma", "Gamma"), "")
        show()
        chooseModel("model-gamma")
        compose.onNodeWithText("Gamma joins your flow as step 3").assertExists()
        compose.onNodeWithText("When the steps above can't take a dictation, your audio goes to Gamma (gamma.example.com). Their terms apply.").assertExists()
        assertEquals(listOf("alpha", "beta"), targets())
        val before = System.currentTimeMillis()
        compose.onNodeWithText("Add to flow").performClick()
        val step = SpeechFlows.load(c).steps.last()
        assertEquals("gamma", step.target);assertEquals("model-gamma", step.model)
        assertTrue(step.addedAt >= before)
    }

    @Test fun notNowLeavesTheFlowUntouched() {
        c.saveConnection(speech("gamma", "Gamma"), "")
        val stored = c.appPrefs().getString(SpeechFlows.KEY, null)
        show()
        chooseModel("model-gamma")
        compose.onNodeWithText("Not now").performClick()
        assertEquals(listOf("alpha", "beta"), targets())
        assertEquals(stored, c.appPrefs().getString(SpeechFlows.KEY, null))
        compose.onNodeWithText("Not in your flow · Add").assertExists()
    }

    @Test fun theSheetChipSaysWhatIsKnownAboutDataUse() {
        assertNull(DataUse.chip(c, speech("g", "Groq", "api.groq.com").toConnection()))
        assertEquals("Depends on the model you pick", DataUse.chip(c, speech("o", "OpenRouter", "openrouter.ai").toConnection()))
        assertEquals("On Google's free tier, Google may use your audio to improve its products, and people may review it", DataUse.chip(c, speech("m", "Gemini", "generativelanguage.googleapis.com").toConnection()))
        assertEquals("Terms unknown", DataUse.chip(c, speech("x", "Custom", "stt.somewhere.io").toConnection()))
        assertNull(DataUse.chip(c, speech("n", "NAS", "nas.local").toConnection()))
        assertNull(DataUse.chip(c, speech(PAIRED_SERVER_ID, "Mine", "gpu.example.com").toConnection()))
        c.saveConnection(speech("x", "Custom", "stt.somewhere.io"), "")
        show()
        chooseModel("m")
        compose.onNodeWithText("Terms unknown").assertExists()
    }

    private fun threeSteps() {
        c.saveConnection(speech("gamma", "Gamma"), "")
        SpeechFlows.save(c, SpeechFlow(steps = listOf("alpha", "beta", "gamma").map { st(it) }))
    }

    @Test fun aHeldStepKeepsItsPlaceButIsNeverRouted() {
        threeSteps()
        SpeechFlows.hold(c, "beta")
        assertEquals(listOf("alpha", "beta", "gamma"), targets())
        assertEquals(listOf("Alpha", "Gamma"), SpeechFlows.resolve(c, SpeechFlows.load(c)).map { it.name })
        assertEquals(listOf("Alpha", "Gamma"), SpeechFlows.resolve(c, SpeechFlows.effective(c)).map { it.name })
    }

    @Test fun aFlowWithOnlyAHeldStepSaysItNeedsYourOk() {
        SpeechFlows.save(c, SpeechFlow(steps = listOf(st("alpha"))))
        SpeechFlows.hold(c, "alpha")
        val e = assertThrows(IllegalStateException::class.java) { SpeechFlows.resolve(c, SpeechFlows.load(c)) }
        assertEquals("Your speech flow needs your OK. Open Speech flow.", e.message)
    }

    @Test fun aStepThatLandsFirstReadsStepOneAndWhenYouDictateAndALaterOneKeepsTheStepsAboveWords() {
        // Behind a phone step with no model nothing can answer, so the step really lands first.
        SpeechFlows.save(c, SpeechFlow(steps = listOf(FlowStep(PHONE_TARGET, addedAt = 0))))
        val gamma = c.saveConnection(speech("gamma", "Gamma"), "")
        compose.setContent { AddToFlowDialog(c, gamma, "model-gamma") {} }
        compose.onNodeWithText("Gamma joins your flow as step 1").assertExists()
        compose.onNodeWithText("When you dictate, your audio goes to Gamma (gamma.example.com). Their terms apply.").assertExists()
        compose.onNodeWithText("steps above", substring = true).assertDoesNotExist()
    }

    /** One way to join: a connection and the two bodies the consent sheet can show for it. */
    private class Joiner(val connection: Connection, val model: String, val first: String, val later: String)

    /** The three first body variants: a cloud service, your own server and Google Gemini. */
    private fun joiners(): List<Joiner> {
        val gamma = c.saveConnection(speech("gamma", "Gamma"), "")
        val nas = c.saveConnection(speech("nas", "NAS", "nas.local"), "")
        val gemini = Connection("gemini1", "Google Gemini", ConnectionKind.GEMINI, GeminiSpeechEngine.DEFAULT_URL, preset = "Google Gemini")
        return listOf(
            Joiner(gamma, "model-gamma", "When you dictate, your audio goes to Gamma (gamma.example.com). Their terms apply.",
                "When the steps above can't take a dictation, your audio goes to Gamma (gamma.example.com). Their terms apply."),
            Joiner(nas, "model-nas", "When you dictate, your audio goes to NAS (nas.local), your own server.",
                "When the steps above can't take a dictation, your audio goes to NAS (nas.local), your own server."),
            Joiner(gemini, "gemini-2.5-flash", "When you dictate, your audio goes to Google Gemini (generativelanguage.googleapis.com) with your own Google key. Their terms apply.",
                "When the steps above can't take a dictation, your audio goes to Google Gemini (generativelanguage.googleapis.com) with your own Google key. Their terms apply."),
        )
    }

    /** Opens the consent sheet for each of the three variants in turn and checks its step number and which body it shows. */
    private fun assertSheets(number: Int, first: Boolean) {
        val all = joiners()
        val which = mutableIntStateOf(0)
        compose.setContent { AddToFlowDialog(c, all[which.intValue].connection, all[which.intValue].model) {} }
        all.forEachIndexed { i, joiner ->
            compose.runOnIdle { which.intValue = i }
            compose.waitForIdle()
            compose.onNodeWithText("${joiner.connection.name} joins your flow as step $number").assertExists()
            compose.onNodeWithText(if (first) joiner.first else joiner.later).assertExists()
            compose.onNodeWithText(if (first) joiner.later else joiner.first).assertDoesNotExist()
        }
    }

    /** Stores a flow as it sits in storage with a step switched off or held, which [SpeechFlows.save] would refuse when no step is left switched on. */
    private fun storeRaw(vararg steps: FlowStep) {
        c.appPrefs().edit().putString(SpeechFlows.KEY, SpeechFlow(2, steps.toList()).json(2).toString()).commit()
    }

    @Test fun aStepBehindOnlyAHeldStepIsNumberTwoAndReadsWhenYouDictate() {
        storeRaw(st("alpha").copy(held = true))
        assertSheets(number = 2, first = true)
    }

    @Test fun aStepBehindOnlyASwitchedOffStepIsNumberTwoAndReadsWhenYouDictate() {
        storeRaw(st("alpha").copy(enabled = false))
        assertSheets(number = 2, first = true)
    }

    @Test fun aStepBehindAnActiveStepWithAMissingKeyIsNumberTwoAndKeepsTheStepsAboveWords() {
        FakeAndroidKeyStore.install()
        try {
            c.saveConnection(speech("alpha", "Alpha").copy(allowNoKey = false), "key")
            SecureKeyStorage.saveProfileApiKey(c, "alpha", "") // the key is gone
            storeRaw(st("alpha"))
            assertSheets(number = 2, first = false)
        } finally { FakeAndroidKeyStore.remove() }
    }

    @Test fun aStepBehindTwoActiveStepsIsNumberThreeAndKeepsTheStepsAboveWords() {
        assertSheets(number = 3, first = false)
    }

    @Test fun aStepBehindPhoneStepsThatCannotRunIsNumberOneAndReadsWhenYouDictate() {
        storeRaw(FlowStep(PHONE_TARGET, addedAt = 0))
        assertSheets(number = 1, first = true)
    }

    @Test fun holdingTheOnlyCloudStepDoesNotCollapseTheFlow() {
        SpeechFlows.save(c, SpeechFlow(steps = listOf(st("alpha"))))
        SpeechFlows.hold(c, "alpha")
        assertEquals(listOf("alpha"), targets())
        assertTrue(SpeechFlows.load(c).steps[0].held)
        assertFalse(c.appPrefs().getBoolean("server_enabled", false) && c.appPrefs().getString("selected_speech_profile", null) == "alpha")
        assertThrows(IllegalStateException::class.java) { SpeechFlows.resolve(c, SpeechFlows.load(c)) }
    }

    @Test fun aCloudStepNeverAgreedToReceivesNothingAndReadsNeedsYourOk() {
        storeRaw(st("alpha").copy(addedAt = 0))
        val thrown = assertThrows(IllegalStateException::class.java) { SpeechFlows.resolve(c, SpeechFlows.load(c)) }
        assertEquals(SpeechFlows.HELD_FLOW, thrown.message)
        show()
        compose.onNodeWithText("Needs your OK").performScrollTo().assertExists()
        compose.onNodeWithText("Needs your OK").performClick()
        compose.onNodeWithText("Alpha joins your flow as step 1").assertExists()
    }

    @Test fun aStepNeverAgreedToIsSkippedForTheNextStepThatMayRun() {
        storeRaw(st("alpha").copy(addedAt = 0), st("beta"))
        assertEquals(listOf("beta"), SpeechFlows.resolve(c, SpeechFlows.load(c)).map { it.step.target })
    }

    @Test fun aConsentTapOnAHeldStepThatIsSwitchedOffAlsoSwitchesItOn() {
        storeRaw(st("alpha").copy(held = true, enabled = false), st("beta"))
        SpeechFlows.addToFlow(c, "alpha", "model-alpha")
        val step = SpeechFlows.load(c).steps.first { it.target == "alpha" }
        assertFalse(step.held)
        assertTrue(step.enabled)
    }

    private fun unstamped(id: String) = st(id).copy(addedAt = 0)

    @Test fun oneUnstampedStepReadsHeldAndEveryRepairStillWorks() {
        storeRaw(unstamped("alpha"), st("beta").copy(enabled = false))
        assertTrue("a connection step without a consent time reads as held", SpeechFlows.load(c).steps[0].held)
        // The phone card (useFirst) must not throw because of the one unstamped step.
        SpeechFlows.useFirst(c, PHONE_TARGET)
        assertTrue(SpeechFlows.load(c).steps.first().isPhone)
        // Adding another service works, and consent to the unstamped one repairs it.
        SpeechFlows.addToFlow(c, "beta", "model-beta")
        assertTrue(SpeechFlows.load(c).steps.any { it.target == "beta" && it.active })
        SpeechFlows.addToFlow(c, "alpha", "model-alpha")
        val alpha = SpeechFlows.load(c).steps.first { it.target == "alpha" }
        assertFalse(alpha.held); assertTrue(alpha.addedAt > 0); assertTrue(alpha.enabled)
    }

    @Test fun twoUnstampedStepsCanBeRepairedOneByOne() {
        storeRaw(unstamped("alpha"), unstamped("beta"), FlowStep(PHONE_TARGET, addedAt = 0))
        assertTrue(SpeechFlows.load(c).steps.filterNot { it.isPhone }.all { it.held })
        SpeechFlows.addToFlow(c, "alpha", "model-alpha")
        assertFalse(SpeechFlows.load(c).steps.first { it.target == "alpha" }.held)
        assertTrue("the other one still waits", SpeechFlows.load(c).steps.first { it.target == "beta" }.held)
        // Removing the other one is a save of the flow without it.
        SpeechFlows.save(c, SpeechFlows.load(c).let { f -> f.copy(steps = f.steps.filterNot { it.target == "beta" }) })
        assertEquals(listOf("alpha", PHONE_TARGET), targets())
    }

    @Test fun anUnstampedStepAboveAGoodOneStillLetsTheGoodOneRun() {
        storeRaw(unstamped("alpha"), st("beta"))
        assertEquals(listOf("beta"), SpeechFlows.resolve(c, SpeechFlows.load(c)).map { it.step.target })
    }

    @Test fun theStatusOfAnUnstampedStepIsNeedsYourOk() {
        storeRaw(unstamped("alpha"), st("beta"))
        show()
        compose.onNodeWithText("Needs your OK").performScrollTo().assertExists()
    }

    @Test fun acceptingAHeldStepRestoresItInPlaceWithANewStamp() {
        threeSteps()
        SpeechFlows.hold(c, "beta")
        show()
        compose.onNodeWithText("Needs your OK").performScrollTo().assertExists().performClick()
        compose.onNodeWithText("Beta joins your flow as step 2").assertExists()
        val before = System.currentTimeMillis()
        compose.onNodeWithText("Add to flow").performClick()
        val steps = SpeechFlows.load(c).steps
        assertEquals(listOf("alpha", "beta", "gamma"), steps.map { it.target })
        assertFalse(steps[1].held);assertTrue(steps[1].addedAt >= before)
        compose.onNodeWithText("Needs your OK").assertDoesNotExist()
    }

    @Test fun notNowLeavesAHeldStepHeld() {
        threeSteps()
        SpeechFlows.hold(c, "beta")
        show()
        compose.onNodeWithText("Needs your OK").performScrollTo().performClick()
        compose.onNodeWithText("Not now").performClick()
        assertTrue(SpeechFlows.load(c).steps[1].held)
        assertEquals(listOf("alpha", "beta", "gamma"), targets())
        compose.onNodeWithText("Needs your OK").assertExists()
    }

    private fun pair(url: String) {
        Connections.pairServer(c, "My GPU server", url, "", false, "m", "auto", allowNoKey = true)
    }

    @Test fun changingThePairedHostHoldsItAndKeepsTheOtherSteps() {
        pair("https://old.example.com/v1")
        SpeechFlows.addToFlow(c, PAIRED_SERVER_ID, "m")
        SpeechFlows.save(c, SpeechFlows.load(c).let { it.copy(steps = it.steps.filter { s -> s.target == PAIRED_SERVER_ID }.let { p -> listOf(st("alpha")) + p + st("beta") }) })
        assertEquals(listOf("alpha", PAIRED_SERVER_ID, "beta"), targets())
        pair("https://old.example.com/v1")
        assertFalse(SpeechFlows.load(c).steps[1].held)
        pair("https://new.example.com/v1")
        val steps = SpeechFlows.load(c).steps
        assertEquals(listOf("alpha", PAIRED_SERVER_ID, "beta"), steps.map { it.target })
        assertEquals(listOf(false, true, false), steps.map { it.held })
        assertEquals(listOf("Alpha", "Beta"), SpeechFlows.resolve(c, SpeechFlows.load(c)).map { it.name })
        assertEquals("alpha", c.appPrefs().getString("selected_speech_profile", null))
    }

    @Test fun firstTimePairingOffersTheSheetAndLeavesTheFlowAlone() {
        val before = targets()
        assertTrue(Connections.pairServer(c, "My GPU server", "https://gpu.example.com/v1", "", false, "m", "auto", allowNoKey = true))
        assertEquals(before, targets())
    }

    @Test fun everyStepCountsAsInUseEvenWhenOffOrHeld() {
        threeSteps()
        SpeechFlows.save(c, SpeechFlows.load(c).withEnabled(1, false))
        SpeechFlows.hold(c, "gamma")
        assertTrue(Connections.unused(c).isEmpty())
        SpeechFlows.save(c, SpeechFlows.load(c).without(1))
        assertEquals(listOf("beta"), Connections.unused(c).map { it.id })
    }

    @Test fun theScreenShowsThePhoneAndMyServerOnlyStateAsReadOnly() {
        show()
        compose.onNodeWithText("Phone and my server only is off, so cloud steps may run. Change it in Advanced.").assertExists()
        assertTrue(compose.onAllNodes(hasText("Phone and my server only") and isToggleable()).fetchSemanticsNodes().isEmpty())

        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        compose.activityRule.scenario.recreate()
        show()
        compose.onNodeWithText("Phone and my server only is on, so cloud steps are skipped. Change it in Advanced.").assertExists()

        PhoneOnly.set(c, true)
        compose.activityRule.scenario.recreate()
        show()
        compose.onNodeWithText(c.getString(R.string.speakerscr_gate_phone_only)).assertExists()
    }

    @Test fun thePairedServerIsLabelledAsReachedOverTheInternet() {
        c.saveConnection(speech(PAIRED_SERVER_ID, "My GPU server", "gpu.example.com"), "")
        SpeechFlows.save(c, SpeechFlows.load(c).let { it.copy(steps = it.steps + st(PAIRED_SERVER_ID)) })
        show()
        compose.onNodeWithText("My GPU server (over the internet)").performScrollTo().assertExists()
    }

    @Test fun recentDictationsListsTheLastFiveTracesAndNeverTheirWords() {
        val rows = listOf(SpeechStepRow(1, 1, "Gamma", "m", SpeechStepRow.OK, null, null, 10, 10, false))
        val entries = (1..7).map { TranscriptEntry(text = "secret words $it", createdAt = it * 1000L, speechSteps = rows) } +
            TranscriptEntry(text = "no trace", createdAt = 99_000L)
        show(entries = entries)
        compose.onAllNodesWithText("Gamma", substring = true).assertCountEquals(5)
        compose.onNodeWithText("secret", substring = true).assertDoesNotExist()
    }

    // Models belong to steps (ADR-004).
    @Test fun changingAStepsModelFromItsSheetTouchesOnlyThatStep() {
        val before = SpeechFlows.load(c)
        show()
        compose.onNodeWithText("model-alpha").performScrollTo().performClick()
        compose.onNodeWithText("Model ID").performTextClearance()
        compose.onNodeWithText("Model ID").performTextInput("whisper-xl")
        compose.onNodeWithText("Language code").performTextClearance()
        compose.onNodeWithText("Language code").performTextInput("ta")
        compose.onNodeWithText("Save").performClick()
        val after = SpeechFlows.load(c)
        assertEquals(before.steps[1], after.steps[1])
        assertEquals(before.steps[0].copy(model = "whisper-xl", language = "ta"), after.steps[0])
        assertEquals(before.steps[0].addedAt, after.steps[0].addedAt) // no new consent
        assertEquals(before.cloudAllowed, after.cloudAllowed)
        compose.onNodeWithText("whisper-xl").assertExists()
        assertEquals("whisper-xl", c.appPrefs().getString("server_model", null)) // the legacy mirror follows the first step
    }

    @Test fun aBlankModelIsRefusedAndNothingChanges() {
        val before = c.appPrefs().getString(SpeechFlows.KEY, null)
        show()
        compose.onNodeWithText("model-alpha").performScrollTo().performClick()
        compose.onNodeWithText("Model ID").performTextClearance()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Choose a model").assertExists()
        assertEquals(before, c.appPrefs().getString(SpeechFlows.KEY, null))
    }

    @Test fun editingAConnectionNeverChangesAnyStepModel() {
        val before = SpeechFlows.load(c).steps
        Connections.save(c, Connections.get(c, "alpha")!!.copy(name = "Alpha renamed", baseUrl = "https://alpha.example.com/v9"), "")
        assertEquals(before, SpeechFlows.load(c).steps)
        show()
        compose.onNodeWithText("Alpha renamed").assertExists()
    }

    @Test fun aHostChangeHoldsEveryStepOfTheConnectionInBothFlows() {
        c.saveConnection(ProviderProfile("t", "Text", "text", "chat", "https://t.example.com/v1", "polish-model", allowNoKey = true), "")
        c.activateCleanup(ProviderProfile("t", "Text", "text", "chat", "https://t.example.com/v1", "polish-model", allowNoKey = true))
        SpeechFlows.addToFlow(c, "alpha", "second-model") // alpha now has two steps
        Connections.save(c, Connections.get(c, "alpha")!!.copy(baseUrl = "https://elsewhere.example.com/v1"), "")
        assertEquals(listOf("alpha", "beta", "alpha"), targets())
        assertEquals(listOf(true, false, true), SpeechFlows.load(c).steps.map { it.held })
        assertEquals(listOf("model-alpha", "model-beta", "second-model"), SpeechFlows.load(c).steps.map { it.model })
        assertFalse(PolishFlows.load(c).steps.single().held) // alpha is a speech only connection here
        Connections.save(c, Connections.get(c, "t")!!.copy(baseUrl = "https://elsewhere.example.com/v1"), "")
        assertTrue(PolishFlows.load(c).steps.single().held)
        assertEquals("polish-model", PolishFlows.load(c).steps.single().model)
        show()
        compose.onAllNodesWithText("Needs your OK").assertCountEquals(2)
    }

    @Test fun oneConnectionCanHaveTwoSpeechStepsWithDifferentModels() {
        show()
        compose.onNodeWithText("Add a connection").performScrollTo().performClick()
        compose.onAllNodesWithText("Alpha").onLast().performClick() // the list's own row, not the step row behind it
        compose.onNodeWithText("Model ID").performTextClearance()
        compose.onNodeWithText("Model ID").performTextInput("another-model")
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Alpha joins your flow as step 3").assertExists()
        compose.onNodeWithText("Add to flow").performClick()
        val steps = SpeechFlows.load(c).steps
        assertEquals(listOf("alpha", "beta", "alpha"), steps.map { it.target })
        assertEquals(listOf("model-alpha", "model-beta", "another-model"), steps.map { it.model })
        assertEquals(3, steps.map { it.id }.toSet().size)
        assertEquals(3, SpeechFlows.resolve(c, SpeechFlows.load(c)).size)
    }

    // Pure pieces.
    @Test fun summaryReadsLikeASentenceAndNamesTheLastResort() {
        val profiles = listOf(speech("a", "ElevenLabs"), speech("b", "Groq")).map { it.toConnection() }
        val flow = SpeechFlow(steps = listOf(st("a"), st("b")))
        assertEquals("Flow · ElevenLabs, then Groq, then this phone", flowSummary(c, flow, profiles, true))
        assertEquals("Flow · ElevenLabs, then Groq", flowSummary(c, flow, profiles, false))
        assertEquals("Flow · This phone", flowSummary(c, SpeechFlow(steps = listOf(FlowStep(PHONE_TARGET, addedAt = 0))), profiles, true))
        assertEquals("Flow · Groq", flowSummary(c, flow.withEnabled(0, false), profiles, true))
        assertEquals("Flow · Choose a speech connection", flowSummary(c, SpeechFlow(steps = emptyList()), profiles, true))
    }

    @Test fun movedClampsAndIgnoresNoOps() {
        val flow = SpeechFlow(steps = listOf("a", "b", "c").map { st(it) })
        assertEquals(listOf("b", "c", "a"), flow.moved(0, 99).steps.map { it.target })
        assertEquals(listOf("c", "a", "b"), flow.moved(2, -5).steps.map { it.target })
        assertSame(flow, flow.moved(1, 1));assertSame(flow, flow.moved(7, 0))
        assertEquals(listOf("a", "c"), flow.without(1).steps.map { it.target })
    }

    @Test fun statusWordsComeFromDataTheAppHolds() {
        val step = st("a")
        val keyed = ProviderProfile("a", "A", "speech", "transcription", "https://a.example.com/v1", "m")
        fun word(profile: ProviderProfile? = keyed, key: String = "k", cloud: Boolean = true, fail: String? = null, s: FlowStep = step) =
            stepStatus(c, s, profile, key, cloud, true, fail).first
        assertEquals("Ready", word())
        assertEquals("Key missing", word(key = ""))
        assertEquals("Off", word(s = step.copy(enabled = false)))
        assertEquals("Connection removed", word(profile = null))
        assertEquals("Skipped, private only", word(cloud = false))
        assertEquals("Ready", word(profile = keyed.copy(baseUrl = "https://nas.local/v1"), cloud = false))
        assertEquals("Ready", word(profile = keyed.copy(id = PAIRED_SERVER_ID), cloud = false))
        assertEquals("Unreachable last time", word(fail = "OFFLINE"))
        assertEquals("Key rejected last time", word(fail = "KEY_REJECTED"))
        assertEquals("Allowance used up last time", word(fail = "QUOTA_EXHAUSTED"))
        assertEquals("No model yet", stepStatus(c, FlowStep(PHONE_TARGET, addedAt = 0), null, "", true, false).first)
    }

    @Test fun aSuccessAfterAFailureClearsTheLastTimeWarning() {
        fun entry(at: Long, ok: Boolean) = TranscriptEntry(text = "t", createdAt = at, speechSteps = listOf(
            SpeechStepRow(1, 1, "Alpha", "m", if (ok) SpeechStepRow.OK else SpeechStepRow.FAILED, if (ok) null else "OFFLINE", null, 1, 1, false)))
        assertEquals("OFFLINE", lastFailureFor("Alpha", listOf(entry(1, true), entry(2, false))))
        assertNull(lastFailureFor("Alpha", listOf(entry(1, false), entry(2, true))))
        assertNull(lastFailureFor("Beta", listOf(entry(1, false))))
        // Two steps of one connection are told apart by model.
        val two = TranscriptEntry(text = "t", createdAt = 3, speechSteps = listOf(
            SpeechStepRow(1, 1, "Alpha", "m1", SpeechStepRow.FAILED, "OFFLINE", null, 1, 1, false),
            SpeechStepRow(1, 1, "Alpha", "m2", SpeechStepRow.OK, null, null, 1, 1, false)))
        assertEquals("OFFLINE", lastFailureFor("Alpha", listOf(two), "m1"))
        assertNull(lastFailureFor("Alpha", listOf(two), "m2"))
    }

    // Copy.
    private val bannedJargon = listOf("threshold", "quota", "window", "breaker", "fallback", "endpoint")

    @Test fun theFlowScreenNeverSpeaksJargonOrUsesDashes() {
        c.saveConnection(speech("gamma", "Gamma"), "")
        show(phone = true)
        val texts = compose.onAllNodes(SemanticsMatcher("any") { true }).fetchSemanticsNodes().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        }
        assertTrue(texts.isNotEmpty())
        for (t in texts) {
            bannedJargon.forEach { assertFalse("'$t' says $it", t.contains(it, ignoreCase = true)) }
            assertFalse("'$t' has a dash", t.contains('\u2013') || t.contains('\u2014') || t.contains(" - "))
        }
    }

    @Test fun noFallbackWordingIsLeftExceptTheNewSentence() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "PRIVACY.md").exists() }
        val allowed = "There is no fallback to a provider you did not add."
        val docs = listOf("PRIVACY.md", "docs/PROVIDERS.md", "README.md", "docs/privacy.html", "docs/API.md", "docs/ARCHITECTURE.md").map { File(root, it) }.filter { it.exists() }
        val sources = File(root, "app/src/main").walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "xml") }.toList()
        val literal = Regex("\"[^\"\\n]*fallback[^\"\\n]*\"", RegexOption.IGNORE_CASE)
        // raw_fallback is an outcome code and the clipboard lines are logs: neither is ever shown
        for (f in sources) {
            val hits = literal.findAll(f.readText()).map { it.value }.filterNot { it.contains("raw_fallback") || it.contains("clipboard fallback only") }.toList()
            assertTrue("${f.relativeTo(root)}: $hits", hits.isEmpty())
        }
        for (f in docs) {
            val left = f.readText().replace(allowed, "")
            assertFalse("${f.relativeTo(root)} still says fallback", left.contains("fallback", ignoreCase = true) && f.name != "ARCHITECTURE.md")
        }
        val privacy = File(root, "PRIVACY.md").readText()
        assertTrue(privacy.contains(allowed))
        assertTrue(privacy.contains("Audio goes only to the connections in your flow, in the order you set. When one is unavailable or its free allowance is used up, BabbleScribe moves to the next and tells you."))
    }

    @Test fun `This phone can be added to the Add list and then moved above a cloud step`() {
        show(phone = true)
        compose.onNodeWithTag("add-phone-speech-step").performScrollTo().performClick()
        assertEquals(listOf("alpha", "beta", PHONE_TARGET), targets())
        compose.onNodeWithTag("add-phone-speech-step").assertDoesNotExist()
        menu("This phone", "Move up"); menu("This phone", "Move up")
        assertEquals(listOf(PHONE_TARGET, "alpha", "beta"), targets())
    }

    @Test fun `the Add list offers no This phone without a model or when the flow already has one`() {
        show(phone = false)
        compose.onNodeWithTag("add-phone-speech-step").assertDoesNotExist()
    }

    @Test fun `a stored This phone step is not offered again`() {
        SpeechFlows.save(c, SpeechFlow(steps = listOf(st("alpha"), FlowStep(PHONE_TARGET, addedAt = 0))))
        show(phone = true)
        compose.onNodeWithTag("add-phone-speech-step").assertDoesNotExist()
    }

    @Test fun `tapping the This phone step opens the Models screen`() {
        SpeechFlows.save(c, SpeechFlow(steps = listOf(st("alpha"), FlowStep(PHONE_TARGET, addedAt = 0))))
        show(phone = true)
        compose.onNodeWithText("This phone").performScrollTo().performClick()
        assertEquals(listOf(Routes.MODELS), navigated)
    }
}
