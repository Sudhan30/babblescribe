package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Play build refuses a plain HTTP setup code. The refusal reads in the phone's language, not in English. Runs only under `testPlayDebugUnitTest`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "tr-w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlayHttpsOnlyLineTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity

    @Test fun `a plain HTTP setup code is refused in the phone's language`() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        compose.setContent { BabbleFlowTheme(false) { ServerScreen(app, 0) {} } }
        compose.onNodeWithText(app.getString(R.string.l10n_srv_paste_button)).performScrollTo().performClick()
        compose.onNodeWithText(app.getString(R.string.l10n_srv_paste_field)).performTextInput("""{"base_url":"http://192.168.1.20:8000","api_key":"k"}""")
        compose.onNodeWithText(app.getString(R.string.l10n_srv_import_code)).performClick()
        assertNotEquals(Distribution.HTTPS_ONLY, app.getString(R.string.srv_https_only))
        compose.onNodeWithText(app.getString(R.string.srv_https_only)).assertIsDisplayed()
    }
}
