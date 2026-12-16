package dev.sudharsana.babbleflow

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The one rule that lets Retry send saved audio after the model changed: [sameConnectionNewModel]. One row per field it guards. Every row changes the route in
 * one way besides the refused step's model (or in place of it) and must refuse; the single true row changes only that model.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SameConnectionNewModelTest {
    private val engine = FakeEngine()

    private class Spec(
        val target: String = "svc", val id: String = "s-svc", val model: String = "m1", val url: String = "https://a.example/v1", val key: String = "k1",
        val profile: String = "svc", val skip: Boolean = false, val held: Boolean = false, val enabled: Boolean = true, val addedAt: Long = 1,
        val language: String = "auto", val name: String = "Svc",
    )

    private fun step(s: Spec): RouteStep {
        val server = ServerConfig(baseUrl = s.url, model = s.model)
        val json = org.json.JSONObject().put("id", s.profile).put("base_url", s.url).put("model", s.model).toString()
        val flow = FlowStep(s.target, enabled = s.enabled, skipInPrivate = s.skip, addedAt = s.addedAt, held = s.held, id = s.id, model = s.model, language = s.language)
        return RouteStep(flow, s.name, s.model, engine, server, s.key, json)
    }
    private fun route(vararg specs: Spec, edit: (StudioRoute) -> StudioRoute = { it }): StudioRoute {
        val steps = specs.map { step(it) }
        val first = steps.first()
        return edit(StudioRoute(first.local, first.model, first.name, first.server, first.key, steps = steps, run = FlowRun(), fingerprint = "fp:" + specs.joinToString { it.model }))
    }
    private val a = Spec(target = "a", id = "s-a", profile = "a", name = "A", url = "https://a.example/v1", model = "ma")
    private val b = Spec(target = "b", id = "s-b", profile = "b", name = "B", url = "https://b.example/v1", model = "m1")
    private val captured = route(a, b)
    private fun b2(spec: Spec) = Spec(spec.target, spec.id, "m2", spec.url, spec.key, spec.profile, spec.skip, spec.held, spec.enabled, spec.addedAt, spec.language, spec.name)
    private fun changedB(edit: (Spec) -> Spec = { it }) = route(a, edit(b2(b)))
    private fun refuses(name: String, fresh: StudioRoute, refused: String? = "s-b") = assertFalse(name, sameConnectionNewModel(captured, fresh, refused))

    @Test fun `only the refused step's model changing is accepted`() {
        assertTrue(sameConnectionNewModel(captured, changedB(), "s-b"))
        assertTrue("a single step route", sameConnectionNewModel(route(b), route(b2(b)), "s-b"))
    }

    @Test fun `route level differences refuse`() {
        refuses("cloudAllowed", changedB().copy(cloudAllowed = false))
        refuses("onEmpty", changedB().copy(onEmpty = OnEmpty.values().first { it != captured.onEmpty }))
        refuses("pairLanguage", changedB().copy(pairLanguage = "ta"))
        refuses("local", changedB().copy(local = true))
        refuses("route key", changedB().copy(key = "other"))
        refuses("route server address", changedB().copy(server = changedB().server?.copy(baseUrl = "https://evil.example/v1")))
        refuses("route model with no step model moving", route(a, b).copy(model = "other"))
        refuses("route model differs while only the refused step moved", changedB().copy(model = "other"))
    }

    @Test fun `step level differences refuse`() {
        refuses("target", changedB { Spec(target = "c", id = it.id, model = it.model, url = it.url, key = it.key, profile = it.profile, name = it.name) })
        refuses("id", changedB { Spec(target = it.target, id = "s-other", model = it.model, url = it.url, key = it.key, profile = it.profile, name = it.name) }, refused = "s-b")
        refuses("language", changedB { Spec(it.target, it.id, it.model, it.url, it.key, it.profile, language = "ta", name = it.name) })
        refuses("skipInPrivate", changedB { Spec(it.target, it.id, it.model, it.url, it.key, it.profile, skip = true, name = it.name) })
        refuses("held", changedB { Spec(it.target, it.id, it.model, it.url, it.key, it.profile, held = true, name = it.name) })
        refuses("enabled", changedB { Spec(it.target, it.id, it.model, it.url, it.key, it.profile, enabled = false, name = it.name) })
        refuses("addedAt", changedB { Spec(it.target, it.id, it.model, it.url, it.key, it.profile, addedAt = 99, name = it.name) })
        refuses("name", changedB { Spec(it.target, it.id, it.model, it.url, it.key, it.profile, name = "Other") })
        refuses("step key", changedB { Spec(it.target, it.id, it.model, it.url, "k2", it.profile, name = it.name) })
        refuses("step address", changedB { Spec(it.target, it.id, it.model, "https://evil.example/v1", it.key, it.profile, name = it.name) })
        refuses("connection profile", changedB { Spec(it.target, it.id, it.model, it.url, it.key, "other", name = it.name) })
    }

    @Test fun `which step moved, and how many steps there are`() {
        refuses("another step's model changed instead", route(b2(a), b))
        refuses("both steps' models changed", route(b2(a), b2(b)))
        refuses("steps in another order", route(b2(b), a))
        refuses("a step missing", route(b2(b)))
        refuses("an extra step", route(a, b2(b), Spec(target = "c", id = "s-c", profile = "c")))
        refuses("no model changed at all", route(a, b))
        refuses("a blank refused step id", changedB(), refused = " ")
        refuses("no refused step id", changedB(), refused = null)
        refuses("a refused step id that is not the moved step", changedB(), refused = "s-a")
    }

    @Test fun `two different profiles that cannot be parsed refuse`() {
        fun raw(profile: String, model: String): StudioRoute {
            val s = step(Spec(target = "b", id = "s-b", model = model))
            return route(a).let { base -> base.copy(steps = base.steps + RouteStep(s.step, s.name, s.model, engine, s.server, s.key, profile)) }
        }
        assertFalse(sameConnectionNewModel(raw("not json one", "m1"), raw("not json two", "m2"), "s-b"))
        assertFalse("too deep", sameConnectionNewModel(raw("[".repeat(500), "m1"), raw("[".repeat(501), "m2"), "s-b"))
    }

    @Test fun `a phone step never qualifies`() {
        val phone = Spec(target = PHONE_TARGET, id = "s-phone", profile = "phone", model = "tiny")
        val before = route(phone)
        val after = route(Spec(PHONE_TARGET, "s-phone", "base", phone.url, phone.key, phone.profile, name = phone.name))
        assertFalse(sameConnectionNewModel(before, after, "s-phone"))
        assertFalse("an empty hand built route", sameConnectionNewModel(StudioRoute(false, "m", "n"), StudioRoute(false, "m2", "n"), "s-b"))
    }
}
