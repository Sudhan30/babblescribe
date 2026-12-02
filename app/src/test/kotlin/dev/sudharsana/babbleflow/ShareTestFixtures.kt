package dev.sudharsana.babbleflow

/** A route step for a test: the phone when [phone] is set, else a connection named [name]. */
internal fun routeStep(name: String, engine: SpeechEngine, phone: Boolean = false, model: String = "model-$name") =
    RouteStep(FlowStep(if (phone) PHONE_TARGET else name, addedAt = 1, id = "s-$name", model = if (phone) model else ""), name, model, engine)

/** Counts the wake lock a [PhoneEngine.Session] takes and gives back. */
internal class FakeWake : WakeLockPort {
    var acquires = 0; var releases = 0
    override fun acquire() { acquires++ }
    override fun release() { releases++ }
}

/** A phone session that loads [loader] once, for the model's lifetime, and counts its wake lock on [wake]. */
internal fun fakeSession(wake: WakeLockPort = FakeWake(), model: String = "model-x", loader: () -> AutoCloseable? = { null }) =
    PhoneEngine.Session(model, "en", RecognizerKey(model, "", "dictionary"), 1, wake, loader)
