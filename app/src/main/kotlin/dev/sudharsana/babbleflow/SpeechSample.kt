package dev.sudharsana.babbleflow

import androidx.compose.ui.res.stringResource
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.QuietDialog
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.launch

/**
 * How a sample test ended, as a value. [note] is the sentence the screen renders in the phone's language (`connectionNote`); [name] is the connection's
 * own name where the sentence names the service. Nothing from the service (an HTTP code, a body, an error text) is kept here: the usage row that
 * [SpeechSample.run] writes already holds the closed failure kind and status for diagnostics.
 */
internal data class SpeechSampleResult(val verdict: Verdict, val note: ConnectionNote, val name: String = "") {
    enum class Verdict { WORKS, WRONG_ADDRESS, KEY_REJECTED, MODEL_REJECTED, OUT_OF_CREDIT, BUSY, OFFLINE, TIMEOUT, BLOCKED, SERVICE_PROBLEM, OTHER }

    val ok get() = verdict == Verdict.WORKS

    companion object {
        /** A sample that never started: the typed problem says why, and any other failure gets the plain "check this connection". */
        fun refused(e: Throwable): SpeechSampleResult =
            if (e is ConnectionProblem) SpeechSampleResult(Verdict.OTHER, e.note, e.name) else SpeechSampleResult(Verdict.OTHER, ConnectionNote.CHECK_CONNECTION)
    }
}

/**
 * "Test with a short sample": one second of silence goes through the real transcription engine with the chosen model, so a
 * wrong address, key or model shows up before a dictation depends on it. Silence that comes back empty is a pass.
 */
internal object SpeechSample {
    private const val SAMPLE_MS = 1_000
    private const val SAMPLE_RATE = 16_000

    /** One second of 16 kHz, 16 bit mono silence. */
    internal fun silence() = ByteArray(SAMPLE_RATE * 2 * SAMPLE_MS / 1000)

    /** True for a service outside the user's own network, or any ElevenLabs address: the audio goes to a third party. */
    fun isCloud(connection: Connection) = connection.kind.fixedProvider || !connection.isPrivate()

    /**
     * Whether the user must agree before the sample leaves the phone. A cloud connection is covered only when the saved copy of it,
     * at the same address, already has an active step in the speech flow: that step carries the user's agreement.
     */
    fun needsConsent(c: Context, connection: Connection): Boolean {
        if (!isCloud(connection)) return false
        val saved = Connections.get(c, connection.id) ?: return true
        if (connectionOrigin(saved.baseUrl) != connectionOrigin(connection.baseUrl)) return true
        return SpeechFlows.load(c).steps.none { it.target == connection.id && it.active }
    }

    /** What [outcome] means for [connection], as a verdict and a note. Pure. */
    fun explain(outcome: SpeechOutcome, connection: Connection): SpeechSampleResult {
        val name = connection.name.trim().take(40)
        fun result(verdict: SpeechSampleResult.Verdict, note: ConnectionNote) = SpeechSampleResult(verdict, note, name)
        return when (outcome) {
            is SpeechOutcome.Text -> result(SpeechSampleResult.Verdict.WORKS, ConnectionNote.WORKS)
            is SpeechOutcome.Failed -> when {
                // The engine refuses for two causes: the On this phone only switch (it stamps [PhoneOnly.REFUSED], an app constant, on any address)
                // or an address outside the person's own network. Say which, so a server on their own network is not blamed.
                outcome.addressRefused && outcome.note == PhoneOnly.REFUSED -> result(SpeechSampleResult.Verdict.BLOCKED, ConnectionNote.NOT_SENT_THIS_PHONE_ONLY)
                outcome.addressRefused -> result(SpeechSampleResult.Verdict.BLOCKED, ConnectionNote.NOT_SENT_ADDRESS)
                outcome.kind == FailureKind.EMPTY -> result(SpeechSampleResult.Verdict.WORKS, ConnectionNote.WORKS_SILENT)
                outcome.kind == FailureKind.KEY_REJECTED ->
                    result(SpeechSampleResult.Verdict.KEY_REJECTED, if (connection.kind == ConnectionKind.PAIRED) ConnectionNote.TOKEN_NOT_ACCEPTED else ConnectionNote.KEY_NOT_ACCEPTED)
                outcome.kind == FailureKind.QUOTA_EXHAUSTED -> result(SpeechSampleResult.Verdict.OUT_OF_CREDIT, ConnectionNote.OUT_OF_CREDIT)
                outcome.kind == FailureKind.RATE_LIMITED -> result(SpeechSampleResult.Verdict.BUSY, ConnectionNote.BUSY)
                outcome.status in setOf(400, 404, 422) && outcome.modelHint -> result(SpeechSampleResult.Verdict.MODEL_REJECTED, ConnectionNote.MODEL_NOT_ACCEPTED)
                // A JSON error from the service proves the request reached its API, so a 404 or 405 is not a wrong address then. Only that yes or no is read.
                (outcome.status == 404 || outcome.status == 405) && !outcome.jsonAnswer -> result(SpeechSampleResult.Verdict.WRONG_ADDRESS, ConnectionNote.WRONG_ADDRESS)
                outcome.status == 400 || outcome.status == 404 || outcome.status == 405 || outcome.status == 422 -> result(SpeechSampleResult.Verdict.OTHER, ConnectionNote.NOT_ACCEPTED)
                outcome.kind == FailureKind.SERVER_ERROR && outcome.status != null -> result(SpeechSampleResult.Verdict.SERVICE_PROBLEM, ConnectionNote.SERVICE_PROBLEM)
                isTimeout(outcome) -> result(SpeechSampleResult.Verdict.TIMEOUT, ConnectionNote.TOOK_TOO_LONG)
                outcome.kind == FailureKind.OFFLINE -> result(SpeechSampleResult.Verdict.OFFLINE, ConnectionNote.CANNOT_REACH)
                outcome.kind == FailureKind.DEADLINE_OR_BAD_RESPONSE && outcome.status != null -> result(SpeechSampleResult.Verdict.OTHER, ConnectionNote.UNUSUAL_ANSWER)
                else -> result(SpeechSampleResult.Verdict.OTHER, ConnectionNote.DID_NOT_GO_THROUGH)
            }
        }
    }

