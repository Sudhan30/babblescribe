package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals

/**
 * The rows of the table in docs/designs/simple-by-default.md, "The Speech choice function", as data. [SpeechChoiceTableTest] runs the pure function on
 * them and [SpeechChoiceAgreementTest] builds each one in a real app and runs the reader and a take on it, so one list of expectations holds both.
 *
 * Shorthand, as in the design: P a This phone step, C a service step (A and B when there are two), S the paired server, O a server on the user's own
 * network, M a step whose connection is gone. A step is `+` when it can run and `-` when it cannot: a phone step runs when the phone model is installed
 * ([PhoneModel.INSTALLED]), a service or a server when its key is there.
 */
internal enum class Kind { P, C, A, B, S, O, M }

/** The phone model of the test phone: none chosen, one chosen and not downloaded, or one installed. */
internal enum class PhoneModel { NONE, MISSING, INSTALLED }

/** One stored step. Two steps of the same [kind] share one connection (row 30). */
internal data class Spec(val kind: Kind, val runs: Boolean = true, val off: Boolean = false, val held: Boolean = false, val skipInPrivate: Boolean = false)

/** What the function must answer for a row. Names are the fixture's: "Model" for a model, and "Service", "A", "B", "Server" and "Own" for a connection. */
internal data class Expect(
    val card: SpeechCard?,
    val status: SpeechStatus,
    /** The stored position of the first step of E: "s0", "s1", ... or "s-phone" for a step the rule adds. Null when E is empty. */
    val firstId: String?, val firstName: String, val firstClass: StepClass?,
    val runsId: String?, val runsName: String, val runsClass: StepClass?,
    val more: Int,
    val phoneId: String? = null, val phoneName: String = "", val phoneRuns: Boolean = false,
    val phoneBackup: Boolean = false, val backupAction: BackupAction = BackupAction.NONE,
    val heldNames: List<String> = emptyList(),
    val privateSkip: Boolean = false,
    val locked: Boolean = false, val cloudOff: Boolean = false,
    /** The read for a private session, when it differs: only `runs` changes (rows 31a and 31b). */
    val privateRuns: Triple<String?, String, StepClass?>? = null,
)

internal data class ChoiceRow(
    val number: String,
    val stored: List<Spec>,
    val expect: Expect,
    val phoneOnly: Boolean = false,
    val cloudAllowed: Boolean = true,
    val phoneModel: PhoneModel = PhoneModel.NONE,
    val phoneSupported: Boolean = true,
    /** A stored `speech_flow_v2` that cannot be read: the flow is read as the phone alone (rows 25a and 25b). */
    val raw: String? = null,
    /** The first run choice that may sit beside the flow. The function never reads it (row 24). */
    val savedChoice: String? = null,
)

internal object SpeechChoiceRows {
    private val P = Spec(Kind.P)
    private val Pn = Spec(Kind.P, runs = false)
    private val C = Spec(Kind.C)
    private val Cn = Spec(Kind.C, runs = false)
    private val A = Spec(Kind.A)
    private val B = Spec(Kind.B)
    private val S = Spec(Kind.S)
    private val Sn = Spec(Kind.S, runs = false)
    private val O = Spec(Kind.O)
    private val M = Spec(Kind.M)

    private val PHONE = StepClass.PHONE
    private val CLOUD = StepClass.CLOUD
    private val SERVER = StepClass.PAIRED_SERVER
    private val OWN = StepClass.OWN_NETWORK
    private val READY = SpeechStatus.READY

