package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The real TextTools against a local server: closing the tools mid run neither cancels nor repeats the paid call, and the result waits for the same note. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteToolsStateUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val source = "um email Ravi ask if we can move our meeting to 11"
    private val output = "Subject: Moving our meeting\n\nHello Ravi,\n\nCould we move our meeting to 11?"
    private var showTools by mutableStateOf(true)
    private var showPage by mutableStateOf(true)
    private var noteId by mutableStateOf("note-A")
    private var kept = 0

    @Before fun setup() { compose.activity.appPrefs().edit().clear().commit() }

    private fun answer(server: MockWebServer, delayMs: Long) = server.enqueue(
        MockResponse().setBodyDelay(delayMs, java.util.concurrent.TimeUnit.MILLISECONDS).setBody(
            JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content", output)))).toString(),
        ),
    )
    private fun connect(server: MockWebServer) {
        val c = compose.activity
        val profile = ProviderProfile(name = "My writing model", role = "text", protocol = "chat", baseUrl = server.url("/v1").toString(), model = "fixture", allowHttp = true, allowNoKey = true)
        c.saveConnection(profile, ""); c.activateText(profile, false)
    }
    private fun holder() = ViewModelProvider(compose.activity)[NoteToolsHolder::class.java]
    /**
     * The lane shows busy on the main thread the moment the button is tapped, but the request leaves later, from an IO thread. A test that leaves while
     * the run is in flight must first wait until the server has the request, or the cancel can win the race and no call is ever made.
     */
    private fun awaitRequestSent(server: MockWebServer) = compose.waitUntilIdling { server.requestCount >= 1 }
    private fun content() = compose.setContent {
        dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme {
            val c = compose.activity
            if (showPage) PageHost(c)
        }
    }
    @androidx.compose.runtime.Composable private fun PageHost(c: ComponentActivity) {
        run {
            val tools = rememberNoteToolsState(noteId)
            // The note page owns the editor text it writes into the state, as NotePage does.
            androidx.compose.runtime.SideEffect { tools.editorText = source }
            if (showTools) ScreenColumn {
                TextTools(
                    c, source, {}, privateSession = false, originalText = source, savedText = source, tools = tools,
                    base = { DraftBase(source, source, 0L) }, keep = { _, _, _, _ -> kept++; null },
                )
            }
        }
    }

    @Test fun `closing the tools while a rewrite runs keeps the one call and the result waits for the same note`() {
        MockWebServer().use { server ->
            server.start(); connect(server); answer(server, 1500)
            content()
            compose.onNodeWithText("Create email draft").performScrollTo().performClick()
            compose.waitUntilIdling { holder().peek("note-A")!!.draft.busy }
            awaitRequestSent(server)
            showTools = false // the tools leave composition mid run
            compose.waitForIdle()
            compose.waitUntilIdling { holder().peek("note-A")!!.draft.preview != null }
            assertEquals("one tap, one paid call", 1, server.requestCount)
            assertNull("note B has nothing", holder().peek("note-B"))
            showTools = true // the tools come back: the review is there, and recomposition sent nothing more
            compose.waitUntilIdling { compose.onAllNodesWithText("Review your email").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("draft-preview").assertTextContains(output)
            assertEquals(1, server.requestCount)
            assertEquals(0, kept)
        }
    }

    @Test fun `a different note shows none of the first note's work`() {
        MockWebServer().use { server ->
            server.start(); connect(server); answer(server, 0)
            content()
            compose.onNodeWithText("Create email draft").performScrollTo().performClick()
            compose.waitUntilIdling { compose.onAllNodesWithText("Review your email").fetchSemanticsNodes().isNotEmpty() }
            noteId = "note-B"
            compose.waitUntilIdling { compose.onAllNodesWithText("Review your email").fetchSemanticsNodes().isEmpty() }
            assertNull("the first note's state was dropped with the switch", holder().peek("note-A"))
            assertNull(holder().peek("note-B")!!.draft.preview)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun `leaving the note page cancels a running rewrite and nothing is kept`() {
        MockWebServer().use { server ->
            server.start(); connect(server); answer(server, 3000)
            content()
            compose.onNodeWithText("Create email draft").performScrollTo().performClick()
            compose.waitUntilIdling { holder().peek("note-A")!!.draft.busy }
            awaitRequestSent(server)
            val state = holder().peek("note-A")!!
            compose.runOnIdle { compose.activity.viewModelStore.clear() }
            assertTrue(!state.draft.busy)
            Thread.sleep(3500)
            compose.waitForIdle()
            assertNull(state.draft.preview)
            assertEquals(0, kept)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun `leaving the page with its state saved (a tab switch) cancels the run and no preview comes back`() {
        MockWebServer().use { server ->
            server.start(); connect(server); answer(server, 2000)
            content()
            compose.onNodeWithText("Create email draft").performScrollTo().performClick()
            compose.waitUntilIdling { holder().peek("note-A")!!.draft.busy }
            awaitRequestSent(server)
            showPage = false // the page leaves composition; the holder stays, as with a popped entry whose state is saved
            compose.waitForIdle()
            val state = holder().peek("note-A")!!
            assertTrue("cancelled when the page left", !state.draft.busy)
            Thread.sleep(2500)
            compose.waitForIdle()
            showPage = true
            compose.waitForIdle()
            assertNull(holder().peek("note-A")!!.draft.preview)
            compose.onAllNodesWithText("Review your email").assertCountEquals(0)
            assertEquals(0, kept)
            assertEquals(1, server.requestCount)
        }
    }
}
