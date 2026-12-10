package dev.sudharsana.babbleflow

// Plain Kotlin on purpose: no android or androidx import, no preference read, no file read. Everything comes in as an argument,
// so this file is the test table for Android and the spec for iOS (docs/designs/simple-by-default.md, "The Speech choice function").
// The class name SpeechChoice is already taken by the choice of Transcribe again, so no type here carries it.

/** What kind of place a step sends audio to. [MISSING] is a step whose connection is gone, or no longer does speech. */
internal enum class StepClass { PHONE, PAIRED_SERVER, OWN_NETWORK, CLOUD, MISSING }

/** The three cards of the Speech page. No card is marked in the mixed state, and none when nothing runs. */
internal enum class SpeechCard { PHONE, CLOUD, SERVER }

/** What the first step of the effective list can do right now. The first row that applies wins. */
internal enum class SpeechStatus { NEEDS_OK, NOTHING_RUNS, READY, PHONE_UNSUPPORTED, NEEDS_MODEL, NEEDS_KEY }

/** Whether a marked cloud or server card offers "Add this phone as a backup". */
internal enum class BackupAction { ADD, NONE }

/**
 * What the reader knows about one step. [name] is the model's name for a phone step (installed or not), else the connection's name; empty when
 * no model is chosen or the connection is gone. [canRun] is true when a take could start on the step right now.
 */
internal data class StepFacts(val cls: StepClass, val canRun: Boolean, val name: String = "")

/** One step of the effective list with what the reader knows about it. */
internal data class EffectiveStep(val step: FlowStep, val facts: StepFacts)

/**
 * The inputs of [speechChoice]. [flow] is the stored speech flow. [phoneReady] is true when a phone model is ready for the automatic last
 * resort. [phoneSupported] is true when the phone engine can run on this device. [privateSession] reads `runs` for a private session.
 * [facts] answers for one step of the stored flow, and for the This phone steps the rule adds itself.
 */
internal class SpeechChoiceInput(
    val flow: SpeechFlow,
    val phoneOnly: Boolean,
    val phoneReady: Boolean,
    val phoneSupported: Boolean,
    val privateSession: Boolean = false,
    val facts: (FlowStep) -> StepFacts,
)

/** The answer. Every screen that says where speech runs reads this and works out nothing of its own. */
internal data class SpeechChoiceOutput(
    val card: SpeechCard?,
    val first: FlowStep?, val firstName: String, val firstClass: StepClass?,
    val runs: FlowStep?, val runsName: String, val runsClass: StepClass?,
    val more: Int,
    val phone: FlowStep?, val phoneName: String, val phoneRuns: Boolean,
    val phoneBackup: Boolean, val backupAction: BackupAction,
    val status: SpeechStatus,
    val lockedByPhoneOnly: Boolean, val cloudOff: Boolean,
    val heldStep: Boolean, val heldNames: List<String>,
    val privateSkip: Boolean, val phoneSupported: Boolean,
    /** The effective list E itself, in order, so a test can set it beside what a take does. No screen needs it. */
    val effective: List<EffectiveStep>,
)

/**
 * Where speech runs and which card says so. Builds the effective list E the way a take does: [PhoneOnly.restrict] or [withLastResort] on the
 * stored flow first, then the active steps, then the steps whose connection is gone, then the cloud steps when the stored `cloud_allowed` is
 * false. Whether a step can run never changes E: it only changes `runs` and the status.
 */
internal fun speechChoice(input: SpeechChoiceInput): SpeechChoiceOutput {
    val stored = input.flow
    // The last resort is decided on the stored flow, before anything is dropped.
    val base = if (input.phoneOnly) PhoneOnly.restrict(stored, on = true) else withLastResort(stored, input.phoneReady)
    val effective = base.steps.filter { it.active }
        .map { it to input.facts(it) }
        .filter { (_, f) -> f.cls != StepClass.MISSING }
        .filter { (_, f) -> stored.cloudAllowed || f.cls != StepClass.CLOUD }

    val first = effective.firstOrNull()
    val runs = effective.firstOrNull { (step, f) -> f.canRun && !(input.privateSession && step.skipInPrivate) }
    val phone = effective.firstOrNull { (_, f) -> f.cls == StepClass.PHONE }

    val card = when {
        first == null -> null
        effective.all { (_, f) -> f.cls == StepClass.PHONE } -> SpeechCard.PHONE
        first.second.cls == StepClass.CLOUD && effective.drop(1).all { (_, f) -> f.cls == StepClass.PHONE } -> SpeechCard.CLOUD
        first.second.cls == StepClass.PAIRED_SERVER && effective.drop(1).all { (_, f) -> f.cls == StepClass.PHONE } -> SpeechCard.SERVER
        else -> null
    }

    val switchedOn = stored.steps.filter { it.enabled }
    val status = when {
        first == null -> if (switchedOn.isNotEmpty() && switchedOn.all { it.held }) SpeechStatus.NEEDS_OK else SpeechStatus.NOTHING_RUNS
        first.second.canRun -> SpeechStatus.READY
        first.second.cls == StepClass.PHONE -> if (input.phoneSupported) SpeechStatus.NEEDS_MODEL else SpeechStatus.PHONE_UNSUPPORTED
        else -> SpeechStatus.NEEDS_KEY
    }

    val phoneBackup = (card == SpeechCard.CLOUD || card == SpeechCard.SERVER) && effective.drop(1).any { (_, f) -> f.cls == StepClass.PHONE && f.canRun }
    val phoneAheadOfFirst = first != null && stored.steps.indexOf(first.first).let { at -> at > 0 && stored.steps.take(at).any { it.isPhone } }
    val backupAction = if ((card == SpeechCard.CLOUD || card == SpeechCard.SERVER) && !phoneBackup && status == SpeechStatus.READY &&
        input.phoneReady && input.phoneSupported && !phoneAheadOfFirst) BackupAction.ADD else BackupAction.NONE

    val held = switchedOn.filter { it.held }
    return SpeechChoiceOutput(
        card = card,
        first = first?.first, firstName = first?.second?.name.orEmpty(), firstClass = first?.second?.cls,
        runs = runs?.first, runsName = runs?.second?.name.orEmpty(), runsClass = runs?.second?.cls,
        more = (effective.size - 1).coerceAtLeast(0),
        phone = phone?.first, phoneName = phone?.second?.name.orEmpty(), phoneRuns = phone?.second?.canRun == true,
        phoneBackup = phoneBackup, backupAction = backupAction,
        status = status,
        lockedByPhoneOnly = input.phoneOnly, cloudOff = !stored.cloudAllowed,
        heldStep = held.isNotEmpty(), heldNames = held.map { input.facts(it).name }.filter { it.isNotBlank() },
        privateSkip = first?.first?.skipInPrivate == true, phoneSupported = input.phoneSupported,
        effective = effective.map { (step, facts) -> EffectiveStep(step, facts) },
    )
}
