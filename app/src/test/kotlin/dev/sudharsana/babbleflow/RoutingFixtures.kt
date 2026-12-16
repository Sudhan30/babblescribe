package dev.sudharsana.babbleflow

import android.content.Context

// Test setup in the connection shape. A ProviderProfile is the shorthand for "this connection plus this model".

internal fun ProviderProfile.kind() = when {
    id == PAIRED_SERVER_ID -> ConnectionKind.PAIRED
    protocol == "elevenlabs" -> ConnectionKind.ELEVENLABS
    protocol == "sarvam" -> ConnectionKind.SARVAM
    protocol == "deepgram" -> ConnectionKind.DEEPGRAM
    protocol == "anthropic" -> ConnectionKind.ANTHROPIC
    protocol == "responses" -> ConnectionKind.OPENAI_RESPONSES
    protocol == "gemini" -> ConnectionKind.GEMINI
    else -> ConnectionKind.OPENAI_COMPATIBLE
}

internal fun ProviderProfile.toConnection() = Connection(id, name, kind(), baseUrl, allowHttp, allowNoKey)

/** Saves the connection behind [profile] with [key]. The model stays with whoever uses the connection. */
internal fun Context.saveConnection(profile: ProviderProfile, key: String = ""): Connection =
    profile.toConnection().also { Connections.save(this, it, key) }

/**
 * Test only: makes [connection] with [model] the whole speech flow, or the phone for null. It writes a stamped, released step the way a finished
 * consent would, so the app never calls it: only a tap on the consent sheet may release a hold.
 */
internal fun SpeechFlows.activate(c: Context, connection: Connection?, model: String, language: String = "auto") {
    val current = load(c)
    val target = connection?.id ?: PHONE_TARGET
    val existing = current.steps.firstOrNull { it.target == target && (connection == null || (it.model == model && it.language == language)) }
    val step = existing?.copy(enabled = true, held = false) ?: FlowStep(target, addedAt = System.currentTimeMillis(), id = newStepId("s"), model = model, language = language)
    save(c, current.copy(steps = listOf(step)))
}

/** Makes [profile] the whole speech flow, or the phone for null. */
internal fun Context.activateSpeech(profile: ProviderProfile?) {
    SpeechFlows.activate(this, profile?.toConnection(), profile?.model.orEmpty(), profile?.language ?: "auto")
}

internal fun Context.selectWriting(profile: ProviderProfile?) {
    WritingChoices.save(this, profile?.let { WritingChoice(1, it.id, it.model) })
}

/** The cleanup choice: [profile] as the only polishing step. */
internal fun Context.activateCleanup(profile: ProviderProfile?, enabled: Boolean = true) {
    PolishFlows.choose(this, enabled && profile != null, profile?.id, profile?.model.orEmpty())
}

/** Writing and cleanup both use [profile], as the old test helper did. */
internal fun Context.activateText(profile: ProviderProfile?, enabled: Boolean = true) {
    selectWriting(profile)
    activateCleanup(profile, enabled)
}

internal fun Context.removeConnection(profile: ProviderProfile) {
    Connections.get(this, profile.id)?.let { Connections.remove(this, it) }
}