    val all: List<ChoiceRow> = listOf(
        ChoiceRow("1", listOf(Pn), Expect(SpeechCard.PHONE, SpeechStatus.NEEDS_MODEL, "s0", "", PHONE, null, "", null, 0, phoneId = "s0")),
        ChoiceRow("2", listOf(P), Expect(SpeechCard.PHONE, READY, "s0", "Model", PHONE, "s0", "Model", PHONE, 0, "s0", "Model", true), phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("2b", listOf(P, C.copy(off = true)), Expect(SpeechCard.PHONE, READY, "s0", "Model", PHONE, "s0", "Model", PHONE, 0, "s0", "Model", true), phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("3a", listOf(Pn), Expect(SpeechCard.PHONE, SpeechStatus.NEEDS_MODEL, "s0", "", PHONE, null, "", null, 0, phoneId = "s0")),
        ChoiceRow("3b", listOf(Pn), Expect(SpeechCard.PHONE, SpeechStatus.NEEDS_MODEL, "s0", "Model", PHONE, null, "", null, 0, phoneId = "s0", phoneName = "Model"), phoneModel = PhoneModel.MISSING),
        ChoiceRow("4", listOf(C, P), Expect(SpeechCard.CLOUD, READY, "s0", "Service", CLOUD, "s0", "Service", CLOUD, 1, "s1", "Model", true, phoneBackup = true), phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("5", listOf(C, Pn), Expect(SpeechCard.CLOUD, READY, "s0", "Service", CLOUD, "s0", "Service", CLOUD, 1, phoneId = "s1")),
        ChoiceRow("6", listOf(C), Expect(SpeechCard.CLOUD, READY, "s0", "Service", CLOUD, "s0", "Service", CLOUD, 0)),
        ChoiceRow("6b", listOf(C), Expect(SpeechCard.CLOUD, READY, "s0", "Service", CLOUD, "s0", "Service", CLOUD, 0, backupAction = BackupAction.ADD), phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("7", listOf(S, P), Expect(SpeechCard.SERVER, READY, "s0", "Server", SERVER, "s0", "Server", SERVER, 1, "s1", "Model", true, phoneBackup = true), phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("7b", listOf(S, Pn), Expect(SpeechCard.SERVER, READY, "s0", "Server", SERVER, "s0", "Server", SERVER, 1, phoneId = "s1")),
        ChoiceRow("8", listOf(S), Expect(SpeechCard.SERVER, READY, "s0", "Server", SERVER, "s0", "Server", SERVER, 0)),
        ChoiceRow("8b", listOf(S), Expect(SpeechCard.SERVER, READY, "s0", "Server", SERVER, "s0", "Server", SERVER, 0, backupAction = BackupAction.ADD), phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("9a", listOf(C, S), Expect(null, READY, "s0", "Service", CLOUD, "s0", "Service", CLOUD, 1)),
        ChoiceRow("9b", listOf(S, C), Expect(null, READY, "s0", "Server", SERVER, "s0", "Server", SERVER, 2, "s-phone", "Model", true), phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("10", listOf(A, B), Expect(null, READY, "s0", "A", CLOUD, "s0", "A", CLOUD, 2, "s-phone", "Model", true), phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("11", listOf(P, C), Expect(null, READY, "s0", "Model", PHONE, "s0", "Model", PHONE, 1, "s0", "Model", true), phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("12", listOf(Pn, C), Expect(null, SpeechStatus.NEEDS_MODEL, "s0", "", PHONE, "s1", "Service", CLOUD, 1, "s0")),
        ChoiceRow("13a", listOf(C), Expect(SpeechCard.PHONE, READY, "s-phone", "Model", PHONE, "s-phone", "Model", PHONE, 0, "s-phone", "Model", true, locked = true),
            phoneOnly = true, phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("13b", listOf(C), Expect(SpeechCard.PHONE, SpeechStatus.NEEDS_MODEL, "s-phone", "", PHONE, null, "", null, 0, "s-phone", locked = true), phoneOnly = true),
        ChoiceRow("14", listOf(C, P), Expect(SpeechCard.PHONE, READY, "s1", "Model", PHONE, "s1", "Model", PHONE, 0, "s1", "Model", true, cloudOff = true),
            cloudAllowed = false, phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("15a", listOf(S, C), Expect(SpeechCard.SERVER, READY, "s0", "Server", SERVER, "s0", "Server", SERVER, 0, cloudOff = true), cloudAllowed = false),
        ChoiceRow("15b", listOf(S, C), Expect(SpeechCard.SERVER, READY, "s0", "Server", SERVER, "s0", "Server", SERVER, 1, "s-phone", "Model", true, phoneBackup = true, cloudOff = true),
            cloudAllowed = false, phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("16", listOf(C), Expect(null, SpeechStatus.NOTHING_RUNS, null, "", null, null, "", null, 0, cloudOff = true), cloudAllowed = false),
        ChoiceRow("17", listOf(O, P), Expect(null, READY, "s0", "Own", OWN, "s0", "Own", OWN, 1, "s1", "Model", true, cloudOff = true), cloudAllowed = false, phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("18", listOf(O), Expect(null, READY, "s0", "Own", OWN, "s0", "Own", OWN, 0)),
        ChoiceRow("19a", listOf(M, P), Expect(SpeechCard.PHONE, READY, "s1", "Model", PHONE, "s1", "Model", PHONE, 0, "s1", "Model", true), phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("19b", listOf(M), Expect(null, SpeechStatus.NOTHING_RUNS, null, "", null, null, "", null, 0)),
        ChoiceRow("19c", listOf(M, C), Expect(SpeechCard.CLOUD, READY, "s1", "Service", CLOUD, "s1", "Service", CLOUD, 1, "s-phone", "Model", true, phoneBackup = true), phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("20", listOf(C.copy(held = true), P), Expect(SpeechCard.PHONE, READY, "s1", "Model", PHONE, "s1", "Model", PHONE, 0, "s1", "Model", true, heldNames = listOf("Service")),
            phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("21a", listOf(C.copy(held = true)), Expect(null, SpeechStatus.NEEDS_OK, null, "", null, null, "", null, 0, heldNames = listOf("Service"))),
        ChoiceRow("21b", listOf(C.copy(off = true), P.copy(off = true)), Expect(null, SpeechStatus.NOTHING_RUNS, null, "", null, null, "", null, 0)),
        ChoiceRow("22", emptyList(), Expect(null, SpeechStatus.NOTHING_RUNS, null, "", null, null, "", null, 0)),
        ChoiceRow("23", listOf(A.copy(off = true), B, P), Expect(SpeechCard.CLOUD, READY, "s1", "B", CLOUD, "s1", "B", CLOUD, 1, "s2", "Model", true, phoneBackup = true), phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("24", listOf(P), Expect(SpeechCard.PHONE, READY, "s0", "Model", PHONE, "s0", "Model", PHONE, 0, "s0", "Model", true), phoneModel = PhoneModel.INSTALLED, savedChoice = "cloud"),
        ChoiceRow("25a", listOf(P), Expect(SpeechCard.PHONE, READY, "s0", "Model", PHONE, "s0", "Model", PHONE, 0, "s0", "Model", true), phoneModel = PhoneModel.INSTALLED,
            raw = """{"version":3,"steps":[]}"""),
        ChoiceRow("25b", listOf(Pn), Expect(SpeechCard.PHONE, SpeechStatus.NEEDS_MODEL, "s0", "", PHONE, null, "", null, 0, phoneId = "s0"), raw = "this is not a flow"),
        ChoiceRow("26", listOf(C, P), Expect(SpeechCard.CLOUD, READY, "s0", "Service", CLOUD, "s0", "Service", CLOUD, 1, "s1", "Model", true, phoneBackup = true), phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("27a", listOf(Pn), Expect(SpeechCard.PHONE, SpeechStatus.PHONE_UNSUPPORTED, "s0", "", PHONE, null, "", null, 0, phoneId = "s0"), phoneSupported = false),
        ChoiceRow("27b", listOf(C, Pn), Expect(SpeechCard.CLOUD, READY, "s0", "Service", CLOUD, "s0", "Service", CLOUD, 1, phoneId = "s1"), phoneSupported = false),
        ChoiceRow("28", listOf(Cn, P), Expect(SpeechCard.CLOUD, SpeechStatus.NEEDS_KEY, "s0", "Service", CLOUD, "s1", "Model", PHONE, 1, "s1", "Model", true, phoneBackup = true),
            phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("29", listOf(Cn), Expect(SpeechCard.CLOUD, SpeechStatus.NEEDS_KEY, "s0", "Service", CLOUD, null, "", null, 0)),
        ChoiceRow("29b", listOf(Sn), Expect(SpeechCard.SERVER, SpeechStatus.NEEDS_KEY, "s0", "Server", SERVER, null, "", null, 0)),
        ChoiceRow("30", listOf(A, A, P), Expect(null, READY, "s0", "A", CLOUD, "s0", "A", CLOUD, 2, "s2", "Model", true), phoneModel = PhoneModel.INSTALLED),
        ChoiceRow("31a", listOf(C.copy(skipInPrivate = true)), Expect(SpeechCard.CLOUD, READY, "s0", "Service", CLOUD, "s0", "Service", CLOUD, 0, privateSkip = true,
            privateRuns = Triple(null, "", null))),
        ChoiceRow("31b", listOf(C.copy(skipInPrivate = true), P), Expect(SpeechCard.CLOUD, READY, "s0", "Service", CLOUD, "s0", "Service", CLOUD, 1, "s1", "Model", true, phoneBackup = true,
            privateSkip = true, privateRuns = Triple("s1", "Model", PHONE)), phoneModel = PhoneModel.INSTALLED),
    )
}

internal object ChoiceAsserts {
    /**
     * Asserts every output of [out] against the row. [real] is true when [out] came from the reader in an app: the step the rule adds for an unreadable
     * stored flow then has the id "s-phone", and the names of models are the catalog's, so they are not compared.
     */
    fun assertMatches(row: ChoiceRow, out: SpeechChoiceOutput, real: Boolean) {
        val e = row.expect
        val at = "row ${row.number}: "
        fun id(x: String?) = if (real && row.raw != null && x == "s0") "s-phone" else x
        assertEquals(at + "card", e.card, out.card)
        assertEquals(at + "status", e.status, out.status)
        assertEquals(at + "first", id(e.firstId), out.first?.id)
        assertEquals(at + "firstClass", e.firstClass, out.firstClass)
        assertEquals(at + "runs", id(e.runsId), out.runs?.id)
        assertEquals(at + "runsClass", e.runsClass, out.runsClass)
        assertEquals(at + "more", e.more, out.more)
        assertEquals(at + "phone", id(e.phoneId), out.phone?.id)
        assertEquals(at + "phoneRuns", e.phoneRuns, out.phoneRuns)
        assertEquals(at + "phoneBackup", e.phoneBackup, out.phoneBackup)
        assertEquals(at + "backupAction", e.backupAction, out.backupAction)
        assertEquals(at + "heldNames", e.heldNames, out.heldNames)
        assertEquals(at + "heldStep", e.heldNames.isNotEmpty(), out.heldStep)
        assertEquals(at + "privateSkip", e.privateSkip, out.privateSkip)
        assertEquals(at + "lockedByPhoneOnly", e.locked, out.lockedByPhoneOnly)
        assertEquals(at + "cloudOff", e.cloudOff, out.cloudOff)
        assertEquals(at + "phoneSupported", row.phoneSupported, out.phoneSupported)
        assertEquals(at + "effective", if (e.firstId == null) 0 else e.more + 1, out.effective.size)
        if (!real) {
            assertEquals(at + "firstName", e.firstName, out.firstName)
            assertEquals(at + "runsName", e.runsName, out.runsName)
            assertEquals(at + "phoneName", e.phoneName, out.phoneName)
        }
    }
}
