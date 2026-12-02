package dev.sudharsana.babbleflow

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The in-app microphone request records that the app asked, so the keyboard's later blocked prompt is explained. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MicLauncherTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun `an in-app denial records that the app asked`() {
        app.appPrefs().edit().clear().commit()
        var launcher: ActivityResultLauncher<String>? = null
        var results = 0
        compose.setContent { launcher = rememberMicLauncher(compose.activity) { results++ } }
        compose.waitUntilIdling { launcher != null }
        assertFalse(app.appPrefs().getBoolean("asked_microphone", false))
        compose.runOnUiThread { launcher!!.launch(Manifest.permission.RECORD_AUDIO) }
        val activity = compose.activity
        val request = shadowOf(activity).nextStartedActivityForResult
        val data = Intent().putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES", arrayOf(Manifest.permission.RECORD_AUDIO))
            .putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_RESULTS", intArrayOf(PackageManager.PERMISSION_DENIED))
        compose.runOnUiThread { shadowOf(activity).receiveResult(request.intent, Activity.RESULT_OK, data) }
        compose.waitUntilIdling { results == 1 }
        assertTrue(app.appPrefs().getBoolean("asked_microphone", false))
    }
}
