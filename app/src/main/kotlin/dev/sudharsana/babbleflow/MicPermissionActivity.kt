package dev.sudharsana.babbleflow

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/** Remembers that the app itself has asked for the microphone, so the keyboard's later denial is known to be Android's "don't ask again". */
internal fun markMicAsked(c: android.content.Context) { c.appPrefs().edit().putBoolean("asked_microphone", true).apply() }

/** The in-app microphone request. Records that the app asked, so the voice keyboard can tell a blocked prompt from a first ask. [onResult] runs after. */
@androidx.compose.runtime.Composable
internal fun rememberMicLauncher(activity: android.content.Context, onResult: () -> Unit): androidx.activity.result.ActivityResultLauncher<String> =
    androidx.activity.compose.rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { markMicAsked(activity); onResult() }

/**
 * Transparent activity that asks for the microphone on behalf of the voice keyboard, then finishes.
 * An input method cannot show a permission dialog itself. If Android will no longer ask, it opens App info.
 */
class MicPermissionActivity : ComponentActivity() {
    private val request = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val asked = appPrefs().getBoolean("asked_microphone", false)
        appPrefs().edit().putBoolean("asked_microphone", true).apply()
        // App Info only when Android showed no prompt at all: no rationale before the request, none after, and the app asked earlier.
        // A real second denial had a rationale before it, so it is just a denial.
        if (!granted && asked && !rationaleBefore && !rationale(this)) {
            Toast.makeText(this, R.string.vk_permission_denied, Toast.LENGTH_LONG).show()
            runCatching {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        finish()
    }

    companion object {
        /** Test seam: Robolectric cannot make Android show or hide the rationale. */
        @Volatile internal var rationale: (MicPermissionActivity) -> Boolean = { it.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) }
    }
    private var rationaleBefore = false

    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); outState.putBoolean("rationale_before", rationaleBefore) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        drawBehindSystemBars()
        if (micGranted(this)) { finish(); return }
        rationaleBefore = savedInstanceState?.getBoolean("rationale_before") ?: rationale(this)
        if (savedInstanceState == null) request.launch(Manifest.permission.RECORD_AUDIO)
    }
}
