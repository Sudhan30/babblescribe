package dev.sudharsana.babbleflow

import android.content.SharedPreferences

/**
 * The one line a take shows when it ran on a different step than usual (ADR-002 section 4). Holds provider names and a
 * reason code only: never a key, a host, a provider message or any transcript text.
 */
data class FlowNotice(val kind: Kind, val producer: String, val trouble: String = "", val reason: Reason = Reason.UNAVAILABLE) {
    enum class Kind { SWITCHED, BACK }
    enum class Reason { UNAVAILABLE, KEY, USED_UP, NETWORK, SETUP }

    /** English wording for Studio and the floating mic. The voice keyboard resolves the same parts from string resources. */
    fun text(): String = when (kind) {
        Kind.BACK -> "Back on $producer"
        Kind.SWITCHED -> "Using $producer for this one, " + when (reason) {
            Reason.UNAVAILABLE -> "$trouble is unavailable"
            Reason.KEY -> "$trouble key rejected"
            Reason.USED_UP -> "$trouble free allowance used up"
            Reason.NETWORK -> "$trouble is not on your private network"
            Reason.SETUP -> "$trouble needs setup"
        }
    }

    companion object {
        const val PHONE_NAME = "this phone"
        const val LAST_PRODUCER = "flow_last_producer"
        const val HOLD_MS = 4000L
        private const val MAX_NAME = 40

        /** How a step is named in a notice: its connection name, or "this phone". */
        fun nameOf(step: RouteStep) = if (step.local) PHONE_NAME else step.name.trim().take(MAX_NAME)

        /**
         * Decides the notice for a finished take, once. [top] is the first step of the flow, [previous] the step that
         * produced the last take. Silence is the default: only a change from the previous take is worth a line.
         */
        fun of(run: FlowRun?, top: String?, previous: String?): FlowNotice? {
            val producer = run?.noticeProducer() ?: return null
            if (producer == previous) return null
            val problem = run.noticeTrouble().entries.firstOrNull { it.key != producer }
            return when {
                problem != null -> FlowNotice(Kind.SWITCHED, producer, problem.key, problem.value)
                previous != null && producer == top -> FlowNotice(Kind.BACK, producer)
                else -> null
            }
        }

        /** The notice for a finished take. Writes nothing: the producer is remembered only once a surface has shown the line. */
        fun decide(run: FlowRun?, top: String?, prefs: SharedPreferences): FlowNotice? = of(run, top, prefs.getString(LAST_PRODUCER, null))

        fun remember(prefs: SharedPreferences, producer: String) { prefs.edit().putString(LAST_PRODUCER, producer).apply() }

        fun reasonOf(o: SpeechOutcome.Failed): Reason? = when {
            o.addressRefused -> Reason.NETWORK
            o.kind == FailureKind.KEY_REJECTED -> Reason.KEY
            o.kind == FailureKind.QUOTA_EXHAUSTED -> Reason.USED_UP
            o.kind == FailureKind.CANCELLED || o.kind == FailureKind.EMPTY -> null
            // The service refused the step's model (the strict rule of ModelRefusal): the step needs setup, it is not down.
            o.modelHint -> Reason.SETUP
            o.kind == FailureKind.NO_LANGUAGE_MODEL -> Reason.UNAVAILABLE
            else -> Reason.UNAVAILABLE
        }
    }
}
