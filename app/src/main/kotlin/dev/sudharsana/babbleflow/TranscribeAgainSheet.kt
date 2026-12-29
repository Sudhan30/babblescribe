package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ui.components.QuietButton
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import dev.sudharsana.babbleflow.ui.components.AppSheet
import dev.sudharsana.babbleflow.ui.components.ChoiceListRows
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.StatusKind

/** Whether a note offers Transcribe again (ADR-006 section 2): it needs its recording, and Save notes in history on to keep the versions. */
internal enum class RerunAvailability { HIDDEN, HISTORY_OFF, AVAILABLE }

internal fun rerunAvailability(recordingId: String?, recordingExists: Boolean, historyOn: Boolean) = when {
    recordingId.isNullOrBlank() || !recordingExists -> RerunAvailability.HIDDEN
    !historyOn -> RerunAvailability.HISTORY_OFF
    else -> RerunAvailability.AVAILABLE
}

/** What the sheet tells the user before anything is sent. Pure, so each sentence is tested without a screen. */
internal object TranscribeAgainPlan {
    fun historyOff(c: Context): String = c.getString(R.string.lo_ta_history_off)
    fun polishNow(c: Context): String = c.getString(R.string.lo_ta_polish_now)
    fun polishOff(c: Context): String = c.getString(R.string.lo_ta_polish_off)
    fun staysOnPhone(c: Context): String = c.getString(R.string.lo_ta_stays_on_phone)
    fun goesToServer(c: Context): String = c.getString(R.string.lo_ta_goes_to_server)

    /** "4 min 30 s", "45 s", "5 min". */
    fun audioLabel(c: Context, ms: Long): String {
        val seconds = ((ms + 500) / 1000).coerceAtLeast(1).toInt()
        val minutes = seconds / 60
        val rest = seconds % 60
        return when {
            minutes == 0 -> c.getString(R.string.lo_ta_audio_s, seconds)
            rest == 0 -> c.getString(R.string.lo_ta_audio_min, minutes)
            else -> c.getString(R.string.lo_ta_audio_min_s, minutes, rest)
        }
    }

    /** The connection a speech choice sends to, or null for the phone. A null choice is the first step of the saved flow. */
    fun speechConnection(c: Context, choice: SpeechChoice?): Connection? {
        val target = choice?.target ?: SpeechFlows.effective(c).primary?.target ?: return null
        return if (target == PHONE_TARGET) null else Connections.get(c, target)
    }

    private fun isOutside(connection: Connection) = !connection.isPrivate()

    /** The one line under the sheet for the speech route, with the estimate when the price table has one. */
    fun speechLine(c: Context, choice: SpeechChoice?, audioMs: Long, prices: PriceTable?): String {
        val connection = speechConnection(c, choice) ?: return staysOnPhone(c)
        if (!isOutside(connection)) return goesToServer(c)
        val model = choice?.model ?: SpeechFlows.effective(c).primary?.model.orEmpty()
        val line = c.getString(R.string.lo_ta_sends_audio, audioLabel(c, audioMs), connection.name.trim(), connectionHost(connection.baseUrl))
        val estimate = prices?.estimateAudio(connectionPresetFor(connection)?.title, model, audioMs)
        return if (estimate != null) line + " " + c.getString(R.string.lo_ta_estimate, UsageFormat().usd(estimate.micros)) else line
    }

    /**
     * Every cloud connection polishing could send the words to, in order. A chosen step is that one connection. "As now" is the whole gated
     * flow: each step that is on, not held and in the flow, so the user sees every place the words may go before tapping, even when the first
     * step is the paired server or a private address and a cloud step only runs if the earlier ones fail.
     */
    private fun polishClouds(c: Context, polish: PolishChoice): List<Connection> {
        val targets = when (polish) {
            PolishChoice.Off -> return emptyList()
            is PolishChoice.Step -> listOf(polish.target)
            PolishChoice.AsNow -> {
                // The saved route is dropped while Phone and my server only is on, so nothing is sent then.
                if (!SpeechFlows.load(c).cloudAllowed || PhoneOnly.isOn(c)) return emptyList()
                PolishFlows.load(c).takeIf { it.enabled }?.steps?.filter { it.active && it.addedAt > 0 }?.map { it.target } ?: return emptyList()
            }
        }
        return targets.distinct().filter { it != PAIRED_SERVER_ID }.mapNotNull { Connections.get(c, it)?.takeIf(::isOutside) }
    }

