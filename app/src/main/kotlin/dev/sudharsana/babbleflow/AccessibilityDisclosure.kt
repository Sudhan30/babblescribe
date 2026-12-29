package dev.sudharsana.babbleflow

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.sudharsana.babbleflow.ui.components.QuietDialog

/**
 * The prominent disclosure Google Play requires before the user is sent to Accessibility settings.
 * This file is the only place allowed to start the Accessibility settings screen (a source scan test enforces it).
 */
internal object AccessibilityDisclosure {
    /** Bump whenever the text below changes, so a recorded consent can be told apart from a stale one. */
    const val VERSION = 5

    /** Text lives in strings.xml so the disclosure reads in the app's language. Its meaning is pinned by [VERSION]. */
    val TITLE = R.string.a11y_disc_title
    val AGREE = R.string.a11y_disc_agree
    val DECLINE = R.string.a11y_disc_decline
    val PARAGRAPH_IDS = listOf(
        R.string.a11y_disc_p1, R.string.a11y_disc_p2, R.string.a11y_disc_p3, R.string.a11y_disc_p4,
        R.string.a11y_disc_p5, R.string.a11y_disc_p6, R.string.a11y_disc_p7,
    )

    fun paragraphs(c: Context): List<String> = PARAGRAPH_IDS.map(c::getString)

    fun acceptedVersion(c: Context): Int = c.appPrefs().getInt(Prefs.A11Y_DISCLOSURE_VERSION, 0)

    /** Android 13 and newer open one app's accessibility page from this action. It is not a public SDK constant, so the string is spelled out. */
    private const val DETAILS_ACTION = "android.settings.ACCESSIBILITY_DETAILS_SETTINGS"

    /** The page of this one service (API 33+), or null on older Android, where only the plain list exists. */
    internal fun detailsIntent(c: Context, sdk: Int = Build.VERSION.SDK_INT): Intent? =
        if (sdk < 33) null
        else Intent(DETAILS_ACTION).putExtra(Intent.EXTRA_COMPONENT_NAME, ComponentName(c.packageName, DictationOverlayService::class.java.name).flattenToString())

    /** Records consent, then opens Android's Accessibility settings. [direct] tries this service's own page first and falls back to the list. */
    fun agree(c: Context, direct: Boolean = false) {
        record(c)
        val details = if (direct) detailsIntent(c) else null
        if (details == null || runCatching { c.startActivity(details) }.isFailure) c.openSystem(Settings.ACTION_ACCESSIBILITY_SETTINGS)
    }

    /** How the running service is switched off. Tests replace it, because Robolectric has no connection to disable. */
    internal var disableService: (DictationOverlayService) -> Unit = { it.disableSelf() }

    /** Records consent without opening anything, for people whose service was already on before this disclosure existed. */
    fun record(c: Context) = c.appPrefs().edit().putInt(Prefs.A11Y_DISCLOSURE_VERSION, VERSION).apply()

    /** True when the service is connected but the user never agreed to this text: a 0.17 or 0.18 install updated in place. */
    fun needsConsent(c: Context): Boolean = DictationOverlayService.instance != null && acceptedVersion(c) < VERSION
}

/** Names this process, so a dismissal of [ExistingServiceConsent] saved with the screen does not count in a new one. */
private var consentProcess = java.util.UUID.randomUUID().toString()

/** Shows the disclosure. Decline, Back and an outside tap only call [onDismiss]: nothing is recorded and nothing starts. */
@Composable internal fun AccessibilityDisclosureDialog(c: Context, afterAgree: () -> Unit = {}, direct: Boolean = false, onDismiss: () -> Unit) {
    DisclosureCard(c, c.getString(AccessibilityDisclosure.TITLE), c.getString(AccessibilityDisclosure.AGREE), c.getString(AccessibilityDisclosure.DECLINE), onDismiss,
        onConfirm = { AccessibilityDisclosure.agree(c, direct); afterAgree(); onDismiss() })
}

/**
 * One time prompt for people who updated with the floating mic already on. Agree records consent and opens nothing.
 * "Turn it off" switches the service off through the running service. Back or an outside tap changes nothing until the next launch of the app.
 * Android may connect the service after the first screen is drawn (seen right after an update), so the need is read again on every resume.
 */
@Composable internal fun ExistingServiceConsent(c: Context) {
    var needed by remember { mutableStateOf(AccessibilityDisclosure.needsConsent(c)) }
    LifecycleResumeEffect(Unit) { needed = AccessibilityDisclosure.needsConsent(c); onPauseOrDispose {} }
    // Saved with the screen, so a dismissal lasts this launch, through rotation and resume. A fresh launch has no saved state and a new process has another name.
    var dismissedIn by rememberSaveable { mutableStateOf("") }
    if (!needed || dismissedIn == consentProcess) return
    DisclosureCard(c, c.getString(R.string.a11y_keep_title), c.getString(R.string.a11y_keep_agree), c.getString(R.string.a11y_keep_off), { dismissedIn = consentProcess },
        onConfirm = { AccessibilityDisclosure.record(c); needed = false },
        onDecline = {
            DictationOverlayService.instance?.let(AccessibilityDisclosure.disableService)
            c.notice(c.getString(R.string.a11y_keep_off_notice))
            // Not a dismissal: if the service is on again without agreement, the next resume asks.
            needed = false
        })
}

@Composable private fun DisclosureCard(
    c: Context, title: String, confirm: String, decline: String, onDismiss: () -> Unit,
    onConfirm: () -> Unit, onDecline: () -> Unit = onDismiss,
) {
    QuietDialog(
        title = title,
        onDismiss = onDismiss,
        confirmLabel = confirm,
        onConfirm = onConfirm,
        dismissLabel = decline,
        onDismissClick = onDecline, protectTaps = true
    ) {
        AccessibilityDisclosure.paragraphs(c).forEach {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(c.getString(R.string.a11y_command_recheck), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton({ PolicyLinks.openPrivacy(c) }, Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(0.dp)) {
            Text(c.getString(R.string.settings_more_policy_title), style = MaterialTheme.typography.labelLarge)
        }
    }
}
