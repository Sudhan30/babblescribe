package dev.sudharsana.babbleflow

import org.json.JSONObject

/**
 * Builds the [SpeakerPass] a finished pass is saved as, and enforces its size bound itself (ADR-011 section 3, "The pass builder and its bound").
 * The store refuses a pass over [MeetingStore.MAX_PASS] after the fact; the builder never produces one. It stops at [MAX_BYTES], 200,000 bytes
 * below the store's bound, so that up to 5,000 later `moves` and the `merges` still fit and a user's edit never fails only because the pass was
 * built full. Pure.
 */
internal object MeetingPassBuilder {
    /** Encoded JSON bytes of a built pass. */
    const val MAX_BYTES = 1_800_000

    /** The facts a pass records about how it was made, apart from the aligned words. */
    class Source(
        val id: String, val createdAt: Long, val versionId: String?, val mode: String, val speakerStep: SpeakerStepInfo,
        val speechSteps: List<SpeechStepRow>, val language: String?, val audioMs: Long,
    )

    /**
     * The pass for [built]. Keeps the longest prefix of segments, in time order, whose encoded size fits [maxBytes] (default [MAX_BYTES]); it never
     * drops from the middle and never splits a segment. [SpeakerPass.truncated] is true when anything was dropped, here or by
     * [SpeakerSegments.build] (more than [MeetingValidator.MAX_SEGMENTS]). [SpeakerPass.speakers] and their talk time still describe the whole
     * meeting. The same input always gives the same pass.
     */
    fun build(source: Source, built: SpeakerSegments.Built, maxBytes: Int = MAX_BYTES): SpeakerPass {
        fun make(segments: List<SpeakerSegment>, truncated: Boolean) = SpeakerPass(
            source.id, source.createdAt, source.versionId, source.mode, source.speakerStep, source.speechSteps, emptyList(), source.language,
            source.audioMs.coerceIn(0L, MeetingValidator.MAX_MS), built.speakers, segments, emptyList(), emptyMap(), truncated,
        )
        val whole = make(built.segments, built.truncated)
        if (size(whole.json()) <= maxBytes) return whole
        // Too big: the flag is on from here, and the bytes everything but the segments take are counted once (their array is "[]" in the base).
        var total = size(make(emptyList(), true).json()).toLong()
        var keep = 0
        for ((i, segment) in built.segments.withIndex()) {
            val encoded = size(JSONObject().put("k", segment.key).put("s", segment.startMs).put("e", segment.endMs).put("t", segment.text)).toLong() + (if (i > 0) 1 else 0)
            if (total + encoded > maxBytes) break
            total += encoded; keep = i + 1
        }
        var kept = built.segments.take(keep)
        var pass = make(kept, true)
        // The sum above is exact, but a bound that is a promise is checked on the real encoding too.
        while (kept.isNotEmpty() && size(pass.json()) > maxBytes) {
            kept = kept.dropLast(1); pass = make(kept, true)
        }
        return pass
    }

    private fun size(json: JSONObject): Int = json.toString().toByteArray(Charsets.UTF_8).size

    /** Where a truncated transcript ends, in audio milliseconds: the end of its last kept segment, or 0 when nothing was kept. */
    fun cutAtMs(pass: SpeakerPass): Long = if (pass.truncated) pass.segments.lastOrNull()?.endMs ?: 0L else pass.audioMs
}
