package dev.sudharsana.babbleflow

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

/** The one place that names the public policy URLs. Settings and the Accessibility disclosure both use it. */
internal object PolicyLinks {
    const val PRIVACY = "https://babblescribe.com/privacy/"

    /**
     * Open the privacy policy in the browser panel over the app when a browser offers one (ADR 0013), otherwise in whatever app Android picks.
     * Returns false when no app can show a web page.
     */
    fun openPrivacy(c: Context): Boolean {
        if (c is android.app.Activity && BrowserPanel.open(c, PRIVACY)) return true
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY)).addCategory(Intent.CATEGORY_BROWSABLE)
        if (c !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try { c.startActivity(intent); true } catch (_: ActivityNotFoundException) { false }
    }
}
