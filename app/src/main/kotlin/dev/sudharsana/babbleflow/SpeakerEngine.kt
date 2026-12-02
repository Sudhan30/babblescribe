package dev.sudharsana.babbleflow

import java.io.OutputStream

/** What a speaker engine can take and where its audio goes. */
internal data class SpeakerCaps(val network: EngineNetwork, val maxSeconds: Int?, val maxBytes: Long?, val allInOne: Boolean)

/**
 * The meeting as a speaker engine reads it: [totalMs] of 16 kHz, 16 bit, little endian, mono audio. [feed] writes all of it to the stream, in order,
 * decrypting from the store as it goes, so a plaintext copy is never held whole or written to disk.
 */
internal class MeetingAudio(val totalMs: Long, val feed: (OutputStream) -> Unit)

/** What a speaker step answers with (ADR-011 section 3). A phone step gives [Turns]; the words then come from the speech flow. */
internal sealed interface SpeakerOutcome {
    /** All in one: words with times and speakers. */
    class Words(val words: List<TimedWord>, val language: String?, val usage: ReportedUsage?) : SpeakerOutcome
    /** Who spoke when, from 0, with at most [SpeakerSegments.MAX_SPEAKERS] cluster ids in `s0`, `s1`, ... order of first appearance. */
    class Turns(val turns: List<SpeakerTurn>, val speakers: Int) : SpeakerOutcome
    /** [note] is a fixed sentence the app wrote, never text from a provider or from the speaker process. */
    data class Failed(val kind: FailureKind, val delivery: Delivery, val note: String, val retryAfterMs: Long? = null) : SpeakerOutcome
}

internal interface SpeakerEngine {
    val caps: SpeakerCaps
    /** [speakers] is the number of people when the user said (1 to 32), else null. */
    suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome
}
