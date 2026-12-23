package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A paired server that moved to a new address keeps its token: entering it again there is enough to test and save it. A local server plays it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MovedServerTokenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val token = "stored-server-token-value"
    private val server = MockWebServer()

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        PhoneOnly.set(app, false)
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"whisper-large-v3"}]}"""))
        server.start()
    }

    @After fun restore() {
        server.shutdown()
        FakeAndroidKeyStore.remove()
    }

    @Test fun `Test connection sends the token entered for the new address, and the eye stays off`() {
        // The old address is never contacted.
        Connections.pairServer(app, "My GPU server", "http://127.0.0.2:9", token, true, "whisper-large-v3", "auto")
        compose.setContent { BabbleFlowTheme(false) { ServerScreen(app, 0) {} } }
        compose.onNodeWithText("Server address").performTextReplacement(server.url("/v1").toString())
        compose.onNodeWithText("Pairing token").performTextReplacement(token)
        compose.onAllNodesWithContentDescription(app.getString(R.string.secret_show)).assertCountEquals(0)
        compose.onNodeWithText("Test connection").performScrollTo().performClick()
        compose.waitUntilIdling { server.requestCount == 1 }
        assertEquals("Bearer $token", server.takeRequest().getHeader("Authorization"))
        compose.onAllNodesWithContentDescription(app.getString(R.string.secret_show)).assertCountEquals(0)
    }
}
