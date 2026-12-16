package dev.sudharsana.babbleflow

/**
 * A provider notice ([FlowNotice]) in the phone's language, from the string resources the voice keyboard panel reads. The floating mic pill
 * uses it so the notice never goes through [FlowNotice.text], which is English. [text] turns a resource id and its arguments into words.
 */
internal object FlowNoticeWords {
    fun render(notice: FlowNotice, text: (Int, Array<out Any>) -> String): String {
        fun name(n: String) = if (n == FlowNotice.PHONE_NAME) text(R.string.flow_this_phone, emptyArray()) else n
        return when (notice.kind) {
            FlowNotice.Kind.BACK -> text(R.string.flow_back, arrayOf(name(notice.producer)))
            FlowNotice.Kind.SWITCHED -> {
                val who = name(notice.trouble)
                val reason = when (notice.reason) {
                    FlowNotice.Reason.UNAVAILABLE -> R.string.flow_reason_unavailable
                    FlowNotice.Reason.KEY -> R.string.flow_reason_key
                    FlowNotice.Reason.USED_UP -> R.string.flow_reason_used_up
                    FlowNotice.Reason.NETWORK -> R.string.flow_reason_network
                    FlowNotice.Reason.SETUP -> R.string.flow_reason_setup
                }
                text(R.string.flow_switched, arrayOf(name(notice.producer), text(reason, arrayOf(who))))
            }
        }
    }
}
