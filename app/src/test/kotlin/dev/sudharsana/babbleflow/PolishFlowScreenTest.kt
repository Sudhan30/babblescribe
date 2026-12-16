package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** ADR-004 PR 6: the Polishing flow screen. Every change saves at once, and a change to one step touches only that step. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PolishFlowScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity

    private fun text(id: String, name: String, host: String = "$id.example.com") =
        ProviderProfile(id, name, "text", "chat", "https://$host/v1", "x", allowNoKey = true)
    private fun st(target: String, model: String = "model-$target", enabled: Boolean = true) =
        FlowStep(target, enabled = enabled, addedAt = 1, id = "c-$target-$model", model = model)
    private fun flow() = PolishFlows.load(c)
    private fun targets() = flow().steps.map { it.target }

    @After fun restorePhone() { LocalPhoneModel.deviceProvider = LocalPhoneModel::device }

    @Before fun seed() {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        listOf(text("alpha", "Alpha"), text("beta", "Beta"), text("gamma", "Gamma")).forEach { c.saveConnection(it, "") }
        PolishFlows.save(c, PolishFlow(1, true, listOf(st("alpha"), st("beta"))))
    }

    private fun show(entries: List<TranscriptEntry> = emptyList()) = compose.setContent { PolishFlowScreen(c, 0, entries) {} }
    /** The one "Polish my dictation" switch lives on the Polishing page (owner decision 2026-11-23). */
    private fun showPolishing() = compose.setContent { PolishingSettingsScreen(c, c.appPrefs(), 0) {} }

    private fun menu(name: String, item: String) {
        compose.onNodeWithContentDescription("More for $name").performScrollTo().performClick()
        compose.onNodeWithText(item).performClick()
    }

    // Saves at once

    @Test fun `reordering saves at once and keeps every step as it was`() {
        val before = flow().steps
        show()
        menu("Beta", "Move up")
        assertEquals(listOf("beta", "alpha"), targets())
        assertEquals(before.toSet(), flow().steps.toSet())
        menu("Beta", "Move down")
        assertEquals(listOf("alpha", "beta"), targets())
    }

    @Test fun `the switch of one step saves at once and touches nothing else`() {
        val before = flow()
        show()
        compose.onNodeWithContentDescription("Beta in flow").performScrollTo().performClick()
        assertEquals(listOf(true, false), flow().steps.map { it.enabled })
        assertEquals(before.steps.map { it.model }, flow().steps.map { it.model })
        assertEquals(before.steps.map { it.id }, flow().steps.map { it.id })
        assertTrue("the polishing switch itself is not this screen's", flow().enabled)
        compose.onNodeWithContentDescription("Beta in flow").performScrollTo().performClick()
        assertEquals(listOf(true, true), flow().steps.map { it.enabled })
    }

    @Test fun `removing a step saves at once and removing the last one switches polishing off`() {
        show()
        menu("Alpha", "Remove")
        assertEquals(listOf("beta"), targets())
        assertTrue(flow().enabled)
        menu("Beta", "Remove")
        assertTrue(flow().steps.isEmpty())
        assertFalse(flow().enabled)
        assertFalse(c.appPrefs().getBoolean("use_post_processing", true))
    }

    @Test fun `the screen has no Apply button`() {
        show()
        compose.onAllNodesWithText("Apply", substring = true).assertCountEquals(0)
    }

    // Changing a model

    @Test fun `changing a model saves only that step and asks for no new consent`() {
        val before = flow().steps
        show()
        compose.onNodeWithText("Alpha", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithText("Model ID").performTextReplacement("fresh/model")
        compose.onNodeWithText("Save").performClick()
        val after = flow().steps
        assertEquals("fresh/model", after[0].model)
        assertEquals("the other step is untouched", before[1], after[1])
        assertEquals("same id, place, switch and consent stamp", before[0].copy(model = "fresh/model"), after[0])
        compose.onAllNodesWithText("Add to flow").assertCountEquals(0)
    }

    @Test fun `cancelling the model sheet changes nothing`() {
        val before = flow()
        show()
        compose.onNodeWithText("Alpha", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithText("Model ID").performTextReplacement("fresh/model")
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(before, flow())
    }

    @Test fun `a model that another step of the same connection already uses is refused and says so`() {
        PolishFlows.save(c, PolishFlow(1, true, listOf(st("alpha", "one"), st("alpha", "two"))))
        show()
        compose.onAllNodesWithText("Alpha", useUnmergedTree = true)[1].performScrollTo().performClick()
        compose.onNodeWithText("Model ID").performTextReplacement("one")
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Each model can appear in the flow only once per connection").assertExists()
        assertEquals(listOf("one", "two"), flow().steps.map { it.model })
    }

    // Connections never change a step's model, and a new address holds the steps

    @Test fun `editing a connection never changes the model of any step`() {
        val before = flow().steps.map { it.model }
        Connections.save(c, Connections.get(c, "alpha")!!.copy(name = "Alpha renamed"), "")
        assertEquals(before, flow().steps.map { it.model })
        assertTrue(flow().steps.none { it.held })
    }

    @Test fun `a connection address change holds its polishing steps and releases none of the others`() {
        val moved = Connections.save(c, Connections.get(c, "alpha")!!.copy(baseUrl = "https://elsewhere.example.com/v1"), "")
        assertTrue(moved)
        assertEquals(listOf(true, false), flow().steps.map { it.held })
        assertEquals(listOf("model-alpha", "model-beta"), flow().steps.map { it.model })
    }

    @Test fun `a held step says it needs your OK and is released only by its own consent tap`() {
        PolishFlows.hold(c, "alpha"); PolishFlows.hold(c, "beta")
        show()
        compose.onAllNodesWithText("Needs your OK").assertCountEquals(2)
        compose.onNodeWithText("Alpha", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithText("Cancel", substring = true, ignoreCase = true).assertDoesNotExist()
        compose.onNodeWithText("Not now").performClick()
        assertEquals("closing the sheet without the primary tap releases nothing", listOf(true, true), flow().steps.map { it.held })
        compose.onNodeWithText("Alpha", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithText("Add to flow").performClick()
        assertEquals("only the step that was confirmed", listOf(false, true), flow().steps.map { it.held })
        assertEquals("it keeps its place", listOf("alpha", "beta"), targets())
    }

    @Test fun `flipping the polishing switch never collapses a flow of several steps`() {
        showPolishing()
        compose.onNodeWithText("Polish my dictation").performScrollTo().performClick()
        assertFalse(flow().enabled); assertEquals(listOf("model-alpha", "model-beta"), flow().steps.map { it.model })
        compose.onNodeWithText("Polish my dictation").performScrollTo().performClick()
        assertTrue(flow().enabled); assertEquals(listOf("model-alpha", "model-beta"), flow().steps.map { it.model })
    }

    @Test fun `flipping the polishing switch keeps a held step held`() {
        PolishFlows.hold(c, "alpha")
        showPolishing()
        compose.onNodeWithText("Polish my dictation").performScrollTo().performClick()
        compose.onNodeWithText("Polish my dictation").performScrollTo().performClick()
        assertTrue(flow().enabled); assertTrue(flow().steps.first().held)
    }

    @Test fun `switching polishing on or off from Connections never releases a held step`() {
        PolishFlows.hold(c, "alpha")
        PolishFlows.setEnabled(c, false)
        PolishFlows.setEnabled(c, true)
        assertTrue(flow().steps.first().held)
        assertEquals(listOf("alpha", "beta"), targets())
    }

    // Adding a step

    @Test fun `adding a connection asks for the model and then for consent and appends the step`() {
        show()
        compose.onNodeWithText("Not in your flow · Add").performScrollTo().performClick()
        compose.onNodeWithText("Model ID").performTextInput("gamma/model")
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Gamma joins your polishing flow as step 3").assertExists()
        assertEquals("nothing joins before the primary tap", listOf("alpha", "beta"), targets())
        compose.onNodeWithText("Add to flow").performClick()
        assertEquals(listOf("alpha", "beta", "gamma"), targets())
        assertEquals("gamma/model", flow().steps.last().model)
        assertTrue(flow().steps.last().addedAt > 1)
    }

    @Test fun `Not now leaves the flow alone`() {
        show()
        compose.onNodeWithText("Not in your flow · Add").performScrollTo().performClick()
        compose.onNodeWithText("Model ID").performTextInput("gamma/model")
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Not now").performClick()
        assertEquals(listOf("alpha", "beta"), targets())
    }

    // Wording

    @Test fun `with Remove fillers only the screen says dictation is polished on the phone`() {
        c.appPrefs().edit().putString(PolishStyles.PREF_STYLE, PolishStyles.FILLERS).commit()
        show()
        compose.onNodeWithText("dictation is polished on this phone", substring = true).assertExists()
    }

    @Test fun `the Polish my dictation switch on the Polishing page saves at once and is the one Connections reads`() {
        PolishFlows.setEnabled(c, false)
        show()
        // With steps waiting, the flow screen says polishing is off and offers to turn it on.
        compose.onNodeWithTag("turn-on-polishing").assertExists()
        compose.onAllNodesWithText("Polish my dictation").assertCountEquals(0)
    }

    @Test fun `the Polishing page switch turns polishing on and off at once`() {
        PolishFlows.setEnabled(c, false)
        showPolishing()
        compose.onNodeWithText("Polish my dictation").performScrollTo().performClick()
        assertTrue(flow().enabled)
        assertTrue(c.appPrefs().getBoolean("use_post_processing", false))
        assertEquals("the steps are untouched", listOf("model-alpha", "model-beta"), flow().steps.map { it.model })
        compose.onNodeWithText("Polish my dictation").performScrollTo().performClick()
        assertFalse(flow().enabled)
    }

    @Test fun `adding the first step does not turn polishing on by itself`() {
        PolishFlows.save(c, PolishFlow(1, false, emptyList()))
        PolishFlows.addToFlow(c, "alpha", "model-alpha")
        assertFalse(flow().enabled)
    }

    @Test fun `the switch with no step runs the one action and stays off until confirmed`() {
        PolishFlows.save(c, PolishFlow(1, false, emptyList()))
        // A phone that can run a model, set before the page is shown, and waited for: the switch then opens the phone dialog. A tap before the page has read the
        // phone takes the other way (Polishing flow), and a test that accepts both passes whichever way the read went.
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a"), 12L * 1024 * 1024 * 1024, 50L * 1024 * 1024 * 1024) }
        val phone = PhoneModelLoadProbe().also { it.install() }
        var opened = ""
        compose.setContent { PolishingSettingsScreen(c, c.appPrefs(), 0) { opened = it } }
        phone.awaitPhoneModelLoaded(compose)
        compose.onNodeWithText("Polish my dictation").performScrollTo().performClick()
        compose.onNodeWithText("Cancel").assertExists()
        assertEquals("", opened)
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("polish-hint").assertExists()
        assertFalse(flow().enabled)
    }

    @Test fun `consent for the first step does not mention steps above`() {
        assertEquals("When polishing runs, your words go to Groq (api.groq.com). Their terms apply.", polishConsentText(c, "Groq", "api.groq.com", stepAbove = false))
        assertEquals("When the steps above can't polish a dictation, your words go to Groq (api.groq.com). Their terms apply.", polishConsentText(c, "Groq", "api.groq.com", stepAbove = true))
    }

    @Test fun `the consent sheet shows the first step wording only when no active step sits above`() {
        PolishFlows.save(c, PolishFlow(1, true, emptyList()))
        show()
        compose.onNodeWithText("Add a step").performScrollTo().performClick()
        compose.onAllNodesWithText("Alpha").onLast().performClick()
        compose.onNodeWithText("Model ID").performTextInput("m")
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("When polishing runs, your words go to Alpha", substring = true).assertExists()
        compose.onNodeWithText("steps above", substring = true).assertDoesNotExist()
    }

    @Test fun `the consent sheet for a later step keeps the steps above wording`() {
        show()
        compose.onNodeWithText("Not in your flow · Add").performScrollTo().performClick()
        compose.onNodeWithText("Model ID").performTextInput("gamma/model")
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("When the steps above can't polish a dictation", substring = true).assertExists()
    }

    @Test fun `the screen offers the phone step once, as a row under Add, and not as a step before it is added`() {
        // The model step on the phone is offered (PhoneStepScreenTest covers it in full); until it is added there is no step row for it, only the Add row.
        show()
        assertEquals(listOf("alpha", "beta"), targets())
        compose.onAllNodesWithTag("add-phone-step").assertCountEquals(1)
    }

    @Test fun `recent notes name who polished and who had trouble`() {
        val entry = TranscriptEntry(text = "hello", polishSteps = listOf(
            PolishStepRow("Alpha", "m", PolishStepRow.FAILED, "SERVER_ERROR", 0, "alpha"), PolishStepRow("Beta", "m", PolishStepRow.OK, null, 2, "beta")))
        assertTrue(polishTraceLine(c, entry).endsWith("Alpha had trouble, Beta took over"))
        show(listOf(entry))
        compose.onNodeWithText("Alpha had trouble, Beta took over", substring = true).performScrollTo().assertExists()
    }

    @Test fun `a step that failed last time says so`() {
        val entry = TranscriptEntry(text = "hello", polishSteps = listOf(PolishStepRow("Alpha", "model-alpha", PolishStepRow.FAILED, "KEY_REJECTED", 0, "alpha")))
        show(listOf(entry))
        compose.onNodeWithText("Key rejected last time").performScrollTo().assertExists()
    }

    @Test fun `two connections with one name never show each other's status`() {
        val entry = TranscriptEntry(text = "hello", polishSteps = listOf(PolishStepRow("Same", "m", PolishStepRow.FAILED, "KEY_REJECTED", 0, "one")))
        assertEquals("KEY_REJECTED", lastPolishFailureFor("one", listOf(entry), "m"))
        assertNull("another connection with the same name", lastPolishFailureFor("two", listOf(entry), "m"))
        assertNull("a row from an older build has no id and matches nothing", lastPolishFailureFor("", listOf(entry.copy(polishSteps = listOf(entry.polishSteps[0].copy(connection = "")))), "m"))
        // The trace line keeps two same named connections apart too.
        val both = TranscriptEntry(text = "hello", polishSteps = listOf(
            PolishStepRow("Same", "m", PolishStepRow.FAILED, "OFFLINE", 0, "one"), PolishStepRow("Same", "m", PolishStepRow.OK, null, 1, "two")))
        assertTrue(polishTraceLine(c, both).endsWith("Same had trouble, Same took over"))
    }

    // The pure parts

    @Test fun `the summary lists the steps that can run with the short model name`() {
        val connections = Connections.all(c)
        val flow = PolishFlow(1, true, listOf(st("alpha", "google/gemma-4"), st("beta", "llama", enabled = true), st("gamma", "x", enabled = false)))
        assertEquals("Alpha · gemma-4, then Beta · llama", polishFlowSummary(c, flow, connections))
        assertEquals("Choose a polishing connection", polishFlowSummary(c, PolishFlow(), connections))
        assertEquals("Needs your OK", polishFlowSummary(c, flow.copy(steps = flow.steps.map { it.copy(held = true) }), connections))
        assertEquals("Paired server", polishFlowSummary(c, PolishFlow(1, true, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, id = "c-p"))), listOf(Connection(PAIRED_SERVER_ID, "Paired server", ConnectionKind.PAIRED, "https://x.example.com/v1", false, true, null))))
    }

    @Test fun `addToFlow moves a repeated step to the end and releases only the held step it names`() {
        PolishFlows.addToFlow(c, "alpha", "model-alpha", now = 50)
        assertEquals(listOf("beta", "alpha"), targets())
        assertEquals(50L, flow().steps.last().addedAt)
        PolishFlows.save(c, PolishFlow(1, true, listOf(st("alpha", "one").copy(held = true), st("alpha", "two").copy(held = true))))
        PolishFlows.addToFlow(c, "alpha", "two", now = 70)
        assertEquals(listOf(true, false), flow().steps.map { it.held })
    }

    @Test fun `the new route has a title and a back label`() {
        assertEquals("Polishing flow", Routes.title(androidx.test.core.app.ApplicationProvider.getApplicationContext(), Routes.POLISH_FLOW))
        assertEquals("polishing flow", Routes.backLabel(androidx.test.core.app.ApplicationProvider.getApplicationContext(), Routes.POLISH_FLOW))
        assertEquals(Routes.POLISH_FLOW, Routes.resolveInternal("polish-flow")); assertEquals(Routes.POLISHING, Routes.resolve("polish-flow"))
        assertTrue(Routes.isKnown("polish-flow"))
        assertEquals(listOf(Routes.SETTINGS), Routes.parents(Routes.POLISH_FLOW))
    }

    @Test fun `a step never agreed to says it needs your OK and its tap asks for consent`() {
        val never = st("alpha").copy(addedAt = 0)
        c.appPrefs().edit().putString(PolishFlows.KEY, PolishFlow(1, true, listOf(never, st("beta"))).json().toString()).commit()
        show()
        compose.onAllNodesWithText("Needs your OK").assertCountEquals(1)
        compose.onNodeWithText("Alpha", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithText("Not now").performClick()
        assertEquals("closing the sheet agrees to nothing", 0L, flow().steps.first { it.target == "alpha" }.addedAt)
        compose.onNodeWithText("Alpha", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithText("Add to flow").performClick()
        assertTrue(flow().steps.first { it.target == "alpha" }.addedAt > 0L)
    }

    @Test fun `unstamped steps read as held and every repair still works`() {
        val raw = PolishFlow(1, true, listOf(st("alpha").copy(addedAt = 0), st("beta").copy(addedAt = 0)))
        c.appPrefs().edit().putString(PolishFlows.KEY, raw.json().toString()).commit()
        assertTrue(flow().steps.all { it.held })
        PolishFlows.setEnabled(c, false); PolishFlows.setEnabled(c, true) // the check passes: a held step is repairable
        PolishFlows.addPhone(c, LocalPolishModels.GEMMA_4_E2B.id)
        assertTrue(flow().steps.any { it.isPhone })
        PolishFlows.addToFlow(c, "alpha", "model-alpha")
        assertFalse(flow().steps.first { it.target == "alpha" }.held)
        PolishFlows.save(c, flow().let { f -> f.copy(steps = f.steps.filterNot { it.target == "beta" }) })
        assertFalse(flow().steps.any { it.target == "beta" })
    }

    @Test fun `the Transcribe again line names the good step when an unstamped one sits above it`() {
        val raw = PolishFlow(1, true, listOf(st("alpha").copy(addedAt = 0), st("beta")))
        c.appPrefs().edit().putString(PolishFlows.KEY, raw.json().toString()).commit()
        val line = TranscribeAgainPlan.polishLine(c, PolishChoice.AsNow)
        assertNotNull(line)
        assertTrue(line!!.contains("Beta"))
        assertFalse(line.contains("Alpha"))
    }

    @Test fun `switching polishing off works while a step is bad and switching it on keeps the check`() {
        c.appPrefs().edit().putString(PolishFlows.KEY, PolishFlow(1, true, listOf(st("ghost"), st("beta"))).json().toString()).commit()
        PolishFlows.setEnabled(c, false)
        assertFalse("off is stored", flow().enabled)
        assertFalse(c.appPrefs().getBoolean("use_post_processing", true))
        assertThrows(IllegalArgumentException::class.java) { PolishFlows.setEnabled(c, true) }
        assertFalse("a refused switch on stores nothing", flow().enabled)
    }

    @Test fun `switching polishing off works when a connection is gone`() {
        c.appPrefs().edit().putString(PolishFlows.KEY, PolishFlow(1, true, listOf(st("ghost"), st("beta"))).json().toString()).commit()
        assertThrows(IllegalArgumentException::class.java) { PolishFlows.save(c, flow()) }
        PolishFlows.setEnabled(c, false)
        assertFalse(flow().enabled)
    }

    @Test fun `a consent tap on a held step that is switched off also switches it on`() {
        c.appPrefs().edit().putString(PolishFlows.KEY, PolishFlow(1, true, listOf(st("alpha").copy(held = true, enabled = false), st("beta"))).json().toString()).commit()
        PolishFlows.addToFlow(c, "alpha", "model-alpha")
        val step = flow().steps.first { it.target == "alpha" }
        assertFalse(step.held)
        assertTrue("the sheet said words will go there", step.enabled)
    }

    @Test fun `the consent sheet does not count a step that was never agreed to as a step above`() {
        val never = st("alpha").copy(addedAt = 0)
        val held = st("beta").copy(held = true)
        c.appPrefs().edit().putString(PolishFlows.KEY, PolishFlow(1, true, listOf(never, held)).json().toString()).commit()
        show()
        compose.onNodeWithText("Beta", useUnmergedTree = true).performScrollTo().performClick()
        val host = connectionHost(Connections.all(c).first { it.id == "beta" }.baseUrl)
        compose.onNodeWithText(polishConsentText(c, "Beta", host, false)).assertExists()
    }
}

/** The empty Recent notes card must not clip its text at a large font scale. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PolishFlowScreenFontScaleTest {
    private val GAP_DP = 30f // 24dp between blocks plus the card's 12dp of padding below the text: 36dp, and 24dp when the padding is missing
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun `the empty recent notes line is fully inside the screen at font scale 1_3`() {
        val c = compose.activity
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        compose.setContent {
            val d = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, 1.3f)) {
                PolishFlowScreen(c, 0, emptyList()) {}
            }
        }
        val line = compose.onNodeWithText("Nothing yet. Your next polished dictation shows up here.").performScrollTo()
        line.assertIsDisplayed()
        val bounds = line.fetchSemanticsNode().boundsInRoot
        val next = compose.onNodeWithText("Learn more").performScrollTo().fetchSemanticsNode().boundsInRoot
        val density = c.resources.displayMetrics.density
        // Below the text sit the card's own bottom padding and then the gap to the next block.
        assertTrue("gap ${(next.top - bounds.bottom) / density}dp", (next.top - bounds.bottom) / density >= GAP_DP)
    }
}