    /**
     * The cloud connections this run may send the audio or the words to, by name: a chosen speech step is that connection, "use my setup" is every
     * step of the saved flow that is on, and polishing adds its own. Used by a note that was kept off the cloud, which asks before any of them (Q5).
     */
    fun cloudNames(c: Context, speech: SpeechChoice?, rawPolish: PolishChoice): List<String> {
        val polish = effectivePolish(c, rawPolish)
        val speechConnections = if (speech != null) listOfNotNull(speechConnection(c, speech))
            else SpeechFlows.effective(c).steps.filter { it.active && !it.isPhone }.mapNotNull { Connections.get(c, it.target) }
        return (speechConnections.mapNotNull { SharedNoteSend.cloudName(it) } + polishClouds(c, polish).mapNotNull { SharedNoteSend.cloudName(it) }).distinct()
    }

    /** Remove fillers only is the saved style: the rule pass runs on the phone whatever polishing was chosen for this run. */
    fun fillersOnly(c: Context) = PolishStyles.read(c).id == PolishStyles.FILLERS
    fun fillersNote(c: Context): String = c.getString(R.string.lo_ta_fillers_note)
    /** Under that style the chosen polishing is ignored, so it can neither need consent nor be refused. */
    fun effectivePolish(c: Context, polish: PolishChoice): PolishChoice = if (fillersOnly(c)) PolishChoice.AsNow else polish

    /** A sentence when polishing sends the words to a cloud connection. Null when nothing leaves the user's network. */
    fun polishLine(c: Context, polish: PolishChoice): String? {
        if (fillersOnly(c)) return null
        val clouds = polishClouds(c, polish)
        if (clouds.isEmpty()) return null
        fun place(x: Connection) = "${x.name.trim()} (${connectionHost(x.baseUrl)})"
        val then = c.getString(R.string.lo_join_then)
        val first = (polish as? PolishChoice.Step)?.target ?: PolishFlows.load(c).steps.firstOrNull { it.active && it.addedAt > 0 }?.target
        return when {
            clouds.first().id == first && clouds.size == 1 -> c.getString(R.string.lo_ta_polish_one, place(clouds[0]))
            clouds.first().id == first -> c.getString(R.string.lo_ta_polish_first, place(clouds[0]), clouds.drop(1).joinToString(then) { place(it) })
            else -> c.getString(R.string.lo_ta_polish_later, clouds.joinToString(then) { place(it) })
        }
    }

    /** Connections the choices use that are not in their flow yet. Each needs the user's tap on "Send to {Name}" first. */
    fun needsConsent(c: Context, speech: SpeechChoice?, rawPolish: PolishChoice): List<Connection> {
        val polish = effectivePolish(c, rawPolish)
        val found = mutableListOf<Connection>()
        if (speech != null && speech.target != PHONE_TARGET) {
            val inFlow = SpeechFlows.load(c).steps.any { it.target == speech.target && !it.held && it.addedAt > 0 }
            if (!inFlow) Connections.get(c, speech.target)?.let { found += it }
        }
        if (polish is PolishChoice.Step) {
            val inFlow = PolishFlows.load(c).steps.any { it.target == polish.target && !it.held && it.addedAt > 0 }
            if (!inFlow) Connections.get(c, polish.target)?.takeIf { found.none { f -> f.id == it.id } }?.let { found += it }
        }
        return found
    }

    fun confirmLabel(c: Context, outside: List<Connection>) =
        if (outside.isEmpty()) c.getString(R.string.note_transcribe_again) else c.getString(R.string.lo_ta_send_to, outside.joinToString(c.getString(R.string.lo_join_and)) { it.name.trim() })

    /** The ADR-002 consent sentence (what goes where, "Their terms apply") for one connection outside the flows, for this run only. */
    fun consentCopy(c: Context, connection: Connection, audio: Boolean, words: Boolean): String = c.getString(
        when {
            audio && words -> R.string.lo_ta_consent_both
            words -> R.string.lo_ta_consent_words
            else -> R.string.lo_ta_consent_audio
        },
        connection.name.trim(), connectionHost(connection.baseUrl),
    )

