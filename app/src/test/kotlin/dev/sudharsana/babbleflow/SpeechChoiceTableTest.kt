package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One case per row of the table in docs/designs/simple-by-default.md ("The Speech choice function", "The table"), named by its row number, each asserting
 * every output of [speechChoice]. The rows are data in [SpeechChoiceRows]; [SpeechChoiceAgreementTest] builds the same rows in a real app.
 */
class SpeechChoiceTableTest {
    private fun row(number: String) = SpeechChoiceRows.all.single { it.number == number }

    /** The pure function on a row, with the fixture's names and with the rule "a phone step runs when the phone model is installed". */
    private fun read(row: ChoiceRow, privateSession: Boolean = false): SpeechChoiceOutput {
        val steps = row.stored.mapIndexed { i, spec ->
            val target = if (spec.kind == Kind.P) PHONE_TARGET else "c-" + spec.kind.name
            FlowStep(target, enabled = !spec.off, skipInPrivate = spec.skipInPrivate, addedAt = if (spec.kind == Kind.P) 0 else 1, held = spec.held, id = "s$i", model = "m$i")
        }
        val modelReady = row.phoneModel == PhoneModel.INSTALLED && row.phoneSupported
        val phoneName = if (row.phoneModel == PhoneModel.NONE) "" else "Model"
        val byId = row.stored.indices.associate { "s$it" to row.stored[it] }
        val facts = { step: FlowStep ->
            // The steps the rule adds (the last resort, or the one a phone only flow implies) are phone steps with no stored position.
            val spec = byId[step.id]
            when (spec?.kind ?: Kind.P) {
                Kind.P -> StepFacts(StepClass.PHONE, modelReady, phoneName)
                Kind.C -> StepFacts(StepClass.CLOUD, spec!!.runs, "Service")
                Kind.A -> StepFacts(StepClass.CLOUD, spec!!.runs, "A")
                Kind.B -> StepFacts(StepClass.CLOUD, spec!!.runs, "B")
                Kind.S -> StepFacts(StepClass.PAIRED_SERVER, spec!!.runs, "Server")
                Kind.O -> StepFacts(StepClass.OWN_NETWORK, spec!!.runs, "Own")
                Kind.M -> StepFacts(StepClass.MISSING, false)
            }
        }
        val flow = SpeechFlow(2, steps, cloudAllowed = row.cloudAllowed)
        return speechChoice(SpeechChoiceInput(flow, row.phoneOnly, modelReady, row.phoneSupported, privateSession, facts))
    }

    private fun assertRow(number: String) {
        val row = row(number); val e = row.expect
        val out = read(row)
        val at = "row $number: "
        ChoiceAsserts.assertMatches(row, out, real = false)
        e.privateRuns?.let { (id, name, cls) ->
            val priv = read(row, privateSession = true)
            assertEquals(at + "private runs", id, priv.runs?.id)
            assertEquals(at + "private runsName", name, priv.runsName)
            assertEquals(at + "private runsClass", cls, priv.runsClass)
            // Only runs, runsName and runsClass differ for a private session.
            assertEquals(at + "private reading changes only the run", out.copy(runs = priv.runs, runsName = priv.runsName, runsClass = priv.runsClass), priv)
        }
    }

