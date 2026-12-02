package dev.sudharsana.babbleflow

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The Battery settings link must open Android's list without the exemption permission, and fall back to App info. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class BatterySettingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun resolves(intent: Intent) {
        val info = ResolveInfo().apply { activityInfo = ActivityInfo().apply { packageName = "com.android.settings"; name = "Settings" } }
        shadowOf(compose.activity.packageManager).addResolveInfoForIntent(intent, info)
    }

    private fun appInfoIntent() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${compose.activity.packageName}"))

    @Test fun `the link opens the battery optimization list with no data`() {
        shadowOf(compose.activity.application).checkActivities(true)
        resolves(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        compose.activity.openBatterySettings()
        val intent = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, intent.action)
        assertNull(intent.data)
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    @Test fun `when nothing resolves the link opens App info for this package`() {
        shadowOf(compose.activity.application).checkActivities(true)
        resolves(appInfoIntent())
        compose.activity.openBatterySettings()
        val intent = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals("package:${compose.activity.packageName}", intent.data.toString())
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    @Test fun `the setup link starts the list and never the exemption request`() {
        compose.setContent { BabbleFlowApp(compose.activity, "setup") }
        compose.onNodeWithText("Having trouble?").performScrollTo().performClick()
        compose.onNodeWithText("Battery settings").performScrollTo().performClick()
        val intent = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, intent.action)
        assertNull(intent.data)
        assertNotEquals(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, intent.action)
    }

    @Test fun `the manifest does not request the battery exemption`() {
        val requested = compose.activity.packageManager
            .getPackageInfo(compose.activity.packageName, android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        assertFalse(requested.contains("android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"))
    }
}