    /** Why this choice cannot run right now, or null. The same rule capture enforces, so the sheet never offers what capture would refuse. */
    fun refusal(c: Context, speech: SpeechChoice?, rawPolish: PolishChoice): String? {
        val polish = effectivePolish(c, rawPolish)
        // On this phone only: only this phone can take a chosen step, speech or polishing. "As now" is not refused: it runs the phone rules and skips the rest.
        if (PhoneOnly.isOn(c)) {
            val away = (speech != null && speech.target != PHONE_TARGET) || (polish is PolishChoice.Step && polish.target != PHONE_TARGET)
            return if (away) RouteRefused.PHONE_ONLY else null
        }
        if (SpeechFlows.load(c).cloudAllowed) return null
        val cloudSpeech = speech?.let { speechConnection(c, it) }?.let(::isOutside) == true
        val cloudPolish = (polish as? PolishChoice.Step)?.let { Connections.get(c, it.target) }?.let { it.id != PAIRED_SERVER_ID && isOutside(it) } == true
        return if (cloudSpeech || cloudPolish) RouteRefused.CLOUD_OFF else null
    }

    fun override(speech: SpeechChoice?, polish: PolishChoice, outside: List<Connection>, now: Long = System.currentTimeMillis()) =
        RouteOverride(speech, polish, consentAt = if (outside.isEmpty()) null else now)
}

/**
 * The Transcribe again sheet: a speech route and a polishing route for one run. Nothing is sent before the final tap, and a connection
 * outside the flows needs that tap to read "Send to {Name}". The choices are never saved.
 */
@Composable internal fun TranscribeAgainSheet(c: Context, record: VoiceRecording, onDismiss: () -> Unit, onRun: (RouteOverride) -> Unit) =
    TranscribeAgainSheetFor(c, record, "studio", onDismiss, onRun)

/**
 * The sheet for the note whose recording is [record]. [source] is the note's source: a `shared_local` note asks before sending to a cloud connection
 * (Q5), and a shared note starts with polishing off, as the note itself does.
 */
