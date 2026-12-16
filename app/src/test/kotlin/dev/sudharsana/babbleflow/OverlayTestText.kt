package dev.sudharsana.babbleflow

/** Stands in for `Context.getString` in pure overlay tests; the real strings are covered by `check_locales.py` and lint. */
internal val overlayTestText: (Int) -> String = { "string#$it" }

/**
 * Stands in for the phone's words in pure pill tests. It answers with the resource id and the arguments, so a test asserts which resource a pill
 * uses and never the English of it. A stored key comes back as `stored:<key>` and a provider notice as `flow:<kind>:<producer>:<trouble>`.
 */
internal val overlayTestWords: PillWords = object : PillWords {
    override fun text(id: Int, vararg args: Any): String = overlayTestText(id) + if (args.isEmpty()) "" else args.joinToString(",", "(", ")")
    override fun stored(key: String): String = "stored:$key"
    override fun flow(notice: FlowNotice): String = "flow:${notice.kind}:${notice.producer}:${notice.trouble}"
}

/** The text [overlayTestWords] gives for resource [id] with [args]. */
internal fun said(id: Int, vararg args: Any): String = overlayTestWords.text(id, *args)
