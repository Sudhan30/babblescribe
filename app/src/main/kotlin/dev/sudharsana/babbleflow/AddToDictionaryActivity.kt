package dev.sudharsana.babbleflow

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import dev.sudharsana.babbleflow.ui.theme.appearanceIsDark

/**
 * Receives Android's native PROCESS_TEXT action from compatible text editors and asks the user to confirm
 * the selected text before it joins the personal dictionary.
 */
class AddToDictionaryActivity : ComponentActivity() {
    private var selected by mutableStateOf("")
    /** The word waiting for a yes to replace the spelling the dictionary holds now. */
    private var replacing by mutableStateOf<Dictionary.Entry?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        drawBehindSystemBars()
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        if (!accept(intent)) return
        setContent {
            // A ComponentActivity, not an AppCompat one: only this Compose content follows the Appearance choice; the window and system bars follow the phone.
            BabbleFlowTheme(appearanceIsDark(AppearanceMode.read(this))) {
                AddToDictionaryDialog(selected, onAdd = ::add, onDismiss = ::finish)
                replacing?.let { entry ->
                    val old = CorrectionOffers.entries(preferences()).firstOrNull { it.canonical.equals(entry.canonical, ignoreCase = true) }
                    EditorialDialog(
                        stringResource(R.string.corr_replace_title, old?.canonical.orEmpty(), DictionaryRules.normalized(entry).canonical),
                        onDismiss = { replacing = null }, confirmText = stringResource(R.string.corr_replace), onConfirm = { save(entry) },
                        dismissText = stringResource(R.string.cancel), modifier = Modifier.testTag("dictionary-replace"), protectTaps = true
                    ) { DialogText(stringResource(R.string.corr_replace_body)) }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        accept(intent)
    }

    /** Reads the selection from [source]. Closes the screen with a toast when there is nothing to add. */
    private fun accept(source: Intent?): Boolean {
        // The extras come from another app: one that cannot be read counts as no text.
        val text = runCatching { source?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.trim() }.getOrNull().orEmpty()
        if (source?.action != Intent.ACTION_PROCESS_TEXT || text.isBlank()) {
            Toast.makeText(this, R.string.dictionary_no_text, Toast.LENGTH_SHORT).show()
            finish()
            return false
        }
        selected = text
        replacing = null
        return true
    }

    private fun preferences() = getSharedPreferences(Prefs.FILE, MODE_PRIVATE)

    /** The text is one term and nothing more: it comes from another app, so it never becomes dictionary syntax. */
    private fun add(text: String) {
        val entry = Dictionary.Entry(text.trim(), emptyList())
        val check = DictionaryRules.check(entry, CorrectionOffers.entries(preferences()))
        when {
            check.problem == DictionaryRules.Problem.ALREADY_THERE -> {
                Toast.makeText(this, R.string.dictionary_already, Toast.LENGTH_SHORT).show()
                finish()
            }
            // The screen stays open, so the text can be put right.
            !check.ok -> Toast.makeText(this, getString(CorrectionOffers.problemText(check), check.other.orEmpty()), Toast.LENGTH_LONG).show()
            check.replace -> replacing = entry
            else -> save(entry)
        }
    }

    private fun save(entry: Dictionary.Entry) {
        if (CorrectionOffers.save(preferences(), entry)) Toast.makeText(this, R.string.dictionary_added, Toast.LENGTH_SHORT).show()
        finish()
    }
}
