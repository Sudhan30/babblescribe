package dev.sudharsana.babbleflow

import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.TextAction
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/** A sentence the owner reads aloud before a voice can be created. Single use, ten minutes. */
data class ConsentChallenge(val id:String,val sentence:String,val expiresAt:Long) {
    fun expired(now:Long=System.currentTimeMillis())=now>=expiresAt
    companion object {
        /** The fixed clause the server uses, then exactly three lowercase code words. Nothing else is shown to the person. */
        val SENTENCE=Regex("I consent to BabbleScribe creating a synthetic copy of my voice\\. Code: [a-z]{2,20} [a-z]{2,20} [a-z]{2,20}")
        fun parse(j:JSONObject):ConsentChallenge {
            val sentence=j.getString("sentence")
            check(SENTENCE.matches(sentence)) {"The server sent an unexpected consent sentence, so it was not used"}
            return ConsentChallenge(j.getString("challenge_id"),sentence,j.getLong("expires_at"))
        }
    }
}

/** The server accepts up to 30 seconds. Recording stops a little before that. */
internal const val CONSENT_STOP_MS=25_000L

/** Voice cloning appears only when the paired server says speech is switched on. */
internal fun speechEnabled(capabilities:JSONObject?):Boolean=capabilities?.optJSONObject("speech")?.optBoolean("enabled",false)==true

/** Plain words for the server's voice error codes. Null means "use the server's own message". */
internal fun voiceErrorMessage(code:String?,detail:String?):String? = when(code) {
    "consent_mismatch"->"The recording did not match the sentence. Read every word, including the three code words, then try again with a new sentence."
    "consent_expired"->"The sentence expired after 10 minutes. Ask for a new one and read it straight away."
    "consent_invalid"->"That sentence was already used. Ask for a new one."
    "speaker_mismatch"->"The consent recording and your voice sample do not sound like the same person."
    "speaker_unverified"->"This server cannot check that the consent recording and your voice sample are the same person, so it will not create a voice. The server owner can change this."
    "consent_synthetic"->"That recording sounds like generated speech. Read the sentence yourself, in your own voice."
    "transcription_unavailable"->"The server could not listen to the recording. Ask for a new sentence and try again."
    "watermark_unavailable"->"Speech is paused on your server because its safety watermark is not working."
    "daily_budget_exceeded"->"Today's speech limit on your server is used up. Try again after midnight UTC."
    else->detail
}

/** These codes use the challenge up, so the app asks for a fresh sentence. */
internal fun consumesChallenge(code:String?)=code in setOf("consent_mismatch","consent_expired","consent_invalid","speaker_mismatch","speaker_unverified","consent_synthetic","transcription_unavailable")

/** 16 kHz mono PCM16 WAV, the same shape the server accepts for any upload. */
internal fun consentWav(pcm:ByteArray,sourceRate:Int):ByteArray {
    val mono=resamplePcm(pcm,sourceRate,16000)
    return wavHeader(mono.size.toLong(),16000)+mono
}

internal fun consentWav(captured:CapturedAudio):ByteArray {
    val record=checkNotNull(captured.recording) {"No consent recording was captured"}
    val store=checkNotNull(captured.store)
    val pcm=ByteArrayOutputStream().also {out->store.pcm(record).forEach(out::write)}.toByteArray()
    return consentWav(pcm,record.sampleRate)
}

/** Shows [content] only when the server has speech switched on. */
@Composable internal fun SpeechFeature(enabled:Boolean,content:@Composable () -> Unit) {
    if(enabled && Distribution.personalVoice)content()
}

/**
 * Reads the paired server's capabilities once. Stays false until the server says otherwise. An http server is not asked by itself
 * ([UnattendedSync.pairedNeedsTap]): speech is offered, and the request the person starts finds out.
 */
@Composable internal fun rememberSpeechEnabled(c:android.content.Context,probe:suspend (android.content.Context)->Boolean={ctx->speechEnabled(VoiceServerClient(ctx).capabilities())}):Boolean {
    var enabled by remember {mutableStateOf(false)}
    LaunchedEffect(Unit) {
        if(!Distribution.personalVoice)return@LaunchedEffect // hidden builds never ask the server
        enabled=runCatching {withContext(Dispatchers.IO) {if(UnattendedSync.pairedNeedsTap(c))!PhoneOnly.isOn(c) else probe(c)}}.getOrDefault(false)
    }
    return enabled
}

@Composable internal fun ConsentStep(challenge:ConsentChallenge?,recording:Boolean,recordedMs:Long,busy:Boolean,onRequest:() -> Unit,onToggleRecord:() -> Unit) {
    Column(Modifier.fillMaxWidth(),verticalArrangement = Arrangement.spacedBy(Spacing.s12)) {
        Text(stringResource(R.string.l10n_st_vc_intro),
            style = MaterialTheme.typography.bodyMedium,color = MaterialTheme.colorScheme.onSurfaceVariant)
        if(challenge==null) {
            SecondaryButton(stringResource(R.string.l10n_st_vc_get_sentence),onRequest,enabled = !busy)
        } else {
            Text(challenge.sentence,Modifier.testTag("consent-sentence"),style = MaterialTheme.typography.titleMedium,color = MaterialTheme.colorScheme.onSurface)
            Text(stringResource(R.string.l10n_st_vc_read_all),
                style = MaterialTheme.typography.bodyMedium,color = MaterialTheme.colorScheme.onSurfaceVariant)
            SecondaryButton(if(recording)stringResource(R.string.l10n_st_vc_stop) else if(recordedMs>0)stringResource(R.string.l10n_st_vc_again) else stringResource(R.string.l10n_st_vc_record),onToggleRecord,enabled = !busy)
            if(recordedMs>0 && !recording) {
                Text(pluralStringResource(R.plurals.l10n_st_recorded_seconds,(recordedMs/1000).toInt(),(recordedMs/1000).toInt()),Modifier.testTag("consent-recorded"),style = MaterialTheme.typography.bodyMedium,color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextAction(onRequest,enabled = !busy && !recording) {Text(stringResource(R.string.l10n_st_vc_new_sentence))}
        }
    }
}
