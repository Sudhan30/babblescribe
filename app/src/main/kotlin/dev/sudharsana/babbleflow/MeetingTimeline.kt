package dev.sudharsana.babbleflow

/**
 * Puts the times a speech step returned for one 30 s part onto the meeting clock (ADR-011 section 3, M3). Part `i` of a recording starts at
 * `i * 30 s - 1 s`, because [VoiceRecordingStore.speechChunks] repeats the last second of the part before it; part 0 starts at 0. A word or
 * segment of part `i >= 1` whose midpoint falls before `i * 30 s` belongs to the previous part and is dropped: that replaces the text based
 * overlap removal for timed parts. Pure.
 */
object MeetingTimeline {
    fun words(index: Int, words: List<TimedWord>): List<TimedWord> = SpeakerAligner.placePart(index, words)

    fun segments(index: Int, segments: List<TimedSegment>): List<TimedSegment> {
        val offset = SpeakerAligner.partStartMs(index); val boundary = index * SpeakerAligner.PART_MS
        return segments.map { it.copy(startMs = it.startMs + offset, endMs = it.endMs + offset) }
            .filter { index == 0 || (it.startMs + it.endMs) / 2 >= boundary }
    }

    /** What a part gave, on the meeting clock. Either list is null when the step gave none. */
    class Placed(val words: List<TimedWord>?, val segments: List<TimedSegment>?)

    fun place(index: Int, text: StudioText): Placed = Placed(text.words?.let { words(index, it) }, text.segments?.let { segments(index, it) })
}
