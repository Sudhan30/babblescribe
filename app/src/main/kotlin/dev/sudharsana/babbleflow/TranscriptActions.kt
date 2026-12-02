package dev.sudharsana.babbleflow

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle

object TranscriptActions {
    fun copy(c:Context,text:String) {
        val clip=ClipData.newPlainText("BabbleScribe transcript",text).apply {
            description.extras=PersistableBundle().apply {putBoolean("android.content.extra.IS_SENSITIVE",true)}
        }
        (c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
        c.notice(c.getString(R.string.l10n_fin_c_copied))
    }
    /** Shares [text]; a non blank [subject] (a note's title) goes along as EXTRA_SUBJECT for mail and similar apps. */
    fun share(c:Context,text:String,title:String?=null,subject:String?=null) {
        c.startActivity(Intent.createChooser(shareIntent(text,subject),title ?: c.getString(R.string.l10n_fin_c_share_transcript)))
    }
    internal fun shareIntent(text:String,subject:String?):Intent=Intent(Intent.ACTION_SEND).apply {
        type="text/plain";putExtra(Intent.EXTRA_TEXT,text)
        subject?.trim()?.takeIf {it.isNotEmpty()}?.let {putExtra(Intent.EXTRA_SUBJECT,it)}
    }
}