@Composable internal fun TranscribeAgainSheetFor(c: Context, record: VoiceRecording, source: String, onDismiss: () -> Unit, onRun: (RouteOverride) -> Unit) {
    // The common case is "run it again with the setup I have", so the sheet opens there. Choose a model is one tap away. A note kept off the cloud
    // still shows its line at once: with no model picked, the cloud names are those of the saved flow (see cloudNames).
    var useCurrent by remember { mutableStateOf(true) }
    var speech by remember { mutableStateOf<SpeechChoice?>(null) }
    var polish by remember { mutableStateOf<PolishChoice>(if (TranscriptSource.isOwnVoice(source)) PolishChoice.AsNow else PolishChoice.Off) }
    var picking by remember { mutableStateOf("") }
    // Saved (a flag only, never a key) so the add connection editor reopens after Android closes the app behind a browser panel.
    var addingApi by rememberSaveable { mutableStateOf(false) }
    var revision by remember { mutableStateOf(0) }
    var modelFor by remember { mutableStateOf<Pair<Boolean, Connection>?>(null) }
    val speechConnections = remember(revision) { Connections.all(c).filter { it.supports(Task.SPEECH) } }
    val textConnections = remember(revision) { Connections.all(c).filter { it.supports(Task.POLISH) } }
    val installed = remember(revision) { MODEL_CATALOG.filter { ModelDownloader.isInstalled(c, it) } }
    val prices = remember { UsageSinks.prices(c)() }
    val cloudAllowed = remember { SpeechFlows.load(c).cloudAllowed }
    val phoneOnly = remember { PhoneOnly.isOn(c) }
    val fillers = remember { TranscribeAgainPlan.fillersOnly(c) }
    val chosen = if (useCurrent) null else speech
    val outside = TranscribeAgainPlan.needsConsent(c, chosen, polish)
    val refusal = TranscribeAgainPlan.refusal(c, chosen, polish)
    val ready = (useCurrent || speech != null) && refusal == null
    // A note kept off the cloud says so once, with the names, before anything is sent to a cloud connection.
    val keptOff = if (SharedNoteSend.applies(source)) SharedNoteSend.names(TranscribeAgainPlan.cloudNames(c, chosen, polish)) else null

    fun name(connection: Connection) = connection.name.trim()
    fun modelLabel() = speech?.let { choice ->
        if (choice.target == PHONE_TARGET) installed.firstOrNull { it.archive == choice.model }?.name ?: choice.model
        else Connections.get(c, choice.target)?.let { name(it) + " · " + choice.model } ?: c.getString(R.string.lo_ta_removed_connection)
    } ?: c.getString(R.string.rerun_choose_provider)
    fun polishLabel() = when (val p = polish) {
        PolishChoice.AsNow -> TranscribeAgainPlan.polishNow(c)
        PolishChoice.Off -> TranscribeAgainPlan.polishOff(c)
        is PolishChoice.Step -> Connections.get(c, p.target)?.let { name(it) + p.model.takeIf { m -> m.isNotBlank() }?.let { m -> " · $m" }.orEmpty() } ?: c.getString(R.string.lo_ta_removed_connection)
    }

    fun mark(connection: Connection) = if (phoneOnly) " · " + c.getString(R.string.lo_ta_off_phone_only)
        else if (!cloudAllowed && !connection.isPrivate()) " · " + c.getString(R.string.lo_ta_off_server_only) else ""

    // "Send to {Name}" sits where "Use this model" and the page rows were, so it is armed only after the main page has been showing for the double
    // tap timeout: a double tap on a page's last button must not send before the consent and price lines are on screen.
    val sendArmed = rememberArmedAfterTap(!addingApi && modelFor == null && picking.isEmpty())
    // Adding a connection ends in the connection editor (a full screen of its own). The sheet steps aside for it and comes back with every choice kept.
    if (addingApi) {
        AddSpeechStep(c, onPicked = { connection ->
        // Adding a speech API is only reachable from Choose a model. useCurrent is not saved, so after Android closed the app it is back on its default (true):
        // set it here, or the model the person is about to pick would be ignored and Run would send the saved flow.
        useCurrent = false; revision++; addingApi = false; modelFor = true to connection
    }, onClose = { addingApi = false })
        return
    }
    val step = modelFor?.let { (isSpeech, connection) ->
        val task = if (isSpeech) Task.SPEECH else Task.POLISH
        val previous = if (isSpeech && speech?.target == connection.id) speech?.model else null
        val saved = if (isSpeech) SpeechFlows.load(c).steps.firstOrNull { it.target == connection.id }?.model
            else PolishFlows.load(c).steps.firstOrNull { it.target == connection.id }?.model
        rememberModelStepState(c, connection, task, previous ?: saved?.takeIf { it.isNotBlank() } ?: defaultModel(connection, task), if (isSpeech) "auto" else null)
    }
    val onModelList = step?.models != null
    // One sheet, several pages: the page is whatever the user opened last, and Back (the arrow or the system key) goes up one page. Only the
    // main page's "Send to {Name}" button runs anything; swiping the sheet away, tapping outside or Back on the main page only call onDismiss.
    val back: (() -> Unit)? = when {
        step != null -> if (onModelList) ({ step.models = null }) else ({ modelFor = null })
        picking.isNotEmpty() -> ({ picking = "" })
        else -> null
    }
    val title = when {
        step != null -> c.getString(R.string.rerun_choose_model)
        picking == "speech" -> c.getString(R.string.rerun_provider_title)
        picking == "local-models" -> c.getString(R.string.rerun_local_models)
        picking == "polish" -> c.getString(R.string.routes_title_polishing)
        else -> c.getString(R.string.note_transcribe_again)
    }
    AppSheet(
        onDismiss, Modifier.testTag("transcribe-again-sheet"), title = title,
        onBack = back, backDescription = c.getString(R.string.sheet_back), scrollBody = !onModelList,
        actions = when {
            step != null && !onModelList -> ({
                val (isSpeech, connection) = modelFor!!
                ModelStepActions(step, c.getString(R.string.l10n_su_w_use_model), { model, language ->
                    if (isSpeech) speech = SpeechChoice(connection.id, model, language.takeIf { it != "auto" }) else polish = PolishChoice.Step(connection.id, model)
                    modelFor = null; picking = ""
                }, c.getString(R.string.sheet_back), { modelFor = null })
            })
            step != null || picking.isNotEmpty() -> null
            else -> ({
                PrimaryButton(
                    if (keptOff != null && outside.isEmpty()) c.getString(R.string.shared_local_send) else TranscribeAgainPlan.confirmLabel(c, outside),
                    { if (ready && sendArmed) onRun(TranscribeAgainPlan.override(chosen, TranscribeAgainPlan.effectivePolish(c, polish), outside)) },
                    Modifier.fillMaxWidth(), enabled = ready && sendArmed,
                )
                QuietButton(c.getString(R.string.cancel), onDismiss, Modifier.fillMaxWidth())
            })
        }, protectTaps = true
    ) {
        when {
            step != null -> ModelStepBody(step)
            picking == "speech" -> ChoiceListRows(
                listOf(PHONE_TARGET to c.getString(R.string.rerun_on_phone)) + speechConnections.map { it.id to name(it) + mark(it) } +
                    listOf("add-api" to c.getString(R.string.rerun_add_api)), speech?.target.orEmpty(),
            ) { id ->
                when (id) {
                    PHONE_TARGET -> picking = "local-models"
                    "add-api" -> addingApi = true
                    else -> speechConnections.firstOrNull { it.id == id }?.let { modelFor = true to it }
                }
            }
            picking == "local-models" -> {
                if (installed.isEmpty()) DialogText(c.getString(R.string.rerun_no_local_models))
                installed.forEach { model ->
                    ListRow(model.name, supporting = c.getString(R.string.rerun_model_size, model.sizeMb), onClick = {
                        speech = SpeechChoice(PHONE_TARGET, model.archive, null); picking = ""
                    })
                }
            }
            picking == "polish" -> ChoiceListRows(
                listOf("now" to TranscribeAgainPlan.polishNow(c), "off" to TranscribeAgainPlan.polishOff(c)) + textConnections.map { it.id to name(it) + mark(it) },
                when (val p = polish) { PolishChoice.AsNow -> "now"; PolishChoice.Off -> "off"; is PolishChoice.Step -> p.target },
            ) { id ->
                val picked = textConnections.firstOrNull { it.id == id }
                when {
                    id == "now" -> { polish = PolishChoice.AsNow; picking = "" }
                    id == "off" -> { polish = PolishChoice.Off; picking = "" }
                    picked == null -> Unit
                    picked.kind == ConnectionKind.PAIRED -> { polish = PolishChoice.Step(picked.id, ""); picking = "" }
                    else -> modelFor = false to picked
                }
            }
            else -> {
                DialogText(c.getString(R.string.rerun_intro))
                dev.sudharsana.babbleflow.ui.components.ChoiceTabs(
                    listOf("model" to c.getString(R.string.rerun_choose_model), "current" to c.getString(R.string.rerun_use_setup)),
                    if (useCurrent) "current" else "model", { useCurrent = it == "current" }, Modifier.testTag("rerun-mode"),
                )
                DialogText(c.getString(if (useCurrent) R.string.rerun_current_hint else R.string.rerun_choose_hint))
                Column(Modifier.fillMaxWidth()) {
                    if (!useCurrent) ListRow(c.getString(R.string.rerun_model_title), Modifier.testTag("rerun-speech"),
                        supporting = modelLabel(), supportingMaxLines = Int.MAX_VALUE, onClick = { picking = "speech" })
                    ListRow(c.getString(R.string.routes_title_polishing), Modifier.testTag("rerun-polish"), supporting = if (fillers) c.getString(R.string.rerun_fillers_row) else polishLabel(),
                        onClick = if (fillers) null else ({ picking = "polish" }), divider = false)
                }
                if (useCurrent || speech != null) DialogText(TranscribeAgainPlan.speechLine(c, chosen, record.durationMs, prices), Modifier.testTag("rerun-line"))
                if (fillers) DialogText(TranscribeAgainPlan.fillersNote(c), Modifier.testTag("rerun-fillers"))
                TranscribeAgainPlan.polishLine(c, polish)?.let { DialogText(it) }
                outside.forEach {
                    DialogText(TranscribeAgainPlan.consentCopy(c, it, audio = it.id == chosen?.target, words = it.id == (polish as? PolishChoice.Step)?.target))
                    DataUse.chip(c, it, words = it.id != chosen?.target)?.let { chip -> DialogText(chip) }
                }
                if (keptOff != null) DialogText(c.getString(R.string.shared_local_confirm, keptOff), Modifier.testTag("shared-send-line"))
                InlineStatus(refusal?.let { userText(c, it) }.orEmpty(), kind = StatusKind.Problem)
            }
        }
    }
}