    private fun isTimeout(f: SpeechOutcome.Failed) = f.status == null && f.note.contains("time", ignoreCase = true) &&
        (f.note.contains("timeout", ignoreCase = true) || f.note.contains("timed out", ignoreCase = true))

    /**
     * Runs the sample. Nothing here logs the key or the audio. A cloud connection is refused while Phone and my server only is on,
     * and a usage row is written like any other call.
     */
    suspend fun run(
        c: Context, connection: Connection, model: String, language: String, key: String,
        sink: UsageSink = UsageSinks.sink(c), prices: () -> PriceTable? = UsageSinks.prices(c),
        deadline: StepDeadline? = null,
    ): SpeechSampleResult {
        val step: RouteStep = try {
            if (!connection.supports(Task.SPEECH)) throw ConnectionProblem(ConnectionNote.NO_SPEECH, "This connection does not do speech.")
            if (model.isBlank()) throw ConnectionProblem(ConnectionNote.MODEL_NEEDED, "Type a model name first.")
            connection.validate(key.trim())
            SpeechFlows.routeStepWith(FlowStep(connection.id, addedAt = 0, id = "sample", model = model.trim(), language = language.trim().ifBlank { "auto" }), connection, key.trim())
        } catch (e: Exception) {
            return SpeechSampleResult.refused(e)
        }
        val cloudAllowed = SpeechFlows.load(c).cloudAllowed
        val network = step.engine.caps.network
        if (!cloudAllowed && network == EngineNetwork.CLOUD) {
            return SpeechSampleResult(SpeechSampleResult.Verdict.BLOCKED, ConnectionNote.NOT_SENT_PHONE_ONLY)
        }
        val request = SpeechRequest(silence(), emptySet(), emptyList()).let { if (!cloudAllowed && network == EngineNetwork.PRIVATE) it.privateOnly() else it }
        val limits = deadline ?: StepDeadline(connectMs = if (network == EngineNetwork.PRIVATE) 2_500 else 5_000, callMs = 20_000)
        val started = System.nanoTime()
        val outcome = step.engine.transcribe(request, limits)
        val ms = ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(0)
        try {
            SpeechUsageRows.build(java.util.UUID.randomUUID().toString(), step, outcome, SAMPLE_MS.toLong(), ms, prices())?.let { sink.record(it) }
        } catch (_: Exception) {
            // Usage never changes what the user is told.
        }
        return explain(outcome, connection)
    }
}

/**
 * The "Test with a short sample" button, its answer, and the agreement a cloud test needs first. [connection] is read when the
 * button is tapped, so an editor can pass the draft it is still editing.
 */
@Composable internal fun SpeechSampleTest(
    c: Context, connection: () -> Connection, key: () -> String, model: () -> String, language: () -> String, modifier: Modifier = Modifier,
) {
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<SpeechSampleResult?>(null) }
    // The target and the key are read together at the tap, so an edit during the agreement dialog cannot pair the key with another address.
    var asking by remember { mutableStateOf<Pair<Connection, String>?>(null) }
    val scope = rememberCoroutineScope()
    val gate = rememberLocalNetworkGate(c) { result = SpeechSampleResult(SpeechSampleResult.Verdict.BLOCKED, ConnectionNote.NETWORK_DENIED) }

    fun send(target: Connection, sendKey: String) {
        scope.launch {
            running = true
            result = null
            result = SpeechSample.run(c, target, model(), language(), sendKey)
            running = false
        }
    }

    fun start() {
        val (target, sendKey) = runCatching { connection() to key() }.getOrElse { result = SpeechSampleResult.refused(it); return }
        if (SpeechSample.needsConsent(c, target)) asking = target to sendKey else gate(target.baseUrl) { send(target, sendKey) }
    }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
        SecondaryButton(if (running) stringResource(R.string.l10n_st_ss_testing) else stringResource(R.string.l10n_st_ss_test), ::start, Modifier.fillMaxWidth(), enabled = !running)
        result?.let { InlineStatus(c.connectionNote(it.note, it.name), kind = if (it.ok) StatusKind.Success else StatusKind.Problem) }
    }
    asking?.let { (target, sendKey) ->
        QuietDialog(stringResource(R.string.l10n_st_ss_title, target.name.trim().ifBlank { stringResource(R.string.l10n_st_ss_this_service) }), { asking = null }, stringResource(R.string.l10n_st_ss_send), onConfirm = {
            asking = null
            gate(target.baseUrl) { send(target, sendKey) }
        }, protectTaps = true) {
            DialogText(stringResource(R.string.l10n_st_ss_body, connectionHost(target.baseUrl)))
            DataUse.chip(c, target)?.let { DialogText(it) }
        }
    }
}
