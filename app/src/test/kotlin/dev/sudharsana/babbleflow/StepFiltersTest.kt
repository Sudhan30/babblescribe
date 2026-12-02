package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** onphone-speed S2a: the preload and the send share one set of skip filters; this proves they agree over every combination. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StepFiltersTest {
    private val c get() = RuntimeEnvironment.getApplication()
    @After fun tearDown() { PhoneOnly.set(c, false) }

    private fun engine(network: EngineNetwork) = FakeEngine(network = network)
    private fun step(active: Boolean, skipInPrivate: Boolean, languages: Set<String>?, network: EngineNetwork) =
        RouteStep(FlowStep("s", addedAt = 1, enabled = active, skipInPrivate = skipInPrivate, languages = languages), "n", "m", engine(network))

    @Test fun `the executor's own skip reason and the shared filter agree over every combination`() {
        val flow = FlowExecutor()
        var checked = 0
        for (active in listOf(true, false)) for (skipInPrivate in listOf(true, false)) for (privateTake in listOf(true, false))
            for (cloudAllowed in listOf(true, false)) for (phoneOnly in listOf(true, false)) for (network in EngineNetwork.entries)
                for (stepLanguages in listOf(null, setOf("en"), setOf("ta"))) for (take in listOf(emptySet(), setOf("en"), setOf("en", "ta"))) {
                    PhoneOnly.set(c, phoneOnly)
                    val s = step(active, skipInPrivate, stepLanguages, network)
                    val route = StudioRoute(false, "m", "p", steps = listOf(s), privateTake = privateTake, cloudAllowed = cloudAllowed, languages = take)
                    val shared = StepFilters.skip(s, route, take, phoneOnly)
                    val executor = flow.skipReason(s, route, SpeechRequest(ByteArray(64), take, emptyList()), 1)
                    assertEquals("active=$active private=$privateTake/$skipInPrivate cloud=$cloudAllowed phoneOnly=$phoneOnly net=$network step=$stepLanguages take=$take", shared, executor)
                    checked++
                }
        assertEquals(2 * 2 * 2 * 2 * 2 * 3 * 3 * 3, checked)
    }

    @Test fun `the preload picks the phone exactly when every step before it is skipped by those filters`() {
        for (phoneOnly in listOf(true, false)) for (cloudAllowed in listOf(true, false)) for (active in listOf(true, false)) for (privateTake in listOf(true, false)) {
            val cloud = step(active, skipInPrivate = true, languages = null, network = EngineNetwork.CLOUD)
            val phone = RouteStep(FlowStep(PHONE_TARGET, addedAt = 0, id = "p"), "This phone", "phone-model", PhoneEngine(c, "phone-model"))
            val route = StudioRoute(false, "m", "p", steps = listOf(cloud, phone), privateTake = privateTake, cloudAllowed = cloudAllowed, run = FlowRun())
            val cloudSkipped = StepFilters.skip(cloud, route, route.languages, phoneOnly) != null
            assertEquals("phoneOnly=$phoneOnly cloudAllowed=$cloudAllowed active=$active private=$privateTake",
                if (cloudSkipped) "phone-model" else null, SpeechPreload.phoneModel(route, phoneOnly))
        }
    }
}
