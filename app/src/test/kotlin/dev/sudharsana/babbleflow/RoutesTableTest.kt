package dev.sudharsana.babbleflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Modifier

/** The routing table is the one place that knows every route, alias, title, Back label, parent chain and bar item. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RoutesTableTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Every old `screen` name the app or an outside caller ever sent, with the route it must open. */
    private val everyOldName = mapOf(
        "home" to "home", "history" to "history", "settings" to "settings",
        "providers" to "providers", "server" to "server", "backup" to "backup", "setup" to "setup",
        "studio" to "studio", "meeting" to "meeting", "insights" to "insights", "recap" to "recap", "licences" to "licences",
        "model-licences" to "model-licences", "usage" to "usage",
        "playground" to "studio", "provider-editor" to "providers",
        // The Settings steps, and the old names that now land on the step that holds them.
        "speech" to "speech", "polishing" to "polishing", "writing" to "writing", "typing" to "typing", "more" to "more",
        "welcome" to "speech", "flow" to "speech", "models" to "models", "speaker-flow" to "speech",
        "polish-style" to "polishing", "polish-flow" to "polishing", "snippets" to "typing",
        // Library and Recordings are gone as places; every name that ever opened them lands on Notes.
        "recordings" to "history", "library" to "history", "notes" to "history", "personal-voice" to "personal-voice",
    )

    @Test fun `every old screen name opens the same place and is known`() {
        for ((name, route) in everyOldName) {
            assertEquals(name, route, Routes.resolve(name))
            assertTrue("$name must be known", Routes.isKnown(name))
        }
    }

    @Test fun `the language filtered models target still opens Models filtered`() {
        assertEquals("models?language=ta", Routes.resolve("models?language=ta"))
        assertTrue(Routes.isKnown("models?language=ta"))
        assertFalse(Routes.isKnown("models?language=zz"))
        assertEquals(Routes.HOME, Routes.resolve("models?language=zz"))
        assertSame(Routes.destination(Routes.MODELS), Routes.destination("models?language={language}"))
    }

    @Test fun `an unknown name is not known and opens Home`() {
        for (name in listOf("", "HOME", "nonsense", "history/abc", Routes.NOTE, Routes.MEETING_VIEW, "meeting-view/abc", Routes.MEETING_NOTE, "meeting-note/abc", "studio/{stepId}", "studio/step-1", "studio ", "../x")) {
            assertFalse("$name must be unknown", Routes.isKnown(name))
            assertEquals(Routes.HOME, Routes.resolve(name))
        }
        assertFalse(Routes.isKnown(null))
    }

    @Test fun `every Routes constant is a destination so a new route cannot skip the table`() {
        val skipped = setOf("LANGUAGE_ARG", "MODELS_PATTERN", "NOTE_ARG")
        val constants = Routes::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java && it.name !in skipped }
            .onEach { it.isAccessible = true }
            .map { it.name to it.get(null) as String }
            .filter { (name, _) -> name == name.uppercase() }
        assertTrue(constants.size >= 20)
        for ((name, route) in constants) assertTrue("$name ($route) is missing from Routes.destinations", Routes.destinations.any { it.route == route })
    }

    @Test fun `routes are unique and an alias names one route only`() {
        val routes = Routes.destinations.map { it.route }
        assertEquals(routes.toSet().size, routes.size)
        val aliases = Routes.destinations.flatMap { it.aliases }
        assertEquals(aliases.toSet().size, aliases.size)
    }

    @Test fun `the names shared by an alias and a route are exactly the old step screens`() {
        val routes = Routes.destinations.map { it.route }.toSet()
        val shared = Routes.destinations.flatMap { it.aliases }.filter { it in routes }.toSet()
        assertEquals(setOf("flow", "speaker-flow", "polish-flow", "snippets"), shared)
    }

    @Test fun `inside the app an old step name is still its own screen`() {
        for (name in listOf("flow", "speaker-flow", "polish-flow", "snippets")) {
            assertEquals(name, Routes.resolveInternal(name))
            assertNotEquals(name, Routes.resolve(name))
        }
        assertEquals(Routes.POLISHING, Routes.resolveInternal("polish-style"))
        assertEquals(Routes.POLISHING, Routes.resolve("polish-style"))
        assertEquals(Routes.SPEECH, Routes.resolveInternal("welcome"))
        assertEquals(Routes.SPEECH, Routes.resolve("welcome"))
        // Models is no alias of a step: an outside "models" and the app's own "models" are the same screen, under Settings.
        assertEquals(Routes.MODELS, Routes.resolveInternal(Routes.MODELS))
        assertEquals(Routes.MODELS, Routes.resolve(Routes.MODELS))
        assertEquals(listOf(Routes.SETTINGS), Routes.parents(Routes.resolve(Routes.MODELS)))
        assertEquals("models?language=ta", Routes.resolveInternal("models?language=ta"))
        assertEquals("studio", Routes.resolveInternal("playground"))
        assertEquals(Routes.HOME, Routes.resolveInternal("nonsense"))
    }

    @Test fun `every step is under Settings, lights the Settings bar item and has its own title and Back label`() {
        val titles = mapOf("speech" to "Speech", "polishing" to "Polishing", "writing" to "Writing", "typing" to "Typing", "more" to "More", "advanced" to "Advanced")
        for ((route, title) in titles) {
            assertEquals(listOf(Routes.SETTINGS), Routes.parents(route))
            assertEquals(BarItem.SETTINGS, Routes.barItem(route))
            assertEquals(title, Routes.title(context, route))
            assertEquals(title.lowercase(), Routes.backLabel(context, route))
        }
    }

    @Test fun `advanced is for in-app navigation only and unknown from outside`() {
        assertFalse(Routes.isKnown(Routes.ADVANCED))
        assertEquals(Routes.HOME, Routes.resolve(Routes.ADVANCED))
        assertEquals(Routes.ADVANCED, Routes.resolveInternal(Routes.ADVANCED))
    }

    @Test fun `every destination has a title and a Back label`() {
        for (d in Routes.destinations) {
            assertTrue("${d.route} title", context.getString(d.titleRes).isNotBlank())
            assertTrue("${d.route} back", context.getString(d.backRes).isNotBlank())
            assertEquals(context.getString(d.titleRes), Routes.title(context, d.route))
            assertEquals(context.getString(d.backRes), Routes.backLabel(context, d.route))
        }
    }

    @Test fun `titles and Back labels keep today's wording`() {
        val titles = mapOf(
            "models" to "Models on this phone", "providers" to "Connections", "flow" to "Speech flow", "polish-flow" to "Polishing flow",
            "speaker-flow" to "Speaker labels", "server" to "My GPU server", "backup" to "Backup & restore", "setup" to "Permissions & setup",
            "studio" to "Recorder", "meeting" to "Meeting", "insights" to "Insights", "licences" to "Licences", "model-licences" to "Model licences",
            "usage" to "Usage", "snippets" to "Snippets",
            "history" to "Notes", Routes.NOTE to "Notes", "personal-voice" to "Personal voice", "settings" to "Settings", "home" to "Home")
        for ((route, title) in titles) assertEquals(route, title, Routes.title(context, route))
        assertEquals("Home", Routes.title(context, null))
        val backs = mapOf(
            "models" to "models on this phone", "providers" to "connections", "flow" to "speech flow", "polish-flow" to "polishing flow",
            "speaker-flow" to "speaker labels", "server" to "My GPU server", "backup" to "backup", "setup" to "setup", "studio" to "recorder",
            "meeting" to "meeting", "insights" to "insights", "licences" to "licences", "model-licences" to "model licences",
            "usage" to "usage", "snippets" to "snippets",
            "history" to "notes", Routes.NOTE to "notes", "personal-voice" to "personal voice", "settings" to "settings", "home" to "home")
        for ((route, back) in backs) assertEquals(route, back, Routes.backLabel(context, route))
        assertEquals("home", Routes.backLabel(context, null))
    }

    @Test fun `parent chains build under a deep start`() {
        val underSettings = listOf("personal-voice", "speech", "polishing", "writing", "typing", "more", "advanced", "models", "providers", "flow", "polish-flow", "speaker-flow", "server", "backup", "setup", "licences", "model-licences", "usage", "snippets")
        for (r in underSettings) assertEquals(r, listOf(Routes.SETTINGS), Routes.parents(r))
        assertEquals(listOf(Routes.SETTINGS), Routes.parents("models?language=ta"))
        assertEquals(listOf(Routes.HISTORY), Routes.parents(Routes.NOTE))
        assertEquals(listOf(Routes.INSIGHTS), Routes.parents(Routes.RECAP))
        for (r in listOf("home", "history", "settings", "studio", "meeting", "insights")) assertEquals(r, emptyList<String>(), Routes.parents(r))
        assertEquals(emptyList<String>(), Routes.parents("nonsense"))
    }

    @Test fun `the bar lights the right item and shows on the right screens`() {
        assertEquals(listOf("home", "history", "settings"), Routes.tabs)
        // The bar has three destinations and the record button: four slots.
        assertEquals(listOf(BarItem.HOME, BarItem.NOTES, BarItem.SETTINGS), BarItem.entries.toList())
        assertEquals(setOf("home", "history", "settings", "models", "studio", "meeting", "insights", "recap", "speech", "polishing", "writing", "typing", "more", "advanced"), Routes.withBottomBar)
        val lit = mapOf(
            "home" to BarItem.HOME, "history" to BarItem.NOTES, Routes.NOTE to BarItem.NOTES, "insights" to BarItem.NOTES, "recap" to BarItem.NOTES,
            "personal-voice" to null, "settings" to BarItem.SETTINGS, "advanced" to BarItem.SETTINGS, "models" to BarItem.SETTINGS, "models?language=ta" to BarItem.SETTINGS,
            "studio" to null, "meeting" to null, "providers" to null, "snippets" to null)
        for ((route, item) in lit) assertEquals(route, item, Routes.barItem(route))
        assertTrue(navSelected("insights", "history")); assertTrue(navSelected(Routes.NOTE, "history")); assertTrue(navSelected("models", "settings"))
        assertTrue(navSelected("history", "history")); assertFalse(navSelected("models", "home")); assertFalse(navSelected("insights", "home"))
        assertFalse(navSelected("providers", "settings"))
    }

    @Test fun `an id target is opened as it is, and an outside caller can never name one`() {
        for (target in listOf(Routes.note("x"), Routes.meetingView("x"), Routes.meetingNote("x"))) {
            assertTrue(target, Routes.isIdTarget(target))
            assertFalse("$target must stay unreachable from outside", Routes.isKnown(target))
            assertEquals("$target resolves to Home from outside", Routes.HOME, Routes.resolve(target))
        }
        for (bare in listOf(Routes.NOTE, Routes.MEETING_VIEW, Routes.MEETING_NOTE)) assertFalse(bare, Routes.isKnown(bare))
        for (name in listOf("home", "history", "meeting", "settings", "models?language=en", "meeting-view", "meeting-note", "studio/step-1")) assertFalse(name, Routes.isIdTarget(name))
    }
}