    @Test fun `row 1 fresh install, phone with no model`() = assertRow("1")
    @Test fun `row 2 phone with a model`() = assertRow("2")
    @Test fun `row 2b phone with a model, a service switched off behind it`() = assertRow("2b")
    @Test fun `row 3a phone, model name blank`() = assertRow("3a")
    @Test fun `row 3b phone, model chosen and not on the phone`() = assertRow("3b")
    @Test fun `row 4 service then phone`() = assertRow("4")
    @Test fun `row 5 service then a phone that cannot run`() = assertRow("5")
    @Test fun `row 6 service alone, no phone model`() = assertRow("6")
    @Test fun `row 6b service alone, a phone model ready`() = assertRow("6b")
    @Test fun `row 7 server then phone`() = assertRow("7")
    @Test fun `row 7b server then a phone that cannot run`() = assertRow("7b")
    @Test fun `row 8 server alone`() = assertRow("8")
    @Test fun `row 8b server alone, a phone model ready`() = assertRow("8b")
    @Test fun `row 9a service then server`() = assertRow("9a")
    @Test fun `row 9b server then service, last resort added`() = assertRow("9b")
    @Test fun `row 10 two services, last resort added`() = assertRow("10")
    @Test fun `row 11 phone then service`() = assertRow("11")
    @Test fun `row 12 phone that cannot run, then service`() = assertRow("12")
    @Test fun `row 13a On this phone only, a model installed`() = assertRow("13a")
    @Test fun `row 13b On this phone only, no model`() = assertRow("13b")
    @Test fun `row 14 cloud off, service then phone`() = assertRow("14")
    @Test fun `row 15a cloud off, server then service, no phone model`() = assertRow("15a")
    @Test fun `row 15b cloud off, server then service, phone model ready`() = assertRow("15b")
    @Test fun `row 16 cloud off, service alone`() = assertRow("16")
    @Test fun `row 17 cloud off, own network server then phone`() = assertRow("17")
    @Test fun `row 18 own network server alone`() = assertRow("18")
    @Test fun `row 19a missing connection then phone`() = assertRow("19a")
    @Test fun `row 19b missing connection alone`() = assertRow("19b")
    @Test fun `row 19c missing connection then service, phone model ready`() = assertRow("19c")
    @Test fun `row 20 held service then phone`() = assertRow("20")
    @Test fun `row 21a every step on is held`() = assertRow("21a")
    @Test fun `row 21b every step switched off`() = assertRow("21b")
    @Test fun `row 22 empty flow`() = assertRow("22")
    @Test fun `row 23 first service switched off`() = assertRow("23")
    @Test fun `row 24 service saved but not in the flow`() = assertRow("24")
    @Test fun `row 25a unreadable stored flow, model installed`() = assertRow("25a")
    @Test fun `row 25b unreadable stored flow, no model`() = assertRow("25b")
    @Test fun `row 26 upgraded install, service then phone`() = assertRow("26")
    @Test fun `row 27a phone engine cannot run, phone alone`() = assertRow("27a")
    @Test fun `row 27b phone engine cannot run, service then phone`() = assertRow("27b")
    @Test fun `row 28 service without a key, then phone`() = assertRow("28")
    @Test fun `row 29 service without a key`() = assertRow("29")
    @Test fun `row 29b server without its token`() = assertRow("29b")
    @Test fun `row 30 two steps of one service then phone`() = assertRow("30")
    @Test fun `row 31a service that sits out private sessions`() = assertRow("31a")
    @Test fun `row 31b service that sits out private sessions, then phone`() = assertRow("31b")

    @Test fun `the table in the test lists every row of the design`() {
        // Unit tests run in the app folder.
        val design = java.io.File("../docs/designs/simple-by-default.md")
        assertTrue("the design the table comes from is missing", design.exists())
        val numbers = Regex("^\\| (\\d+[a-c]?) \\| ", RegexOption.MULTILINE).findAll(design.readText().substringAfter("### The table").substringBefore("**Notes on the table.**"))
            .map { it.groupValues[1] }.toList()
        assertEquals(numbers, SpeechChoiceRows.all.map { it.number })
    }

    @Test fun `no step of a held flow is named when the connection is gone`() {
        // A held step whose connection is gone has no name to show, so the held names stay clean.
        val flow = SpeechFlow(2, listOf(FlowStep("gone", held = true, addedAt = 1, id = "h", model = "m")))
        val out = speechChoice(SpeechChoiceInput(flow, false, false, true) { StepFacts(StepClass.MISSING, false) })
        assertTrue(out.heldStep)
        assertTrue(out.heldNames.isEmpty())
        assertEquals(SpeechStatus.NEEDS_OK, out.status)
        assertNull(out.first)
    }

    @Test fun `a phone step stored ahead of the marked service blocks the backup action`() {
        // Not a row of the table: a switched off phone step ahead of the service. usePhone would put it back ahead of the service, so no action is offered.
        val cloud = ChoiceRow("x", listOf(Spec(Kind.P, off = true), Spec(Kind.C)), SpeechChoiceRows.all.single { it.number == "6b" }.expect, phoneModel = PhoneModel.INSTALLED)
        val out = read(cloud)
        assertEquals(SpeechCard.CLOUD, out.card)
        assertEquals(SpeechStatus.READY, out.status)
        assertEquals(BackupAction.NONE, out.backupAction)
        // The same flow with the phone step behind the service offers it (row 6b's shape, one switched off phone step after the service).
        val behind = read(ChoiceRow("y", listOf(Spec(Kind.C), Spec(Kind.P, off = true)), cloud.expect, phoneModel = PhoneModel.INSTALLED))
        assertEquals(BackupAction.ADD, behind.backupAction)
    }

    @Test fun `a phone only flow keeps its stored phone steps and counts a held one as missing`() {
        val stored = ChoiceRow("x", listOf(Spec(Kind.C), Spec(Kind.P, held = true)), SpeechChoiceRows.all.single { it.number == "13a" }.expect, phoneOnly = true, phoneModel = PhoneModel.INSTALLED)
        val out = read(stored)
        // The held phone step is not active, so the rule falls back to the one implied step.
        assertEquals("s-phone", out.first?.id)
        assertEquals(SpeechCard.PHONE, out.card)
        assertTrue(out.lockedByPhoneOnly)
        val kept = read(ChoiceRow("y", listOf(Spec(Kind.C), Spec(Kind.P)), stored.expect, phoneOnly = true, phoneModel = PhoneModel.INSTALLED))
        assertEquals("s1", kept.first?.id)
    }
}
