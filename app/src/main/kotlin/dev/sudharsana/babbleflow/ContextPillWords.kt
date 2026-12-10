package dev.sudharsana.babbleflow

import android.content.Context

/** [PillWords] from the phone's string resources and [userText]. The floating mic and the voice keyboard each build one from their own context. */
internal class ContextPillWords(private val context: Context) : PillWords {
    override fun text(id: Int, vararg args: Any): String = context.getString(id, *args)
    override fun stored(key: String): String = userText(context, key)
    override fun flow(notice: FlowNotice): String = FlowNoticeWords.render(notice) { id, args -> context.getString(id, *args) }
}
