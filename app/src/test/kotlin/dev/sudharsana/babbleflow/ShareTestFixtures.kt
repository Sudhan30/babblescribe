package dev.sudharsana.babbleflow

/** A route step for a test: the phone when [phone] is set, else a connection named [name]. */
internal fun routeStep(name: String, engine: SpeechEngine, phone: Boolean = false, model: String = "model-$name") =
    RouteStep(FlowStep(if (phone) PHONE_TARGET else name, addedAt = 1, id = "s-$name", model = if (phone) model else ""), name, model, engine)

/** Counts the wake lock a [PhoneEngine.Session] takes and gives back. */
internal class FakeWake : WakeLockPort {
    @Volatile var acquires = 0; @Volatile var releases = 0
    override fun acquire() { acquires++ }
    override fun release() { releases++ }
}

/**
 * A session gives its wake lock back with its model, so a session whose load had not ended when it closed gives it back when the load ends, a moment
 * later on the shared load thread. Waits for that, then the caller asserts the count.
 */
internal fun awaitReleases(wake: FakeWake, atLeast: Int) = awaitTrue("the wake lock given back $atLeast time(s)", seen = { "releases=${wake.releases}" }) { wake.releases >= atLeast }

/** A phone session that loads [loader] once, for the model's lifetime, and counts its wake lock on [wake]. */
internal fun fakeSession(wake: WakeLockPort = FakeWake(), model: String = "model-x", loader: () -> AutoCloseable? = { null }) =
    PhoneEngine.Session(model, "en", RecognizerKey(model, "", "dictionary"), 1, wake, loader)
