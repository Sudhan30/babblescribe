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

/** How a sample test ended, in the words the user reads. [message] never holds a key, an address query or a provider body. */
internal data class SpeechSampleResult(val verdict: Verdict, val message: String) {
    enum class Verdict { WORKS, WRONG_ADDRESS, KEY_REJECTED, MODEL_REJECTED, OUT_OF_CREDIT, BUSY, OFFLINE, TIMEOUT, BLOCKED, SERVICE_PROBLEM, OTHER }

    val ok get() = verdict == Verdict.WORKS
}

/**
 * "Test with a short sample": one second of silence goes through the real transcription engine with the chosen model, so a
 * wrong address, key or model shows up before a dictation depends on it. Silence that comes back empty is a pass.
 */
internal object SpeechSample {
    const val WRONG_ADDRESS = "This address does not accept speech in the usual format. The service may need its own setup in BabbleScribe."
    const val MODEL_REJECTED = "That model name was not accepted"
    const val NO_NETWORK = "Could not reach the service. Check the address and your network."
    const val TIMED_OUT = "The service took too long to answer."
    const val UNUSUAL_ANSWER = "The service answered, but not in the usual speech format. It may need its own setup in BabbleScribe."
    const val WORKS = "Works. The service accepted the sample."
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

    /** Plain words for what [outcome] means for [connection]. Pure. */
    fun explain(outcome: SpeechOutcome, connection: Connection): SpeechSampleResult {
        return when (outcome) {
            is SpeechOutcome.Text -> SpeechSampleResult(SpeechSampleResult.Verdict.WORKS, WORKS)
            is SpeechOutcome.Failed -> when {
                outcome.addressRefused -> SpeechSampleResult(SpeechSampleResult.Verdict.BLOCKED, outcome.note)
                outcome.kind == FailureKind.EMPTY -> SpeechSampleResult(SpeechSampleResult.Verdict.WORKS, "$WORKS It heard silence and returned no words, which is right.")
                outcome.kind == FailureKind.KEY_REJECTED ->
                    SpeechSampleResult(SpeechSampleResult.Verdict.KEY_REJECTED, if (connection.kind == ConnectionKind.PAIRED) OpenAiTranscriptionEngine.PAIRED_REJECTED else OpenAiTranscriptionEngine.keyRejectedBy(connection.name))
                outcome.kind == FailureKind.QUOTA_EXHAUSTED ->
                    SpeechSampleResult(SpeechSampleResult.Verdict.OUT_OF_CREDIT, "${connection.name.trim().take(40)} says the account is out of credit or over its limit.")
                outcome.kind == FailureKind.RATE_LIMITED -> SpeechSampleResult(SpeechSampleResult.Verdict.BUSY, "The service is busy. Try again in a moment.")
                outcome.status in setOf(400, 404, 422) && outcome.modelHint -> SpeechSampleResult(SpeechSampleResult.Verdict.MODEL_REJECTED, MODEL_REJECTED)
                outcome.status == 404 || outcome.status == 405 -> SpeechSampleResult(SpeechSampleResult.Verdict.WRONG_ADDRESS, WRONG_ADDRESS)
                outcome.status == 400 || outcome.status == 422 ->
                    SpeechSampleResult(SpeechSampleResult.Verdict.OTHER, "The service did not accept the sample (HTTP ${outcome.status}). Check the model name and the address.")
                outcome.kind == FailureKind.SERVER_ERROR && outcome.status != null ->
                    SpeechSampleResult(SpeechSampleResult.Verdict.SERVICE_PROBLEM, "The service had a problem (HTTP ${outcome.status}). Try again later.")
                isTimeout(outcome) -> SpeechSampleResult(SpeechSampleResult.Verdict.TIMEOUT, TIMED_OUT)
                outcome.kind == FailureKind.OFFLINE -> SpeechSampleResult(SpeechSampleResult.Verdict.OFFLINE, NO_NETWORK)
                outcome.kind == FailureKind.DEADLINE_OR_BAD_RESPONSE && outcome.status != null -> SpeechSampleResult(SpeechSampleResult.Verdict.OTHER, UNUSUAL_ANSWER)
                else -> SpeechSampleResult(SpeechSampleResult.Verdict.OTHER, "The sample did not go through. Check the address, key and model name.")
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
            require(connection.supports(Task.SPEECH)) { "This connection does not do speech." }
            require(model.isNotBlank()) { "Type a model name first." }
            connection.validate(key.trim())
            SpeechFlows.routeStepWith(FlowStep(connection.id, addedAt = 0, id = "sample", model = model.trim(), language = language.trim().ifBlank { "auto" }), connection, key.trim())
        } catch (e: Exception) {
            return SpeechSampleResult(SpeechSampleResult.Verdict.OTHER, e.message ?: "Check this connection first.")
        }
        val cloudAllowed = SpeechFlows.load(c).cloudAllowed
        val network = step.engine.caps.network
        if (!cloudAllowed && network == EngineNetwork.CLOUD) {
            return SpeechSampleResult(SpeechSampleResult.Verdict.BLOCKED, "Phone and my server only is on, so the sample was not sent.")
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
    val gate = rememberLocalNetworkGate(c) { result = SpeechSampleResult(SpeechSampleResult.Verdict.BLOCKED, c.getString(R.string.l10n_fin_c_net_denied)) }

    fun send(target: Connection, sendKey: String) {
        scope.launch {
            running = true
            result = null
            result = SpeechSample.run(c, target, model(), language(), sendKey)
            running = false
        }
    }

    fun start() {
        val (target, sendKey) = runCatching { connection() to key() }.getOrElse { result = SpeechSampleResult(SpeechSampleResult.Verdict.OTHER, it.message ?: "Check this connection first."); return }
        if (SpeechSample.needsConsent(c, target)) asking = target to sendKey else gate(target.baseUrl) { send(target, sendKey) }
    }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
        SecondaryButton(if (running) stringResource(R.string.l10n_st_ss_testing) else stringResource(R.string.l10n_st_ss_test), ::start, Modifier.fillMaxWidth(), enabled = !running)
        result?.let { InlineStatus(it.message, kind = if (it.ok) StatusKind.Success else StatusKind.Problem) }
    }
    asking?.let { (target, sendKey) ->
        QuietDialog(stringResource(R.string.l10n_st_ss_title, target.name.trim().ifBlank { stringResource(R.string.l10n_st_ss_this_service) }), { asking = null }, stringResource(R.string.l10n_st_ss_send), onConfirm = {
            asking = null
            gate(target.baseUrl) { send(target, sendKey) }
        }) {
            DialogText(stringResource(R.string.l10n_st_ss_body, connectionHost(target.baseUrl)))
            DataUse.chip(c, target)?.let { DialogText(it) }
        }
    }
}
