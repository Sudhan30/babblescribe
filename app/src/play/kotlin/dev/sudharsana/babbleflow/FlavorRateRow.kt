package dev.sudharsana.babbleflow

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import dev.sudharsana.babbleflow.ui.components.NavRow

/**
 * Settings, More, About: opens the app's page on Google Play. It never calls the review popup (Google's guidance is that a button
 * must not) and asks nothing first. The GitHub build draws nothing here.
 */
@Composable internal fun FlavorRateRow(c: Context) {
    NavRow(c.getString(R.string.settings_more_rate_title), null, { if (!openStorePage(c)) c.notice(c.getString(R.string.settings_more_no_browser)) }, Modifier.testTag("settings-rate"))
}

/** The Play Store app, else the web page. Returns false when neither can be opened. */
internal fun openStorePage(c: Context): Boolean {
    val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${c.packageName}")).setPackage("com.android.vending")
    val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=${c.packageName}")).addCategory(Intent.CATEGORY_BROWSABLE)
    return listOf(market, web).any { intent ->
        if (c !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { c.startActivity(intent); true } catch (_: ActivityNotFoundException) { false }
    }
}
