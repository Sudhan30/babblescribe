package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * The Notes list's index for as long as the screen is on show. It starts when the screen opens and releases every row when it leaves,
 * because the rows hold the full text of every note and nothing may keep that text for the life of the app (notes-list.md, Part 2).
 * Rebuilds pause while a take records, so the index never competes with the capture thread.
 */
@Composable internal fun rememberNotesIndex(c: Context, history: TranscriptRepository, studio: StudioViewModel): NotesIndexHolder {
    val scope = rememberCoroutineScope()
    val holder = remember(history, studio) {
        val recording = studio.state.map { it.phase == StudioPhase.RECORDING }.distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, studio.state.value.phase == StudioPhase.RECORDING)
        val source = NotesIndexSources.of(history, VoiceRecordingStore.get(c), MeetingRuntime.get(c), LiveWork::isLive, recording,
            shareJobs = { ShareJobs.get(c).openIds() })
        NotesIndexHolder(scope, source)
    }
    DisposableEffect(holder) {
        holder.start()
        onDispose { holder.release() }
    }
    return holder
}
