package dev.sudharsana.babbleflow

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/**
 * "Use as connection key" in the text menu of the browser that shows a provider's key page (guided connect design, section 5). It has no screen.
 *
 * This activity is exported, so any app can send it text. It therefore accepts text only through [acceptedKeyText]: a guided setup must be open and
 * under 15 minutes old, the caller must be named by Android and must be the browser the panel used, and the text must be short. It is also switched off in
 * the manifest and on only while a setup is open ([BrowserPanel]). It never returns text, so the page is not changed, and it never logs the text.
 * The key only fills the editor: the user still taps Save.
 */
class KeyFromTextMenuActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The extras come from another app: one that cannot be read counts as no text.
        val sent = runCatching { intent?.takeIf { it.action == Intent.ACTION_PROCESS_TEXT }?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString() }.getOrNull()
        val session = BrowserPanel.activeSession()
        val opener = session?.opener
        val text = acceptedKeyText(sent, callingPackage, session)
        when {
            text != null && opener != null -> {
                GuidedKeyInbox.put(text)
                // Back to the screen that opened the page (the editor lives there), not always MainActivity. CLEAR_TOP with SINGLE_TOP brings the
                // running one forward without a second copy, which also closes the browser panel.
                startActivity(Intent(this, opener).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
            session == null || sent == null -> Toast.makeText(this, R.string.text_menu_key_no_setup, Toast.LENGTH_SHORT).show()
            else -> Toast.makeText(this, R.string.text_menu_key_refused, Toast.LENGTH_SHORT).show()
        }
        // No setResult: a PROCESS_TEXT result would replace the selection on the page.
        finish()
    }

    internal companion object {
        /**
         * The text to hand to the editor, or null to refuse. Refuses with no open setup, with a caller that Android does not name, with a caller other
         * than the setup's browser, and with text that is empty or longer than [MAX_PASTED_KEY]. An unnamed caller is refused because any app can start
         * this activity with a plain startActivity and no name while the item is on; browsers send the selection with startActivityForResult, which
         * names them. Paste key stays the way in for a browser that sends no name.
         */
        fun acceptedKeyText(sent: String?, callingPackage: String?, session: GuidedSession?): String? {
            if (session == null) return null
            if (callingPackage == null || callingPackage != session.browserPackage) return null
            if (sent == null || sent.isBlank() || sent.length > MAX_PASTED_KEY) return null
            return sent
        }
    }
}
