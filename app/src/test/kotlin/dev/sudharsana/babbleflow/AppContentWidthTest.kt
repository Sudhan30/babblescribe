package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w840dp-h600dp-xhdpi")
class AppContentWidthTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun repo(): TranscriptRepository {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return TranscriptRepository(
            compose.activity,
            TranscriptStore(TranscriptDatabase(compose.activity, "cw-${UUID.randomUUID()}.db"), AesHistoryCipher { key }),
        )
    }

    @Test fun `wide tablet window centers content within APP_MAX_CONTENT_WIDTH`() {
        FirstRun.finish(compose.activity.appPrefs(), FirstRunChoice.PHONE)
        compose.setContent { BabbleFlowApp(compose.activity, Routes.HOME, repo()) }
        compose.waitForIdle()

        val bounds = compose.onNodeWithTag("app-content-frame").getUnclippedBoundsInRoot()
        val widthDp = bounds.right - bounds.left
        assertTrue("Expected content width <= $APP_MAX_CONTENT_WIDTH, got $widthDp", widthDp <= APP_MAX_CONTENT_WIDTH + 0.5.dp)
        assertTrue("Expected centered content with left margin > 0, got ${bounds.left}", bounds.left > 50.dp)
        assertEquals(840f, (bounds.left + bounds.right).value, 2f)
    }

    @Config(qualifiers = "w412dp-h892dp-xhdpi")
    @Test fun `phone window keeps full width without side margins`() {
        FirstRun.finish(compose.activity.appPrefs(), FirstRunChoice.PHONE)
        compose.setContent { BabbleFlowApp(compose.activity, Routes.HOME, repo()) }
        compose.waitForIdle()

        val bounds = compose.onNodeWithTag("app-content-frame").getUnclippedBoundsInRoot()
        val widthDp = bounds.right - bounds.left
        assertTrue("Expected left near 0.dp on phone, got ${bounds.left}", abs(bounds.left.value) < 0.5f)
        assertEquals(412f, widthDp.value, 1f)
    }
}
