package dev.sudharsana.babbleflow

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle

object TranscriptActions {
    /** Copies [text], cleaned as for any other app. False when the system refused, which it does for a very long text. */
    fun copy(c:Context,text:String):Boolean {
        val clip=ClipData.newPlainText("BabbleScribe transcript",sanitizeInsertedText(text)).apply {
            description.extras=PersistableBundle().apply {putBoolean("android.content.extra.IS_SENSITIVE",true)}
        }
        val copied=runCatching {(c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)}.isSuccess
        c.notice(c.getString(if(copied)R.string.l10n_fin_c_copied else R.string.recordings_action_failed))
        return copied
    }
    /** Shares [text]; a non blank [subject] (a note's title) goes along as EXTRA_SUBJECT for mail and similar apps. */
    fun share(c:Context,text:String,title:String?=null,subject:String?=null) {
        // The system refuses a very long text, which would otherwise end the app.
        runCatching {c.startActivity(Intent.createChooser(shareIntent(sanitizeInsertedText(text),subject?.let(::sanitizeInsertedText)),title ?: c.getString(R.string.l10n_fin_c_share_transcript)))}
            .onFailure {c.notice(c.getString(R.string.recordings_action_failed))}
    }
    internal fun shareIntent(text:String,subject:String?):Intent=Intent(Intent.ACTION_SEND).apply {
        type="text/plain";putExtra(Intent.EXTRA_TEXT,text)
        subject?.trim()?.takeIf {it.isNotEmpty()}?.let {putExtra(Intent.EXTRA_SUBJECT,it)}
    }
}
