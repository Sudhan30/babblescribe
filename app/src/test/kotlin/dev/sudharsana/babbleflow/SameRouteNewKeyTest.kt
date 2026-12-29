package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The rule that lets Retry send saved audio after a rejected key was corrected: [sameRouteNewKey]. One row per field it guards. Every refused row changes
 * the key too, so only the other change can be why it refuses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SameRouteNewKeyTest {
    private val engine = FakeEngine()
    private val salt = ByteArray(32) { 7 }

    private data class Spec(
        val target: String = "svc", val id: String = "s-svc", val model: String = "m1", val url: String = "https://a.example/v1", val key: String = "old",
        val profile: String = "svc", val skip: Boolean = false, val held: Boolean = false, val enabled: Boolean = true, val addedAt: Long = 1,
        val language: String = "auto", val name: String = "Svc", val stepModel: String = "",
    )

    private fun step(s: Spec): RouteStep {
        val server = ServerConfig(baseUrl = s.url, model = s.model)
        val json = org.json.JSONObject().put("id", s.profile).put("base_url", s.url).put("model", s.model).toString()
        val flow = FlowStep(s.target, enabled = s.enabled, skipInPrivate = s.skip, addedAt = s.addedAt, held = s.held, id = s.id, model = s.stepModel, language = s.language)
        return RouteStep(flow, s.name, s.model, engine, server, s.key, json)
    }
    private fun route(vararg specs: Spec, flow: List<FlowStep>? = null): StudioRoute {
        val steps = specs.map { step(it) }
        val first = steps.first()
        val print = FlowFingerprint.of(SpeechFlow(2, flow ?: steps.map { it.step }), steps, salt)
        return StudioRoute(first.local, first.model, first.name, first.server, first.key, steps = steps, run = FlowRun(), fingerprint = print)
    }
    private val a = Spec(target = "a", id = "s-a", profile = "a", name = "A", url = "https://a.example/v1", model = "ma", key = "ka")
    private val b = Spec(target = "b", id = "s-b", profile = "b", name = "B", url = "https://b.example/v1")
    private val captured = route(a, b)
    private val newKey = b.copy(key = "new")
    private fun changed(edit: (Spec) -> Spec) = route(a, edit(newKey))
    private fun refuses(name: String, fresh: StudioRoute) = assertFalse(name, sameRouteNewKey(captured, fresh))

    @Test fun `only a key changing is accepted`() {
        assertTrue("a later step's key", sameRouteNewKey(captured, changed { it }))
        assertTrue("the first step's key", sameRouteNewKey(captured, route(a.copy(key = "new"), b)))
        assertTrue("both keys", sameRouteNewKey(captured, route(a.copy(key = "new"), newKey)))
        assertTrue("a key added to a keyless step", sameRouteNewKey(route(b.copy(key = "")), route(newKey)))
    }

    @Test fun `route level differences refuse`() {
        val fresh = changed { it }
        refuses("cloudAllowed", fresh.copy(cloudAllowed = false))
        refuses("onEmpty", fresh.copy(onEmpty = OnEmpty.values().first { it != captured.onEmpty }))
        refuses("pairLanguage", fresh.copy(pairLanguage = "ta"))
        refuses("local", fresh.copy(local = true))
        refuses("route model", fresh.copy(model = "other"))
        refuses("route server address", fresh.copy(server = fresh.server?.copy(baseUrl = "https://evil.example/v1")))
        // Steps that are off or could not be built are not among the resolved steps: only the fingerprint sees them.
        val extra = FlowStep("c", enabled = false, addedAt = 1, id = "s-c")
        refuses("a step added to the flow that is not resolved", route(a, newKey, flow = captured.steps.map { it.step } + extra))
    }

    @Test fun `step level differences refuse`() {
        // The flow is held the same, so each row is refused by its own comparison, not by the fingerprint's flow part.
        val flow = captured.steps.map { it.step }
        fun same(name: String, edit: (Spec) -> Spec) {
            val fresh = changed(edit)
            refuses(name, fresh.copy(fingerprint = route(a, newKey, flow = flow).fingerprint, model = captured.model, server = captured.server))
        }
        same("target") { it.copy(target = "c") }
        same("id") { it.copy(id = "s-other") }
        same("step model choice") { it.copy(stepModel = "m2") }
        same("language") { it.copy(language = "ta") }
        same("skipInPrivate") { it.copy(skip = true) }
        same("held") { it.copy(held = true) }
        same("enabled") { it.copy(enabled = false) }
        same("addedAt") { it.copy(addedAt = 99) }
        same("name") { it.copy(name = "Other") }
        same("model") { it.copy(model = "m2") }
        same("address") { it.copy(url = "https://evil.example/v1") }
        same("connection profile") { it.copy(profile = "other") }
        same("key removed") { it.copy(key = "") }
    }

    @Test fun `how many steps there are, their order, and a key that did not change`() {
        refuses("steps in another order", route(newKey, a))
        refuses("a step missing", route(newKey))
        refuses("an extra step", route(a, newKey, Spec(target = "c", id = "s-c", profile = "c")))
        refuses("nothing changed", route(a, b))
        assertFalse("an empty hand built route", sameRouteNewKey(StudioRoute(false, "m", "n", key = "old"), StudioRoute(false, "m", "n", key = "new")))
        val phone = Spec(target = PHONE_TARGET, id = "s-phone", profile = "phone", key = "")
        assertFalse("a phone step has no key to correct", sameRouteNewKey(route(phone), route(phone.copy(key = "new"))))
    }

    @Test fun `a fingerprint without its key hashes keeps everything else`() {
        fun print(s: Spec) = FlowFingerprint.withoutKeys(route(s).fingerprint)
        assertEquals(print(b), print(newKey))
        for (other in listOf(b.copy(target = "c"), b.copy(model = "m2"), b.copy(url = "https://evil.example/v1"), b.copy(addedAt = 2))) assertFalse(print(b) == print(other))
    }

    @Test fun `a polishing step takes a new key only when nothing else about it changed`() {
        fun polish(url: String = "https://a.example/v1", model: String = "writer", key: String = "old", id: String = "p-a") = DictationCleanupRoute(
            profile = ProviderProfile("a", "A", "cleanup", "openai", url, model), key = key, stepId = id)
        val captured = polish()
        assertEquals("new", captured.withKeysFrom(polish(key = "new")).key)
        for ((name, fresh) in listOf("address" to polish(url = "https://evil.example/v1", key = "new"), "model" to polish(model = "other", key = "new"),
            "step" to polish(id = "p-b", key = "new"), "key removed" to polish(key = ""), "no polishing now" to null)) assertEquals(name, captured, captured.withKeysFrom(fresh))
        // Each step of a chain is matched on its own.
        val second = polish(url = "https://b.example/v1", id = "p-b")
        val chain = captured.copy(then = listOf(second)).withKeysFrom(polish(key = "new").copy(then = listOf(second.copy(profile = second.profile!!.copy(model = "x"), key = "new"))))
        assertEquals(listOf("new", "old"), chain.steps().map { it.key })
    }
}
