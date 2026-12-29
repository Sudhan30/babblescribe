package dev.sudharsana.babbleflow

import androidx.compose.ui.res.stringResource
import android.media.MediaDataSource
import android.media.MediaPlayer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.size
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.AppSlider
import dev.sudharsana.babbleflow.ui.theme.Spacing
import dev.sudharsana.babbleflow.ui.theme.tabular
import kotlinx.coroutines.delay


/** Random access decrypts just one segment; listening never creates a plaintext recording file. */
class RecordingDataSource(private val store:VoiceRecordingStore,private val record:VoiceRecording,startMs:Long=0,endMs:Long?=null):MediaDataSource() {
    private val firstFrame=(startMs*record.sampleRate/1000).coerceIn(0,record.frames)
    private val lastFrame=if(endMs==null)record.frames else (endMs*record.sampleRate/1000).coerceIn(firstFrame,record.frames)
    private val header=wavHeader((lastFrame-firstFrame)*2,record.sampleRate)
    private val offsets=LongArray(record.chunks+1).also {positions->
        for(i in 0 until record.chunks)positions[i+1]=positions[i]+java.io.File(store.root,"${record.id}/audio-$i").length()-28
    }
    private var cachedIndex=-1
    private var cached=ByteArray(0)
    override fun getSize()=44+(lastFrame-firstFrame)*2
    @Synchronized override fun readAt(position:Long,buffer:ByteArray,offset:Int,size:Int):Int {
        if(position>=getSize())return -1
        if(size==0)return 0
        var at=position;var written=0
        while(written<size && at<getSize()) {
            if(at<44) {
                val count=minOf(size-written,44-at.toInt());header.copyInto(buffer,offset+written,at.toInt(),at.toInt()+count)
                at+=count;written+=count;continue
            }
            val pcmAt=at-44+firstFrame*2
            var index=java.util.Arrays.binarySearch(offsets,pcmAt)
            index=if(index>=0)index else -index-2
            if(index>=record.chunks)break
            if(cachedIndex!=index) {cached.fill(0);cached=store.read(record.id,"audio-$index");cachedIndex=index}
            val within=(pcmAt-offsets[index]).toInt();val count=minOf(size-written,cached.size-within,(getSize()-at).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            if(count<=0)break
            cached.copyInto(buffer,offset+written,within,within+count);at+=count;written+=count
        }
        return written
    }
    @Synchronized override fun close() {cached.fill(0);cached=ByteArray(0)}
}

class VoicePlayer(private val store:VoiceRecordingStore,private val record:VoiceRecording) {
    companion object {
        /** The messages [play] reports. They stay English ids; the screens show them through [userText]. */
        const val TOO_LONG="This very long recording can be exported as a voice archive"
        const val PLAY_FAILED="Could not play this saved audio"
        const val PLAY_FAILED_GENERIC="Could not play audio"
    }
    private var player:MediaPlayer?=null
    private var source:RecordingDataSource?=null
    var ready=false;private set
    val playing get()=runCatching {player?.isPlaying==true}.getOrDefault(false)
    val position get()=runCatching {player?.currentPosition?.toLong() ?: 0}.getOrDefault(0)
    fun play(startMs:Long=0,endMs:Long?=null,onError:(String)->Unit={}) {
        if(player!=null) {if(playing)player?.pause() else player?.start();return}
        runCatching {
            require(record.frames*2<=0xffff_ffffL-36) {TOO_LONG}
            source=RecordingDataSource(store,record,startMs,endMs)
            player=MediaPlayer().apply {
                setDataSource(source!!)
                setOnPreparedListener {
                    ready=true;start()
                }
                setOnErrorListener {_,_,_->onError(PLAY_FAILED);close();true}
                prepareAsync()
            }
        }.onFailure {onError(it.appSentence() ?: PLAY_FAILED_GENERIC);close()}
    }
    fun seek(ms:Long) {if(ready)player?.seekTo(ms.toInt())}
    fun pause() {runCatching {player?.pause()}}
    fun close() {runCatching {player?.release()};player=null;source?.close();source=null;ready=false}
}

data class VoiceCandidate(val startMs:Long,val endMs:Long,val score:Double)
/** Signal-quality shortlist only. Review explicitly verifies the speaker and words. */
fun voiceCandidates(store:VoiceRecordingStore,record:VoiceRecording):List<VoiceCandidate> {
    val best=mutableListOf<VoiceCandidate>();var offset=0L
    for(i in 0 until record.chunks) {
        val pcm=store.read(record.id,"audio-$i");val duration=pcm.size/2L*1000/record.sampleRate
        if(duration>=3000) {
            val samples=StudioPcm.samples(pcm);var energy=0.0;var clipped=0;var voiced=0
            samples.forEach {s->energy+=s*s;if(kotlin.math.abs(s)>.98)clipped++;if(kotlin.math.abs(s)>.015)voiced++}
            val rms=kotlin.math.sqrt(energy/samples.size);val clip=clipped.toDouble()/samples.size
            val voice=voiced.toDouble()/samples.size
            if(rms>.012 && clip<.005 && voice>.15)best+=VoiceCandidate(offset,offset+duration,rms*(1-clip))
        }
        offset+=duration;pcm.fill(0)
        // A bounded shortlist avoids making library opening a full-dataset analysis task.
        if(best.size>=20)break
    }
    return best.sortedByDescending {it.score}.take(5)
}

@Composable internal fun RecordingPlayer(store: VoiceRecordingStore, record: VoiceRecording) {
    val c = androidx.compose.ui.platform.LocalContext.current
    val player = remember(record.id, store) { VoicePlayer(store, record) }
    var position by remember(record.id) { mutableLongStateOf(0) }
    var playing by remember(record.id) { mutableStateOf(false) }
    var error by remember(record.id) { mutableStateOf("") }
    DisposableEffect(player) { onDispose { player.close() } }
    LaunchedEffect(player) {
        while (true) {
            position = player.position
            playing = player.playing
            delay(250)
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s12)) {
        FilledTonalIconButton(
            { player.play(onError = { error = it }) }, Modifier.size(48.dp),
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ),
        ) {
            Icon(
                if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                stringResource(if (playing) R.string.audio_pause else R.string.audio_play),
                Modifier.size(24.dp),
            )
        }
        Column(Modifier.weight(1f)) {
            AppSlider(position.toFloat(), { position = it.toLong(); player.seek(position) }, 0f..record.durationMs.coerceAtLeast(1).toFloat())
            Text(
                stringResource(R.string.l10n_st_pb_position, recordingTime(position), recordingTime(record.durationMs)),
                style = MaterialTheme.typography.bodySmall.tabular(), color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (error.isNotBlank()) {
        Text(userText(c, error), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
    }
}
